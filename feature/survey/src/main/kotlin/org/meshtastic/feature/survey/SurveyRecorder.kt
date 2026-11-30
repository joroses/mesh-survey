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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.annotation.Single
import org.meshtastic.core.common.BuildConfigProvider
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.core.model.ChannelOption
import org.meshtastic.core.model.ConnectionState
import org.meshtastic.core.model.RegionInfo
import org.meshtastic.core.repository.NodeRepository
import org.meshtastic.core.repository.RadioConfigRepository
import org.meshtastic.core.repository.RadioInterfaceService
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.core.repository.ServiceRepository
import org.meshtastic.core.repository.SurveyPacketTap
import org.meshtastic.proto.ChannelSet
import org.meshtastic.proto.Config
import org.meshtastic.proto.LocalConfig
import org.meshtastic.proto.MeshPacket
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import org.meshtastic.core.model.Channel as MeshChannel

/** Why the survey could not start, or why it stopped on its own. */
enum class SurveyProblem {
    NO_RADIO,
    NO_LORA_SETTINGS,
    NO_LOCATION,
    STORAGE,
}

/** What the screen and the notification show. */
data class SurveyState(
    val session: SurveySession? = null,
    val waitingForRadio: Boolean = false,
    val measurementCount: Int = 0,
    /** This session's measurements with a valid cell, coordinates and RSSI, for the map overlay. */
    val placedCount: Int = 0,
    /** This session's measurements heard straight from their sender ([isDirect]). */
    val directCount: Int = 0,
    /** How many of this session's measurements SigSleuth has answered for. */
    val acknowledged: Long = 0,
    /**
     * Whether this session waits behind a failed upload, its own or an older session's, until an upload of it works.
     * Never while it stays on the phone.
     */
    val uploadFailing: Boolean = false,
    /** What this session measured and added to SigSleuth's map, as of its last upload. */
    val news: SurveyNews? = null,
    /** What this session measured so far and what is new to this phone, live; no server counts. */
    val newToYou: SurveyNews? = null,
    val fix: SurveyFix? = null,
    val lastMeasurement: SurveyMeasurement? = null,
    /**
     * The relay bytes this session's measurements carry, with their packet counts and latest guesses; a packet heard
     * directly carries its sender's byte.
     */
    val relays: Map<Int, RelayStats> = emptyMap(),
    /** The nodes the survey radio has heard directly, this session and in the [DIRECT_HISTORY] before it. */
    val neighbours: Map<Long, DirectSender> = emptyMap(),
    /** SigSleuth's relay node list this session uses, if any. */
    val mapped: MappedNodes? = null,
    /** This session's last ping and its answers; null until the first. */
    val ping: SurveyPing? = null,
    val problem: SurveyProblem? = null,
    /** How the last session ended, until the next one starts. */
    val lastEnd: SurveyStatus? = null,
    /** Upload replies can arrive before the writer publishes a relay byte's first packet. */
    internal val pendingServerAnswers: Map<Int, ServerAnswer> = emptyMap(),
)

/**
 * The LoRa settings a session is recorded under. A change ends the session, so one session never mixes presets (Local
 * Mesh Discovery switches the preset while it scans). Hop limit and transmit power do not matter here.
 */
data class SurveyLora(
    val modemPreset: String?,
    val spreadingFactor: Int,
    val bandwidthKhz: Float,
    val region: Int,
    val channel: Int,
    /** The frequency the app's LoRa settings show, in MHz; 0 when the node has no region or no primary channel. */
    val frequency: Float,
    val frequencyOffset: Float,
)

private const val MIN_SPREADING_FACTOR = 5
private const val MAX_SPREADING_FACTOR = 12

/** The session-relevant LoRa settings, or null while the node has not sent usable ones. */
fun surveyLora(config: LocalConfig, channels: ChannelSet): SurveyLora? {
    val lora = config.lora ?: return null
    val preset = ChannelOption.from(lora.modem_preset).takeIf { lora.use_preset }
    val spreadingFactor = if (lora.use_preset) preset?.spreadingFactor else lora.spread_factor
    return spreadingFactor
        ?.takeIf { it in MIN_SPREADING_FACTOR..MAX_SPREADING_FACTOR }
        ?.let { factor ->
            SurveyLora(
                modemPreset = preset?.modemPreset?.name,
                spreadingFactor = factor,
                bandwidthKhz = lora.bandwidthKhz(preset),
                region = lora.region.value,
                channel = lora.channel_num,
                // Unless channel_num pins it, the slot follows the primary channel's name, so renaming it moves the
                // radio.
                frequency = channels.settings.firstOrNull()?.let { MeshChannel(it, lora).radioFreq } ?: 0f,
                frequencyOffset = lora.frequency_offset,
            )
        }
}

