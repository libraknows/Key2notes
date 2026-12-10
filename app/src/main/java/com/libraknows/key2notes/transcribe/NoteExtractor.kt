package com.libraknows.key2notes.transcribe

import kotlin.math.floor
import kotlin.math.roundToInt

/** One detected note. Times are in seconds, pitch is a MIDI note number (21 = A0 ... 108 = C8). */
data class NoteEvent(
    val startSec: Double,
    val endSec: Double,
    val pitch: Int,
    val amplitude: Float,
) {
    val velocity: Int get() = (127f * amplitude).roundToInt().coerceIn(1, 127)
}

/**
 * Kotlin port of Basic Pitch's `output_to_notes_polyphonic` (spotify/basic-pitch, Apache 2.0),
 * using the library's default settings.
 */
object NoteExtractor {
    const val SAMPLE_RATE = 22050
    const val FFT_HOP = 256
    const val ANNOTATIONS_FPS = SAMPLE_RATE / FFT_HOP // 86
    const val AUDIO_N_SAMPLES = SAMPLE_RATE * 2 - FFT_HOP // 43844
    const val ANNOT_N_FRAMES = ANNOTATIONS_FPS * 2 // 172
    const val MIDI_OFFSET = 21
    const val N_PITCHES = 88
    private const val MAX_FREQ_IDX = 87

    /**
     * @param frames  [nFrames][88] note activation
     * @param onsets  [nFrames][88] onset activation
     */
    fun extract(
        frames: Array<FloatArray>,
        onsets: Array<FloatArray>,
        onsetThresh: Float = 0.5f,
        frameThresh: Float = 0.3f,
        minNoteLen: Int = 11,
        energyTol: Int = 11,
        inferOnsets: Boolean = true,
        melodiaTrick: Boolean = true,
    ): List<NoteEvent> {
        val nFrames = frames.size
        if (nFrames < 3) return emptyList()

        val on = if (inferOnsets) inferredOnsets(onsets, frames) else onsets

        // Peak picking along time (scipy.signal.argrelmax, axis 0), keep peaks >= onsetThresh.
        // np.where order reversed => time descending, then pitch descending.
        val onsetTimes = ArrayList<Int>()
        val onsetFreqs = ArrayList<Int>()
        for (t in nFrames - 2 downTo 1) {
            val prev = on[t - 1]; val cur = on[t]; val next = on[t + 1]
            for (f in N_PITCHES - 1 downTo 0) {
                val v = cur[f]
                if (v > prev[f] && v > next[f] && v >= onsetThresh) {
                    onsetTimes.add(t); onsetFreqs.add(f)
                }
            }
        }

        val remaining = Array(nFrames) { frames[it].copyOf() }
        val notes = ArrayList<IntNote>()

        for (n in onsetTimes.indices) {
            val start = onsetTimes[n]
            val f = onsetFreqs[n]
            if (start >= nFrames - 1) continue
            var i = start + 1
            var k = 0
            while (i < nFrames - 1 && k < energyTol) {
                if (remaining[i][f] < frameThresh) k++ else k = 0
                i++
            }
            i -= k
            if (i - start <= minNoteLen) continue
            for (t in start until i) {
                remaining[t][f] = 0f
                if (f < MAX_FREQ_IDX) remaining[t][f + 1] = 0f
                if (f > 0) remaining[t][f - 1] = 0f
            }
            notes.add(IntNote(start, i, f + MIDI_OFFSET, mean(frames, start, i, f)))
        }

        if (melodiaTrick) {
            // Repeated argmax over values that only ever get zeroed == walking cells in
            // descending order of their original value, skipping ones already zeroed.
            val cells = ArrayList<Long>()
            for (t in 0 until nFrames) for (f in 0 until N_PITCHES) {
                if (remaining[t][f] > frameThresh) cells.add(t.toLong() * N_PITCHES + f)
            }
            val sorted = cells.sortedWith(compareByDescending<Long> {
                remaining[(it / N_PITCHES).toInt()][(it % N_PITCHES).toInt()]
            }.thenBy { it })

            for (cell in sorted) {
                val mid = (cell / N_PITCHES).toInt()
                val f = (cell % N_PITCHES).toInt()
                if (remaining[mid][f] <= frameThresh) continue
                remaining[mid][f] = 0f

                var i = mid + 1
                var k = 0
                while (i < nFrames - 1 && k < energyTol) {
                    if (remaining[i][f] < frameThresh) k++ else k = 0
                    zeroAround(remaining, i, f)
                    i++
                }
                val end = i - 1 - k

                i = mid - 1
                k = 0
                while (i > 0 && k < energyTol) {
                    if (remaining[i][f] < frameThresh) k++ else k = 0
                    zeroAround(remaining, i, f)
                    i--
                }
                val start = i + 1 + k

                if (end - start <= minNoteLen) continue
                notes.add(IntNote(start, end, f + MIDI_OFFSET, mean(frames, start, end, f)))
            }
        }

        val times = frameTimes(nFrames)
        return notes.map {
            NoteEvent(times[it.start], times[it.end.coerceAtMost(nFrames - 1)], it.pitch, it.amp)
        }.sortedWith(compareBy({ it.startSec }, { it.pitch }))
    }

    private class IntNote(val start: Int, val end: Int, val pitch: Int, val amp: Float)

    private fun zeroAround(m: Array<FloatArray>, t: Int, f: Int) {
        m[t][f] = 0f
        if (f < MAX_FREQ_IDX) m[t][f + 1] = 0f
        if (f > 0) m[t][f - 1] = 0f
    }

    private fun mean(m: Array<FloatArray>, start: Int, end: Int, f: Int): Float {
        var s = 0.0
        for (t in start until end) s += m[t][f]
        return (s / (end - start)).toFloat()
    }

    private fun inferredOnsets(onsets: Array<FloatArray>, frames: Array<FloatArray>, nDiff: Int = 2): Array<FloatArray> {
        val n = frames.size
        val diff = Array(n) { FloatArray(N_PITCHES) }
        var maxDiff = 0f
        var maxOnset = 0f
        for (t in 0 until n) for (f in 0 until N_PITCHES) {
            var d = Float.MAX_VALUE
            for (lag in 1..nDiff) {
                val prev = if (t - lag >= 0) frames[t - lag][f] else 0f
                d = minOf(d, frames[t][f] - prev)
            }
            if (d < 0f || t < nDiff) d = 0f
            diff[t][f] = d
            if (d > maxDiff) maxDiff = d
            if (onsets[t][f] > maxOnset) maxOnset = onsets[t][f]
        }
        val scale = if (maxDiff > 0f) maxOnset / maxDiff else 0f
        return Array(n) { t ->
            FloatArray(N_PITCHES) { f -> maxOf(onsets[t][f], diff[t][f] * scale) }
        }
    }

    /** Port of `model_frames_to_time`. */
    fun frameTimes(nFrames: Int): DoubleArray {
        val windowOffset = (FFT_HOP.toDouble() / SAMPLE_RATE) *
            (ANNOT_N_FRAMES - AUDIO_N_SAMPLES.toDouble() / FFT_HOP) + 0.0018
        return DoubleArray(nFrames) { i ->
            val original = i * FFT_HOP.toDouble() / SAMPLE_RATE
            original - windowOffset * floor(i.toDouble() / ANNOT_N_FRAMES)
        }
    }
}
