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

/** What a sound cue tells a surveyor who isn't looking, most worth hearing first. */
enum class SurveyCue {
    /** SigSleuth's reply to an upload added cells to its map: at most once an upload. */
    ADDED_TO_MAP,

    /** A relay byte no earlier session on this network heard. */
    NEW_RELAY,

    /** The first answer to a ping; later answers to it stay quiet. */
    PING_ANSWER,

    /** A packet heard straight from its sender. */
    DIRECT,

    /** Any other packet, when [SurveySounds.everyPacket] is on. A ping's answers are never one. */
    PACKET,
}

/**
 * The cue for what changed from [before] to [now] in one recording session, or null. Only the most worth hearing plays
 * when several come at once. The recorder's state flow skips states when packets come quickly, so it compares counts,
 * never single packets: a burst sounds once.
 */
fun surveyCue(before: SurveyState, now: SurveyState, everyPacket: Boolean): SurveyCue? {
    if (now.session == null || before.session?.id != now.session.id || now.waitingForRadio) return null
    val ping = now.ping
    val firstAnswer =
        ping != null && ping.answers.isNotEmpty() && (before.ping?.id != ping.id || before.ping.answers.isEmpty())
    // A ping's answers come straight back, so they are direct too; the first one has its own cue and the rest none.
    val answer = now.lastMeasurement?.snrTowards != null
    return when {
        (now.news?.newCells ?: 0) > (before.news?.newCells ?: 0) -> SurveyCue.ADDED_TO_MAP
        (now.newToYou?.localNewRelays ?: 0) > (before.newToYou?.localNewRelays ?: 0) -> SurveyCue.NEW_RELAY
        firstAnswer -> SurveyCue.PING_ANSWER
        answer -> null
        now.directCount > before.directCount -> SurveyCue.DIRECT
        everyPacket && now.measurementCount > before.measurementCount -> SurveyCue.PACKET
        else -> null
    }
}
