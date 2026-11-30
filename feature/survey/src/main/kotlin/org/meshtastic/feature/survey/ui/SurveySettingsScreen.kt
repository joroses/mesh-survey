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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.compose.viewmodel.koinViewModel
import org.meshtastic.core.ui.component.SwitchPreference
import org.meshtastic.core.ui.icon.ArrowBack
import org.meshtastic.core.ui.icon.MeshtasticIcons
import org.meshtastic.core.ui.icon.PlayArrow
import org.meshtastic.feature.survey.R
import org.meshtastic.feature.survey.SurveyCue
import org.meshtastic.feature.survey.SurveySounds

/** The survey's settings, opened from the survey screen's gear. */
@Composable
fun SurveySettingsScreen(onNavigateUp: () -> Unit, viewModel: SurveySettingsViewModel = koinViewModel()) {
    val sounds by viewModel.sounds.collectAsStateWithLifecycle()
    SurveySettingsContent(sounds, onNavigateUp, viewModel::setSounds, viewModel::play)
}

/**
 * Each cue's sound as the settings screen lists it to try, with the survey screen's mark for what it tells, if any. The
 * ping's first answer shares the direct packet's sound.
 */
private val CUES: List<Triple<SurveyCue, Int, (@Composable () -> Unit)?>> =
    listOf(
        Triple(SurveyCue.ADDED_TO_MAP, R.string.survey_cue_added_to_map) { AddedMark() },
        Triple(SurveyCue.NEW_RELAY, R.string.survey_cue_new_relay) { NewMark() },
        Triple(SurveyCue.DIRECT, R.string.survey_cue_direct, null),
        Triple(SurveyCue.PACKET, R.string.survey_cue_packet, null),
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SurveySettingsContent(
    sounds: SurveySounds?,
    onNavigateUp: () -> Unit,
    onSounds: (SurveySounds) -> Unit,
    onPlay: (SurveyCue) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.survey_settings)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateUp) {
                        Icon(MeshtasticIcons.ArrowBack, contentDescription = stringResource(R.string.survey_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            Text(
                stringResource(R.string.survey_sounds_heading),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp),
            )
            // Until the saved settings are read, the switches show their defaults, not to be flipped.
            val current = sounds ?: SurveySounds()
            SwitchPreference(
                title = stringResource(R.string.survey_sounds),
                checked = current.on,
                enabled = sounds != null,
                onCheckedChange = { onSounds(current.copy(on = it)) },
            )
            SwitchPreference(
                title = stringResource(R.string.survey_packet_blips),
                checked = current.everyPacket,
                enabled = sounds != null && current.on,
                onCheckedChange = { onSounds(current.copy(everyPacket = it)) },
            )
            Text(
                stringResource(R.string.survey_cues_heading),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp),
            )
            CUES.forEach { (cue, label, mark) ->
                ListItem(
                    headlineContent = { Text(stringResource(label)) },
                    overlineContent = mark,
                    trailingContent = {
                        IconButton(onClick = { onPlay(cue) }) {
                            Icon(
                                MeshtasticIcons.PlayArrow,
                                contentDescription = stringResource(R.string.survey_cue_play),
                            )
                        }
                    },
                )
            }
        }
    }
}