/**
 * The bandwidth the radio uses, in kHz. Repeats upstream's private `LoRaConfig.bandwidth(regionInfo)` in core:model's
 * `ChannelOption.kt`, so the fork changes no upstream file: wide-LoRa regions widen presets, and some custom codes are
 * rounded (62 means 62.5 kHz).
 */
@Suppress("MagicNumber") // The radio's bandwidth codes.
private fun Config.LoRaConfig.bandwidthKhz(preset: ChannelOption?): Float =
    if (preset != null) {
        val wide = RegionInfo.fromRegionCode(region)?.wideLora == true
        preset.bandwidth * 1000 * if (wide) 3.25f else 1f
    } else {
        when (bandwidth) {
            31 -> 31.25f
            62 -> 62.5f
            200 -> 203.125f
            400 -> 406.25f
            800 -> 812.5f
            1600 -> 1625f
            else -> bandwidth.toFloat()
        }
    }

/**
 * Records a signal survey: one session at a time, with every LoRa packet the survey node hears and the phone's newest
 * GPS fix. The session ends on Stop, when the survey node or its LoRa settings change, or when the radio stays away for
 * [RADIO_WAIT]. While the radio is away GPS is off, so a forgotten survey does not drain the battery.
 *
 * The packet tap runs on the inbound radio pipeline, so it only builds the row and hands it to a bounded channel; one
 * writer coroutine does the inserts. A full channel drops the packet rather than wait.
 */
