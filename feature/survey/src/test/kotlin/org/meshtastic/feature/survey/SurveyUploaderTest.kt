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

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import java.io.IOException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SurveyUploaderTest {
    private val dao = FakeSurveyDao()
    private val settings =
        object : SurveySettings {
            override val settings =
                MutableStateFlow(SurveyUploadSettings(url = "https://maps.example/", user = "u", password = "p"))

            /** Set to make every read fail, as an unreadable settings file does. */
            var readError: IOException? = null

            override suspend fun current(): SurveyUploadSettings = readError?.let { throw it } ?: super.current()

            override suspend fun saveServer(url: String, user: String, password: String): Boolean {
                val changed = settings.value.url != url
                settings.value = settings.value.copy(url = url, user = user, password = password)
                return changed
            }

            override suspend fun setAutomatic(automatic: Boolean) {
                settings.value = settings.value.copy(automatic = automatic)
            }

            override val carMode = MutableStateFlow(false)

            override suspend fun setCarMode(carMode: Boolean) = Unit

            override val sounds = MutableStateFlow(SurveySounds())

            override suspend fun setSounds(sounds: SurveySounds) = Unit
        }
    private val clock =
        object : SurveyClock {
            override fun wallTimeMs() = 1_000L

            override fun elapsedRealtimeMs() = 0L
        }

    /** Bodies the server received, and what it answers: it saves every batch unless [fail] is set. */
    private val received = mutableListOf<JsonObject>()
    private var fail = false

    /** Thrown by the client instead of an answer, as the network layer throws when the phone is offline. */
    private var thrown: Throwable? = null
    private var authorization: String? = null

    /** How many times a background retry was queued. */
    private var retries = 0

    /** Rows the server skips in every batch, by reason. */
    private var skipPerBatch = emptyMap<String, Int>()

    /** Rows each batch's reply leaves out over the cell cap. */
    private var cappedPerBatch = 0

    /** Runs as each batch arrives, before the server answers. */
    private var onBatch: () -> Unit = {}

    /** More fields for every answer, such as the heard nodes; none, as from an older server, by default. */
    private var replyFields = ""

    /** The answer's fields for quiet squares, which come with no measurements; none from an older server. */
    private var quietReply = """, "quiet_saved": 1"""

    /** Whether the server answers a batch without saying which rows it has. */
    private var keepsNone = false

    private val answers = SurveyAnswers()

    /** Whether Android says the phone reaches the internet, and its changes. */
    private val internet = MutableStateFlow(true)
    private var online by internet::value

    /** How many times a run asked whether the phone is online, which it does just before sending a batch. */
    private var onlineChecks = 0

    /** Every request the server got, including those it failed. */
    private var requests = 0

    private fun TestScope.uploader(): SurveyUploader {
        val engine = MockEngine { request ->
            requests++
            authorization = request.headers[HttpHeaders.Authorization]
            thrown?.let { throw it }
            if (fail) return@MockEngine respondError(HttpStatusCode.ServiceUnavailable)
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            received += body
            onBatch()
            val rows = body.getValue("measurements").jsonArray
            if (rows.isEmpty()) {
                return@MockEngine respond(
                    """{"last_seq": null$quietReply}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
            if (keepsNone) {
                return@MockEngine respond(
                    """{"saved": 0, "last_seq": null}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
            val lastSeq = rows.last().jsonObject.getValue("seq").jsonPrimitive.long
            val skipped = skipPerBatch.entries.joinToString { (reason, count) -> "\"$reason\": $count" }
            respond(
                """{"saved": ${rows.size - skipPerBatch.values.sum() - cappedPerBatch}, "already_saved": 0, """ +
                    """"skipped": {$skipped}, "capped": $cappedPerBatch, "last_seq": $lastSeq$replyFields}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        return SurveyUploader(
            dao,
            settings,
            // Retries like the app's shared client, which the uploader must turn off.
            HttpClient(engine) {
                install(HttpRequestRetry) {
                    retryOnException(maxRetries = 3, retryOnTimeout = true)
                    retryOnServerErrors(maxRetries = 3)
                    constantDelay(millis = 1, randomizationMs = 0)
                }
            },
            clock,
            object : ApplicationCoroutineScope, CoroutineScope by backgroundScope {},
            object : SurveyUploadRetry {
                override fun schedule() {
                    retries++
                }
            },
            answers,
            fakeInternet,
        )
    }

    private val fakeInternet =
        object : SurveyInternet {
            override fun online(): Boolean {
                onlineChecks++
                return online
            }

            override fun changes(): Flow<Boolean> = internet
        }

    private fun runs(uploader: SurveyUploader) = SurveyUploadRuns(uploader, fakeInternet)

    private suspend fun record(sessionId: String, count: Int, upload: Boolean = true) {
        if (dao.sessions.none { it.id == sessionId }) {
            dao.insertSession(
                SurveySession(
                    id = sessionId,
                    startedAt = dao.sessions.size.toLong(),
                    receiverNodeId = 1,
                    receiverName = "Survey node",
                    modemPreset = "LONG_FAST",
                    spreadingFactor = 11,
                    bandwidthKhz = 250f,
                    frequencyMhz = 869.525f,
                    appVersion = "test",
                    upload = upload,
                ),
            )
        }
        repeat(count) {
            dao.insertMeasurement(
                SurveyMeasurement(
                    sessionId = sessionId,
                    heardAtMs = 1,
                    latitude = 41.9,
                    longitude = 1.57,
                    accuracyM = 5f,
                    fixAgeMs = 300,
                    senderNodeId = 2,
                    recipientNodeId = 4_294_967_295,
                    packetId = 3,
                    rxSnr = 0f,
                    rxRssi = null,
                    hopStart = 3,
                    hopLimit = 1,
                    relayByte = 0x1a,
                    okToMqtt = false,
                ),
            )
        }
    }

    @Test
    fun `batches advance uploaded_seq, and a rerun sends nothing twice`() = runTest {
        record("a", SurveyUploader.BATCH_SIZE + 1)
        record("b", 2)
        val uploader = uploader()

        uploader.upload()
        uploader.upload()

        assertEquals(listOf(500, 1, 2), received.map { it.getValue("measurements").jsonArray.size })
        assertEquals(
            listOf("a", "a", "b"),
            received.map { it.getValue("session").jsonObject["id"]!!.jsonPrimitive.content },
        )
        assertEquals(listOf(501L, 503L), dao.sessions.map { it.uploadedSeq })
        assertEquals("Basic dTpw", authorization)
    }

    @Test
    fun `SigSleuth's answers for the packets heard relayed go to the recorder`() = runTest {
        record("a", 1)
        // Heard straight from its sender, 0x1a: the phone needs no answer for it.
        dao.insertMeasurement(dao.measurements.single().copy(senderNodeId = 0x1a, hopLimit = 3))
        replyFields =
            """, "heard": [{"seq": 1, "node_id": 26, "how": "survey_link"}, """ +
            """{"seq": 2, "node_id": 26, "how": "direct"}], """ +
            """"nodes": [{"node_id": 26, "long_name": "Hill", "short_name": " "}]"""
        val seen = mutableListOf<Pair<String, List<ServerAnswer>>>()
        answers.listener = { session, list -> seen += session to list }

        uploader().upload()

        assertEquals(listOf("a" to listOf(ServerAnswer(1, 1, 0x1a, 26, "survey_link", "Hill"))), seen)
    }

    @Test
    fun `SigSleuth's newest answer for each relay byte is saved, with no recorder listening`() = runTest {
        record("a", 2)
        dao.insertMeasurement(dao.measurements.last().copy(relayByte = 0x2b))
        replyFields =
            """, "heard": [{"seq": 1, "node_id": null, "how": "unknown"}, """ +
            """{"seq": 2, "node_id": 26, "how": "survey_link"}, {"seq": 3, "node_id": 43, "how": "reported"}], """ +
            """"nodes": [{"node_id": 26, "long_name": "Hill", "short_name": "HL"}]"""

        uploader().upload()

        assertEquals(
            setOf(ServerAnswer(2, 1, 0x1a, 26, "survey_link", "HL"), ServerAnswer(3, 1, 0x2b, 43, "reported", null)),
            dao.answers("a").toSet(),
        )
    }

    @Test
    fun `an unknown relay keeps the server's ordered candidate hints`() = runTest {
        record("a", 1)
        replyFields =
            """, "heard": [{"seq": 1, "node_id": null, "how": "unknown", "candidates": [""" +
            """{"node_id": 282, "long_name": "Hill", "short_name": " ", "km": 1.2}, """ +
            """{"node_id": 538, "long_name": "Tower", "short_name": "TW", "km": 3.4}, """ +
            """{"node_id": 794, "long_name": null, "short_name": null, "km": 5.6}]}]"""
        val seen = mutableListOf<ServerAnswer>()
        answers.listener = { _, list -> seen += list }

        uploader().upload()

        assertEquals(
            listOf(
                ServerAnswer(
                    1,
                    1,
                    0x1a,
                    null,
                    "unknown",
                    null,
                    listOf(
                        ServerCandidate(282, "Hill", 1.2),
                        ServerCandidate(538, "TW", 3.4),
                        ServerCandidate(794, null, 5.6),
                    ),
                ),
            ),
            seen,
        )
    }

    @Test
    fun `a survey link keeps where and when its relay was heard directly`() = runTest {
        record("a", 2)
        // Seq 2's link has no evidence, as an older server answers.
        replyFields =
            """, "heard": [{"seq": 1, "node_id": 26, "how": "survey_link", "link_km": 2.3, """ +
            """"link_offset_ms": -2400000, "link_mine": true, "link_rssi": -97}, """ +
            """{"seq": 2, "node_id": 26, "how": "survey_link"}]"""
        val seen = mutableListOf<ServerAnswer>()
        answers.listener = { _, list -> seen += list }

        uploader().upload()

        assertEquals(listOf(LinkEvidence(2.3, -2_400_000, true, -97), null), seen.map { it.evidence })
    }

    @Test
    fun `a near link keeps the node it was linked to and how far that is`() = runTest {
        record("a", 2)
        // Seq 2's link has no evidence, as an older server answers.
        replyFields =
            """, "heard": [{"seq": 1, "node_id": 26, "how": "near_link", "near_node_id": 282, "near_km": 6.8}, """ +
            """{"seq": 2, "node_id": 26, "how": "near_link"}], """ +
            """"nodes": [{"node_id": 282, "long_name": "Hill", "short_name": "HL"}]"""
        val seen = mutableListOf<ServerAnswer>()
        answers.listener = { _, list -> seen += list }

        uploader().upload()

        assertEquals(listOf(NearEvidence(282, "HL", 6.8), null), seen.map { it.near })
    }

    @Test
    fun `a private session stays on the phone until its Upload button sends it`() = runTest {
        record("private", 2, upload = false)
        record("shared", 1)
        val uploader = uploader()

        uploader.upload()
        assertEquals(listOf("shared"), received.map { it.getValue("session").jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(0L, dao.sessions.first().uploadedSeq)

        uploader.uploadNow("private")
        // Starts the button's run, which then holds the run lock while the mock server answers off this dispatcher;
        // a second run waits for it and finds nothing left.
        testScheduler.runCurrent()
        assertTrue(uploader.upload())

        assertEquals(2, received.size)
        assertEquals("private", received.last().getValue("session").jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(2L, dao.sessions.first().uploadedSeq)
    }

    @Test
    fun `turning automatic uploads off keeps the rest of the recording session here`() = runTest {
        record("a", 2)
        val uploader = uploader()
        uploader.upload()

        record("a", 2)
        uploader.setAutomatic(false) { "a" }
        assertFalse(settings.settings.value.automatic)
        uploader.upload()

        assertEquals(1, received.size)
        assertEquals(2L, dao.sessions.single().uploadedSeq)

        uploader.setAutomatic(true) { "a" }
        uploader.upload()
        assertEquals(4L, dao.sessions.single().uploadedSeq)
    }

    @Test
    fun `a session made private during a run gets no further batch`() = runTest {
        record("a", SurveyUploader.BATCH_SIZE + 1)
        val uploader = uploader()
        onBatch = { dao.sessions.replaceAll { it.copy(upload = false) } }

        assertTrue(uploader.upload())

        assertEquals(1, received.size)
        assertEquals(SurveyUploader.BATCH_SIZE.toLong(), dao.sessions.single().uploadedSeq)
    }

    @Test
    fun `a new server URL gets every row again, with its own counts`() = runTest {
        record("a", 2)
        skipPerBatch = mapOf("no_position" to 1)
        val uploader = uploader()
        uploader.upload()

        uploader.saveServer("https://maps.example/", "u", "new password")
        uploader.upload()
        assertEquals(1, received.size) // Same server: nothing to send.

        uploader.saveServer("https://other.example", "u", "p")
        assertEquals(0L, dao.sessions.single().uploadedSeq)
        assertEquals(0L, dao.sessions.single().serverKept)
        assertNull(dao.sessions.single().serverSkipReasons)
        uploader.upload()

        assertEquals(2, received.size)
        assertEquals(2, received.last().getValue("measurements").jsonArray.size)
        assertEquals(1L, dao.sessions.single().serverKept)
        assertEquals(1L, dao.sessions.single().serverSkipped)
    }

    @Test
    fun `a password without a user name is still sent, and none without either`() = runTest {
        record("a", 1)
        settings.settings.value = SurveyUploadSettings(url = "https://maps.example/", password = "p")
        val uploader = uploader()

        uploader.upload()
        assertEquals("Basic OnA=", authorization)

        record("a", 1)
        settings.settings.value = SurveyUploadSettings(url = "https://maps.example/")
        uploader.upload()
        assertNull(authorization)
    }

    @Test
    fun `unreadable settings keep the run retryable until settings can be read`() = runTest {
        record("a", 1)
        settings.readError = IOException("disk")
        val uploader = uploader()

        assertFalse(uploader.uploadIfAutomatic())
        assertFalse(uploader.upload())

        assertTrue(received.isEmpty())
        assertEquals(0L, dao.sessions.single().uploadedSeq)

        settings.readError = null
        assertTrue(uploader.uploadIfAutomatic())
        assertEquals(1L, dao.sessions.single().uploadedSeq)
    }

    @Test
    fun `missing readings are sent as null, a zero SNR as zero`() = runTest {
        record("a", 1)

        uploader().upload()

        val row = received.single().getValue("measurements").jsonArray.single().jsonObject
        assertEquals("null", row.getValue("rx_rssi").toString())
        assertEquals("0.0", row.getValue("rx_snr").toString())
        assertEquals(26, row.getValue("relay_byte").jsonPrimitive.content.toInt())
        assertEquals("false", row.getValue("ok_to_mqtt").toString())
        assertEquals("null", row.getValue("default_key").toString())
    }

    @Test
    fun `the session sends its bandwidth and frequency`() = runTest {
        record("a", 1)

        uploader().upload()

        val session = received.single().getValue("session").jsonObject
        assertEquals("250.0", session.getValue("bandwidth_khz").toString())
        assertEquals("869.525", session.getValue("frequency_mhz").toString())
    }

    @Test
    fun `what the server kept and skipped adds up across batches`() = runTest {
        record("a", SurveyUploader.BATCH_SIZE + 3)
        skipPerBatch = mapOf("no_position" to 2, "too_old" to 1)

        uploader().upload()

        val session = dao.sessions.single()
        assertEquals(SurveyUploader.BATCH_SIZE + 3 - 6L, session.serverKept)
        assertEquals(6L, session.serverSkipped)
        assertEquals(
            mapOf("no_position" to 4L, "too_old" to 2L),
            SurveyUploader.decodeSkipReasons(session.serverSkipReasons),
        )
    }

    @Test
    fun `rows over the cell cap count as usable, also from an older server that calls them skipped`() = runTest {
        record("a", 10)
        cappedPerBatch = 2
        skipPerBatch = mapOf("no_position" to 1, SurveyUploader.CELL_CAP to 3)

        uploader().upload()

        val session = dao.sessions.single()
        assertEquals(9L, session.serverKept)
        assertEquals(1L, session.serverSkipped)
        assertEquals(mapOf("no_position" to 1L), SurveyUploader.decodeSkipReasons(session.serverSkipReasons))
    }

    @Test
    fun `a zero-hop packet heard from its sender keeps its hop counts`() = runTest {
        record("a", 1)
        // Sender 2's own relay byte, as on a Range Test packet heard straight from its sender.
        dao.measurements.replaceAll { it.copy(hopStart = 0, hopLimit = 0, relayByte = 2) }

        uploader().upload()

        val row = received.single().getValue("measurements").jsonArray.single().jsonObject
        assertEquals("0", row.getValue("hop_start").toString())
        assertEquals("0", row.getValue("hop_limit").toString())
        assertEquals("2", row.getValue("relay_byte").toString())
    }

    @Test
    fun `a hop_start of 0 from old firmware is sent raw for SigSleuth to judge`() = runTest {
        record("a", 1)
        dao.measurements.replaceAll { it.copy(hopStart = 0, hopLimit = 3, relayByte = null) }

        uploader().upload()

        val row = received.single().getValue("measurements").jsonArray.single().jsonObject
        assertEquals("0", row.getValue("hop_start").toString())
        assertEquals("3", row.getValue("hop_limit").toString())
        assertEquals("null", row.getValue("relay_byte").toString())
    }

    @Test
    fun `a URL without a scheme or host is never posted`() = runTest {
        record("a", 1)
        val uploader = uploader()
        for (
        url in
        listOf("sigsleuth.example.org", "sigsleuth.example.org/api", "localhost:8001", "ftp://x.org", "https://")
        ) {
            settings.settings.value = SurveyUploadSettings(url = url, password = "p")
            uploader.upload()
        }

        assertEquals(emptyList(), received)
        assertNull(authorization)
        assertEquals(0L, dao.sessions.single().uploadedSeq)
        assertTrue(dao.sessions.single().lastUploadError!!.contains("https://"))
        assertEquals(0, retries) // Retrying cannot help until the URL is fixed.
        assertTrue(isUploadUrl("http://localhost:8001") && isUploadUrl("HTTPS://sigsleuth.example.org/"))
    }

    @Test
    fun `plain http is accepted only for this device, the one place cleartext may go`() {
        assertTrue(isUploadUrl("http://127.0.0.1:8001") && isUploadUrl("HTTP://LOCALHOST/"))
        assertFalse(isUploadUrl("http://192.168.1.10:8000"))
        assertFalse(isUploadUrl("http://sigsleuth.example.org"))
        assertFalse(isUploadUrl("ftp://sigsleuth.example.org"))
    }

    @Test
    fun `a host alone gets https, a typed scheme stays, and the field shows it back without https`() {
        assertEquals("https://sigsleuth.example.org", uploadUrlFrom("  sigsleuth.example.org "))
        assertEquals("http://localhost:8001", uploadUrlFrom("http://localhost:8001"))
        assertEquals("", uploadUrlFrom("  "))
        assertEquals("sigsleuth.example.org/", uploadUrlTyped("HTTPS://sigsleuth.example.org/"))
        assertEquals("http://localhost:8001", uploadUrlTyped("http://localhost:8001"))
        val saved = "https://sigsleuth.example.org"
        assertEquals(saved, uploadUrlFrom(uploadUrlTyped(saved)))
    }

    @Test
    fun `what SigSleuth says each row adds is saved and counted, and reaches the recorder`() = runTest {
        record("a", 2)
        dao.measurements.replaceAll { it.copy(cellX = 5, cellY = 5) }
        val progress = mutableListOf<SurveyUploadProgress>()
        answers.progress = { _, it -> progress += it }
        replyFields =
            """, "heard": [""" +
            """{"seq": 1, "how": "unknown", "new_cell": true, "new_byte": true, "new_direct": false}, """ +
            """{"seq": 2, "how": "unknown", "new_cell": false, "new_byte": false, "new_direct": false}]"""
        val uploader = uploader()

        uploader.upload()

        // Only the new cell is kept; the reply's other answers are not read.
        assertEquals(listOf(SurveyNews.NEW_CELL, 0), dao.measurements.map { it.serverNew })
        val news = SurveyNews(cells = 1, relays = 1, direct = 0, newCells = 1, localNewRelays = 1)
        assertEquals(news, dao.sessions.single().news)
        assertEquals(
            listOf(
                SurveyUploadProgress(acknowledged = 2, news = null, failed = false),
                SurveyUploadProgress(acknowledged = 2, news, failed = false),
            ),
            progress,
        )

        // An older server says nothing new: the counts stay, with nothing called new.
        record("b", 1)
        dao.measurements.replaceAll { if (it.sessionId == "b") it.copy(cellX = 6, cellY = 6) else it }
        replyFields = ""
        uploader.upload()
        assertNull(dao.measurements.last().serverNew)
        assertEquals(SurveyNews(cells = 1, relays = 1, direct = 0), dao.sessions.last().news)

        record("b", 1)
        fail = true
        uploader.upload()
        assertEquals(SurveyUploadProgress(acknowledged = 1, news = null, failed = true), progress.last())
    }

    @Test
    fun `a session is counted once per run, after its last batch, even when a failure ends the run`() = runTest {
        record("a", SurveyUploader.BATCH_SIZE * 2 + 1)
        dao.measurements.replaceAll { it.copy(cellX = 5, cellY = 5) }
        val progress = mutableListOf<SurveyUploadProgress>()
        answers.progress = { _, it -> progress += it }
        val uploader = uploader()

        uploader.upload()

        assertEquals(1, dao.recounts)
        assertEquals(listOf(500L, 1_000L, 1_001L, 1_001L), progress.map { it.acknowledged })
        assertEquals(listOf(null, null, null), progress.dropLast(1).map { it.news })
        assertEquals(SurveyNews(cells = 1, relays = 1, direct = 0, localNewRelays = 1), progress.last().news)

        // The first batch works, the second fails.
        record("a", SurveyUploader.BATCH_SIZE + 1)
        onBatch = { fail = true }
        uploader.upload()
        assertEquals(2, dao.recounts)
        assertEquals(
            SurveyUploadProgress(1_501, SurveyNews(1, 1, 0, localNewRelays = 1), failed = true),
            progress.last(),
        )
    }

    @Test
    fun `a run cut short when recording stops still counts the batches it saved`() = runTest {
        record("a", SurveyUploader.BATCH_SIZE + 1)
        dao.measurements.replaceAll { it.copy(cellX = 5, cellY = 5) }
        val uploader = uploader()
        lateinit var run: Job
        var batches = 0
        onBatch = { if (++batches > 1) run.cancel() }

        run = launch { uploader.upload() }
        run.join()

        assertTrue(run.isCancelled)
        assertEquals(SurveyUploader.BATCH_SIZE.toLong(), dao.sessions.single().uploadedSeq)
        assertEquals(SurveyNews(cells = 1, relays = 1, direct = 0, localNewRelays = 1), dao.sessions.single().news)
    }

    @Test
    fun `the recorder hears when the server or the recording session's consent changes`() = runTest {
        var serverChanges = 0
        val consent = mutableListOf<Pair<String, Boolean>>()
        answers.serverChanged = { serverChanges++ }
        answers.consent = { id, upload -> consent += id to upload }
        record("a", 1)
        val uploader = uploader()

        uploader.saveServer("https://maps.example/", "u", "new password")
        assertEquals(0, serverChanges)
        uploader.saveServer("https://other.example", "u", "p")
        assertEquals(1, serverChanges)

        uploader.setAutomatic(false) { "a" }
        uploader.setAutomatic(true) { null }
        uploader.uploadNow("a")
        testScheduler.runCurrent()
        assertEquals(listOf("a" to false, "a" to true), consent)
    }

    @Test
    fun `a failure keeps uploaded_seq, saves the error, and the next run resumes`() = runTest {
        record("a", 3)
        val uploader = uploader()
        fail = true

        uploader.upload()

        assertEquals(0L, dao.sessions.single().uploadedSeq)
        assertEquals("HTTP 503", dao.sessions.single().lastUploadError)

        fail = false
        uploader.upload()

        assertEquals(3L, dao.sessions.single().uploadedSeq)
        assertNull(dao.sessions.single().lastUploadError)
    }

    @Test
    fun `a batch answered without the rows kept saves an error and keeps uploaded_seq`() = runTest {
        record("a", 3)
        keepsNone = true

        uploader().upload()

        assertEquals(0L, dao.sessions.single().uploadedSeq)
        assertEquals("Unexpected reply from the server", dao.sessions.single().lastUploadError)
    }

    @Test
    fun `a server name that cannot be looked up is saved as no connection, not as the lookup error`() = runTest {
        record("a", 3)
        val uploader = uploader()
        thrown = UnknownHostException("Unable to resolve host \"example.org\": No address associated with hostname")

        uploader.upload()

        assertEquals(SurveyUploader.NO_CONNECTION, dao.sessions.single().lastUploadError)
        assertEquals(0L, dao.sessions.single().uploadedSeq)
    }

    @Test
    fun `a request that fails is not retried within the run`() = runTest {
        record("a", 3)
        val uploader = uploader()
        thrown = IOException("timeout")

        assertFalse(uploader.upload())
        fail = true
        thrown = null
        assertFalse(uploader.upload())

        assertEquals(2, requests)
    }

    @Test
    fun `without internet a run sends nothing, saves no connection and queues a retry`() = runTest {
        record("a", 3)
        val uploader = uploader()
        online = false

        assertFalse(uploader.uploadIfAutomatic())

        assertEquals(0, requests)
        assertEquals(SurveyUploader.NO_CONNECTION, dao.sessions.single().lastUploadError)
        assertEquals(1, retries)

        online = true
        assertTrue(uploader.uploadIfAutomatic())
        assertEquals(3L, dao.sessions.single().uploadedSeq)
    }

    @Test
    fun `without internet a run with nothing to send saves no error`() = runTest {
        record("a", 3)
        val uploader = uploader()
        uploader.upload()
        online = false

        assertTrue(uploader.upload())

        assertNull(dao.sessions.single().lastUploadError)
    }

    @Test
    fun `a server on the phone itself is reached without internet`() = runTest {
        settings.settings.value = settings.settings.value.copy(url = "http://localhost:8000")
        record("a", 3)
        val uploader = uploader()
        online = false

        assertTrue(uploader.upload())

        assertEquals(3L, dao.sessions.single().uploadedSeq)
    }

    @Test
    fun `while recording, failures in a row double the wait up to ten minutes`() {
        assertEquals(
            listOf(1, 2, 4, 8, 10, 10, 10).map { it.minutes },
            listOf(0, 1, 2, 3, 4, 5, Int.MAX_VALUE).map(SurveyUploadRuns::recordingDelay),
        )
    }

    @Test
    fun `while recording, the internet coming back starts a run without waiting out the delay`() = runTest {
        record("a", 3)
        val uploader = uploader()
        online = false
        backgroundScope.launch { runs(uploader).whileRecording() }

        // Runs at 1, 3 and 7 minutes find no internet; the next would wait until 15.
        testScheduler.advanceTimeBy(7.minutes + 1.milliseconds)
        assertEquals(3, onlineChecks)
        testScheduler.advanceTimeBy(1.minutes)
        online = true
        testScheduler.runCurrent()

        // The run has checked the internet and is sending; a second run waits for it and finds nothing left.
        assertEquals(4, onlineChecks)
        assertTrue(uploader.upload())
        assertEquals(3L, dao.sessions.single().uploadedSeq)
        assertEquals(1, requests)
    }

    @Test
    fun `a background retry waits for Android to confirm the internet`() = runTest {
        record("a", 3)
        val uploader = uploader()
        online = false
        backgroundScope.launch { runs(uploader).retryWhenOnline() }

        testScheduler.advanceTimeBy(10.seconds)
        assertEquals(0, onlineChecks)
        online = true
        testScheduler.runCurrent()

        assertEquals(1, onlineChecks)
        assertTrue(uploader.upload())
        assertEquals(3L, dao.sessions.single().uploadedSeq)
        assertNull(dao.sessions.single().lastUploadError)
    }

    @Test
    fun `a background retry still offline after the wait saves no connection`() = runTest {
        record("a", 3)
        val uploader = uploader()
        online = false
        val retry = backgroundScope.async { runs(uploader).retryWhenOnline() }

        testScheduler.advanceTimeBy(SurveyUploadRuns.INTERNET_WAIT + 1.milliseconds)

        assertTrue(retry.isCompleted)
        assertFalse(retry.await())
        assertEquals(0, requests)
        assertEquals(SurveyUploader.NO_CONNECTION, dao.sessions.single().lastUploadError)
    }

    @Test
    fun `a failed automatic upload queues a retry, which runs until it succeeds`() = runTest {
        record("a", 3)
        val uploader = uploader()
        fail = true

        assertFalse(uploader.uploadIfAutomatic())
        assertEquals(1, retries)

        // The worker's own run: still failing, so WorkManager tries again later (KEEP leaves the queued retry as is).
        assertFalse(uploader.uploadIfAutomatic())
        assertEquals(2, retries)

        fail = false
        assertTrue(uploader.uploadIfAutomatic())
        assertEquals(3L, dao.sessions.single().uploadedSeq)
        assertTrue(uploader.upload()) // Nothing left: done.
        assertEquals(2, retries) // A success queues nothing.
    }

    @Test
    fun `with automatic uploads off, a failure queues nothing and a queued retry does nothing`() = runTest {
        record("a", 3)
        settings.settings.value = settings.settings.value.copy(automatic = false)
        val uploader = uploader()
        fail = true

        assertFalse(uploader.upload()) // Upload now.
        assertEquals(0, retries)

        fail = false
        assertTrue(uploader.uploadIfAutomatic())
        assertEquals(0L, dao.sessions.single().uploadedSeq)
    }

    /** Ends a recording session with quiet squares at (x, y). */
    private suspend fun end(sessionId: String, vararg squares: Pair<Int, Int>) {
        dao.insertQuiet(squares.map { (x, y) -> SurveyQuiet(sessionId, x, y, dwellMs = 30_000) })
        dao.endSession(sessionId, SurveyStatus.STOPPED, endedAt = 2_000)
    }

    @Test
    fun `an ended session's quiet squares go once, after its measurements, and count as none of them`() = runTest {
        record("a", 2)
        val uploader = uploader()
        uploader.upload()
        end("a", 16_526 to 12_173, 16_527 to 12_173)
        fail = true
        uploader.upload()
        assertEquals("HTTP 503", dao.sessions.single().lastUploadError)
        fail = false

        uploader.upload()
        uploader.upload()

        assertNull(dao.sessions.single().lastUploadError)
        assertEquals(2, received.size)
        assertTrue(received.last().getValue("measurements").jsonArray.isEmpty())
        val quiet = received.last().getValue("quiet").jsonObject
        assertEquals(2_000L, quiet.getValue("ended_at_ms").jsonPrimitive.long)
        assertEquals(
            listOf(16_526L, 16_527L),
            quiet.getValue("squares").jsonArray.map { it.jsonObject.getValue("x").jsonPrimitive.long },
        )
        assertTrue(dao.sessions.single().quietUploaded)
        assertEquals(2L, dao.sessions.single().serverKept)
    }

    @Test
    fun `a session that heard nothing at all still sends its quiet squares`() = runTest {
        record("a", 0)
        end("a", 1 to 1)

        uploader().upload()

        assertEquals(1, received.size)
        assertTrue(dao.sessions.single().quietUploaded)
    }

    @Test
    fun `quiet squares an older server ignores wait for a server that keeps them`() = runTest {
        quietReply = ""
        record("a", 0)
        end("a", 1 to 1)
        record("b", 0)
        end("b", 1 to 1)
        val uploader = uploader()
        online = false
        uploader.upload()
        online = true

        assertTrue(uploader.upload())
        assertEquals(1, received.size)
        assertFalse(dao.sessions.any { it.quietUploaded })
        assertNull(dao.sessions.first { it.id == "a" }.lastUploadError)
        quietReply = """, "quiet_saved": 1"""
        uploader.upload()
        assertTrue(dao.sessions.all { it.quietUploaded })
    }
}
