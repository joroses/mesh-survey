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

import co.touchlab.kermit.Severity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.model.ConnectionState
import org.meshtastic.core.repository.RadioConfigRepository
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.core.repository.SurveyPacketTap
import org.meshtastic.core.testing.CapturingLogWriter
import org.meshtastic.core.testing.FakeBuildConfigProvider
import org.meshtastic.core.testing.FakeNodeRepository
import org.meshtastic.core.testing.FakeRadioConfigRepository
import org.meshtastic.core.testing.FakeRadioInterfaceService
import org.meshtastic.core.testing.FakeServiceRepository
import org.meshtastic.core.testing.TestDataFactory
import org.meshtastic.proto.ChannelSet
import org.meshtastic.proto.ChannelSettings
import org.meshtastic.proto.Config
import org.meshtastic.proto.Data
import org.meshtastic.proto.LocalConfig
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.Position
import org.meshtastic.proto.RouteDiscovery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SurveyRecorderTest {
    private val tap =
        object : SurveyPacketTap {
            override var listener: ((MeshPacket, RadioSessionContext) -> Unit)? = null
            override var pingIds: Set<Int> = emptySet()
            override var onPingRefused: ((Int) -> Unit)? = null
        }
    private val location = FakeSurveyLocation()
    private val dao = FakeSurveyDao()
    private val nodes = FakeNodeRepository().apply { setMyNodeInfo(TestDataFactory.createMyNodeInfo(myNodeNum = 1)) }
    private val service = FakeServiceRepository().apply { setConnectionState(ConnectionState.Connected) }
    private val lora = MutableStateFlow(loraConfig(Config.LoRaConfig.ModemPreset.LONG_FAST))
    private val channels =
        FakeRadioConfigRepository().apply {
            setChannelSet(
                ChannelSet.Builder()
                    .apply {
                        settings = listOf(ChannelSettings.Builder().build())
                        lora_config = loraConfig(Config.LoRaConfig.ModemPreset.LONG_FAST)
                    }
                    .build(),
            )
        }
    private val radioConfig =
        object : RadioConfigRepository by channels {
            override val localConfigFlow: Flow<LocalConfig> = lora.map {
                LocalConfig.Builder().apply { lora = it }.build()
            }
        }

    private lateinit var radio: FakeRadioInterfaceService

    /** SigSleuth's relay node list as saved on the phone, and the one a refresh fetches, once. */
    private var savedMapped: MappedNodes? = null
    private var fetchedMapped: MappedNodes? = null
    private val relayNodes =
        object : SurveyRelayNodes {
            override suspend fun saved(spreadingFactor: Int, bandwidthKhz: Float, frequencyMhz: Float?) = savedMapped

            override suspend fun refresh(spreadingFactor: Int, bandwidthKhz: Float, frequencyMhz: Float?) =
                fetchedMapped.also {
                    fetchedMapped = null
                }
        }
    private val answers = SurveyAnswers()

    /** How many pings went to the radio (each one's ID), and whether the next one is taken. */
    private var pingsSent = 0
    private var pingTaken = true
    private val pings = SurveyPingSender {
        pingsSent++
        pingsSent.takeIf { pingTaken }
    }

    /** Set to make the clock throw, which fails capturing a packet. */
    private var clockError: IllegalStateException? = null

    private fun loraConfig(
        preset: Config.LoRaConfig.ModemPreset,
        region: Config.LoRaConfig.RegionCode = Config.LoRaConfig.RegionCode.EU_868,
    ) = Config.LoRaConfig.Builder()
        .apply {
            use_preset = true
            modem_preset = preset
            this.region = region
        }
        .build()

    private fun primaryChannel(name: String) = ChannelSet.Builder()
        .apply { settings = listOf(ChannelSettings.Builder().apply { this.name = name }.build()) }
        .build()

    /** The clock that keeps counting while the phone sleeps; tests move it to fake a sleep. */
    private var elapsedRealtime = 5_000L

    /** The wall clock, which a radio's position times are compared with. */
    private var wallTime = 1_000_000L

    private fun TestScope.recorder(
        surveyDao: SurveyDao = dao,
        pingSender: SurveyPingSender = pings,
        address: String = "xradio",
    ): SurveyRecorder {
        radio =
            FakeRadioInterfaceService(backgroundScope).apply {
                setDeviceAddress(address)
                connect()
            }
        val clock =
            object : SurveyClock {
                override fun wallTimeMs() = clockError?.let { throw it } ?: wallTime

                override fun elapsedRealtimeMs() = elapsedRealtime
            }
        return SurveyRecorder(
            tap,
            location,
            clock,
            surveyDao,
            nodes,
            radio,
            service,
            radioConfig,
            FakeBuildConfigProvider(versionName = "2.8.3-survey"),
            object : ApplicationCoroutineScope, CoroutineScope by backgroundScope {},
            relayNodes,
            pingSender,
            answers,
        )
    }

    private fun hear(from: Int = 42, generation: Long = 1, hopsUsed: Int = 0, relay: Int = 0) = tap.listener?.invoke(
        MeshPacket.Builder()
            .apply {
                this.from = from
                hop_start = HOP_START
                hop_limit = HOP_START - hopsUsed
                relay_node = relay
                id = 7
                rx_rssi = -90
                transport_mechanism = MeshPacket.TransportMechanism.TRANSPORT_LORA
            }
            .build(),
        RadioSessionContext(generation = generation, address = "xradio"),
    )

    @Test
    fun `records heard packets, and a change of LoRa settings ends the session`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()

            assertTrue(recorder.start(upload = true))
            val session = dao.sessions.single()
            assertTrue(session.upload)
            assertEquals("LONG_FAST", session.modemPreset)
            assertEquals(11, session.spreadingFactor)
            assertEquals(250f, session.bandwidthKhz)
            assertEquals(869.525f, session.frequencyMhz)
            hear()
            assertEquals(1, recorder.state.value.measurementCount)

            lora.value = loraConfig(Config.LoRaConfig.ModemPreset.MEDIUM_FAST)
            hear()
            assertEquals(SurveyStatus.RECORDING, dao.sessions.single().status) // It waits for the change to last.
            advanceTimeBy(SurveyRecorder.LORA_SETTLE + 1.seconds)

            assertNull(recorder.state.value.session)
            assertEquals(SurveyStatus.LORA_CHANGED, dao.sessions.single().status)
            assertNull(tap.listener)
            assertFalse(location.running)
            assertEquals(1, dao.measurements.size)
        }

    @Test
    fun `custom settings give the bandwidth the radio uses`() {
        val custom =
            Config.LoRaConfig.Builder()
                .apply {
                    use_preset = false
                    spread_factor = 7
                    bandwidth = 62
                    region = Config.LoRaConfig.RegionCode.EU_868
                }
                .build()

        val config = LocalConfig.Builder().apply { lora = custom }.build()

        assertEquals(62.5f, surveyLora(config, primaryChannel(""))?.bandwidthKhz)
    }

    @Test
    fun `a new frequency offset ends the session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        recorder.start()

        lora.value = lora.value.newBuilder().apply { frequency_offset = 0.01f }.build()
        advanceTimeBy(SurveyRecorder.LORA_SETTLE + 1.seconds)

        assertEquals(SurveyStatus.LORA_CHANGED, dao.sessions.single().status)
        assertNull(recorder.state.value.session)
    }

    @Test
    fun `renaming the primary channel moves the frequency and ends the session`() =
        runTest(UnconfinedTestDispatcher()) {
            // US has many slots, and the primary channel's name picks one of them.
            lora.value = loraConfig(Config.LoRaConfig.ModemPreset.LONG_FAST, Config.LoRaConfig.RegionCode.US)
            channels.setChannelSet(primaryChannel(""))
            val recorder = recorder()
            recorder.start()
            val frequency = dao.sessions.single().frequencyMhz

            channels.setChannelSet(primaryChannel("Hike")) // Slot 7, where the default LongFast is in slot 20.
            advanceTimeBy(SurveyRecorder.LORA_SETTLE + 1.seconds)

            assertEquals(906.875f, frequency)
            assertEquals(SurveyStatus.LORA_CHANGED, dao.sessions.single().status)
        }

    @Test
    fun `packets from a reconnect wait until the handshake and connect settle have finished`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()
            hear()

            service.setConnectionState(ConnectionState.Disconnected)
            hear()
            radio.restartTransport()
            service.setConnectionState(ConnectionState.Connecting)
            hear(generation = 2) // The new transport, before its handshake has confirmed the node and settings.
            assertEquals(1, recorder.state.value.measurementCount)

            service.setConnectionState(ConnectionState.Connected)
            hear(generation = 1) // The old transport is gone.
            hear(generation = 2) // Within CONNECT_SETTLE: queued replays from an RTC-less radio stay out.
            assertEquals(1, recorder.state.value.measurementCount)

            elapsedRealtime += SurveyRecorder.CONNECT_SETTLE.inWholeMilliseconds - 1
            hear(generation = 2)
            assertEquals(1, recorder.state.value.measurementCount)

            elapsedRealtime += 1
            hear(generation = 1) // Still rejected after settle.
            hear(generation = 2)
            assertEquals(2, recorder.state.value.measurementCount)
            assertEquals(SurveyStatus.RECORDING, dao.sessions.single().status)
        }

    @Test
    fun `fresh connect settles for 15 s before recording packets or quiet dwell, unless already settled`() =
        runTest(UnconfinedTestDispatcher()) {
            service.setConnectionState(ConnectionState.Disconnected)
            val recorder = recorder()
            service.setConnectionState(ConnectionState.Connected)
            assertTrue(recorder.start())

            // Within 15 s of a fresh connect: packets and quiet dwell are both ignored.
            location.send(SurveyFix(elapsedRealtime, 41.9, 1.57, 5f))
            elapsedRealtime += 10_000
            location.send(SurveyFix(elapsedRealtime, 41.9, 1.57, 5f))
            hear()
            assertEquals(0, recorder.state.value.measurementCount)

            // Past 15 s: quiet dwell and packets record normally.
            elapsedRealtime += SurveyRecorder.CONNECT_SETTLE.inWholeMilliseconds
            location.send(SurveyFix(elapsedRealtime, 43.0, 1.57, 5f))
            elapsedRealtime += 5_000
            location.send(SurveyFix(elapsedRealtime, 43.0, 1.57, 5f))
            location.send(SurveyFix(elapsedRealtime, 42.5, 1.57, 5f))
            hear()
            assertEquals(1, recorder.state.value.measurementCount)

            // Only the post-settle quiet square (43.0) was saved, not 41.9; a new session starts settled immediately.
            val firstSessionId = dao.sessions.single().id
            recorder.stop()
            val postSettleSquare = QuietSquare.of(SurveyCell.of(43.0, 1.57))
            assertEquals(
                listOf(SurveyQuiet(firstSessionId, postSettleSquare.x, postSettleSquare.y, 5_000)),
                dao.quiet,
            )
            assertTrue(recorder.start())
            hear()
            assertEquals(1, recorder.state.value.measurementCount)
        }

    @Test
    fun `settings that differ only for a moment during a reconnect keep the session`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()
            val settings = channels.channelSetFlow.first()

            service.setConnectionState(ConnectionState.Disconnected)
            radio.restartTransport()
            service.setConnectionState(ConnectionState.Connected)
            channels.setChannelSet(primaryChannel("Hike")) // The handshake's channels, not yet the node's.
            advanceTimeBy(SurveyRecorder.LORA_SETTLE / 2)
            channels.setChannelSet(settings)
            elapsedRealtime += SurveyRecorder.CONNECT_SETTLE.inWholeMilliseconds
            hear(generation = 2)
            advanceTimeBy(SurveyRecorder.LORA_SETTLE * 2)

            assertEquals(SurveyStatus.RECORDING, dao.sessions.single().status)
            assertEquals(1, recorder.state.value.measurementCount)
        }

    @Test
    fun `a stopped session saves, by square, the time its radio was checked and heard nothing`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()
            val settings = lora.value
            fun fixAt(second: Long, latitude: Double) {
                elapsedRealtime = second * 1_000
                location.send(SurveyFix(elapsedRealtime, latitude, 1.57, 5f))
            }

            (5L..15L step 5).forEach { fixAt(it, 41.9) }
            // Settings that may still settle back: until they do, the radio is not verified.
            lora.value = settings.newBuilder().apply { frequency_offset = 0.01f }.build()
            (20L..30L step 5).forEach { fixAt(it, 42.5) }
            lora.value = settings
            recorder.stop()

            val square = QuietSquare.of(SurveyCell.of(41.9, 1.57))
            assertEquals(listOf(SurveyQuiet(dao.sessions.single().id, square.x, square.y, 10_000)), dao.quiet)
        }

    @Test
    fun `a lost radio pauses GPS until it returns, and ends the session if it stays away`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()

            service.setConnectionState(ConnectionState.Disconnected)
            assertTrue(recorder.state.value.waitingForRadio)
            assertFalse(location.running)
            service.setConnectionState(ConnectionState.Connected)
            assertTrue(location.running)

            service.setConnectionState(ConnectionState.Disconnected)
            advanceTimeBy(SurveyRecorder.RADIO_WAIT - 1.seconds)
            assertEquals(SurveyStatus.RECORDING, dao.sessions.single().status)
            advanceTimeBy(2.seconds)
            assertEquals(SurveyStatus.RADIO_LOST, dao.sessions.single().status)
            assertNull(recorder.state.value.session)
        }

    @Test
    fun `a radio back after the phone slept through the wait ends the session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        recorder.start()

        service.setConnectionState(ConnectionState.Disconnected)
        // Asleep: the delay barely moved, the elapsed-realtime clock ran on.
        advanceTimeBy(1.seconds)
        elapsedRealtime += SurveyRecorder.RADIO_WAIT.inWholeMilliseconds
        service.setConnectionState(ConnectionState.Connected)

        assertEquals(SurveyStatus.RADIO_LOST, dao.sessions.single().status)
        assertNull(recorder.state.value.session)
        assertFalse(location.running)
    }

    @Test
    fun `a radio back within the wait keeps the session, and the next absence gets a full wait`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()

            service.setConnectionState(ConnectionState.Disconnected)
            elapsedRealtime += SurveyRecorder.RADIO_WAIT.inWholeMilliseconds - 1_000
            service.setConnectionState(ConnectionState.Connected)
            assertEquals(SurveyStatus.RECORDING, dao.sessions.single().status)

            service.setConnectionState(ConnectionState.Disconnected)
            elapsedRealtime += 2_000
            service.setConnectionState(ConnectionState.Connected)
            assertEquals(SurveyStatus.RECORDING, dao.sessions.single().status)
            assertTrue(location.running)
        }

    @Test
    fun `a disconnect by hand waits for the radio, and another radio ends the session`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()

            service.setConnectionState(ConnectionState.Disconnected)
            radio.setDeviceAddress(null)
            assertEquals(SurveyStatus.RECORDING, dao.sessions.single().status)
            assertTrue(recorder.state.value.waitingForRadio)

            radio.setDeviceAddress("xradio")
            service.setConnectionState(ConnectionState.Connected)
            assertTrue(location.running)

            radio.setDeviceAddress("yradio")
            assertEquals(SurveyStatus.NODE_CHANGED, dao.sessions.single().status)
        }

    @Test
    fun `another survey node ends the session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        recorder.start()

        nodes.setMyNodeInfo(TestDataFactory.createMyNodeInfo(myNodeNum = 2))

        assertEquals(SurveyStatus.NODE_CHANGED, dao.sessions.single().status)
    }

    @Test
    fun `a capture failure is logged once per session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        val logs = CapturingLogWriter.install()
        try {
            fun warnings() = logs.messages(Severity.Warn).count { it.startsWith("Signal survey could not record") }

            assertTrue(recorder.start())
            clockError = IllegalStateException("capture bug")
            hear()
            hear()
            assertEquals(1, warnings())
            assertEquals(0, recorder.state.value.measurementCount)

            clockError = null
            recorder.stop()
            assertTrue(recorder.start())
            clockError = IllegalStateException("capture bug")
            hear()
            assertEquals(2, warnings())
        } finally {
            CapturingLogWriter.uninstall()
        }
    }

    @Test
    fun `it does not start without a connected radio`() = runTest(UnconfinedTestDispatcher()) {
        service.setConnectionState(ConnectionState.Disconnected)
        val recorder = recorder()

        assertFalse(recorder.start())
        assertEquals(SurveyProblem.NO_RADIO, recorder.state.value.problem)
        assertNull(tap.listener)
        assertEquals(emptyList(), dao.sessions)
    }

    @Test
    fun `the no-radio problem clears once a radio connects`() = runTest(UnconfinedTestDispatcher()) {
        service.setConnectionState(ConnectionState.Disconnected)
        val recorder = recorder()
        recorder.start()

        service.setConnectionState(ConnectionState.Connected)

        assertNull(recorder.state.value.problem)
    }

    @Test
    fun `a direct packet names its sender, and makes it the likely relay of the next with its byte`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()
            val relays = { recorder.state.value.relays }

            val last = { assertNotNull(recorder.state.value.lastMeasurement) }

            hear(from = 0x13F, relay = 0x3F)
            assertEquals(RelayStats(1, last(), RelayGuess.Direct(0x13F)), relays()[0x3F])
            assertEquals(setOf(0x13FL), recorder.state.value.neighbours.keys)

            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            assertEquals(
                RelayStats(2, last(), RelayGuess.Likely(0x13F), listOf(RelayCandidate.Heard(0x13F))),
                relays()[0x3F],
            )
            assertEquals(0x500L, relays()[0x3F]?.last?.senderNodeId)

            hear(from = 0x500, hopsUsed = 1, relay = 0x77)
            assertEquals(RelayGuess.Unknown, relays()[0x77]?.guess)

            hear(from = 0x500) // Older firmware: no relay byte.
            assertEquals(setOf(0x3F, 0x77), relays().keys)
            assertEquals(4, recorder.state.value.measurementCount)
        }

    @Test
    fun `live direct packets add cells and guesses use the packet's own fix even when stale`() =
        runTest(UnconfinedTestDispatcher()) {
            val saving = CompletableDeferred<Unit>()
            val savePacket = CompletableDeferred<Unit>()
            val delayedDao =
                object : SurveyDao by dao {
                    override suspend fun insertMeasurement(measurement: SurveyMeasurement): Long {
                        if (measurement.senderNodeId == 0x500L) {
                            saving.complete(Unit)
                            savePacket.await()
                        }
                        return dao.insertMeasurement(measurement)
                    }
                }
            val elapsed = 2.hours.inWholeMilliseconds
            elapsedRealtime = elapsed
            val recorder = recorder(delayedDao)
            recorder.start()
            location.send(SurveyFix(elapsed, 0.0, 0.0, 10f))
            hear(from = 0x13F, relay = 0x3F)
            assertEquals(mapOf(DirectCell(0, 0) to 1_000_000L), recorder.state.value.neighbours[0x13F]?.places)

            location.send(SurveyFix(elapsed, 0.1, 0.0, 10f))
            hear(from = 0x23F, relay = 0x3F)
            location.send(SurveyFix(0, 0.0, 0.0, 10f)) // Two-hour-old fix still belongs to this packet.
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            saving.await()
            location.send(SurveyFix(elapsed, 0.1, 0.0, 10f)) // The screen moves while the insert waits.
            savePacket.complete(Unit)

            assertEquals(0.0, recorder.state.value.lastMeasurement?.latitude)
            assertEquals(elapsed, recorder.state.value.lastMeasurement?.fixAgeMs)
            assertEquals(0.1, recorder.state.value.fix?.latitude)
            assertEquals(RelayGuess.Likely(0x13F), recorder.state.value.relays[0x3F]?.guess)
        }

    @Test
    fun `relay guesses check current radio node roles but direct packets still name mute senders`() =
        runTest(UnconfinedTestDispatcher()) {
            val muteId = 0x8000_013F.toInt()
            val mute =
                TestDataFactory.createTestNode(num = muteId).let { node ->
                    node.copy(
                        user = node.user.newBuilder().apply { role = Config.DeviceConfig.Role.CLIENT_MUTE }.build(),
                    )
                }
            nodes.setNodes(listOf(mute))
            val recorder = recorder()
            recorder.start()
            location.send(SurveyFix(5_000, 0.0, 0.0, 10f))
            hear(from = muteId, relay = 0x3F)
            assertEquals(RelayGuess.Direct(0x8000_013FL), recorder.state.value.relays[0x3F]?.guess)
            hear(from = 0x23F, relay = 0x3F) // Absent from the radio's node database: unknown role.
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)

            assertEquals(RelayGuess.Likely(0x23F), recorder.state.value.relays[0x3F]?.guess)

            nodes.setNodes(emptyList()) // Unknown roles must keep both candidates on the next packet.
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            assertEquals(
                RelayGuess.Ambiguous(listOf(0x23F, 0x8000_013FL)),
                recorder.state.value.relays[0x3F]?.guess,
            )
        }

    @Test
    fun `nodes reporting a nearby position become candidates, but not the survey radio itself`() =
        runTest(UnconfinedTestDispatcher()) {
            fun positioned(num: Int) = TestDataFactory.createTestNode(num = num, lastHeard = 1_000)
                .copy(
                    position = position(100_000, 100_000), // 0.01°, about 1.6 km away.
                )
            nodes.setNodes(listOf(positioned(0x33F), positioned(1)))
            val recorder = recorder()
            recorder.start()
            location.send(SurveyFix(5_000, 0.0, 0.0, 10f))

            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            hear(from = 0x500, hopsUsed = 1, relay = 0x01)

            val relay = recorder.state.value.relays.getValue(0x3F)
            assertEquals(RelayGuess.Possible(0x33F), relay.guess)
            val candidate = relay.candidates.single() as RelayCandidate.Reported
            assertEquals(0x33F, candidate.nodeId)
            assertEquals(0.01, candidate.latitude, 1e-9)
            assertEquals(RelayGuess.Unknown, recorder.state.value.relays[0x01]?.guess)
        }

    @Test
    fun `SigSleuth's map adds the nodes within their reach, and a fetched list replaces the saved one`() =
        runTest(UnconfinedTestDispatcher()) {
            // 0.5° is 55.6 km: only a node known to reach 60 km can have relayed a packet heard here.
            val reaching = MappedNode(0x43F, "FAR", 0.5, 0.0, estimated = false, reachMeters = 60_000.0)
            val unknownReach = MappedNode(0x53F, "NOR", 0.5, 0.0, estimated = false, reachMeters = null)
            savedMapped = MappedNodes(0, listOf(unknownReach))
            fetchedMapped = MappedNodes(1, listOf(reaching, unknownReach))
            val recorder = recorder()
            recorder.start()
            location.send(SurveyFix(5_000, 0.0, 0.0, 10f))

            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)

            assertEquals(1L, recorder.state.value.mapped?.fetchedAtMs)
            val relay = recorder.state.value.relays.getValue(0x3F)
            assertEquals(RelayGuess.Possible(0x43F), relay.guess)
            assertEquals(listOf(RelayCandidate.Mapped(0x43F, 0.5, 0.0, 60_000.0, false)), relay.candidates)
        }

    @Test
    fun `SigSleuth's answers go to the recording session's relay bytes, the newest packet's kept`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start()
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            val session = dao.sessions.single().id
            fun answer(seq: Long, node: Long?) = ServerAnswer(seq, 1_000_000, 0x3F, node, "survey_link", "FAR")

            answers.listener?.invoke(session, listOf(answer(2, 0x43F)))
            // An earlier packet's answer arriving late, and another session's, change nothing.
            answers.listener?.invoke(session, listOf(answer(1, null)))
            answers.listener?.invoke("other", listOf(answer(3, null)))
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)

            val relay = recorder.state.value.relays.getValue(0x3F)
            assertEquals(2, relay.packets)
            assertEquals(answer(2, 0x43F), relay.server)
        }

    @Test
    fun `the recording session counts direct packets, follows its uploads and is counted when it ends`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            recorder.start(upload = true)
            location.send(SurveyFix(5_000, 41.9, 1.57, 10f))
            hear(from = 0x542, hopsUsed = 0, relay = 0x42)
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            assertEquals(1, recorder.state.value.directCount)
            val session = dao.sessions.single().id
            val news = SurveyNews(cells = 1, relays = 2, direct = 1, newCells = 1)

            answers.progress?.invoke(session, SurveyUploadProgress(acknowledged = 2, news, failed = false))
            assertEquals(news, recorder.state.value.news)
            assertEquals(2L, recorder.state.value.acknowledged)
            // An older session's failure holds this one back too, without its counts.
            answers.progress?.invoke("other", SurveyUploadProgress(acknowledged = 9, news = null, failed = true))
            assertTrue(recorder.state.value.uploadFailing)
            assertEquals(news, recorder.state.value.news)
            assertEquals(2L, recorder.state.value.acknowledged)
            // A batch's progress clears the failure and keeps what SigSleuth said last.
            answers.progress?.invoke(session, SurveyUploadProgress(acknowledged = 2, news = null, failed = false))
            assertFalse(recorder.state.value.uploadFailing)
            assertEquals(news, recorder.state.value.news)
            answers.progress?.invoke(session, SurveyUploadProgress(acknowledged = 2, news = null, failed = true))
            assertTrue(recorder.state.value.uploadFailing)
            assertEquals(news, recorder.state.value.news)

            // Kept on the phone, the session waits for no upload.
            answers.consent?.invoke(session, false)
            assertFalse(recorder.state.value.uploadFailing)
            answers.progress?.invoke("other", SurveyUploadProgress(acknowledged = 9, news = null, failed = true))
            assertFalse(recorder.state.value.uploadFailing)
            answers.consent?.invoke(session, true)
            answers.progress?.invoke(session, SurveyUploadProgress(acknowledged = 2, news = null, failed = true))
            assertTrue(recorder.state.value.uploadFailing)

            // A new server: nothing the old one said still holds.
            answers.serverChanged?.invoke()
            assertEquals(0L, recorder.state.value.acknowledged)
            assertFalse(recorder.state.value.uploadFailing)
            assertNull(recorder.state.value.news)

            recorder.stop()
            // The phone had nothing before it, so all of it is new to you.
            assertEquals(
                SurveyNews(1, 2, 1, localNewCells = 1, localNewRelays = 2, localNewDirect = 1),
                dao.sessions.single().news,
            )
        }

    @Test
    fun `a recording counts what no earlier session on its settings had`() = runTest(UnconfinedTestDispatcher()) {
        val here = SurveyCell.of(41.9, 1.57)
        // Byte 3F was heard here before on these settings; byte 50 only on another network.
        for ((earlier, spreadingFactor, relay) in listOf(Triple("earlier", 11, 0x3F), Triple("other", 12, 0x50))) {
            dao.insertSession(
                SurveySession(
                    id = earlier,
                    startedAt = 0,
                    status = SurveyStatus.STOPPED,
                    receiverNodeId = 1,
                    receiverName = "",
                    modemPreset = null,
                    spreadingFactor = spreadingFactor,
                    bandwidthKhz = 250f,
                    frequencyMhz = 869.525f,
                    appVersion = "test",
                ),
            )
            dao.insertMeasurement(
                SurveyMeasurement(
                    sessionId = earlier,
                    heardAtMs = 10,
                    latitude = 41.9,
                    longitude = 1.57,
                    accuracyM = 10f,
                    fixAgeMs = 0,
                    senderNodeId = 0x600,
                    recipientNodeId = 0xFFFFFFFF,
                    packetId = 1,
                    rxSnr = null,
                    rxRssi = null,
                    hopStart = HOP_START,
                    hopLimit = HOP_START - 1,
                    relayByte = relay,
                    cellX = here.x,
                    cellY = here.y,
                ),
            )
        }
        val recorder = recorder()
        recorder.start(upload = false)
        location.send(SurveyFix(5_000, 41.9, 1.57, 10f))

        hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
        hear(from = 0x500, hopsUsed = 1, relay = 0x50)
        hear(from = 0x542, hopsUsed = 0, relay = 0x42)
        hear(from = 0x500, hopsUsed = 1, relay = 0x50)
        location.send(SurveyFix(5_000, 42.5, 1.57, 10f))
        hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
        // A fixless packet with a new relay byte and direct sender still counts.
        location.send(SurveyFix(5_000, 42.5, 1.57, 500f))
        hear(from = 0x560, hopsUsed = 0, relay = 0x60)

        val session = recorder.state.value.session!!.id
        // Only the second cell is new; relays and direct senders are counted from the session lists.
        assertEquals(
            listOf(0, 0, 0, 0, SurveyNews.NEW_CELL, 0),
            dao.measurements.filter { it.sessionId == session }.map { it.localNew },
        )
        // Byte 3F was already known on the network, so hearing it in a new cell adds only the cell.
        val news = SurveyNews(2, 4, 2, localNewCells = 1, localNewRelays = 3, localNewDirect = 2)
        assertEquals(news, recorder.state.value.newToYou)
        recorder.stop()
        assertEquals(news, dao.sessions.single { it.id == session }.news)
    }

    @Test
    fun `a session a dead process left recording is ended and counted before the next starts`() =
        runTest(UnconfinedTestDispatcher()) {
            dao.insertSession(
                SurveySession(
                    id = "killed",
                    startedAt = 0,
                    receiverNodeId = 1,
                    receiverName = "",
                    modemPreset = "LONG_FAST",
                    spreadingFactor = 11,
                    bandwidthKhz = 250f,
                    frequencyMhz = 869.525f,
                    appVersion = "test",
                ),
            )
            dao.insertMeasurement(
                SurveyMeasurement(
                    sessionId = "killed",
                    heardAtMs = 10,
                    latitude = 41.9,
                    longitude = 1.57,
                    accuracyM = 10f,
                    fixAgeMs = 0,
                    senderNodeId = 0x500,
                    recipientNodeId = 0xFFFFFFFF,
                    packetId = 1,
                    rxSnr = null,
                    rxRssi = null,
                    hopStart = HOP_START,
                    hopLimit = HOP_START - 1,
                    relayByte = 0x3F,
                    cellX = 1,
                    cellY = 1,
                ),
            )
            val recorder = recorder()
            recorder.start()

            val killed = dao.sessions.single { it.id == "killed" }
            assertEquals(SurveyStatus.INTERRUPTED, killed.status)
            assertEquals(SurveyNews(cells = 1, relays = 1, direct = 0, localNewRelays = 1), killed.news)
        }

    @Test
    fun `SigSleuth's answer survives arriving before its relay is published`() = runTest(UnconfinedTestDispatcher()) {
        val committed = CompletableDeferred<Long>()
        val publish = CompletableDeferred<Unit>()
        val delayedDao =
            object : SurveyDao by dao {
                override suspend fun insertMeasurement(measurement: SurveyMeasurement): Long {
                    val seq = dao.insertMeasurement(measurement)
                    committed.complete(seq)
                    publish.await()
                    return seq
                }
            }
        val recorder = recorder(delayedDao)
        recorder.start()
        hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
        val seq = committed.await()
        val session = dao.sessions.single().id
        val answer = ServerAnswer(seq, 1_000_000, 0x3F, 0x43F, "survey_link", "Hill")

        answers.listener?.invoke(session, listOf(answer))
        answers.listener?.invoke(session, listOf(answer.copy(seq = seq - 1, nodeId = null)))
        answers.listener?.invoke("other", listOf(answer.copy(seq = seq + 1, nodeId = null)))
        assertTrue(recorder.state.value.relays.isEmpty())
        publish.complete(Unit)

        val relay = recorder.state.value.relays.getValue(0x3F)
        assertEquals(1, relay.packets)
        assertEquals(answer, relay.server)
    }

    @Test
    fun `an earlier session with the same radio and settings seeds the guesses`() =
        runTest(UnconfinedTestDispatcher()) {
            // Another network surveyed with the same radio, here on another frequency, adds no candidates.
            for (
            (earlier, frequency, sender) in
            listOf(Triple("earlier", 869.525f, 0x13FL), Triple("other", 869.275f, 0x23FL))
            ) {
                dao.insertSession(
                    SurveySession(
                        id = earlier,
                        startedAt = 0,
                        status = SurveyStatus.STOPPED,
                        receiverNodeId = 1,
                        receiverName = "",
                        modemPreset = "LONG_FAST",
                        spreadingFactor = 11,
                        bandwidthKhz = 250f,
                        frequencyMhz = frequency,
                        appVersion = "test",
                    ),
                )
                dao.insertMeasurement(
                    SurveyMeasurement(
                        sessionId = earlier,
                        heardAtMs = 999_000,
                        latitude = null,
                        longitude = null,
                        accuracyM = null,
                        fixAgeMs = null,
                        senderNodeId = sender,
                        recipientNodeId = 0xFFFFFFFF,
                        packetId = 1,
                        rxSnr = null,
                        rxRssi = null,
                        hopStart = HOP_START,
                        hopLimit = HOP_START,
                        relayByte = 0x3F,
                    ),
                )
            }
            val recorder = recorder()
            recorder.start()

            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)

            assertEquals(RelayGuess.Likely(0x13F), recorder.state.value.relays[0x3F]?.guess)
            assertEquals(setOf(0x13FL), recorder.state.value.neighbours.keys)
        }

    @Test
    fun `an ended session's relays replay as they were guessed while it recorded`() =
        runTest(UnconfinedTestDispatcher()) {
            // Heard directly in an earlier session on the same radio and settings, without a fix.
            dao.insertSession(
                SurveySession(
                    id = "earlier",
                    startedAt = 0,
                    status = SurveyStatus.STOPPED,
                    receiverNodeId = 1,
                    receiverName = "",
                    modemPreset = "LONG_FAST",
                    spreadingFactor = 11,
                    bandwidthKhz = 250f,
                    frequencyMhz = 869.525f,
                    appVersion = "test",
                ),
            )
            dao.insertMeasurement(
                SurveyMeasurement(
                    sessionId = "earlier",
                    heardAtMs = 999_000,
                    latitude = null,
                    longitude = null,
                    accuracyM = null,
                    fixAgeMs = null,
                    senderNodeId = 0x13F,
                    recipientNodeId = 0xFFFFFFFF,
                    packetId = 1,
                    rxSnr = null,
                    rxRssi = null,
                    hopStart = HOP_START,
                    hopLimit = HOP_START,
                    relayByte = 0x3F,
                ),
            )
            nodes.setNodes(
                listOf(
                    TestDataFactory.createTestNode(num = 0x355, lastHeard = 1_000)
                        .copy(position = position(10_000, 10_000)),
                ),
            )
            savedMapped = MappedNodes(0, listOf(MappedNode(0x466, "MAP", 0.01, 0.0, estimated = true, null)))
            val recorder = recorder()
            recorder.start()
            location.send(SurveyFix(5_000, 0.0, 0.0, 10f))
            hear(from = 0x23F, relay = 0x3F)
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            hear(from = 0x500, hopsUsed = 1, relay = 0x55)
            hear(from = 0x500, hopsUsed = 1, relay = 0x66)
            hear(from = 0x500, hopsUsed = 1, relay = 0x77)
            hear(from = 0x500, hopsUsed = 1, relay = 0x3F)
            val live = recorder.state.value
            recorder.stop()

            val session = dao.sessions.single { it.id == live.session?.id }
            val replayed = dao.replayRelays(session, nodes.nodeDBbyNum.value, savedMapped)

            assertEquals(
                mapOf(0x3F to 3, 0x55 to 1, 0x66 to 1, 0x77 to 1),
                replayed.relays.mapValues { it.value.packets },
            )
            assertEquals(RelayGuess.Ambiguous(listOf(0x23F, 0x13F)), replayed.relays[0x3F]?.guess)
            assertEquals(RelayGuess.Possible(0x355), replayed.relays[0x55]?.guess)
            assertEquals(RelayGuess.Possible(0x466), replayed.relays[0x66]?.guess)
            assertEquals(live.relays, replayed.relays)
            assertEquals(live.neighbours, replayed.neighbours)
        }

    @Test
    fun `a problem met while recording ends with the session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        recorder.start()
        dao.failInserts = true
        hear()
        assertEquals(SurveyProblem.STORAGE, recorder.state.value.problem)

        recorder.stop()

        assertNull(recorder.state.value.problem)
        assertEquals(SurveyStatus.STOPPED, recorder.state.value.lastEnd)
    }

    /**
     * A node's answer to traceroute [request], by default the last ping: straight back to the survey node (1), heard at
     * -5 dB, having heard it at [towards].
     */
    private fun answerPing(from: Int, towards: Int, request: Int = pingsSent) = tap.listener?.invoke(
        MeshPacket.Builder()
            .apply {
                this.from = from
                to = 1
                id = from
                rx_snr = -5f
                rx_rssi = -100
                // A packet with hop start 0 reaches the phone without its relay byte.
                relay_node = 0
                transport_mechanism = MeshPacket.TransportMechanism.TRANSPORT_LORA
                decoded =
                    Data.Builder()
                        .apply {
                            portnum = PortNum.TRACEROUTE_APP
                            bitfield = 1
                            request_id = request
                            payload =
                                RouteDiscovery.Builder()
                                    .apply {
                                        // As the answer arrives: the survey node's radio and the sender added
                                        // themselves.
                                        route = listOf(1, from)
                                        snr_towards = listOf(0, towards)
                                    }
                                    .build()
                                    .encodeByteString()
                        }
                        .build()
            }
            .build(),
        RadioSessionContext(generation = 1, address = "xradio"),
    )

    @Test
    fun `a ping collects the answers heard after it and waits out the firmware's limit`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            assertFalse(recorder.ping()) // No session.
            assertTrue(recorder.start())

            assertTrue(recorder.ping())
            answerPing(from = 42, towards = -30)
            answerPing(from = 7, towards = -20, request = 900) // A reply to the app's own traceroute: not listed.
            answerPing(from = 43, towards = 8)

            val ping = assertNotNull(recorder.state.value.ping)
            assertEquals(setOf(42L, 43L), ping.answers.keys)
            assertEquals(PingAnswer(42, heardSnr = -5f, heardRssi = -100, snrTowards = -7.5f), ping.answers[42])
            assertEquals(3, recorder.state.value.directCount) // The replies are ordinary direct packets too.

            assertFalse(recorder.ping())
            assertEquals(1, pingsSent)
            elapsedRealtime += PING_COOLDOWN.inWholeMilliseconds
            pingTaken = false
            assertFalse(recorder.ping()) // The queue refused it: the answers stay.
            assertEquals(2, recorder.state.value.ping?.answers?.size)
            pingTaken = true
            assertTrue(recorder.ping())
            assertEquals(emptyMap(), recorder.state.value.ping?.answers)
            answerPing(from = 42, towards = -30, request = 1) // A late answer to the first ping.
            assertEquals(emptyMap(), recorder.state.value.ping?.answers)
        }

    @Test
    fun `a ping the radio refuses says so and lists no answers`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        assertTrue(recorder.start())
        assertTrue(recorder.ping())
        val id = assertNotNull(recorder.state.value.ping).id

        tap.onPingRefused?.invoke(id + 1) // An earlier ping's.
        assertFalse(assertNotNull(recorder.state.value.ping).refused)
        tap.onPingRefused?.invoke(id)
        answerPing(from = 42, towards = -30, request = 900) // A reply to the app's traceroute, which blocked it.

        val ping = assertNotNull(recorder.state.value.ping)
        assertTrue(ping.refused)
        assertEquals(emptyMap(), ping.answers)
        recorder.stop()
        assertNull(tap.onPingRefused)
    }

    @Test
    fun `a refusal that arrives before send returns still marks the ping refused`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder =
                recorder(
                    pingSender = {
                        val id = ++pingsSent
                        tap.onPingRefused?.invoke(id)
                        id
                    },
                )
            assertTrue(recorder.start())

            assertTrue(recorder.ping())

            val ping = assertNotNull(recorder.state.value.ping)
            assertEquals(pingsSent, ping.id)
            assertTrue(ping.refused)
        }

    @Test
    fun `a remote TCP radio with a fixed position starts without phone GPS and places packets at the radio`() =
        runTest(UnconfinedTestDispatcher()) {
            val fixedPosition =
                Position.Builder()
                    .apply {
                        latitude_i = 522_297_000
                        longitude_i = 210_122_000
                        location_source = Position.LocSource.LOC_MANUAL
                    }
                    .build()
            nodes.setOurNode(TestDataFactory.createTestNode(num = 1).copy(position = fixedPosition))
            location.available = false
            val recorder = recorder(address = "t192.168.1.10")

            assertTrue(recorder.hasRemoteOwnPosition())
            assertTrue(recorder.start())
            assertFalse(location.running)
            assertEquals(52.2297, recorder.state.value.fix?.latitude)

            tap.listener?.invoke(
                MeshPacket.Builder()
                    .apply {
                        from = 42
                        hop_start = HOP_START
                        hop_limit = HOP_START
                        relay_node = 42
                        id = 9
                        rx_rssi = -85
                        transport_mechanism = MeshPacket.TransportMechanism.TRANSPORT_LORA
                    }
                    .build(),
                requireNotNull(radio.activeSession.value),
            )

            val saved = dao.measurements.single()
            assertEquals(52.2297, saved.latitude)
            assertEquals(21.0122, saved.longitude)
            assertEquals(0L, saved.fixAgeMs)
            assertNotNull(saved.cellX)
        }

    @Test
    fun `the fix shown follows a remote radio's position as time passes`() = runTest(UnconfinedTestDispatcher()) {
        val node = TestDataFactory.createTestNode(num = 1)
        val fixedPosition =
            Position.Builder()
                .apply {
                    latitude_i = 522_297_000
                    longitude_i = 210_122_000
                    location_source = Position.LocSource.LOC_MANUAL
                }
                .build()
        nodes.setOurNode(node.copy(position = fixedPosition))
        val recorder = recorder(address = "t192.168.1.10")
        assertTrue(recorder.start())

        // The screen ages the fix it shows, so a fixed position must be shown as current again and again.
        elapsedRealtime += 60_000
        wallTime += 60_000
        advanceTimeBy(SurveyRecorder.RADIO_FIX_REFRESH)
        runCurrent()
        assertEquals(elapsedRealtime, recorder.state.value.fix?.elapsedRealtimeMs)

        // A moving radio's GPS position places readings only while it is fresh, and the fix shown goes with it.
        val movingPosition =
            Position.Builder()
                .apply {
                    latitude_i = 522_297_000
                    longitude_i = 210_122_000
                    location_source = Position.LocSource.LOC_INTERNAL
                    time = (wallTime / 1_000).toInt()
                    ground_speed = 30
                }
                .build()
        nodes.setOurNode(node.copy(position = movingPosition))
        assertEquals(elapsedRealtime, recorder.state.value.fix?.elapsedRealtimeMs)
        elapsedRealtime += SIGSLEUTH_MAX_FIX_AGE_S * 1_000L + 1_000
        wallTime += SIGSLEUTH_MAX_FIX_AGE_S * 1_000L + 1_000
        advanceTimeBy(SurveyRecorder.RADIO_FIX_REFRESH)
        runCurrent()
        assertNull(recorder.state.value.fix)
    }

    @Test
    fun `a remote TCP radio without its own position or with phone-echoed position still uses phone GPS`() =
        runTest(UnconfinedTestDispatcher()) {
            val echoedPosition =
                Position.Builder()
                    .apply {
                        latitude_i = 522_297_000
                        longitude_i = 210_122_000
                        location_source = Position.LocSource.LOC_EXTERNAL
                    }
                    .build()
            nodes.setOurNode(TestDataFactory.createTestNode(num = 1).copy(position = echoedPosition))
            val recorder = recorder(address = "t192.168.1.10")

            assertFalse(recorder.hasRemoteOwnPosition())
            assertTrue(recorder.start())
            assertTrue(location.running)
            location.send(SurveyFix(elapsedRealtime, 41.9, 1.57, 5f))

            tap.listener?.invoke(
                MeshPacket.Builder()
                    .apply {
                        from = 42
                        hop_start = HOP_START
                        hop_limit = HOP_START
                        relay_node = 42
                        id = 10
                        rx_rssi = -85
                        transport_mechanism = MeshPacket.TransportMechanism.TRANSPORT_LORA
                    }
                    .build(),
                requireNotNull(radio.activeSession.value),
            )

            val saved = dao.measurements.single()
            assertEquals(41.9, saved.latitude)
            assertEquals(1.57, saved.longitude)
        }
}

private const val HOP_START = 3

private class FakeSurveyLocation : SurveyLocation {
    var available = true
    var running = false
    private var onFix: ((SurveyFix) -> Unit)? = null

    override fun isAvailable() = available

    override fun start(onFix: (SurveyFix) -> Unit) {
        running = true
        this.onFix = onFix
    }

    override fun stop() {
        running = false
        onFix = null
    }

    fun send(fix: SurveyFix) = onFix?.invoke(fix)
}

private fun position(latitudeI: Int, longitudeI: Int) = Position.Builder()
    .apply {
        latitude_i = latitudeI
        longitude_i = longitudeI
    }
    .build()
