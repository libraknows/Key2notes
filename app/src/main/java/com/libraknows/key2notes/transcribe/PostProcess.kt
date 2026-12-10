package com.libraknows.key2notes.transcribe

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/** User-facing settings. sensitivity: 0 = only sure notes, 1 = catch everything. */
data class TranscribeSettings(
    val sensitivity: Float = 0.5f,
    val quantize: Boolean = true,
)

/** Result after cleanup: notes plus the tempo the MIDI should be written in. */
class CleanResult(val notes: List<NoteEvent>, val bpm: Double)

object PostProcess {

    /** Minimum average activation a note needs, from sensitivity. */
    fun minAmplitude(s: Float) = 0.35f - 0.25f * s

    fun clean(input: List<NoteEvent>, settings: TranscribeSettings, filterWeak: Boolean = true): CleanResult {
        var notes = if (filterWeak) input.filter { it.amplitude >= minAmplitude(settings.sensitivity) } else input
        notes = removeHarmonicGhosts(notes)
        if (notes.isEmpty()) return CleanResult(notes, 120.0)
        notes = fixSamePitchOverlaps(notes)
        if (!settings.quantize || notes.size < 4) return CleanResult(notes, 120.0)
        val bpm = estimateTempo(notes)
        return CleanResult(quantize(notes, bpm), bpm)
    }

    /**
     * Drops quieter notes sitting an octave / octave+fifth / two octaves above a louder note
     * that starts at the same moment — the usual "extra notes" from piano overtones.
     */
    private fun removeHarmonicGhosts(notes: List<NoteEvent>): List<NoteEvent> {
        val intervals = intArrayOf(12, 19, 24, 28)
        return notes.filter { n ->
            notes.none { m ->
                m !== n && (n.pitch - m.pitch) in intervals &&
                    abs(n.startSec - m.startSec) < 0.06 &&
                    n.amplitude < 0.75f * m.amplitude &&
                    n.endSec <= m.endSec + 0.1
            }
        }
    }

    /** Same pitch overlapping or nearly touching: merge tiny gaps, cut real overlaps. */
    private fun fixSamePitchOverlaps(notes: List<NoteEvent>): List<NoteEvent> {
        val out = ArrayList<NoteEvent>()
        for ((_, group) in notes.groupBy { it.pitch }) {
            val sorted = group.sortedBy { it.startSec }
            var cur = sorted[0]
            for (i in 1 until sorted.size) {
                val nx = sorted[i]
                cur = when {
                    nx.startSec - cur.endSec < 0.03 && nx.startSec - cur.startSec < 0.08 ->
                        cur.copy(endSec = max(cur.endSec, nx.endSec), amplitude = max(cur.amplitude, nx.amplitude))
                    nx.startSec < cur.endSec -> { out.add(cur.copy(endSec = nx.startSec)); nx }
                    else -> { out.add(cur); nx }
                }
            }
            out.add(cur)
        }
        return out.sortedWith(compareBy({ it.startSec }, { it.pitch }))
    }

    /** Finds the beat grid (BPM + phase) that best fits the note starts. */
    fun estimateTempo(notes: List<NoteEvent>): Double {
        // Merge chord tones into single onsets.
        val onsets = ArrayList<Double>()
        for (n in notes.sortedBy { it.startSec }) {
            if (onsets.isEmpty() || n.startSec - onsets.last() > 0.05) onsets.add(n.startSec)
        }
        if (onsets.size < 4) return 120.0

        var best = 120.0
        var bestScore = Double.NEGATIVE_INFINITY
        var bpm = 60.0
        while (bpm <= 180.0) {
            val beat = 60.0 / bpm
            val grid = beat / 2 // eighth notes
            val sigma = grid * 0.12
            // Score = how close onsets sit to the eighth-note grid, best phase.
            var bestPhase = Double.NEGATIVE_INFINITY
            for (p in 0 until 12) {
                val phase = grid * p / 12
                var s = 0.0
                for (t in onsets) {
                    val x = (t - phase) / grid
                    val d = (x - Math.round(x)) * grid
                    s += exp(-(d * d) / (2 * sigma * sigma))
                }
                if (s > bestPhase) bestPhase = s
            }
            // Mild preference for common tempos, avoids half/double-time picks.
            val prior = exp(-Math.pow(Math.log(bpm / 100.0) / 0.5, 2.0) / 2)
            val score = bestPhase / onsets.size * (0.85 + 0.15 * prior)
            if (score > bestScore) { bestScore = score; best = bpm }
            bpm += 0.5
        }
        return best
    }

    private class GridFit(val step: Double, val phase: Double, val rot: Int, val snapped: List<NoteEvent>)

    /** Finds the 16th-note grid phase and where the downbeat (beat 1) falls. */
    private fun fitGrid(notes: List<NoteEvent>, bpm: Double): GridFit {
        val step = 60.0 / bpm / 4
        var bestPhase = 0.0
        var bestErr = Double.MAX_VALUE
        for (p in 0 until 16) {
            val phase = step * p / 16
            var err = 0.0
            for (n in notes) {
                val x = (n.startSec - phase) / step
                err += abs(x - Math.round(x))
            }
            if (err < bestErr) { bestErr = err; bestPhase = phase }
        }
        // Times measured from the grid (grid lines at multiples of step).
        fun snap(t: Double) = Math.round((t - bestPhase) / step) * step
        val snapped = notes.map { n ->
            val s = snap(n.startSec)
            var e = snap(n.endSec)
            if (e < s + step) e = s + step
            n.copy(startSec = s, endSec = e)
        }
        // Try every 16th offset in a 4/4 bar; pick the one putting long/chordal notes on strong beats.
        val beatWeight = DoubleArray(16) { i ->
            when {
                i == 0 -> 3.0
                i == 8 -> 2.0
                i % 4 == 0 -> 1.5
                i % 2 == 0 -> 0.5
                else -> 0.0
            }
        }
        var bestRot = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (r in 0 until 16) {
            var sc = 0.0
            for (n in snapped) {
                val u = Math.round(n.startSec / step).toInt() + r
                val w = ((n.endSec - n.startSec) / step).coerceAtMost(8.0)
                sc += beatWeight[((u % 16) + 16) % 16] * w
            }
            if (sc > bestScore + 1e-9) { bestScore = sc; bestRot = r }
        }
        return GridFit(step, bestPhase, bestRot, snapped)
    }

    /** Real time (seconds, in the original audio) of the first downbeat at or after 0. */
    fun downbeatTime(notes: List<NoteEvent>, bpm: Double): Double {
        if (notes.isEmpty()) return 0.0
        val g = fitGrid(notes, bpm)
        val bar = g.step * 16
        val t = g.phase - g.rot * g.step
        return ((t % bar) + bar) % bar
    }

    /** Snaps starts and ends to the nearest 16th note at the given tempo, beat 1 at bar starts. */
    fun quantize(notes: List<NoteEvent>, bpm: Double): List<NoteEvent> {
        val g = fitGrid(notes, bpm)
        val step = g.step
        // Rotate, then drop leading silence in whole bars and avoid negative times.
        val bar = step * 16
        val firstStart = g.snapped.minOf { it.startSec } + g.rot * step
        val shift = g.rot * step - floor(firstStart / bar) * bar
        return g.snapped.map { it.copy(startSec = it.startSec + shift, endSec = it.endSec + shift) }
            .distinctBy { it.pitch to (it.startSec / step).roundToInt() }
            .sortedWith(compareBy({ it.startSec }, { it.pitch }))
    }
}
