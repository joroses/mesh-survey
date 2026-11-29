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

import androidx.room3.ColumnInfo
import androidx.room3.Entity

/** SigSleuth's quiet squares are Web Mercator tiles at zoom 15 (its QUIET_LEVEL): 4 by 4 of its cells. */
private const val QUIET_SHIFT = 2

/** A square where SigSleuth may show that surveys heard nothing. */
data class QuietSquare(val x: Int, val y: Int) {
    companion object {
        fun of(cell: SurveyCell) = QuietSquare(cell.x shr QUIET_SHIFT, cell.y shr QUIET_SHIFT)
    }
}

/**
 * One square where a session heard nothing, and how long it spent there ([QuietSquares]); written when the session
 * ends.
 */
@Entity(tableName = "survey_quiet", primaryKeys = ["session_id", "x", "y"])
data class SurveyQuiet(
    @ColumnInfo(name = "session_id") val sessionId: String,
    val x: Int,
    val y: Int,
    @ColumnInfo(name = "dwell_ms") val dwellMs: Long,
)

/**
 * Where a recording session heard nothing, which only the phone can tell: SigSleuth drops some packets and never learns
 * when the radio was away. Fixes arrive on the main thread and packets on the radio thread, so every call is
 * synchronized.
 */
class QuietSquares {
    private val dwellMs = HashMap<QuietSquare, Long>()
    private val heardIn = HashSet<QuietSquare>()
    private var last: QuietSquare? = null
    private var lastAtMs = 0L

    /** A GPS fix at [elapsedMs]; [cell] is its SigSleuth cell, null when SigSleuth would not use the fix. */
    @Synchronized
    fun fix(elapsedMs: Long, cell: SurveyCell?) {
        val square = cell?.let(QuietSquare::of)
        val gapMs = elapsedMs - lastAtMs
        if (square != null && square == last && gapMs in 1..MAX_GAP_MS) {
            dwellMs[square] = (dwellMs[square] ?: 0) + gapMs
        }
        last = square
        lastAtMs = elapsedMs
    }

    /** A packet the survey node heard; [cell] is its measurement's, else it was heard in the last fix's square. */
    @Synchronized
    fun heard(cell: SurveyCell?) {
        (cell?.let(QuietSquare::of) ?: last)?.let(heardIn::add)
        last = null
    }

    /** The radio is away or not checked yet: the time until the next fix counts for nothing. */
    @Synchronized
    fun pause() {
        last = null
    }

    @Synchronized fun quiet(): Map<QuietSquare, Long> = dwellMs.filterKeys { it !in heardIn }

    companion object {
        /** Fixes further apart than SigSleuth's limit on a fix's age leave the time between them out. */
        const val MAX_GAP_MS = SIGSLEUTH_MAX_FIX_AGE_S * 1_000L
    }
}
