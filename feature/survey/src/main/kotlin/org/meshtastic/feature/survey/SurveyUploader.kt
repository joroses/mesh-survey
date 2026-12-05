/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.feature.survey

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.retry
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Single
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.util.safeCatching
import java.net.UnknownHostException
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Uploads every measurement SigSleuth does not have yet, oldest session first, in batches of [BATCH_SIZE], from the
 * sessions the user lets go ([SurveySession.upload]); the others stay on the phone. Each batch is the rows after the
 * session's `uploaded_seq`; the `last_seq` the server returns becomes the new `uploaded_seq`. The server ignores rows
 * it already holds, so a repeated batch saves nothing twice.
 *
 * A run stops at the first failure and saves its error; the next run tries again. With automatic uploads on, a failed
 * run also queues [SurveyUploadRetry], which tries again once the phone is online ([SurveyUploadRuns]). Two runs never
 * overlap, so each request gets [REQUEST_TIMEOUT] and no automatic retries: on a weak link, one run must not keep
 * Upload now and the final upload at Stop waiting for minutes. Without internet ([SurveyInternet]) a run sends nothing.
 *
 * Each reply names the node SigSleuth decided every saved row heard; those of relayed packets go to [answers], and the
 * newest for each relay byte is saved ([SavedAnswer]). It also says what each row adds to SigSleuth's map, which is
 * saved on the row and counted on its session ([SurveyNews]).
 */
