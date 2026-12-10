package com.libraknows.key2notes.midi

import com.libraknows.key2notes.transcribe.NoteEvent
import java.io.ByteArrayOutputStream
import kotlin.math.roundToLong

/** A lyric line with the time (seconds in the song) it starts. */
data class LyricLine(val text: String, val startSec: Double, val newParagraph: Boolean)

/** A word with its time, ready for the .kar "Words" track. */
data class TimedWord(val text: String, val timeSec: Double)

object LyricTiming {
    /**
     * Spreads each line's words between its start and the next line's start,
     * weighted by word length. Produces .kar style text: "\" new paragraph, "/" new line,
     * a leading space between words.
     */
    fun words(lines: List<LyricLine>, songEndSec: Double): List<TimedWord> {
        val out = ArrayList<TimedWord>()
        for ((i, line) in lines.withIndex()) {
            val words = line.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            val next = if (i + 1 < lines.size) lines[i + 1].startSec else songEndSec
            val end = minOf(next, line.startSec + 8.0).coerceAtLeast(line.startSec + 0.5)
            // Don't stretch a short line across a long instrumental gap.
            val span = minOf((end - line.startSec) * 0.85, words.size * 0.7)
            val weights = words.map { it.length + 1.0 }
            val total = weights.sum()
            var acc = 0.0
            for ((k, w) in words.withIndex()) {
                val prefix = when {
                    k > 0 -> " "
                    line.newParagraph || i == 0 -> "\\"
                    else -> "/"
                }
                out.add(TimedWord(prefix + w, line.startSec + span * acc / total))
                acc += weights[k]
            }
        }
        return out
    }
}

/** Writes a karaoke MIDI (.kar): type 1, with Words, Piano, Bass and optional Drums tracks. */
object KarWriter {
    private const val PPQ = 480
    private const val BASS_SPLIT = 48 // below C3 -> bass

