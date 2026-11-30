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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps the app alive with location access while a survey records. MeshService is not enough: after a start at boot it
 * holds only the connectedDevice type, without location.
 *
 * The screen starts it; it starts the recorder and stops itself when the session ends, however it ends.
 */
class SurveyService : Service() {
    private val recorder: SurveyRecorder by inject()
    private val location: SurveyLocation by inject()
    private val uploader: SurveyUploader by inject()
    private val uploadRuns: SurveyUploadRuns by inject()
    private val settings: SurveySettings by inject()
    private val scope: ApplicationCoroutineScope by inject()
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("ReturnCount")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (job?.isActive == true) {
                scope.launch { recorder.stop() }
            } else {
                // A notification left behind by an earlier service: nothing is recording, so just remove it.
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (job != null) return START_NOT_STICKY
        val foregroundType =
            if (location.status() == SurveyLocationStatus.NO_PERMISSION) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
        @Suppress("TooGenericExceptionCaught") // Android 12+ throws several types when it refuses a foreground start.
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(recorder.state.value), foregroundType)
        } catch (error: Exception) {
            Logger.w { "Signal survey could not start in the foreground: ${error::class.simpleName}" }
            stopSelf()
            return START_NOT_STICKY
        }
        job = scope.launch {
            if (uploader.startSession { recorder.start(upload = it) }) {
                val whileRecording =
                    listOf(
                        launch { updateNotification() },
                        launch { uploadRuns.whileRecording() },
                        launch { alertWithoutGps() },
                        launch { playCues() },
                    )
                recorder.state.first { it.session == null }
                // Join, not just cancel: a notify() still running would bring the notification back after removal.
                whileRecording.forEach { it.cancelAndJoin() }
                scope.launch { uploader.uploadIfAutomatic() }
            }
            withContext(Dispatchers.Main) {
                ServiceCompat.stopForeground(this@SurveyService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        recorder.state
            .map { it.copy(fix = null, lastMeasurement = null) }
            .distinctUntilChanged()
            .conflate()
            .collect {
                manager.notify(NOTIFICATION_ID, notification(it))
                // Android drops an app's notification updates beyond about five a second, which can leave a stale
                // count showing; one a second is plenty, and conflate keeps the newest.
                delay(NOTIFICATION_INTERVAL)
            }
    }

    /** Shows [SurveyGpsAlert]'s "No GPS fix" while it says so, and removes it when the session ends. */
    private suspend fun alertWithoutGps() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                GPS_CHANNEL_ID,
                getString(R.string.survey_gps_alert_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val alert = SurveyGpsAlert()
        var measured: SurveyMeasurement? = null
        var fix: SurveyFix? = null
        try {
            recorder.state.collect { state ->
                val changes =
                    listOfNotNull(
                        state.lastMeasurement
                            ?.takeIf { it !== measured }
                            ?.let {
                                measured = it
                                alert.measured(it)
                            },
                        state.fix
                            ?.takeIf { it !== fix }
                            ?.let {
                                fix = it
                                alert.fixed(it)
                            },
                        state.takeIf { it.waitingForRadio }?.let { alert.paused() },
                    )
                when (changes.lastOrNull()) {
                    GpsAlertChange.SOUND ->
                        manager.notify(GPS_NOTIFICATION_ID, gpsAlert(silent = !settings.sounds.first().on))

                    GpsAlertChange.SHOW_QUIETLY -> manager.notify(GPS_NOTIFICATION_ID, gpsAlert(silent = true))

                    GpsAlertChange.REMOVE -> manager.cancel(GPS_NOTIFICATION_ID)

                    null -> Unit
                }
            }
        } finally {
            manager.cancel(GPS_NOTIFICATION_ID)
        }
    }

    /** Plays [surveyCue]'s cues while [SurveySounds.on]. */
    private suspend fun playCues(): Unit = coroutineScope {
        val sounds = settings.sounds.stateIn(this)
        val player = SurveySoundPlayer()
        var before = recorder.state.value
        try {
            recorder.state.collect { now ->
                val cue = surveyCue(before, now, sounds.value.everyPacket)
                before = now
                if (cue != null && sounds.value.on) player.play(cue)
            }
        } finally {
            player.release()
        }
    }

    private fun gpsAlert(silent: Boolean): Notification = NotificationCompat.Builder(this, GPS_CHANNEL_ID)
        .setSmallIcon(R.drawable.survey_ic_notification)
        .setContentTitle(getString(R.string.survey_gps_alert))
        .setCategory(NotificationCompat.CATEGORY_STATUS)
        .setSilent(silent)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, surveyScreenIntent(this), PendingIntent.FLAG_IMMUTABLE),
        )
        .build()

    private fun notification(state: SurveyState): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.survey_title), NotificationManager.IMPORTANCE_LOW),
        )
        val stop =
            PendingIntent.getService(
                this,
                0,
                Intent(this, SurveyService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val text =
            if (state.waitingForRadio) {
                getString(R.string.survey_waiting_for_radio)
            } else {
                // The recording card's figures, in its words.
                val news = state.newToYou
                getString(
                    R.string.survey_notification_stats,
                    news?.cells ?: 0,
                    state.relays.size,
                    news?.direct ?: 0,
                )
            }
        // What is new to the phone, and the cells the map gained once SigSleuth has said; what is not uploaded, while
        // uploads fail.
        val waiting = (state.measurementCount - state.acknowledged).coerceAtLeast(0).toInt()
        val details =
            listOfNotNull(
                state.newToYou?.takeIf { it.cells > 0 || it.relays > 0 || it.direct > 0 }?.let(::newToYouText),
                state.news?.newCells?.let { resources.getQuantityString(R.plurals.survey_cells_added, it, it) },
                resources.getQuantityString(R.plurals.survey_upload_pending, waiting, waiting).takeIf {
                    state.uploadFailing && waiting > 0
                },
            )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.survey_ic_notification)
            .setContentTitle(getString(R.string.survey_title))
            .setContentText(text)
            .apply {
                if (details.isNotEmpty()) {
                    setStyle(NotificationCompat.BigTextStyle().bigText((listOf(text) + details).joinToString("\n")))
                }
            }
            .apply {
                // The session's running time; the system keeps the clock going, so it needs no updates.
                val startedAt = state.session?.startedAt
                if (startedAt != null) setWhen(startedAt).setUsesChronometer(true) else setShowWhen(false)
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.survey_stop), stop)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, surveyScreenIntent(this), PendingIntent.FLAG_IMMUTABLE),
            )
            .build()
    }

    override fun onDestroy() {
        job?.cancel()
        // The system stopped the service while recording: end the session rather than record without a foreground.
        if (recorder.state.value.session != null) scope.launch { recorder.stop(SurveyStatus.INTERRUPTED) }
        super.onDestroy()
    }

    /** "New to you: 4 cells · 2 relays · 1 direct node". */
    private fun newToYouText(news: SurveyNews): String {
        fun part(plural: Int, count: Int) = count.takeIf { it > 0 }?.let { resources.getQuantityString(plural, it, it) }
        val parts =
            listOfNotNull(
                part(R.plurals.survey_cells, news.localNewCells),
                part(R.plurals.survey_relays, news.localNewRelays),
                part(R.plurals.survey_direct_nodes, news.localNewDirect),
            )
        if (parts.isEmpty()) return getString(R.string.survey_nothing_new)
        return getString(R.string.survey_new_to_you, parts.joinToString(" · "))
    }

    companion object {
        private const val ACTION_STOP = "org.meshtastic.feature.survey.STOP"
        private const val CHANNEL_ID = "signal_survey"
        private const val NOTIFICATION_ID = 7319
        private const val GPS_CHANNEL_ID = "signal_survey_gps"
        private const val GPS_NOTIFICATION_ID = 7320
        private val NOTIFICATION_INTERVAL = 1.seconds

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, SurveyService::class.java))
        }
    }
}