// Injected collaborators, and one small function per step of a run.
@Suppress("LongParameterList", "TooManyFunctions")
@Single
class SurveyUploader(
    private val dao: SurveyDao,
    private val settings: SurveySettings,
    private val http: HttpClient,
    private val clock: SurveyClock,
    private val scope: ApplicationCoroutineScope,
    private val retry: SurveyUploadRetry,
    private val answers: SurveyAnswers,
    private val internet: SurveyInternet,
) {
    private val runs = Mutex()

    // Set by the run's first reply that ignores quiet squares, so the other sessions don't each post theirs.
    private var serverIgnoresQuiet = false

    // Starting a session and flipping the automatic switch take turns, so a switch flipped as a session starts
    // either reaches that session's flag or is read by the start.
    private val consent = Mutex()
    private val mutableUploading = MutableStateFlow(false)
    val uploading: StateFlow<Boolean> = mutableUploading.asStateFlow()

    /** Lets [sessionId] go to SigSleuth and uploads it, for the Upload buttons. */
    fun uploadNow(sessionId: String) {
        scope.launch {
            // A session that cannot be marked is not sent; the run still sends the sessions already allowed.
            safeCatching { dao.setUpload(sessionId, true) }.onSuccess { answers.consent?.invoke(sessionId, true) }
            upload()
        }
    }

    /** Uploads the sessions already allowed, for Upload all; it allows no other. */
    fun uploadAll() {
        scope.launch { upload() }
    }

    /**
     * Runs [start] with whether the new session may be uploaded: automatic uploads are on, and unreadable settings keep
     * it on the phone. [start] must have published its session by the time it returns, for [setAutomatic] to find.
     */
    suspend fun startSession(start: suspend (upload: Boolean) -> Boolean): Boolean = consent.withLock {
        start(safeCatching { settings.current().automatic }.getOrDefault(false))
    }

    /**
     * Turns automatic uploads on or off; the session [recordingSessionId] returns, the one recording now if any,
     * follows the switch. It is read after any start in progress. Rows already sent stay on the server; turning it off
     * keeps the rest of the session on the phone.
     */
    suspend fun setAutomatic(automatic: Boolean, recordingSessionId: () -> String?) = consent.withLock {
        settings.setAutomatic(automatic)
        recordingSessionId()?.let { id ->
            safeCatching { dao.setUpload(id, automatic) }.onSuccess { answers.consent?.invoke(id, automatic) }
        }
    }

    /**
     * Saves where to upload. A new URL starts every session's upload over, since the old server's progress and counts
     * say nothing about the new one; rows a server already holds cost only the resend.
     */
    suspend fun saveServer(url: String, user: String, password: String) {
        if (!settings.saveServer(url, user, password)) return
        // After any run in flight: it still posts to the old server and would save its progress over the reset.
        runs.withLock {
            safeCatching { dao.resetUploads() }
            answers.serverChanged?.invoke()
        }
    }

    /**
     * [SurveyUploadRuns] calls this while recording and after a failure, the service once when the session ends.
     * Returns false when a later run may get further, as [upload] does.
     */
    suspend fun uploadIfAutomatic(): Boolean {
        // An unreadable settings file skips this run but keeps a queued background retry alive.
        val target = safeCatching { settings.current() }.getOrNull() ?: return false
        return if (target.automatic) upload() else true
    }

    /**
     * Returns false when settings could not be read or a session failed to upload, so a later run may get further. A
     * missing or invalid URL returns true: nothing will change until it is fixed.
     */
    suspend fun upload(): Boolean = runs.withLock {
        val target = safeCatching { settings.current() }.getOrNull() ?: return@withLock false
        if (target.url.isBlank()) return@withLock true
        mutableUploading.value = true
        val sent =
            try {
                send(target)
            } finally {
                mutableUploading.value = false
            }
        // Surveys go where no gateway listens, often with no mobile data either: try again once the phone is online.
        if (!sent && target.automatic) {
            safeCatching { retry.schedule() }.onFailure { Logger.w { "Signal survey upload retry not queued: $it" } }
        }
        sent
    }

    private suspend fun send(target: SurveyUploadSettings): Boolean {
        // A database error ends the run like a network error; the next run tries again.
        val sessions = safeCatching { dao.sessionsToUpload() }.getOrNull() ?: return false
        serverIgnoresQuiet = false
        return if (isUploadUrl(target.url)) {
            // all() stops at the first failure.
            sessions.all { safeCatching { uploadSession(it.session, target) }.getOrDefault(false) }
        } else {
            sessions.firstOrNull()?.let { safeCatching { dao.uploadFailed(it.session.id, INVALID_URL) } }
            true
        }
    }

    /**
     * Returns false at the first failure, after saving its error on the session. Tells the recorder how the run went,
     * with the session's [SurveyNews] counted once at its end rather than per batch: a count reads the whole session
     * and holds the write lock the recorder waits on.
     */
    private suspend fun uploadSession(session: SurveySession, target: SurveyUploadSettings): Boolean {
        var progress = SurveyUploadProgress(session.serverKept + session.serverSkipped, news = null, failed = true)
        var saved = false
        try {
            val sent =
                sendBatches(session, target) { acknowledged ->
                    saved = true
                    progress = progress.copy(acknowledged = acknowledged)
                    answers.progress?.invoke(session.id, progress.copy(failed = false))
                } && sendQuiet(session, target)
            progress = progress.copy(failed = !sent)
            return sent
        } finally {
            // Also when recording stops and cancels the run, so the batches it saved are counted.
            withContext(NonCancellable) {
                val news = if (saved) safeCatching { dao.recountNews(session.id) }.getOrNull() else null
                answers.progress?.invoke(session.id, progress.copy(news = news))
            }
        }
    }

    /** Sends [session]'s batches; [onSaved] gets how many measurements SigSleuth has answered for after each. */
    @Suppress("ReturnCount")
    private suspend fun sendBatches(
        session: SurveySession,
        target: SurveyUploadSettings,
        onSaved: (acknowledged: Long) -> Unit,
    ): Boolean {
        var afterSeq = session.uploadedSeq
        var kept = session.serverKept
        var skipped = session.serverSkipped
        val skipReasons = decodeSkipReasons(session.serverSkipReasons).toMutableMap()
        while (true) {
            // Checked before every batch: automatic uploads may have been turned off while this run was sending.
            if (!dao.uploadAllowed(session.id)) return true
            val rows = dao.measurementsAfter(session.id, afterSeq, BATCH_SIZE)
            if (rows.isEmpty()) return true
            // Also before each later batch: the network may have gone since the last one.
            if (!isLocalUrl(target.url) && !internet.online()) {
                dao.uploadFailed(session.id, NO_CONNECTION)
                return false
            }
            val ack = post(target, UploadRequest(session.toUpload(), rows.map { it.toUpload() }))
            val response = ack.getOrElse { error ->
                dao.uploadFailed(session.id, errorText(error))
                Logger.w { "Signal survey upload failed: ${error.message}" }
                return false
            }
            val lastSeq = response.lastSeq
            if (lastSeq == null) {
                dao.uploadFailed(session.id, "Unexpected reply from the server")
                return false
            }
            // Counted only when the phone records the batch, so a batch sent again is not counted twice.
            // An older server counts the cell cap among its skip reasons; it is no fault of the packets.
            val unusable = response.skipped - CELL_CAP
            kept += response.saved + response.alreadySaved + response.capped + (response.skipped[CELL_CAP] ?: 0)
            skipped += unusable.values.sum()
            unusable.forEach { (reason, count) ->
                skipReasons[reason] = skipReasons.getOrElse(reason) { 0 } + count
            }
            val heard = serverAnswers(rows, response)
            dao.batchUploaded(
                session.id,
                lastSeq,
                clock.wallTimeMs(),
                kept,
                skipped,
                skipReasons.takeIf { it.isNotEmpty() }?.let { json.encodeToString(it) },
                serverNew(response),
                // Rows go up in seq, so a byte's last answer here is its newest, and newer than any saved before.
                heard.associateBy { it.relayByte }.values.map { it.saved(session.id) },
            )
            answers.listener?.invoke(session.id, heard)
            onSaved(kept + skipped)
            // A server that acknowledges less than it was sent would otherwise get the same batch forever.
            if (lastSeq < rows.last().seq) {
                dao.uploadFailed(session.id, "Server kept $lastSeq of ${rows.last().seq}")
                return false
            }
            afterSeq = lastSeq
        }
    }

    /**
     * Sends an ended session's quiet squares, once its measurements are all sent. They add nothing to the session's
     * counts. An older server ignores them, so they wait for one that keeps them.
     */
    @Suppress("ReturnCount")
    private suspend fun sendQuiet(session: SurveySession, target: SurveyUploadSettings): Boolean {
        val endedAt = session.endedAt
        val skip = serverIgnoresQuiet || session.quietUploaded || session.status == SurveyStatus.RECORDING
        if (skip || endedAt == null) return true
        val squares = dao.quietSquares(session.id)
        for (chunk in squares.chunked(BATCH_SIZE)) {
            if (!dao.uploadAllowed(session.id)) return true
            if (!isLocalUrl(target.url) && !internet.online()) {
                dao.uploadFailed(session.id, NO_CONNECTION)
                return false
            }
            val quiet = UploadQuiet(endedAt, chunk.map { UploadQuietSquare(it.x, it.y, it.dwellMs) })
            val response =
                post(target, UploadRequest(session.toUpload(), emptyList(), quiet)).getOrElse { error ->
                    dao.uploadFailed(session.id, errorText(error))
                    return false
                }
            if (response.quietSaved == null) {
                serverIgnoresQuiet = true
                dao.clearUploadError(session.id)
                return true
            }
        }
        if (squares.isNotEmpty()) dao.quietUploaded(session.id)
        return true
    }

    private suspend fun post(target: SurveyUploadSettings, request: UploadRequest): Result<UploadResponse> =
        safeCatching {
            val response =
                http.post(target.url.trimEnd('/') + UPLOAD_PATH) {
                    timeout {
                        requestTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds
                        connectTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds
                        socketTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds
                    }
                    // The next run sends the batch again, and the server ignores rows it already has.
                    retry { noRetry() }
                    authorize(target)
                    setBody(TextContent(json.encodeToString(request), ContentType.Application.Json))
                }
            if (!response.status.isSuccess()) throw UploadException("HTTP ${response.status.value}")
            json.decodeFromString<UploadResponse>(response.bodyAsText())
        }

    private class UploadException(message: String) : Exception(message)

    companion object {
        const val UPLOAD_PATH = "/api/v1/coverage/uploads"
        const val BATCH_SIZE = 500
        private const val INVALID_URL = "The SigSleuth URL must start with https://"

        /**
         * The saved error when Android says the phone has no internet, or the server's name could not be looked up: no
         * internet, or a wrong server name.
         */
        const val NO_CONNECTION = "No connection"

        /** The skip reason an older server gives for [UploadResponse.capped]. */
        const val CELL_CAP = "cell_cap"
        val REQUEST_TIMEOUT = 20.seconds

        /** A session's saved skip reasons; an unreadable value counts as none. */
        fun decodeSkipReasons(text: String?): Map<String, Long> =
            text?.let { safeCatching { json.decodeFromString<Map<String, Long>>(it) }.getOrNull() }.orEmpty()

        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = true
        }
    }
}