    fun write(
        title: String,
        backing: List<NoteEvent>,
        bpm: Double,
        downbeatSec: Double,
        choice: ArrangeChoice,
        words: List<TimedWord>,
    ): ByteArray {
        val tps = PPQ * bpm / 60.0
        fun tick(sec: Double) = (sec.coerceAtLeast(0.0) * tps).roundToLong()
        val tempoUs = (60_000_000.0 / bpm).toInt()

        val tracks = ArrayList<Track>()

        tracks.add(Track().apply {
            text(0, 0x01, "@KMIDI KARAOKE FILE")
            text(0, 0x03, title)
            meta(0, 0x51, byteArrayOf((tempoUs shr 16).toByte(), (tempoUs shr 8).toByte(), tempoUs.toByte()))
            meta(0, 0x58, byteArrayOf(4, 2, 24, 8))
        })

        tracks.add(Track().apply {
            text(0, 0x03, "Words")
            text(0, 0x01, "@LENGL")
            text(0, 0x01, "@T$title")
            for (w in words) text(tick(w.timeSec), 0x01, w.text)
        })

        fun noteTrack(name: String, channel: Int, inst: Instrument, volume: Int, velScale: Float, notes: List<NoteEvent>) {
            if (inst.program < 0 || notes.isEmpty()) return
            tracks.add(Track().apply {
                text(0, 0x03, "$name (${inst.label})")
                event(0, byteArrayOf((0xC0 or channel).toByte(), inst.program.toByte()))
                event(0, byteArrayOf((0xB0 or channel).toByte(), 7, volume.toByte()))
                for (n in notes) {
                    val on = tick(n.startSec)
                    var off = tick(n.endSec)
                    if (off <= on) off = on + 1
                    note(on, off, channel, n.pitch, (n.velocity * velScale).toInt().coerceIn(20, 127))
                }
            })
        }
        val parts = Arranger.split(backing)
        noteTrack("Bass", 1, Instruments.BASS[choice.bass], 110, 1.1f, parts.bass)
        noteTrack("Chords", 0, Instruments.CHORDS[choice.chords], 85, 0.9f, parts.chords)
        noteTrack("Lead", 2, Instruments.LEAD[choice.lead], 80, 0.9f, parts.lead)

        if (choice.drums != DrumStyle.NONE && backing.isNotEmpty()) {
            tracks.add(Track().apply {
                text(0, 0x03, "Drums (${choice.drums.label})")
                event(0, byteArrayOf(0xB9.toByte(), 7, 100))
                val step = 60.0 / bpm / 4
                val bar = step * 16
                val first = backing.minOf { it.startSec }
                val last = backing.maxOf { it.endSec }
                var barStart = downbeatSec
                while (barStart > first) barStart -= bar
                while (barStart + bar <= first) barStart += bar
                var barNo = 0
                while (barStart < last) {
                    for (i in 0 until 16) {
                        val t = barStart + i * step
                        if (t < first - 0.01 || t > last) continue
                        val on = tick(t); val off = tick(t + step * 0.9)
                        for ((pitch, vel) in DrumPatterns.hits(choice.drums, i, barNo)) note(on, off, 9, pitch, vel)
                    }
                    barStart += bar
                    barNo++
                }
            })
        }

        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray()); int32(out, 6)
        int16(out, 1); int16(out, tracks.size); int16(out, PPQ)
        for (t in tracks) {
            val body = t.build()
            out.write("MTrk".toByteArray()); int32(out, body.size); out.write(body)
        }
        return out.toByteArray()
    }

    private class Ev(val tick: Long, val order: Int, val bytes: ByteArray)

    /** Collects timed events and writes them in order with delta times. */
    private class Track {
        private val events = ArrayList<Ev>()
        private var seq = 0

        fun meta(t: Long, type: Int, data: ByteArray) {
            val b = ByteArrayOutputStream()
            b.write(0xFF); b.write(type); vlq(b, data.size.toLong()); b.write(data)
            events.add(Ev(t, seq++, b.toByteArray()))
        }

        fun text(t: Long, type: Int, s: String) = meta(t, type, s.toByteArray(Charsets.ISO_8859_1))

        fun event(t: Long, bytes: ByteArray) { events.add(Ev(t, seq++, bytes)) }

        fun note(on: Long, off: Long, ch: Int, pitch: Int, vel: Int) {
            // Offs sort before ons at the same tick.
            events.add(Ev(off, -1_000_000 + seq++, byteArrayOf((0x80 or ch).toByte(), pitch.toByte(), 64)))
            events.add(Ev(on, seq++, byteArrayOf((0x90 or ch).toByte(), pitch.toByte(), vel.coerceIn(1, 127).toByte())))
        }

        fun build(): ByteArray {
            val b = ByteArrayOutputStream()
            var last = 0L
            for (e in events.sortedWith(compareBy({ it.tick }, { it.order }))) {
                vlq(b, e.tick - last); last = e.tick; b.write(e.bytes)
            }
            vlq(b, 0); b.write(0xFF); b.write(0x2F); b.write(0)
            return b.toByteArray()
        }
    }

    private fun vlq(out: ByteArrayOutputStream, value: Long) {
        var v = value
        val bytes = ArrayList<Int>()
        bytes.add((v and 0x7F).toInt()); v = v shr 7
        while (v > 0) { bytes.add(((v and 0x7F) or 0x80).toInt()); v = v shr 7 }
        for (i in bytes.indices.reversed()) out.write(bytes[i])
    }

    private fun int32(out: ByteArrayOutputStream, v: Int) {
        out.write(v ushr 24 and 0xFF); out.write(v ushr 16 and 0xFF); out.write(v ushr 8 and 0xFF); out.write(v and 0xFF)
    }

    private fun int16(out: ByteArrayOutputStream, v: Int) { out.write(v ushr 8 and 0xFF); out.write(v and 0xFF) }
}
