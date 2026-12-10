package com.libraknows.key2notes.midi

import com.libraknows.key2notes.transcribe.NoteEvent

/** A General MIDI instrument choice. program = -1 means "off". */
data class Instrument(val label: String, val program: Int)

enum class DrumStyle(val label: String) { POP("Pop"), BALLAD("Ballad"), ROCK("Rock"), NONE("Walang drums") }

object Instruments {
    val OFF = Instrument("Wala", -1)

    val BASS = listOf(
        Instrument("Electric Bass", 33), Instrument("Picked Bass", 34), Instrument("Fretless Bass", 35),
        Instrument("Acoustic Bass", 32), Instrument("Synth Bass", 38), Instrument("Piano", 0), OFF,
    )
    val CHORDS = listOf(
        Instrument("Electric Guitar", 27), Instrument("Acoustic Guitar", 25), Instrument("Nylon Guitar", 24),
        Instrument("Piano", 0), Instrument("Electric Piano", 4), Instrument("Strings", 48),
        Instrument("Organ", 16), Instrument("Synth Pad", 89), OFF,
    )
    val LEAD = listOf(
        Instrument("Flute", 73), Instrument("Alto Sax", 65), Instrument("Violin", 40), Instrument("Synth Lead", 80),
        Instrument("Trumpet", 56), Instrument("Piano", 0), Instrument("Electric Guitar", 27), OFF,
    )
}

/** Which instrument plays each part. Values are indexes into [Instruments] lists. */
data class ArrangeChoice(val bass: Int, val chords: Int, val lead: Int, val drums: DrumStyle)

data class Preset(val label: String, val choice: ArrangeChoice)

object Presets {
    private fun idx(list: List<Instrument>, label: String) = list.indexOfFirst { it.label == label }

    val ALL = listOf(
        Preset("Banda", ArrangeChoice(idx(Instruments.BASS, "Electric Bass"), idx(Instruments.CHORDS, "Electric Guitar"),
            idx(Instruments.LEAD, "Synth Lead"), DrumStyle.ROCK)),
        Preset("Pop", ArrangeChoice(idx(Instruments.BASS, "Synth Bass"), idx(Instruments.CHORDS, "Electric Piano"),
            idx(Instruments.LEAD, "Alto Sax"), DrumStyle.POP)),
        Preset("Acoustic", ArrangeChoice(idx(Instruments.BASS, "Acoustic Bass"), idx(Instruments.CHORDS, "Acoustic Guitar"),
            idx(Instruments.LEAD, "Flute"), DrumStyle.BALLAD)),
        Preset("Ballad", ArrangeChoice(idx(Instruments.BASS, "Fretless Bass"), idx(Instruments.CHORDS, "Strings"),
            idx(Instruments.LEAD, "Violin"), DrumStyle.BALLAD)),
        Preset("Piano lang", ArrangeChoice(idx(Instruments.BASS, "Piano"), idx(Instruments.CHORDS, "Piano"),
            idx(Instruments.LEAD, "Piano"), DrumStyle.NONE)),
    )
}

/** Notes split by their role in the song. */
class Parts(val bass: List<NoteEvent>, val chords: List<NoteEvent>, val lead: List<NoteEvent>)

object Arranger {
    private const val BASS_MAX = 47   // B2 and below -> bass
    private const val LEAD_MIN = 60   // melody lives from middle C up
    private const val CLUSTER = 0.06  // notes starting within 60 ms play "together"

    /**
     * Bass = low notes. Lead = the top note of each onset cluster (the "skyline") when it's
     * high enough and stands alone above the rest. Everything else = chords.
     */
    fun split(notes: List<NoteEvent>): Parts {
        val bass = ArrayList<NoteEvent>()
        val upper = ArrayList<NoteEvent>()
        for (n in notes) if (n.pitch <= BASS_MAX) bass.add(n) else upper.add(n)

        val lead = HashSet<NoteEvent>()
        val sorted = upper.sortedBy { it.startSec }
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j + 1 < sorted.size && sorted[j + 1].startSec - sorted[i].startSec < CLUSTER) j++
            val cluster = sorted.subList(i, j + 1)
            val top = cluster.maxByOrNull { it.pitch }!!
            // Ignore a top note that is just part of a chord held by other notes still sounding above it.
            val coveredByHigher = sorted.any { o ->
                o !== top && o.pitch > top.pitch && o.startSec < top.startSec - CLUSTER && o.endSec > top.startSec + 0.05
            }
            if (top.pitch >= LEAD_MIN && !coveredByHigher) lead.add(top)
            i = j + 1
        }
        val chords = upper.filter { it !in lead }
        return Parts(bass, chords, lead.sortedBy { it.startSec })
    }
}

/** Simple one-bar drum grooves on a 16th-note grid (General MIDI drum notes). */
object DrumPatterns {
    private const val KICK = 36; private const val SNARE = 38; private const val STICK = 37
    private const val HAT = 42; private const val OPEN_HAT = 46; private const val RIDE = 51; private const val CRASH = 49

    fun hits(style: DrumStyle, step: Int, bar: Int): List<Pair<Int, Int>> {
        val h = ArrayList<Pair<Int, Int>>()
        when (style) {
            DrumStyle.POP -> {
                if (step == 0 || step == 8 || step == 10) h.add(KICK to 100)
                if (step == 4 || step == 12) h.add(SNARE to 95)
                if (step % 2 == 0) h.add(HAT to if (step % 4 == 0) 75 else 58)
                if (step == 0 && bar % 8 == 0) h.add(CRASH to 80)
            }
            DrumStyle.BALLAD -> {
                if (step == 0 || step == 9) h.add(KICK to 85)
                if (step == 4 || step == 12) h.add(STICK to 70)
                if (step % 4 == 0) h.add(RIDE to 55)
                if (step == 0 && bar % 8 == 0) h.add(CRASH to 60)
            }
            DrumStyle.ROCK -> {
                if (step == 0 || step == 6 || step == 8) h.add(KICK to 110)
                if (step == 4 || step == 12) h.add(SNARE to 110)
                if (step % 2 == 0) h.add((if (step == 14) OPEN_HAT else HAT) to if (step % 4 == 0) 90 else 70)
                if (step == 0 && bar % 4 == 0) h.add(CRASH to 95)
            }
            DrumStyle.NONE -> {}
        }
        return h
    }
}