/** Hands SigSleuth's answers from upload replies to the recorder, which shows those of the session it records. */
@Single
class SurveyAnswers {
    @Volatile var listener: ((sessionId: String, answers: List<ServerAnswer>) -> Unit)? = null

    @Volatile var progress: ((sessionId: String, progress: SurveyUploadProgress) -> Unit)? = null

    /** Automatic uploads were turned on or off, and the recording session [sessionId] with them. */
    @Volatile var consent: ((sessionId: String, upload: Boolean) -> Unit)? = null

    /** Every session's upload starts over for a new server; what the old one said no longer holds. */
    @Volatile var serverChanged: (() -> Unit)? = null
}

/**
 * Where a session's upload stands after a batch or at the end of a run: how many of its measurements SigSleuth has
 * answered for, and what they measured and added ([news], counted only at the end of a run that saved a batch).
 */
data class SurveyUploadProgress(val acknowledged: Long, val news: SurveyNews?, val failed: Boolean)

/**
 * Whether the reply says each row adds a cell to the map, as [SurveyNews.NEW_CELL] or 0 by seq; empty from servers that
 * do not say.
 */
internal fun serverNew(response: UploadResponse): Map<Long, Int> = response.heard
    .mapNotNull { heard -> heard.newCell?.let { heard.seq to if (it) SurveyNews.NEW_CELL else 0 } }
    .toMap()

