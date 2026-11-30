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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.model.ConnectionState
import org.meshtastic.core.model.SignalSample
import org.meshtastic.core.model.snrLimit
import org.meshtastic.core.repository.RadioConfigRepository
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.core.repository.SignalSurveyBlocker
import org.meshtastic.core.repository.SurveyPacketTap
import org.meshtastic.core.testing.FakeBuildConfigProvider
import org.meshtastic.core.testing.FakeNodeRepository
import org.meshtastic.core.testing.FakeRadioConfigRepository
import org.meshtastic.core.testing.FakeRadioInterfaceService
import org.meshtastic.core.testing.FakeServiceRepository
import org.meshtastic.core.testing.TestDataFactory
import org.meshtastic.proto.ChannelSet
import org.meshtastic.proto.ChannelSettings
import org.meshtastic.proto.Config
import org.meshtastic.proto.Config.LoRaConfig.ModemPreset
import org.meshtastic.proto.LocalConfig
import org.meshtastic.proto.MeshPacket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SurveyMapRepositoryTest {
    private val tap =
        object : SurveyPacketTap {
            override var listener: ((MeshPacket, RadioSessionContext) -> Unit)? = null
            override var pingIds: Set<Int> = emptySet()
            override var onPingRefused: ((Int) -> Unit)? = null
        }
    private val dao = FakeSurveyDao()
    private val nodes = FakeNodeRepository().apply { setMyNodeInfo(TestDataFactory.createMyNodeInfo(myNodeNum = 1)) }
    private val service = FakeServiceRepository().apply { setConnectionState(ConnectionState.Connected) }
    private val lora =
        MutableStateFlow(
            Config.LoRaConfig.Builder()
                .apply {
                    use_preset = true
                    modem_preset = Config.LoRaConfig.ModemPreset.LONG_FAST
                    region = Config.LoRaConfig.RegionCode.EU_868
                }
                .build(),
        )
    private val channels =
        FakeRadioConfigRepository().apply {
            setChannelSet(
                ChannelSet.Builder()
                    .apply {
                        settings = listOf(ChannelSettings.Builder().build())
                        lora_config = lora.value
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
    private val clock =
        object : SurveyClock {
            override fun wallTimeMs() = 1_700_000_000_000L

            override fun elapsedRealtimeMs() = 10_000L
        }
    private val location =
        object : SurveyLocation {
            var currentStatus = SurveyLocationStatus.READY
            var onFix: ((SurveyFix) -> Unit)? = null

            override fun status() = currentStatus

            override fun isAvailable() = currentStatus == SurveyLocationStatus.READY

            override fun start(onFix: (SurveyFix) -> Unit) {
                this.onFix = onFix
            }

            override fun stop() {
                onFix = null
            }
        }

    private fun TestScope.recorder(): SurveyRecorder {
        val radio =
            FakeRadioInterfaceService(backgroundScope).apply {
                setDeviceAddress("xAA:BB")
                connect()
            }
        val appScope = object : ApplicationCoroutineScope, CoroutineScope by backgroundScope {}
        val relayNodes =
            object : SurveyRelayNodes {
                override suspend fun saved(spreadingFactor: Int, bandwidthKhz: Float, frequencyMhz: Float?) = null

                override suspend fun refresh(spreadingFactor: Int, bandwidthKhz: Float, frequencyMhz: Float?) = null
            }
        return SurveyRecorder(
            tap = tap,
            location = location,
            clock = clock,
            dao = dao,
            nodes = nodes,
            radio = radio,
            service = service,
            radioConfig = radioConfig,
            buildConfig = FakeBuildConfigProvider(),
            scope = appScope,
            relayNodes = relayNodes,
            pings = SurveyPingSender { null },
            answers = SurveyAnswers(),
        )
    }

    private fun TestScope.repository(
        recorder: SurveyRecorder,
        startService: () -> Unit = { backgroundScope.launch { recorder.start() } },
        liveSampleThrottle: Duration = Duration.ZERO,
    ) = SurveyMapRepository(
        recorder = recorder,
        dao = dao,
        location = location,
        service = service,
        scope = object : ApplicationCoroutineScope, CoroutineScope by backgroundScope {},
        starter = SurveyServiceStarter(startService),
    )
        .apply {
            this.liveSampleThrottle = liveSampleThrottle
            retryInterval = 1.seconds
            startTimeout = 5.seconds
        }

    @Test
    fun `start exposes activeSessionId, live reading count, samples and stop ends the session`() =
        runTest(UnconfinedTestDispatcher()) {
            val recorder = recorder()
            val repo = repository(recorder)

            assertFalse(repo.recording.value)
            assertNull(repo.activeSessionId.value)
            assertNull(repo.blocker.value)

            repo.start()
            runCurrent()

            assertTrue(repo.recording.value)
            val mapId = assertNotNull(repo.activeSessionId.value)
            assertEquals(SignalSurveyBlocker.NO_FIX, repo.blocker.value)

            location.onFix?.invoke(SurveyFix(elapsedRealtimeMs = 10_000L, latitude = 52.0, longitude = 21.0, 5f))
            runCurrent()
            assertNull(repo.blocker.value)

            val session = RadioSessionContext(address = "xAA:BB", generation = 1L)
            tap.listener?.invoke(
                MeshPacket.Builder()
                    .apply {
                        from = 0x1002
                        to = -1
                        id = 77
                        rx_rssi = -88
                        rx_snr = 4.5f
                        hop_start = 3
                        hop_limit = 3
                        relay_node = 0x02
                        transport_mechanism = MeshPacket.TransportMechanism.TRANSPORT_LORA
                    }
                    .build(),
                session,
            )
            runCurrent()

            val sessions = repo.sessions.first()
            assertEquals(1, sessions.size)
            assertEquals(mapId, sessions.single().id)
            assertEquals("LONG_FAST", sessions.single().modemPreset)
            assertEquals(1, sessions.single().readingCount)

            val samples = repo.samplesOnce(mapId)
            assertEquals(
                listOf(
                    SignalSample(
                        timeMillis = 1_700_000_000_000L,
                        latitude = 52.0,
                        longitude = 21.0,
                        accuracyM = 5f,
                        fromNum = 0x1002,
                        rssi = -88,
                        snr = 4.5f,
                        direct = true,
                    ),
                ),
                samples,
            )
            assertEquals(samples, repo.samples(mapId).first())

            // Active session cannot be deleted while recording.
            repo.delete(mapId)
            assertEquals(1, dao.sessions.size)

            repo.stop()
            runCurrent()
            assertFalse(repo.recording.value)
            assertNull(repo.activeSessionId.value)
            assertNull(repo.blocker.value)

            // Once ended, delete removes the session via SurveyDao.
            repo.delete(mapId)
            assertTrue(dao.sessions.isEmpty())
        }

    private val olderSession =
        SurveySession(
            id = "older",
            startedAt = 1L,
            endedAt = 2L,
            status = SurveyStatus.STOPPED,
            receiverNodeId = 1L,
            receiverName = "",
            modemPreset = "LONG_FAST",
            spreadingFactor = 11,
            bandwidthKhz = 250f,
            frequencyMhz = 869.525f,
            appVersion = "test",
        )

    private fun hearDirect(id: Int) = tap.listener?.invoke(
        MeshPacket.Builder()
            .apply {
                from = 0x1002
                to = -1
                this.id = id
                rx_rssi = -88
                hop_start = 3
                hop_limit = 3
                relay_node = 0x02
                transport_mechanism = MeshPacket.TransportMechanism.TRANSPORT_LORA
            }
            .build(),
        RadioSessionContext(address = "xAA:BB", generation = 1L),
    )

    @Test
    fun `a stop while the service opens the session ends that session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        val repo =
            repository(
                recorder,
                startService = {
                    backgroundScope.launch {
                        delay(100.milliseconds)
                        recorder.start()
                    }
                },
            )
        repo.start()
        runCurrent()
        assertNull(recorder.state.value.session)

        repo.stop()
        advanceTimeBy(200.milliseconds)
        runCurrent()

        assertNull(recorder.state.value.session)
        assertFalse(repo.recording.value)
        assertEquals(SurveyStatus.STOPPED, dao.sessions.single().status)
    }

    @Test
    fun `a start right after such a stop keeps the session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        val repo =
            repository(
                recorder,
                startService = {
                    backgroundScope.launch {
                        delay(100.milliseconds)
                        recorder.start()
                    }
                },
            )
        repo.start()
        runCurrent()
        repo.stop()
        repo.start()
        advanceTimeBy(200.milliseconds)
        runCurrent()

        assertNotNull(recorder.state.value.session)
        assertTrue(repo.recording.value)
        repo.stop()
        runCurrent()
    }

    @Test
    fun `an unchanged session's samples are not sent again when another session records`() =
        runTest(UnconfinedTestDispatcher()) {
            dao.insertSession(olderSession)
            val olderMapId = assertNotNull(dao.mapIdOf("older"))
            val recorder = recorder()
            val repo = repository(recorder)
            val emissions = mutableListOf<List<SignalSample>>()
            backgroundScope.launch { repo.samples(olderMapId).collect { emissions += it } }
            repo.start()
            runCurrent()
            location.onFix?.invoke(SurveyFix(elapsedRealtimeMs = 10_000L, latitude = 52.0, longitude = 21.0, 5f))

            hearDirect(1)
            hearDirect(2)
            runCurrent()

            assertEquals(3, dao.mapSampleQueries) // The first read, then one per row the recording session saved.
            assertEquals(listOf(emptyList<SignalSample>()), emissions)
            repo.stop()
            runCurrent()
        }

    @Test
    fun `a session on custom LoRa settings is rated by its own spreading factor`() =
        runTest(UnconfinedTestDispatcher()) {
            dao.insertSession(olderSession.copy(id = "custom", startedAt = 3L, modemPreset = null, spreadingFactor = 9))
            dao.insertSession(olderSession)
            val repo = repository(recorder())

            val (custom, preset) = repo.sessions.first()
            assertEquals(-12.5f, ModemPreset.valueOf(assertNotNull(custom.modemPreset)).snrLimit) // SF9's floor
            assertEquals("LONG_FAST", preset.modemPreset)
            assertNull(presetWithSpreadingFactor(13))
        }

    @Test
    fun `no session is deleted while another records`() = runTest(UnconfinedTestDispatcher()) {
        dao.insertSession(olderSession)
        val olderMapId = assertNotNull(dao.mapIdOf("older"))
        val recorder = recorder()
        val repo = repository(recorder)
        repo.start()
        runCurrent()
        assertNotNull(repo.activeSessionId.value)

        repo.delete(olderMapId)
        assertNotNull(dao.session("older"))

        repo.stop()
        runCurrent()
        repo.delete(olderMapId)
        assertNull(dao.session("older"))
    }

    @Test
    fun `start waits for location permission and launches once granted`() = runTest(UnconfinedTestDispatcher()) {
        location.currentStatus = SurveyLocationStatus.NO_PERMISSION
        val recorder = recorder()
        var serviceStarts = 0
        val repo =
            repository(
                recorder,
                startService = {
                    serviceStarts++
                    backgroundScope.launch { recorder.start() }
                },
            )

        repo.start()
        runCurrent()

        assertTrue(repo.recording.value)
        assertNull(repo.activeSessionId.value)
        assertEquals(SignalSurveyBlocker.LOCATION_PERMISSION, repo.blocker.value)
        assertEquals(0, serviceStarts)

        location.currentStatus = SurveyLocationStatus.PROVIDER_OFF
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(SignalSurveyBlocker.LOCATION_OFF, repo.blocker.value)
        assertEquals(0, serviceStarts)

        location.currentStatus = SurveyLocationStatus.READY
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(1, serviceStarts)
        assertNotNull(repo.activeSessionId.value)
        assertEquals(SignalSurveyBlocker.NO_FIX, repo.blocker.value)

        repo.stop()
        runCurrent()
    }

    @Test
    fun `stop cancels a pending start before the radio connects`() = runTest(UnconfinedTestDispatcher()) {
        service.setConnectionState(ConnectionState.Disconnected)
        val recorder = recorder()
        var serviceStarts = 0
        val repo = repository(recorder, startService = { serviceStarts++ })

        repo.start()
        runCurrent()
        assertTrue(repo.recording.value)
        assertEquals(SignalSurveyBlocker.NOT_CONNECTED, repo.blocker.value)

        repo.stop()
        runCurrent()
        assertFalse(repo.recording.value)
        assertNull(repo.blocker.value)

        service.setConnectionState(ConnectionState.Connected)
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(0, serviceStarts)
    }

    @Test
    fun `pending start clears itself when service fails to open a session`() = runTest(UnconfinedTestDispatcher()) {
        val recorder = recorder()
        val repo = repository(recorder, startService = { /* simulates refused foreground start */ })

        repo.start()
        runCurrent()
        assertTrue(repo.recording.value)

        advanceTimeBy(5.seconds)
        runCurrent()
        assertFalse(repo.recording.value)
    }
}
