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

import android.app.Application
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.annotation.Single
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.model.ChannelOption
import org.meshtastic.core.model.ConnectionState
import org.meshtastic.core.model.SignalSample
import org.meshtastic.core.model.SignalSurveySession
import org.meshtastic.core.repository.ServiceRepository
import org.meshtastic.core.repository.SignalSurveyBlocker
import org.meshtastic.core.repository.SignalSurveyRepository
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Starts [SurveyService] in the foreground; replaced by a lambda in unit tests. */
fun interface SurveyServiceStarter {
    fun start()
}

@Single(binds = [SurveyServiceStarter::class])
class AndroidSurveyServiceStarter(private val context: Application) : SurveyServiceStarter {
    override fun start() = SurveyService.start(context)
}

/**
 * Adapts [SurveyRecorder] and [SurveyDao] (`signal_survey.db`) to upstream's [SignalSurveyRepository], so the map
 * overlay, heatmap, direct-link lines, AR ground view, and Map layers sheet all read and control the same survey.
 */
@Single(binds = [SignalSurveyRepository::class])
class SurveyMapRepository(
    private val recorder: SurveyRecorder,
    private val dao: SurveyDao,
    private val location: SurveyLocation,
    private val service: ServiceRepository,
    private val scope: ApplicationCoroutineScope,
    private val starter: SurveyServiceStarter,
) : SignalSurveyRepository {
    internal var liveSampleThrottle: Duration = LIVE_SAMPLE_THROTTLE
    internal var retryInterval: Duration = RETRY_INTERVAL
    internal var startTimeout: Duration = START_TIMEOUT

    private val pendingStart = MutableStateFlow(false)
    private var startJob: Job? = null

    /** Set once [awaitAndStart] has asked [SurveyService] to start, until its start job ends. */
    @Volatile private var serviceAsked = false

    /** Counts starts and stops, so a stop that waits for a session to open cannot end a later start's session. */
    @Volatile private var requests = 0

    override val recording: StateFlow<Boolean> =
        combine(recorder.state.map { it.session != null }, pendingStart) { active, pending -> active || pending }
            .stateIn(scope, SharingStarted.Eagerly, recorder.state.value.session != null)

    override val activeSessionId: StateFlow<Long?> =
        recorder.state
            .map { it.session?.id }
            .distinctUntilChanged()
            .map { id -> id?.let { dao.mapIdOf(it) } }
            .stateIn(scope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    override val blocker: StateFlow<SignalSurveyBlocker?> =
        combine(recorder.state, pendingStart, service.connectionState) { state, pending, connection ->
            Triple(state, pending, connection)
        }
            .flatMapLatest { (state, pending, connection) ->
                val active = state.session != null
                when {
                    !active && !pending -> flowOf<SignalSurveyBlocker?>(null)

                    active &&
                        !state.waitingForRadio &&
                        state.fix != null &&
                        state.problem != SurveyProblem.NO_LOCATION -> flowOf<SignalSurveyBlocker?>(null)

                    else ->
                        flow {
                            while (true) {
                                emit(
                                    blockerFor(
                                        state,
                                        pending,
                                        connection,
                                        location.status(),
                                        recorder.hasRemoteOwnPosition(),
                                    ),
                                )
                                delay(retryInterval)
                            }
                        }
                }
            }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, null)

    override val sessions: Flow<List<SignalSurveySession>> =
        combine(
            dao.mapSessions(),
            recorder.state.map { it.session?.id to it.placedCount }.distinctUntilChanged(),
        ) { rows, (activeId, livePlaced) ->
            rows.map { row ->
                SignalSurveySession(
                    id = row.mapId,
                    startedAtMillis = row.startedAt,
                    endedAtMillis = row.endedAt,
                    modemPreset = row.modemPreset ?: presetWithSpreadingFactor(row.spreadingFactor),
                    readingCount = if (row.id == activeId) maxOf(row.sampleCount, livePlaced) else row.sampleCount,
                )
            }
        }

    override fun start() {
        if (recorder.state.value.session != null || pendingStart.value) return
        requests++
        pendingStart.value = true
        startJob?.cancel()
        startJob = scope.launch {
            try {
                awaitAndStart()
            } finally {
                pendingStart.value = false
                serviceAsked = false
            }
        }
    }

    override fun stop() {
        val request = ++requests
        val starting = serviceAsked
        pendingStart.value = false
        startJob?.cancel()
        startJob = null
        scope.launch {
            // The service may still be opening the session this stop cancels: wait for it, or it would record on.
            if (starting) withTimeoutOrNull(startTimeout) { recorder.state.first { it.session != null } }
            if (requests == request) recorder.stop()
        }
    }

    override fun samples(sessionId: Long): Flow<List<SignalSample>> = flow {
        // Room queries again whenever any session gains a row; a session that did not change is not drawn again.
        dao.mapSamples(sessionId).distinctUntilChanged().conflate().collect { rows ->
            emit(rows.map(MapSurveySample::toSignalSample))
            if (activeSessionId.value == sessionId && liveSampleThrottle > Duration.ZERO) {
                delay(liveSampleThrottle)
            }
        }
    }

    override suspend fun samplesOnce(sessionId: Long): List<SignalSample> =
        dao.mapSamplesOnce(sessionId).map(MapSurveySample::toSignalSample)

    /**
     * Deletes nothing while any session records, as the survey screen: a delete recounts later sessions, and the
     * recording one keeps earlier sessions' keys from its start.
     */
    override suspend fun delete(sessionId: Long) {
        if (recorder.state.value.session != null) return
        val uuid = dao.sessionIdOf(sessionId) ?: return
        dao.deleteSession(uuid)
    }

    /**
     * Waits until the radio is connected and phone GPS is ready, then starts [SurveyService]. This lets the Map layers
     * sheet show its one-tap permission or location-settings prompt and begin recording as soon as access is granted.
     */
    private suspend fun awaitAndStart() {
        while (pendingStart.value && recorder.state.value.session == null) {
            if (
                service.connectionState.value == ConnectionState.Connected &&
                (location.status() == SurveyLocationStatus.READY || recorder.hasRemoteOwnPosition())
            ) {
                serviceAsked = true
                starter.start()
                withTimeoutOrNull(startTimeout) {
                    recorder.state.first { it.session != null || it.problem != null }
                }
                return
            }
            delay(retryInterval)
        }
    }

    private companion object {
        val LIVE_SAMPLE_THROTTLE = 1.seconds
        val RETRY_INTERVAL = 1.seconds
        val START_TIMEOUT = 5.seconds
    }
}