/**
 * [SurveyUploader.NO_CONNECTION] when the server's name could not be looked up, which is what having no internet looks
 * like, so the screen can say so in words; else the error's own message.
 */
private fun errorText(error: Throwable): String =
    if (generateSequence(error) { it.cause }.any { it is UnknownHostException }) {
        SurveyUploader.NO_CONNECTION
    } else {
        (error.message ?: error::class.simpleName.orEmpty()).take(MAX_ERROR_LENGTH)
    }

private const val MAX_ERROR_LENGTH = 120

/** The upload password as HTTP Basic. SigSleuth ignores the user name, so a password alone must still be sent. */
internal fun HttpRequestBuilder.authorize(target: SurveyUploadSettings) {
    if (target.user.isNotBlank() || target.password.isNotEmpty()) {
        val credentials = Base64.encode("${target.user}:${target.password}".encodeToByteArray())
        header(HttpHeaders.Authorization, "Basic $credentials")
    }
}

/** SigSleuth's answers for the [rows] this phone thought relayed, from the reply to their upload. */
internal fun serverAnswers(rows: List<SurveyMeasurement>, response: UploadResponse): List<ServerAnswer> {
    val heard = response.heard.associateBy { it.seq }
    val names =
        response.nodes
            .mapNotNull { node ->
                (node.shortName?.takeIf(String::isNotBlank) ?: node.longName?.takeIf(String::isNotBlank))?.let {
                    node.nodeId to it
                }
            }
            .toMap()
    return rows.mapNotNull { row ->
        val relayByte = row.relayByte?.takeUnless { row.isDirect() }
        val answer = heard[row.seq]
        if (relayByte == null || answer == null) return@mapNotNull null
        ServerAnswer(
            row.seq,
            row.heardAtMs,
            relayByte,
            answer.nodeId,
            answer.how,
            answer.nodeId?.let(names::get),
            answer.candidates.map { candidate ->
                ServerCandidate(
                    candidate.nodeId,
                    candidate.shortName?.takeIf(String::isNotBlank) ?: candidate.longName?.takeIf(String::isNotBlank),
                    candidate.km,
                )
            },
            answer.evidence(),
            answer.nearNodeId?.let { node -> answer.nearKm?.let { km -> NearEvidence(node, names[node], km) } },
        )
    }
}

