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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SurveyCueTest {
    private val session =
        SurveySession(
            id = "s",
            startedAt = 0,
            receiverNodeId = 1,
            receiverName = "Survey",
            modemPreset = "LONG_FAST",
            spreadingFactor = 11,
            bandwidthKhz = 250f,
            frequencyMhz = 869.525f,
            appVersion = "test",
        )
    private val recording = SurveyState(session = session, newToYou = SurveyNews(cells = 0, relays = 0, direct = 0))

    private fun row(answer: Boolean = false) = SurveyMeasurement(
        sessionId = "s",
        heardAtMs = 0,
        latitude = null,
        longitude = null,
        accuracyM = null,
        fixAgeMs = null,
        senderNodeId = 7,
        recipientNodeId = 1,
        packetId = 1,
        rxSnr = -5f,
        rxRssi = -100,
        hopStart = 0,
        hopLimit = 0,
        relayByte = 7,
        snrTowards = if (answer) 4f else null,
    )

    /** [state] after one more packet, heard directly when [direct]. */
    private fun heard(state: SurveyState, direct: Boolean = false, answer: Boolean = false) = state.copy(
        measurementCount = state.measurementCount + 1,
        directCount = state.directCount + if (direct || answer) 1 else 0,
        lastMeasurement = row(answer),
    )

    private fun cue(before: SurveyState, now: SurveyState, everyPacket: Boolean = false) =
        surveyCue(before, now, everyPacket)

    @Test
    fun `an upload that adds cells to the map chimes, and one that adds none does not`() {
        val answered = recording.copy(news = SurveyNews(cells = 3, relays = 1, direct = 0, newCells = 2))
        assertEquals(SurveyCue.ADDED_TO_MAP, cue(recording, answered))
        assertNull(cue(answered, answered.copy(acknowledged = 40)))
        assertNull(cue(answered, answered.copy(news = answered.news?.copy(cells = 5))))
    }

    @Test
    fun `the map's chime wins over a packet heard at the same time`() {
        val now = heard(recording, direct = true).copy(news = SurveyNews(1, 1, 1, newCells = 1))
        assertEquals(SurveyCue.ADDED_TO_MAP, cue(recording, now, everyPacket = true))
    }

    @Test
    fun `a relay new to the phone has its own cue over the direct blip`() {
        val now = heard(recording, direct = true).copy(newToYou = SurveyNews(1, 1, 1, localNewRelays = 1))
        assertEquals(SurveyCue.NEW_RELAY, cue(recording, now))
    }

    @Test
    fun `a ping sounds once, on its first answer`() {
        val sent = recording.copy(ping = SurveyPing(id = 5, sentAtMs = 0))
        val first = sent.copy(ping = sent.ping?.copy(answers = mapOf(7L to PingAnswer(7, -5f, -100, 4f))))
        assertEquals(SurveyCue.PING_ANSWER, cue(sent, first))
        // The answer's row is saved after, and counts as direct.
        val saved = heard(first, answer = true)
        assertNull(cue(first, saved, everyPacket = true))
        val second =
            saved.copy(ping = saved.ping?.copy(answers = saved.ping.answers + (8L to PingAnswer(8, -9f, -110, 1f))))
        assertNull(cue(saved, second))
        assertNull(cue(second, heard(second, answer = true), everyPacket = true))
        // The next ping's first answer sounds again.
        val next = second.copy(ping = SurveyPing(id = 6, sentAtMs = 40_000, answers = first.ping!!.answers))
        assertEquals(SurveyCue.PING_ANSWER, cue(second, next))
    }

    @Test
    fun `direct packets blip, others only with every packet on`() {
        assertEquals(SurveyCue.DIRECT, cue(recording, heard(recording, direct = true)))
        assertNull(cue(recording, heard(recording)))
        assertEquals(SurveyCue.PACKET, cue(recording, heard(recording), everyPacket = true))
    }

    @Test
    fun `nothing sounds outside a session, at its start, or while the radio is away`() {
        val idle = SurveyState()
        assertNull(cue(idle, heard(recording, direct = true)))
        assertNull(cue(heard(recording), idle))
        val away = heard(recording, direct = true).copy(waitingForRadio = true)
        assertNull(cue(recording, away, everyPacket = true))
        val other = heard(recording, direct = true).copy(session = session.copy(id = "t"))
        assertNull(cue(recording, other))
    }

    @Test
    fun `every cue's sound starts and ends quietly, within full scale`() {
        for (cue in SurveyCue.entries) {
            val samples = synthesize(cue)
            assertEquals(0, samples.first().toInt(), "$cue starts on a click")
            assertEquals(0, samples.last().toInt(), "$cue ends on a click")
            assertTrue(samples.any { it > Short.MAX_VALUE / 8 }, "$cue is too quiet")
        }
    }
}
