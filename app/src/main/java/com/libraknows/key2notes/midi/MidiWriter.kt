package com.libraknows.key2notes.midi

import com.libraknows.key2notes.transcribe.NoteEvent
import java.io.ByteArrayOutputStream
import kotlin.math.roundToLong

/** Writes a Standard MIDI File (type 0, one piano track, 120 BPM). */
object MidiWriter {
    private const val PPQ = 480
    private const val TEMPO_US = 500_000 // 120 BPM
    private const val TICKS_PER_SEC = PPQ * 1_000_000.0 / TEMPO_US // 960

    private class Ev(val tick: Long, val isOn: Boolean, val pitch: Int, val vel: Int)

    fun write(notes: List<NoteEvent>): ByteArray {
        val events = ArrayList<Ev>(notes.size * 2)
        for (n in notes) {
            val on = (n.startSec.coerceAtLeast(0.0) * TICKS_PER_SEC).roundToLong()
            var off = (n.endSec.coerceAtLeast(0.0) * TICKS_PER_SEC).roundToLong()
            if (off <= on) off = on + 1
            events.add(Ev(on, true, n.pitch, n.velocity))
            events.add(Ev(off, false, n.pitch, 0))
        }
        // Note-offs before note-ons at the same tick so repeated notes retrigger cleanly.
        events.sortWith(compareBy<Ev>({ it.tick }, { if (it.isOn) 1 else 0 }, { it.pitch }))

        val track = ByteArrayOutputStream()
        // Track name
        val name = "Key2notes Piano".toByteArray()
        writeVlq(track, 0); track.write(byteArrayOf(0xFF.toByte(), 0x03)); writeVlq(track, name.size.toLong()); track.write(name)
        // Tempo
        writeVlq(track, 0)
        track.write(byteArrayOf(0xFF.toByte(), 0x51, 0x03,
            (TEMPO_US shr 16 and 0xFF).toByte(), (TEMPO_US shr 8 and 0xFF).toByte(), (TEMPO_US and 0xFF).toByte()))
        // Time signature 4/4
        writeVlq(track, 0); track.write(byteArrayOf(0xFF.toByte(), 0x58, 0x04, 0x04, 0x02, 0x18, 0x08))
        // Program change: Acoustic Grand Piano
        writeVlq(track, 0); track.write(byteArrayOf(0xC0.toByte(), 0x00))

        var last = 0L
        for (e in events) {
            writeVlq(track, e.tick - last)
            last = e.tick
            if (e.isOn) track.write(byteArrayOf(0x90.toByte(), e.pitch.toByte(), e.vel.toByte()))
            else track.write(byteArrayOf(0x80.toByte(), e.pitch.toByte(), 0x40))
        }
        writeVlq(track, 0); track.write(byteArrayOf(0xFF.toByte(), 0x2F, 0x00))

        val body = track.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray()); writeInt(out, 6)
        writeShort(out, 0); writeShort(out, 1); writeShort(out, PPQ)
        out.write("MTrk".toByteArray()); writeInt(out, body.size)
        out.write(body)
        return out.toByteArray()
    }

    private fun writeVlq(out: ByteArrayOutputStream, value: Long) {
        var v = value
        val bytes = ArrayList<Int>()
        bytes.add((v and 0x7F).toInt())
        v = v shr 7
        while (v > 0) {
            bytes.add(((v and 0x7F) or 0x80).toInt())
            v = v shr 7
        }
        for (i in bytes.indices.reversed()) out.write(bytes[i])
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Int) {
        out.write(v ushr 24 and 0xFF); out.write(v ushr 16 and 0xFF); out.write(v ushr 8 and 0xFF); out.write(v and 0xFF)
    }

    private fun writeShort(out: ByteArrayOutputStream, v: Int) {
        out.write(v ushr 8 and 0xFF); out.write(v and 0xFF)
    }
}