private fun UploadHeard.evidence(): LinkEvidence? = when {
    linkKm == null || linkOffsetMs == null || linkMine == null -> null
    else -> LinkEvidence(linkKm, linkOffsetMs, linkMine, linkRssi)
}

@Serializable
internal data class UploadRequest(
    val session: UploadSession,
    val measurements: List<UploadMeasurement>,
    val quiet: UploadQuiet? = null,
)

/** A session's [SurveyQuiet] squares, sent once it has ended at [endedAtMs]. */
@Serializable
internal data class UploadQuiet(@SerialName("ended_at_ms") val endedAtMs: Long, val squares: List<UploadQuietSquare>)

@Serializable internal data class UploadQuietSquare(val x: Int, val y: Int, @SerialName("dwell_ms") val dwellMs: Long)

@Serializable
internal data class UploadSession(
    val id: String,
    @SerialName("receiver_node_id") val receiverNodeId: Long,
    @SerialName("receiver_name") val receiverName: String,
    @SerialName("modem_preset") val modemPreset: String?,
    @SerialName("spreading_factor") val spreadingFactor: Int,
    @SerialName("bandwidth_khz") val bandwidthKhz: Float,
    @SerialName("frequency_mhz") val frequencyMhz: Float?,
    @SerialName("app_version") val appVersion: String,
)

@Serializable
internal data class UploadMeasurement(
    val seq: Long,
    @SerialName("heard_at_ms") val heardAtMs: Long,
    val latitude: Double?,
    val longitude: Double?,
    @SerialName("accuracy_m") val accuracyM: Float?,
    @SerialName("fix_age_ms") val fixAgeMs: Long?,
    @SerialName("sender_node_id") val senderNodeId: Long,
    @SerialName("recipient_node_id") val recipientNodeId: Long,
    @SerialName("packet_id") val packetId: Long,
    @SerialName("rx_snr") val rxSnr: Float?,
    @SerialName("rx_rssi") val rxRssi: Int?,
    @SerialName("hop_start") val hopStart: Int,
    @SerialName("hop_limit") val hopLimit: Int,
    @SerialName("relay_byte") val relayByte: Int?,
    @SerialName("ok_to_mqtt") val okToMqtt: Boolean?,
    @SerialName("default_key") val defaultKey: Boolean?,
)

/**
 * SigSleuth's answer: [lastSeq] is the batch's highest seq, saved or not, null without measurements; [skipped] counts
 * unusable rows by reason, and [capped] usable ones not saved, as the session already had enough where they were heard.
 * [heard] has the node each usable row heard, or possible relays when unknown, and [nodes] the names of those named;
 * older servers send neither. [quietSaved] counts new quiet squares; null from a server that ignores them.
 */
@Serializable
internal data class UploadResponse(
    val saved: Long = 0,
    @SerialName("already_saved") val alreadySaved: Long = 0,
    val skipped: Map<String, Long> = emptyMap(),
    val capped: Long = 0,
    @SerialName("last_seq") val lastSeq: Long? = null,
    val heard: List<UploadHeard> = emptyList(),
    val nodes: List<UploadNode> = emptyList(),
    @SerialName("quiet_saved") val quietSaved: Long? = null,
)

