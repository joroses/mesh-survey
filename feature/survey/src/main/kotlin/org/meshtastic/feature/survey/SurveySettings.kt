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
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.koin.core.annotation.Single
import org.meshtastic.core.common.util.safeCatching
import java.net.URI

/** Where to upload. A blank [url] means uploads are off. The password goes in a Basic header, never in the URL. */
data class SurveyUploadSettings(
    val url: String = "",
    val user: String = "",
    val password: String = "",
    val automatic: Boolean = true,
) {
    override fun toString(): String = "SurveyUploadSettings(url=$url, automatic=$automatic)"
}

/**
 * Whether [url] is an absolute https URL with a host, or an http one to this device. The shared HttpClient resolves
 * anything else against its default base URL, api.meshtastic.org, so "sigsleuth.example.org" would post the survey and
 * its password there. The app's network security config blocks cleartext except to localhost and 127.0.0.1, so any
 * other http URL would save but never upload.
 */
fun isUploadUrl(url: String): Boolean {
    val uri = safeCatching { URI(url.trim()) }.getOrNull()
    return when (uri?.scheme?.lowercase()) {
        "https" -> !uri.host.isNullOrBlank()
        "http" -> isLocalUrl(url)
        else -> false
    }
}

/** Whether [url] names this phone itself, which needs no internet: a server reached through `adb reverse`. */
fun isLocalUrl(url: String): Boolean {
    val host = safeCatching { URI(url.trim()).host }.getOrNull()?.lowercase() ?: return false
    return host == "localhost" || host.endsWith(".localhost") || host == "127.0.0.1"
}

private const val HTTPS = "https://"

/**
 * The URL to save for what was typed in the server field: a host alone gets https://, so nobody types it. A typed
 * scheme stays, for [isUploadUrl] to judge.
 */
fun uploadUrlFrom(typed: String): String {
    val url = typed.trim()
    return if (url.isEmpty() || "://" in url) url else HTTPS + url
}

/** [url] as the server field and the upload card show it: without https://, which [uploadUrlFrom] adds back. */
fun uploadUrlTyped(url: String): String = if (url.startsWith(HTTPS, ignoreCase = true)) url.drop(HTTPS.length) else url

interface SurveySettings {
    val settings: Flow<SurveyUploadSettings>

    suspend fun current(): SurveyUploadSettings = settings.first()

    /**
     * Saves where to upload; leaves [SurveyUploadSettings.automatic] alone. Returns whether the URL changed. Call
     * [SurveyUploader.saveServer] instead, which also starts the uploads over for a new URL.
     */
    suspend fun saveServer(url: String, user: String, password: String): Boolean

    /**
     * Saves only the switch, so a tap right after Save, before the screen has the saved values, cannot write the old
     * URL or password back.
     */
    suspend fun setAutomatic(automatic: Boolean)

    /**
     * Car mode: while recording, the survey screen keeps the display on and shows its figures in big type, to read at a
     * glance. Off unless the user turns it on.
     */
    val carMode: Flow<Boolean>

    suspend fun setCarMode(carMode: Boolean)

    /** The survey's sound cues ([surveyCue]); the survey settings screen sets them. */
    val sounds: Flow<SurveySounds>

    suspend fun setSounds(sounds: SurveySounds)
}

/**
 * Whether the survey plays its cues at all ([on]; off also silences the "No GPS fix" alert), and whether every packet
 * gets a soft blip of its own ([everyPacket]).
 */
data class SurveySounds(val on: Boolean = true, val everyPacket: Boolean = false)

@Single
class DataStoreSurveySettings(context: Application) : SurveySettings {
    // A corrupt file would otherwise throw out of every read, including the service's automatic upload.
    private val store: DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler(produceNewData = { emptyPreferences() }),
        ) {
            context.preferencesDataStoreFile("signal_survey_ds")
        }

    override val settings: Flow<SurveyUploadSettings> =
        store.data.map {
            SurveyUploadSettings(
                url = it[URL].orEmpty(),
                user = it[USER].orEmpty(),
                password = it[PASSWORD].orEmpty(),
                automatic = it[AUTOMATIC] ?: true,
            )
        }

    override suspend fun saveServer(url: String, user: String, password: String): Boolean {
        var changed = false
        store.edit {
            changed = it[URL].orEmpty() != url.trim()
            it[URL] = url.trim()
            it[USER] = user.trim()
            it[PASSWORD] = password
        }
        return changed
    }

    override suspend fun setAutomatic(automatic: Boolean) {
        store.edit { it[AUTOMATIC] = automatic }
    }

    override val carMode: Flow<Boolean> = store.data.map { it[CAR_MODE] ?: false }

    override suspend fun setCarMode(carMode: Boolean) {
        store.edit { it[CAR_MODE] = carMode }
    }

    override val sounds: Flow<SurveySounds> =
        store.data.map { SurveySounds(on = it[SOUNDS] ?: true, everyPacket = it[PACKET_BLIPS] ?: false) }

    override suspend fun setSounds(sounds: SurveySounds) {
        store.edit {
            it[SOUNDS] = sounds.on
            it[PACKET_BLIPS] = sounds.everyPacket
        }
    }

    private companion object {
        val URL = stringPreferencesKey("url")
        val USER = stringPreferencesKey("user")
        val PASSWORD = stringPreferencesKey("password")
        val AUTOMATIC = booleanPreferencesKey("automatic")

        // Named when it only kept the screen on; car mode took the setting over with its choice.
        val CAR_MODE = booleanPreferencesKey("keep_screen_on")
        val SOUNDS = booleanPreferencesKey("sounds")
        val PACKET_BLIPS = booleanPreferencesKey("packet_blips")
    }
}