@Suppress("LongParameterList", "TooManyFunctions")
@Single
class SurveyRecorder(
    private val tap: SurveyPacketTap,
    private val location: SurveyLocation,
    private val clock: SurveyClock,
    private val dao: SurveyDao,
    private val nodes: NodeRepository,
    private val radio: RadioInterfaceService,
    private val service: ServiceRepository,
    private val radioConfig: RadioConfigRepository,
    private val buildConfig: BuildConfigProvider,
    private val scope: ApplicationCoroutineScope,
    private val relayNodes: SurveyRelayNodes,
    private val pings: SurveyPingSender,
    answers: SurveyAnswers,
) {
    private val mutableState = MutableStateFlow(SurveyState())
    val state: StateFlow<SurveyState> = mutableState.asStateFlow()

    /** What the packet tap needs, swapped as one object so the radio thread never sees half of it. */
    private class Active(
        val session: SurveySession,
        val surveyNode: Int,
        val address: String,
        val rows: Channel<SurveyMeasurement>,
        /** The candidates for relay guesses; only the writer touches it. */
        val neighbours: DirectNeighbours,
        /** Follows the survey node's channels; see [defaultKeyChannels]. */
        @Volatile var defaultKeyChannels: Set<Int>,
        /** SigSleuth's relay node list, replaced when a fresher one arrives. */
        @Volatile var mapped: MappedNodes?,
        /** Only the writer touches it. */
        val newToYou: NewToYou,
        /** Reached over TCP, so it may be kilometres from the phone. */
        val remote: Boolean,
        /** The connected radio's own fixed or internal-GPS position, or null when it reports none. */
        @Volatile var radioFix: SurveyRadioFix?,
    ) {
        val quiet = QuietSquares()

        /**
         * The transport session whose node and LoRa settings the watcher has checked against this session; only its
         * packets are recorded. Null while the radio is away, and a reconnect is a new transport session, so the
         * packets it delivers during the handshake wait until the watcher has seen the handshake finish with the same
         * settings.
         */
        @Volatile var verified: RadioSessionContext? = null

        /** Whether a failed capture was logged, so a bug that fails on every packet logs once per session. */
        @Volatile var loggedFailure = false
    }

    @Volatile private var active: Active? = null

    @Volatile private var fix: SurveyFix? = null
    private val lifecycle = Mutex()
    private val pinging = Mutex()

    /**
     * When the last ping went, on the clock that keeps counting while the phone sleeps. Kept across sessions, as the
     * firmware's limit is.
     */
    @Volatile private var lastPingElapsedMs: Long? = null

    /** Last ping ID firmware refused; kept in case the refusal arrives before [sendPing] publishes [SurveyPing]. */
    @Volatile private var lastRefusedPingId: Int? = null

    /**
     * Monotonic time when the radio last transitioned into [ConnectionState.Connected], or null while disconnected.
     * Initialized as already settled when the radio was connected before this recorder existed; any connect or
     * reconnect after that waits [CONNECT_SETTLE] so unstamped packets replayed by an RTC-less radio are dropped.
     */
    @Volatile
    private var connectedSinceElapsedMs: Long? =
        if (service.connectionState.value == ConnectionState.Connected) ALREADY_SETTLED else null
    private var writer: Job? = null
    private var watcher: Job? = null
    private var refresher: Job? = null

    // A session left recording belongs to a process that died; mark it before any new session starts.
    private val recovery = scope.launch { safeCatching { dao.recoverRecording() } }

    init {
        answers.listener = ::onServerAnswers
        answers.progress = ::onUploadProgress
        answers.consent = ::onUploadConsent
        answers.serverChanged = {
            mutableState.update { it.copy(acknowledged = 0, uploadFailing = false, news = null) }
        }
        // "Connect a radio first" is out of date as soon as one connects, and every connect/reconnect starts the
        // settle window for unstamped replays from RTC-less radios.
        scope.launch {
            var wasConnected = service.connectionState.value == ConnectionState.Connected
            service.connectionState.collect { connection ->
                val connected = connection == ConnectionState.Connected
                if (connected && !wasConnected) {
                    connectedSinceElapsedMs = clock.elapsedRealtimeMs()
                    mutableState.update { if (it.problem == SurveyProblem.NO_RADIO) it.copy(problem = null) else it }
                } else if (!connected) {
                    connectedSinceElapsedMs = null
                }
                wasConnected = connected
            }
        }
    }

    /** True when connected to a TCP radio that reports its own position, so phone GPS is neither needed nor used. */
    fun hasRemoteOwnPosition(): Boolean =
        isRemoteRadioAddress(radio.getDeviceAddress()) && nodes.ourNodeInfo.value?.position?.toSurveyRadioFix() != null

    /** Starts a session; [upload] says whether it may go to SigSleuth ([SurveySession.upload]). */
    @Suppress("ReturnCount")
    suspend fun start(upload: Boolean = false): Boolean = lifecycle.withLock {
        recovery.join()
        if (active != null) return true
        val myNode = nodes.myNodeInfo.value
        val address = radio.getDeviceAddress()
        if (myNode == null || address.isNullOrBlank() || service.connectionState.value != ConnectionState.Connected) {
            return fail(SurveyProblem.NO_RADIO)
        }
        val lora = currentLora() ?: return fail(SurveyProblem.NO_LORA_SETTINGS)
        val remote = isRemoteRadioAddress(address)
        val initialRadioFix = nodes.ourNodeInfo.value?.position?.toSurveyRadioFix()
        if (!(remote && initialRadioFix != null) && !location.isAvailable()) return fail(SurveyProblem.NO_LOCATION)
        val session =
            SurveySession(
                id = Uuid.random().toString(),
                startedAt = clock.wallTimeMs(),
                receiverNodeId = myNode.myNodeNum.toUInt().toLong(),
                receiverName = nodes.ourNodeInfo.value?.user?.long_name.orEmpty(),
                modemPreset = lora.modemPreset,
                spreadingFactor = lora.spreadingFactor,
                bandwidthKhz = lora.bandwidthKhz,
                frequencyMhz = lora.frequency.takeIf { it > 0f },
                appVersion = buildConfig.versionName,
                upload = upload,
            )
        if (safeCatching { dao.insertSession(session) }.isFailure) return fail(SurveyProblem.STORAGE)
        // Without the history the guesses only start from this session's packets, which is no reason not to record.
        val history = safeCatching {
            dao.directPlaces(session, session.startedAt - DIRECT_HISTORY.inWholeMilliseconds)
        }
            .getOrDefault(emptyList())
        val mapped = safeCatching {
            relayNodes.saved(session.spreadingFactor, session.bandwidthKhz, session.frequencyMhz)
        }
            .getOrNull()
        val rows = Channel<SurveyMeasurement>(capacity = QUEUE_CAPACITY)
        val current =
            Active(
                session,
                myNode.myNodeNum,
                address,
                rows,
                DirectNeighbours(history.map { it.toDirectSender() }),
                defaultKeyChannels(radioConfig.channelSetFlow.first()),
                mapped,
                NewToYou(
                    hasCell = { cell -> dao.hasCell(session, cell) },
                    earlierKeys = { dao.earlierKeys(session) },
                ),
                remote = remote,
                radioFix = initialRadioFix,
            )
        mutableState.value = SurveyState(session = session, neighbours = current.neighbours.all, mapped = mapped)
        writer = scope.launch { write(current) }
        watcher = scope.launch { watch(current, lora) }
        refresher = scope.launch { refreshRelayNodes(current) }
        active = current
        tap.listener = ::onPacket
        tap.onPingRefused = ::onPingRefused
        resumeGps()
        Logger.i { "Signal survey started" }
        true
    }

    /** Ends the recording session. [sessionId], when given, keeps a late automatic stop off a newer session. */
    suspend fun stop(status: SurveyStatus = SurveyStatus.STOPPED, sessionId: String? = null) = lifecycle.withLock {
        val current = active ?: return@withLock
        if (sessionId != null && sessionId != current.session.id) return@withLock
        active = null
        tap.listener = null
        tap.onPingRefused = null
        refresher?.cancel()
        // The watcher may be resuming GPS on another thread right now; let it finish before GPS goes off for good.
        watcher?.cancelAndJoin()
        pauseGps()
        current.rows.close()
        writer?.join() // Saves the rows already queued.
        // Before the end, which lets uploads send them.
        safeCatching {
            dao.insertQuiet(
                current.quiet.quiet().map { (square, dwellMs) ->
                    SurveyQuiet(current.session.id, square.x, square.y, dwellMs)
                },
            )
        }
        safeCatching { dao.endSession(current.session.id, status, clock.wallTimeMs()) }
        // A session that never uploads gets its counts here; one that does, after each upload too.
        safeCatching { dao.recountNews(current.session.id) }
        // A problem met while recording belonged to this session; the idle card shows only how it ended.
        mutableState.update {
            it.copy(session = null, waitingForRadio = false, fix = null, problem = null, lastEnd = status)
        }
        Logger.i { "Signal survey ended: $status" }
    }

    /**
     * Pings the survey node's neighbours ([zeroHopTraceroute]) while the session records from its radio; their answers
     * collect in [SurveyState.ping]. Returns whether the ping went to the radio: not while the radio is away, a ping is
     * on its way, or within [PING_COOLDOWN] of the last. The radio may still refuse it ([onPingRefused]).
     */
    suspend fun ping(): Boolean {
        if (!pinging.tryLock()) return false
        return try {
            sendPing()
        } finally {
            pinging.unlock()
        }
    }

    private suspend fun sendPing(): Boolean {
        val sessionId = active?.takeIf { it.verified != null }?.session?.id
        val now = clock.elapsedRealtimeMs()
        val coolingDown = lastPingElapsedMs?.let { now - it < PING_COOLDOWN.inWholeMilliseconds } == true
        val sentAtMs = clock.wallTimeMs()
        val id = if (sessionId != null && !coolingDown) safeCatching { pings.send() }.getOrNull() else null
        if (id != null) {
            lastPingElapsedMs = now
            mutableState.update {
                if (it.session?.id == sessionId) {
                    it.copy(ping = SurveyPing(id, sentAtMs, refused = lastRefusedPingId == id))
                } else {
                    it
                }
            }
        }
        return id != null
    }

    /**
     * Marks the session's last ping refused when firmware names it ([SurveyPacketTap.onPingRefused]). The cooldown
     * keeps running from the refused ping, which is enough: the traceroute that blocked it went before.
     */
    private fun onPingRefused(pingId: Int) {
        Logger.i { "Signal survey ping refused by the radio" }
        lastRefusedPingId = pingId
        mutableState.update { state ->
            val ping = state.ping?.takeIf { it.id == pingId } ?: return@update state
            state.copy(ping = ping.copy(refused = true))
        }
    }

    /** Shows a problem found before [start] could run, such as a refused permission. */
    fun report(problem: SurveyProblem) {
        mutableState.update { it.copy(problem = problem) }
    }

    private fun fail(problem: SurveyProblem): Boolean {
        report(problem)
        return false
    }

    private fun isSettled(): Boolean {
        val since = connectedSinceElapsedMs ?: return false
        return since == ALREADY_SETTLED || clock.elapsedRealtimeMs() - since >= CONNECT_SETTLE.inWholeMilliseconds
    }

    private fun onPacket(packet: MeshPacket, session: RadioSessionContext) {
        val current = active?.takeIf { it.verified == session } ?: return
        if (!isSettled()) return
        safeCatching { record(current, packet) }
            .onFailure { e ->
                if (!current.loggedFailure) {
                    current.loggedFailure = true
                    // The packet is left out: it carries node ids and possibly a position.
                    Logger.w(e) {
                        "Signal survey could not record a packet; later failures this session are not logged"
                    }
                }
            }
    }

    private fun currentFix(current: Active): SurveyFix? =
        effectiveFix(fix, current.radioFix, current.remote, clock.wallTimeMs(), clock.elapsedRealtimeMs())

    private fun record(current: Active, packet: MeshPacket) {
        val wallTimeMs = clock.wallTimeMs()
        val elapsedRealtimeMs = clock.elapsedRealtimeMs()
        val row =
            measurementOf(
                packet,
                current.surveyNode,
                current.session.id,
                wallTimeMs,
                elapsedRealtimeMs,
                effectiveFix(fix, current.radioFix, current.remote, wallTimeMs, elapsedRealtimeMs),
                current.defaultKeyChannels,
            )
        if (row != null) {
            current.quiet.heard(row.cellX?.let { x -> row.cellY?.let { y -> SurveyCell(x, y) } })
            if (current.rows.trySend(row).isFailure) Logger.w { "Signal survey queue full; dropped a packet" }
        }
        // Only the packet says which request it answers.
        val requestId = packet.decoded?.request_id
        if (row?.snrTowards != null && requestId != null) {
            mutableState.update { it.copy(ping = it.ping?.withAnswer(row, requestId)) }
        }
    }

    private suspend fun write(current: Active) {
        for (unsaved in current.rows) {
            val row = safeCatching {
                val flagged = unsaved.copy(localNew = current.newToYou.bits(unsaved))
                flagged.copy(seq = dao.insertMeasurement(flagged))
            }
                .getOrNull()
            if (row == null) {
                mutableState.update { it.copy(problem = SurveyProblem.STORAGE) }
                continue
            }
            current.newToYou.count(row)
            val relayByte = row.relayByte
            val evidence =
                current.neighbours.evidenceFor(row, nodes.nodeDBbyNum.value, current.mapped, current.surveyNode)
            // After the guess, so a packet is never its own evidence.
            current.neighbours.record(row)
            val placed = row.cellX != null && row.latitude != null && row.longitude != null && row.rxRssi != null
            mutableState.update {
                it.copy(
                    measurementCount = it.measurementCount + 1,
                    placedCount = it.placedCount + if (placed) 1 else 0,
                    directCount = it.directCount + if (row.isDirect()) 1 else 0,
                    lastMeasurement = row,
                    newToYou = current.newToYou.news,
                    relays =
                    if (relayByte == null || evidence == null) {
                        it.relays
                    } else {
                        val stats =
                            it.relays[relayByte].withPacket(row, evidence, it.pendingServerAnswers[relayByte])
                        it.relays + (relayByte to stats)
                    },
                    pendingServerAnswers =
                    if (relayByte == null) it.pendingServerAnswers else it.pendingServerAnswers - relayByte,
                    neighbours = current.neighbours.all,
                )
            }
        }
    }

    /** Keeps SigSleuth's answer for each relay byte's newest uploaded packet, for the session recording now. */
    private fun onServerAnswers(sessionId: String, answers: List<ServerAnswer>) {
        mutableState.update { state ->
            if (state.session?.id != sessionId) return@update state
            answers.fold(state) { current, answer ->
                val stats = current.relays[answer.relayByte]
                val known = stats?.server ?: current.pendingServerAnswers[answer.relayByte]
                when {
                    known != null && known.seq > answer.seq -> current

                    stats == null ->
                        current.copy(pendingServerAnswers = current.pendingServerAnswers + (answer.relayByte to answer))

                    else -> current.copy(relays = current.relays + (answer.relayByte to stats.copy(server = answer)))
                }
            }
        }
    }

    private fun onUploadProgress(sessionId: String, progress: SurveyUploadProgress) {
        mutableState.update { state ->
            val session = state.session
            when {
                session == null -> state

                // A batch's progress has no news; keep the last.
                session.id == sessionId ->
                    state.copy(
                        acknowledged = progress.acknowledged,
                        uploadFailing = progress.failed && session.upload,
                        news = progress.news ?: state.news,
                    )

                // A failed run stops before the newer sessions, so the recording one waits whichever failed.
                progress.failed && session.upload -> state.copy(uploadFailing = true)

                else -> state
            }
        }
    }

    /** A session kept on the phone waits for no upload. */
    private fun onUploadConsent(sessionId: String, upload: Boolean) {
        mutableState.update { state ->
            val session = state.session?.takeIf { it.id == sessionId } ?: return@update state
            state.copy(session = session.copy(upload = upload), uploadFailing = state.uploadFailing && upload)
        }
    }

    /**
     * Fetches SigSleuth's relay node list once the saved one is stale, trying again every [RELAY_NODES_RETRY]: a survey
     * often starts where the phone has no signal.
     */
    private suspend fun refreshRelayNodes(current: Active) {
        var warned = false
        while (true) {
            safeCatching {
                with(current.session) { relayNodes.refresh(spreadingFactor, bandwidthKhz, frequencyMhz) }
            }
                .onFailure {
                    if (!warned) Logger.w { "Signal survey relay node list not fetched: ${it::class.simpleName}" }
                    warned = true
                }
                .getOrNull()
                ?.let { fresh ->
                    current.mapped = fresh
                    mutableState.update { if (it.session?.id == current.session.id) it.copy(mapped = fresh) else it }
                }
            delay(RELAY_NODES_RETRY)
        }
    }

    private suspend fun currentLora(): SurveyLora? =
        surveyLora(radioConfig.localConfigFlow.first(), radioConfig.channelSetFlow.first())

    /** What the watcher acts on: why the session must end, whether the radio is here, and which transport it uses. */
    private data class RadioCheck(val end: SurveyStatus?, val connected: Boolean, val transport: RadioSessionContext?)

    /**
     * Ends the session when the survey node or its LoRa settings change; pauses GPS while the radio is away. Capture
     * follows the connection: it stops when the radio leaves and resumes, for the new transport session, once the
     * handshake has finished and the node and settings still match.
     */
    private suspend fun watch(current: Active, lora: SurveyLora) = coroutineScope {
        val sessionId = current.session.id
        var radioWait: Job? = null
        // When the radio left, on the clock that keeps counting while the phone sleeps. [radioWait]'s delay does not,
        // and with GPS off the phone may sleep through most of an absence.
        var awaySinceMs: Long? = null
        var loraSettle: Job? = null
        launch { radioConfig.channelSetFlow.collect { current.defaultKeyChannels = defaultKeyChannels(it) } }
        launch { watchRadioFix(current) }
        combine(
            service.connectionState,
            nodes.myNodeInfo,
            radio.activeSession,
            radio.currentDeviceAddressFlow,
            combine(radioConfig.localConfigFlow, radioConfig.channelSetFlow, ::surveyLora),
        ) { connection, myNode, transport, address, loraNow ->
            val connected = connection == ConnectionState.Connected
            // A disconnect by hand clears the address; like a lost radio, the session waits for it to return.
            val end =
                when {
                    address != null && address != current.address -> SurveyStatus.NODE_CHANGED
                    myNode != null && myNode.myNodeNum != current.surveyNode -> SurveyStatus.NODE_CHANGED
                    connected && loraNow != null && loraNow != lora -> SurveyStatus.LORA_CHANGED
                    else -> null
                }
            RadioCheck(end, connected, transport?.takeIf { it.address == current.address })
        }
            .distinctUntilChanged()
            .collect { (end, connected, transport) ->
                current.verified = null
                loraSettle?.cancel()
                loraSettle = null
                when {
                    end != null && end != SurveyStatus.LORA_CHANGED -> scope.launch { stop(end, sessionId) }

                    // Back after the wait ran out while the phone slept: this is a new trip, not the same session.
                    connected &&
                        awaySinceMs?.let { clock.elapsedRealtimeMs() - it >= RADIO_WAIT.inWholeMilliseconds } == true ->
                        scope.launch { stop(SurveyStatus.RADIO_LOST, sessionId) }

                    connected -> {
                        radioWait?.cancel()
                        radioWait = null
                        awaySinceMs = null
                        resumeGps()
                        if (end == SurveyStatus.LORA_CHANGED) {
                            // During a reconnect the config and channel flows can show a half-written state for a
                            // moment, so only a mismatch that lasts ends the session. Nothing is recorded meanwhile.
                            loraSettle = launch {
                                delay(LORA_SETTLE)
                                val now = currentLora()
                                when {
                                    now != null && now != lora ->
                                        scope.launch { stop(SurveyStatus.LORA_CHANGED, sessionId) }

                                    now == lora && transport != null -> current.verified = transport
                                }
                            }
                        } else if (transport != null && currentLora() == lora) {
                            // Read the settings again rather than trust this emission: a setting saved during the
                            // handshake may not have reached the combined flow yet. A mismatch arrives there next,
                            // so until then nothing is recorded.
                            current.verified = transport
                        }
                    }

                    radioWait == null -> {
                        pauseGps()
                        awaySinceMs = clock.elapsedRealtimeMs()
                        // Ends a session whose radio never comes back.
                        radioWait = launch {
                            delay(RADIO_WAIT)
                            scope.launch { stop(SurveyStatus.RADIO_LOST, sessionId) }
                        }
                    }
                }
            }
    }

    private suspend fun watchRadioFix(current: Active) {
        nodes.ourNodeInfo
            .map { it?.position?.toSurveyRadioFix() }
            .distinctUntilChanged()
            .collectLatest { ownFix ->
                current.radioFix = ownFix
                val usesRadioFix = current.remote && ownFix != null
                if (current.remote && !mutableState.value.waitingForRadio) {
                    if (usesRadioFix) {
                        location.stop()
                        fix = null
                    } else {
                        resumeGps()
                    }
                }
                // A radio reports its position rarely, so the fix shown is worked out again each second, as GPS would
                // send one: a fixed position stays current and a moving one goes stale when record() stops using it.
                do {
                    mutableState.update { if (it.waitingForRadio) it else it.copy(fix = currentFix(current)) }
                    if (usesRadioFix) delay(RADIO_FIX_REFRESH)
                } while (usesRadioFix)
            }
    }

    private fun resumeGps() {
        mutableState.update { it.copy(waitingForRadio = false) }
        val current = active
        if (current != null && current.remote && current.radioFix != null) {
            location.stop()
            fix = null
            mutableState.update { it.copy(fix = currentFix(current)) }
            return
        }
        val started = safeCatching {
            location.start { newFix ->
                fix = newFix
                active?.let { running ->
                    quietFix(running, newFix)
                    mutableState.update { it.copy(fix = currentFix(running)) }
                } ?: mutableState.update { it.copy(fix = newFix) }
            }
        }
        // Location turned off or revoked mid-session: keep recording, the rows just carry no position.
        if (started.isFailure) mutableState.update { it.copy(problem = SurveyProblem.NO_LOCATION) }
    }

    /** Only while the radio is checked and settled do its packets reach [record], so only then is silence quiet. */
    private fun quietFix(current: Active, newFix: SurveyFix) {
        if (current.verified == null || !isSettled()) return current.quiet.pause()
        val ageMs = clock.elapsedRealtimeMs() - newFix.elapsedRealtimeMs
        current.quiet.fix(
            newFix.elapsedRealtimeMs,
            sigSleuthCell(newFix.latitude, newFix.longitude, newFix.accuracyM, ageMs),
        )
    }

    private fun pauseGps() {
        active?.quiet?.pause()
        location.stop()
        fix = null
        mutableState.update { it.copy(waitingForRadio = active != null, fix = null) }
    }

    companion object {
        /** How long a session waits for its radio to reconnect before it ends. */
        val RADIO_WAIT = 30.minutes

        /** How long LoRa settings must differ from the session's before it ends. */
        val LORA_SETTLE = 10.seconds

        /**
         * How long after connecting packets and quiet dwell wait, so unstamped replays queued while disconnected on an
         * RTC-less radio are not placed at the current location.
         */
        val CONNECT_SETTLE = 15.seconds

        /** How often the fix shown is worked out again while a remote radio's own position places readings. */
        val RADIO_FIX_REFRESH = 1.seconds

        /** How often a recording session checks whether SigSleuth's relay node list needs fetching. */
        val RELAY_NODES_RETRY = 10.minutes
        private const val ALREADY_SETTLED = Long.MIN_VALUE
        private const val QUEUE_CAPACITY = 256
    }
}