@Serializable
internal data class UploadHeard(
    val seq: Long,
    @SerialName("node_id") val nodeId: Long? = null,
    val how: String,
    val candidates: List<UploadCandidate> = emptyList(),
    /** A survey link's evidence (see [LinkEvidence]); null for other answers, and older servers send none. */
    @SerialName("link_km") val linkKm: Double? = null,
    @SerialName("link_offset_ms") val linkOffsetMs: Long? = null,
    @SerialName("link_mine") val linkMine: Boolean? = null,
    @SerialName("link_rssi") val linkRssi: Int? = null,
    /** A near link's evidence (see [NearEvidence]); null for other answers, and older servers send none. */
    @SerialName("near_node_id") val nearNodeId: Long? = null,
    @SerialName("near_km") val nearKm: Double? = null,
    /** Whether the row adds a cell to the map; older servers do not say. */
    @SerialName("new_cell") val newCell: Boolean? = null,
)

@Serializable
internal data class UploadCandidate(
    @SerialName("node_id") val nodeId: Long,
    @SerialName("long_name") val longName: String? = null,
    @SerialName("short_name") val shortName: String? = null,
    val km: Double,
)

@Serializable
internal data class UploadNode(
    @SerialName("node_id") val nodeId: Long,
    @SerialName("long_name") val longName: String? = null,
    @SerialName("short_name") val shortName: String? = null,
)

private fun SurveySession.toUpload() = UploadSession(
    id,
    receiverNodeId,
    receiverName,
    modemPreset,
    spreadingFactor,
    bandwidthKhz,
    frequencyMhz,
    appVersion,
)

private fun SurveyMeasurement.toUpload() = UploadMeasurement(
    seq = seq,
    heardAtMs = heardAtMs,
    latitude = latitude,
    longitude = longitude,
    accuracyM = accuracyM,
    fixAgeMs = fixAgeMs,
    senderNodeId = senderNodeId,
    recipientNodeId = recipientNodeId,
    packetId = packetId,
    rxSnr = rxSnr,
    rxRssi = rxRssi,
    // Raw: a hop start of 0 is either firmware older than hop counts or a zero-hop packet, and SigSleuth tells them
    // apart with the relay byte (known_hop_start).
    hopStart = hopStart,
    hopLimit = hopLimit,
    relayByte = relayByte,
    okToMqtt = okToMqtt,
    defaultKey = defaultKey,
)

/** When automatic uploads run: while recording, and in the background retry after a failure. */
@Single
class SurveyUploadRuns(private val uploader: SurveyUploader, private val internet: SurveyInternet) {
    /**
     * The service's runs while recording: each after [recordingDelay], or as soon as the phone gets the internet back
     * during that wait, so a session uploads soon after a dead zone rather than at the end of a ten-minute wait.
     */
    suspend fun whileRecording(): Nothing {
        var failures = 0
        while (true) {
            // Back online: the internet gone, then confirmed again by Android.
            withTimeoutOrNull(recordingDelay(failures)) { internet.changes().dropWhile { it }.first { it } }
            failures = if (uploader.uploadIfAutomatic()) 0 else failures + 1
        }
    }

    /**
     * For [SurveyUploadWorker], which WorkManager starts as soon as a network connects. Android confirms that it
     * reaches the internet a few seconds later; a run before then would only save No connection and back off.
     */
    suspend fun retryWhenOnline(): Boolean {
        withTimeoutOrNull(INTERNET_WAIT) { internet.changes().first { it } }
        return uploader.uploadIfAutomatic()
    }

    companion object {
        /** How long [retryWhenOnline] waits for Android to confirm the internet before running anyway. */
        val INTERNET_WAIT = 30.seconds

        /**
         * How long [whileRecording] waits before its next run, unless the phone gets the internet back first: a minute,
         * doubled after each run in a row that failed ([failures]), up to ten.
         */
        fun recordingDelay(failures: Int): Duration =
            (RECORDING_DELAY_BASE * (1 shl failures.coerceIn(0, MAX_DOUBLINGS))).coerceAtMost(RECORDING_DELAY_MAX)

        private val RECORDING_DELAY_BASE = 1.minutes
        private val RECORDING_DELAY_MAX = 10.minutes

        /** 16 minutes, already past [RECORDING_DELAY_MAX]; more would only overflow. */
        private const val MAX_DOUBLINGS = 4
    }
}