internal fun blockerFor(
    state: SurveyState,
    pendingStart: Boolean,
    connection: ConnectionState,
    locationStatus: SurveyLocationStatus,
    remoteHasOwnPosition: Boolean = false,
): SignalSurveyBlocker? = when {
    state.session == null && !pendingStart -> null

    state.session == null ->
        when {
            connection != ConnectionState.Connected -> SignalSurveyBlocker.NOT_CONNECTED
            remoteHasOwnPosition -> null
            locationStatus == SurveyLocationStatus.NO_PERMISSION -> SignalSurveyBlocker.LOCATION_PERMISSION
            locationStatus == SurveyLocationStatus.PROVIDER_OFF -> SignalSurveyBlocker.LOCATION_OFF
            else -> null
        }

    state.waitingForRadio -> SignalSurveyBlocker.NOT_CONNECTED

    state.fix == null && remoteHasOwnPosition -> SignalSurveyBlocker.NO_FIX

    state.fix == null || state.problem == SurveyProblem.NO_LOCATION ->
        when (locationStatus) {
            SurveyLocationStatus.NO_PERMISSION -> SignalSurveyBlocker.LOCATION_PERMISSION
            SurveyLocationStatus.PROVIDER_OFF -> SignalSurveyBlocker.LOCATION_OFF
            SurveyLocationStatus.READY -> SignalSurveyBlocker.NO_FIX.takeIf { state.fix == null }
        }

    else -> null
}

/**
 * A session on custom LoRa settings has no preset, and the map would rate its squares against LongFast's SNR floor. The
 * floor depends only on the spreading factor, so it gets a preset with the same one, or none outside SF7–12.
 */
internal fun presetWithSpreadingFactor(spreadingFactor: Int): String? =
    ChannelOption.entries.firstOrNull { it.spreadingFactor == spreadingFactor }?.modemPreset?.name

private fun MapSurveySample.toSignalSample() = SignalSample(
    timeMillis = timeMillis,
    latitude = latitude,
    longitude = longitude,
    accuracyM = accuracyM,
    fromNum = senderNodeId.toInt(),
    rssi = rssi,
    snr = snr,
    direct = direct,
)
