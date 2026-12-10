package com.libraknows.key2notes.transcribe

import kotlin.math.roundToInt

/**
 * Turns Onsets and Frames outputs into notes (same idea as Magenta's
 * pianoroll_to_note_sequence with onset predictions): a note may only start on a
 * predicted onset, and lasts while its frame stays active.
 */
object OnsetsFramesDecoder {
    const val FRAME_SEC = 512.0 / 16000.0 // 32 ms

    /** sensitivity 0..1 -> logit threshold (0.5 -> 0.0, i.e. probability 0.5). */
    fun threshold(sensitivity: Float) = (0.5f - sensitivity) * 2.8f

    fun decode(
        frameLogits: Array<FloatArray>,
        onsetLogits: Array<FloatArray>,
        offsetLogits: Array<FloatArray>,
        velocities: Array<FloatArray>,
        sensitivity: Float,
    ): List<NoteEvent> {
        val n = frameLogits.size
        val th = threshold(sensitivity)
        val notes = ArrayList<NoteEvent>()
        val startFrame = IntArray(88) { -1 }
        val startVel = FloatArray(88)

        fun time(frame: Int) = (frame + 0.5) * FRAME_SEC
        fun end(p: Int, frame: Int) {
            val s = startFrame[p]
            if (s >= 0) {
                val vel = (startVel[p] * 80f + 10f).roundToInt().coerceIn(1, 127)
                notes.add(NoteEvent(time(s), time(frame), p + NoteExtractor.MIDI_OFFSET, vel / 127f))
            }
            startFrame[p] = -1
        }

        for (t in 0 until n) {
            for (p in 0 until 88) {
                val onset = onsetLogits[t][p] > th
                val prevOnset = t > 0 && onsetLogits[t - 1][p] > th
                val offset = offsetLogits[t][p] > th + 1.5f // offsets are noisy; be strict
                val active = (frameLogits[t][p] > th || onset) && !(offset && !onset)
                if (active) {
                    if (startFrame[p] < 0) {
                        if (!onset) continue // no onset, no new note
                        startFrame[p] = t; startVel[p] = velocities[t][p]
                    } else if (onset && !prevOnset) {
                        end(p, t) // re-struck key
                        startFrame[p] = t; startVel[p] = velocities[t][p]
                    }
                } else if (startFrame[p] >= 0) {
                    end(p, t)
                }
            }
        }
        for (p in 0 until 88) end(p, n)
        // Drop blips shorter than ~2 frames.
        return notes.filter { it.endSec - it.startSec >= FRAME_SEC * 1.5 }
            .sortedWith(compareBy({ it.startSec }, { it.pitch }))
    }
}
