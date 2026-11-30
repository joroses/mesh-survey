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
package org.meshtastic.feature.survey.ui

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.koin.core.annotation.KoinViewModel
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.ui.viewmodel.stateInWhileSubscribed
import org.meshtastic.feature.survey.SurveyCue
import org.meshtastic.feature.survey.SurveySettings
import org.meshtastic.feature.survey.SurveySoundPlayer
import org.meshtastic.feature.survey.SurveySounds

/** The survey settings screen's ([SurveySettingsScreen]) settings, and the player for its cues' play buttons. */
@KoinViewModel
class SurveySettingsViewModel(
    private val settings: SurveySettings,
    // A switch flipped just before leaving is still saved.
    private val appScope: ApplicationCoroutineScope,
) : ViewModel() {
    val sounds: StateFlow<SurveySounds?> = settings.sounds.stateInWhileSubscribed(null)

    // Its own player, for the cues' play buttons; the recording service has another.
    private val player = SurveySoundPlayer()

    fun setSounds(sounds: SurveySounds) {
        appScope.launch { settings.setSounds(sounds) }
    }

    fun play(cue: SurveyCue) = player.play(cue)

    override fun onCleared() = player.release()
}
