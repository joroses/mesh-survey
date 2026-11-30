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

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import co.touchlab.kermit.Logger
import org.meshtastic.core.common.util.safeCatching
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * One note of a cue: a sine at [hz] with [partials] (multiple of [hz] to loudness) over it, starting [atS] into the cue
 * and dying away with time constant [decayS].
 */
private class Note(
    val hz: Double,
    val atS: Double,
    val decayS: Double,
    val gain: Double,
    val partials: List<Pair<Double, Double>> = emptyList(),
    /** How far the pitch falls over the note, as a fraction: a tap's slight drop. */
    val drop: Double = 0.0,
)

private const val SAMPLE_RATE = 44_100
private const val ATTACK_S = 0.004

// A note's pitch drop takes this many of its decay times, by when it is nearly silent.
private const val DROP_DECAYS = 3

// A bell's overtones, soft so the chime stays warm.
private val BELL = listOf(2.0 to 0.35, 3.0 to 0.12, 4.2 to 0.05)

/** The notes of each cue's sound. The ping's first answer and a direct packet share the tap. */
@Suppress("MagicNumber") // Pitches, times and loudness.
private fun notes(cue: SurveyCue): Pair<Double, List<Note>> =
    when (cue) {
        // A rising major arpeggio, G5 C6 E6, ringing on: the reward.
        SurveyCue.ADDED_TO_MAP ->
            0.9 to
                listOf(
                    Note(784.0, 0.0, 0.28, 0.26, BELL),
                    Note(1046.5, 0.08, 0.28, 0.26, BELL),
                    Note(1318.5, 0.16, 0.40, 0.30, BELL),
                )

        // Two soft rounded notes up a fifth, E5 then B5: lower and plainer than the map's chime.
        SurveyCue.NEW_RELAY ->
            0.5 to
                listOf(
                    Note(659.3, 0.0, 0.10, 0.40, listOf(2.0 to 0.1)),
                    Note(987.8, 0.11, 0.16, 0.40, listOf(2.0 to 0.1)),
                )

        // A light, quick blip.
        SurveyCue.PING_ANSWER,
        SurveyCue.DIRECT,
        -> 0.08 to listOf(Note(1760.0, 0.0, 0.018, 0.45, drop = 0.08))

        // Quieter, lower and shorter than the tap, like a wood block, so a busy mesh doesn't drown out the others.
        SurveyCue.PACKET -> 0.05 to listOf(Note(880.0, 0.0, 0.009, 0.28, listOf(2.7 to 0.3)))
    }

/** [cue]'s sound as 16-bit samples. */
internal fun synthesize(cue: SurveyCue): ShortArray {
    val (lengthS, notes) = notes(cue)
    val samples = DoubleArray((lengthS * SAMPLE_RATE).roundToInt())
    for (note in notes) {
        val start = (note.atS * SAMPLE_RATE).roundToInt()
        var phase = 0.0
        for (i in start until samples.size) {
            val t = (i - start).toDouble() / SAMPLE_RATE
            val envelope = note.gain * min(1.0, t / ATTACK_S) * exp(-t / note.decayS)
            val hz = note.hz * (1 - note.drop * min(1.0, t / (note.decayS * DROP_DECAYS)))
            phase += 2 * PI * hz / SAMPLE_RATE
            val tone = sin(phase) + note.partials.sumOf { (multiple, loudness) -> loudness * sin(phase * multiple) }
            samples[i] += envelope * tone
        }
    }
    // The last few milliseconds fade to nothing, so the cue never ends on a click.
    val fade = (ATTACK_S * SAMPLE_RATE).roundToInt()
    return ShortArray(samples.size) { i ->
        val tail = min(1.0, (samples.size - 1 - i).toDouble() / fade)
        (samples[i] * tail).coerceIn(-1.0, 1.0).times(Short.MAX_VALUE).roundToInt().toShort()
    }
}

/**
 * Plays [SurveyCue]s, made in code rather than shipped as files. Each cue's track is made on its first play and kept
 * until [release]; a cue playing again starts over. At media volume, so the cues come through a car's speakers and play
 * with the ringer silenced.
 */
class SurveySoundPlayer {
    private val tracks = mutableMapOf<SurveyCue, AudioTrack?>()
    private var loggedFailure = false

    fun play(cue: SurveyCue) {
        val track = tracks.getOrPut(cue) { safeCatching { track(synthesize(cue)) }.onFailure(::logOnce).getOrNull() }
        safeCatching {
            track?.stop()
            track?.reloadStaticData()
            track?.play()
        }
            .onFailure(::logOnce)
    }

    fun release() {
        tracks.values.forEach { it?.release() }
        tracks.clear()
    }

    private fun logOnce(error: Throwable) {
        if (loggedFailure) return
        loggedFailure = true
        Logger.w(error) { "Signal survey could not play a sound; later failures are not logged" }
    }

    private fun track(samples: ShortArray): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
        .setTransferMode(AudioTrack.MODE_STATIC)
        .build()
        .also { it.write(samples, 0, samples.size) }
}
