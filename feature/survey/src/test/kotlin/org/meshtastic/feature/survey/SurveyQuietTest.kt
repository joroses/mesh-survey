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

class SurveyQuietTest {
    // A and its neighbour share a quiet square; B is the next square east, C four squares on.
    private val a = SurveyCell(66_107, 48_695)
    private val besideA = SurveyCell(66_106, 48_695)
    private val b = SurveyCell(66_108, 48_695)
    private val c = SurveyCell(66_120, 48_695)
    private val quiet = QuietSquares()

    private fun square(cell: SurveyCell) = QuietSquare.of(cell)

    @Test
    fun `a drive counts the time between fixes in each square, not the second it crosses`() {
        (0..30).forEach { second ->
            quiet.fix(
                second * 1_000L,
                when {
                    second < 10 -> a
                    second < 20 -> besideA
                    else -> b
                },
            )
        }

        assertEquals(mapOf(square(a) to 19_000L, square(b) to 10_000L), quiet.quiet())
    }

    @Test
    fun `fixes too far apart, unusable or after a pause count nothing between them`() {
        quiet.fix(0, a)
        quiet.fix(11_000, a)
        quiet.fix(12_000, null)
        quiet.fix(13_000, a)
        quiet.fix(14_000, a)
        quiet.pause()
        quiet.fix(15_000, a)
        quiet.fix(16_000, a)

        assertEquals(mapOf(square(a) to 2_000L), quiet.quiet())
    }

    @Test
    fun `a square where anything was heard is left out, a fixless packet in the last fix's`() {
        quiet.fix(0, a)
        quiet.fix(5_000, a)
        quiet.fix(6_000, b)
        quiet.fix(9_000, b)
        quiet.fix(10_000, c)
        quiet.fix(12_000, c)
        quiet.heard(null)
        quiet.heard(a)

        assertEquals(mapOf(square(b) to 3_000L), quiet.quiet())
    }
}
