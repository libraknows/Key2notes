package com.libraknows.key2notes.notation

import com.libraknows.key2notes.transcribe.NoteEvent
import kotlin.math.roundToInt

/**
 * Builds a two-staff piano score (MusicXML) from beat-snapped notes.
 * Grid: 16th notes (divisions = 4 per quarter), 4/4 time.
 */
object MusicXmlWriter {
    private const val BAR = 16
    private const val SPLIT_PITCH = 60 // middle C and up -> treble

    private class Seg(val start: Int, val dur: Int, val pitches: List<Int>) // empty pitches = rest

    fun write(notes: List<NoteEvent>, bpm: Double, title: String): String {
        val step = 60.0 / bpm / 4
        val grid = notes.map { n ->
            val s = (n.startSec / step).roundToInt().coerceAtLeast(0)
            val e = (n.endSec / step).roundToInt().coerceAtLeast(s + 1)
            Triple(s, e, n.pitch)
        }
        val fifths = KeyFinder.fifths(notes)
        val total = maxOf(grid.maxOfOrNull { it.second } ?: BAR, 1)
        val nBars = (total + BAR - 1) / BAR

        val treble = staffSegments(grid.filter { it.third >= SPLIT_PITCH }, nBars * BAR)
        val bass = staffSegments(grid.filter { it.third < SPLIT_PITCH }, nBars * BAR)

        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<!DOCTYPE score-partwise PUBLIC "-//Recordare//DTD MusicXML 4.0 Partwise//EN" "http://www.musicxml.org/dtds/partwise.dtd">
<score-partwise version="4.0">
<work><work-title>${esc(title)}</work-title></work>
<identification><encoding><software>Key2notes</software></encoding></identification>
<part-list><score-part id="P1"><part-name>Piano</part-name></score-part></part-list>
<part id="P1">
""")
        for (m in 0 until nBars) {
            sb.append("<measure number=\"${m + 1}\">\n")
            if (m == 0) {
                sb.append("<attributes><divisions>4</divisions><key><fifths>$fifths</fifths></key>")
                sb.append("<time><beats>4</beats><beat-type>4</beat-type></time><staves>2</staves>")
                sb.append("<clef number=\"1\"><sign>G</sign><line>2</line></clef>")
                sb.append("<clef number=\"2\"><sign>F</sign><line>4</line></clef></attributes>\n")
                val q = bpm.roundToInt()
                sb.append("<direction placement=\"above\"><direction-type><metronome><beat-unit>quarter</beat-unit>")
                sb.append("<per-minute>$q</per-minute></metronome></direction-type><staff>1</staff><sound tempo=\"$q\"/></direction>\n")
            }
            writeStaff(sb, treble, m, staff = 1, voice = 1, fifths = fifths)
            sb.append("<backup><duration>$BAR</duration></backup>\n")
            writeStaff(sb, bass, m, staff = 2, voice = 5, fifths = fifths)
            if (m == nBars - 1) sb.append("<barline location=\"right\"><bar-style>light-heavy</bar-style></barline>\n")
            sb.append("</measure>\n")
        }
        sb.append("</part>\n</score-partwise>\n")
        return sb.toString()
    }

    /** One voice per staff: notes starting together form a chord, held until the next chord starts. */
    private fun staffSegments(notes: List<Triple<Int, Int, Int>>, totalLen: Int): List<Seg> {
        val byStart = notes.groupBy { it.first }.toSortedMap()
        val starts = byStart.keys.toList()
        val segs = ArrayList<Seg>()
        var pos = 0
        for ((i, s) in starts.withIndex()) {
            if (s > pos) segs.add(Seg(pos, s - pos, emptyList()))
            val group = byStart[s]!!
            val next = if (i + 1 < starts.size) starts[i + 1] else totalLen
            val end = minOf(group.maxOf { it.second }, next)
            segs.add(Seg(s, end - s, group.map { it.third }.distinct().sorted()))
            pos = end
        }
        if (pos < totalLen) segs.add(Seg(pos, totalLen - pos, emptyList()))
        return segs
    }

    private fun writeStaff(sb: StringBuilder, segs: List<Seg>, bar: Int, staff: Int, voice: Int, fifths: Int) {
        val barStart = bar * BAR
        val barEnd = barStart + BAR
        val inBar = segs.filter { it.start < barEnd && it.start + it.dur > barStart }
        if (inBar.all { it.pitches.isEmpty() }) {
            sb.append("<note><rest measure=\"yes\"/><duration>$BAR</duration><voice>$voice</voice><staff>$staff</staff></note>\n")
            return
        }
        for (seg in inBar) {
            val s = maxOf(seg.start, barStart)
            val e = minOf(seg.start + seg.dur, barEnd)
            val pieces = split(s - barStart, e - s)
            for ((k, d) in pieces.withIndex()) {
                val isRest = seg.pitches.isEmpty()
                // Tied if the note continues from before this piece or after it.
                val tieStop = !isRest && (k > 0 || seg.start < s)
                val tieStart = !isRest && (k < pieces.size - 1 || seg.start + seg.dur > e)
                if (isRest) {
                    sb.append("<note><rest/><duration>$d</duration><voice>$voice</voice>${typeXml(d)}<staff>$staff</staff></note>\n")
                } else {
                    for ((ci, p) in seg.pitches.withIndex()) {
                        sb.append("<note>")
                        if (ci > 0) sb.append("<chord/>")
                        sb.append(pitchXml(p, fifths))
                        sb.append("<duration>$d</duration>")
                        if (tieStop) sb.append("<tie type=\"stop\"/>")
                        if (tieStart) sb.append("<tie type=\"start\"/>")
                        sb.append("<voice>$voice</voice>").append(typeXml(d)).append("<staff>$staff</staff>")
                        if (tieStop || tieStart) {
                            sb.append("<notations>")
                            if (tieStop) sb.append("<tied type=\"stop\"/>")
                            if (tieStart) sb.append("<tied type=\"start\"/>")
                            sb.append("</notations>")
                        }
                        sb.append("</note>\n")
                    }
                }
            }
        }
    }

    /** Splits a duration at [pos] in the bar into standard note values that sit on sensible beats. */
    fun split(pos: Int, len: Int): List<Int> {
        val out = ArrayList<Int>()
        var p = pos
        var left = len
        while (left > 0) {
            val d = intArrayOf(16, 12, 8, 6, 4, 3, 2, 1).first { d ->
                d <= left && when (d) {
                    16 -> p % 16 == 0
                    12 -> p % 4 == 0 && p + d <= BAR
                    8 -> p % 8 == 0
                    6 -> p % 4 == 0 && (p % 8) + d <= 8
                    4 -> p % 4 == 0
                    3 -> p % 2 == 0 && (p % 4) + d <= 4
                    2 -> p % 2 == 0
                    else -> true
                }
            }
            out.add(d); p += d; left -= d
        }
        return out
    }

    private fun typeXml(d: Int) = when (d) {
        16 -> "<type>whole</type>"
        12 -> "<type>half</type><dot/>"
        8 -> "<type>half</type>"
        6 -> "<type>quarter</type><dot/>"
        4 -> "<type>quarter</type>"
        3 -> "<type>eighth</type><dot/>"
        2 -> "<type>eighth</type>"
        else -> "<type>16th</type>"
    }

    private val SHARP_STEPS = arrayOf("C" to 0, "C" to 1, "D" to 0, "D" to 1, "E" to 0, "F" to 0, "F" to 1, "G" to 0, "G" to 1, "A" to 0, "A" to 1, "B" to 0)
    private val FLAT_STEPS = arrayOf("C" to 0, "D" to -1, "D" to 0, "E" to -1, "E" to 0, "F" to 0, "G" to -1, "G" to 0, "A" to -1, "A" to 0, "B" to -1, "B" to 0)

    private fun pitchXml(midi: Int, fifths: Int): String {
        val (step, alter) = (if (fifths >= 0) SHARP_STEPS else FLAT_STEPS)[midi % 12]
        val octave = midi / 12 - 1
        val alterXml = if (alter != 0) "<alter>$alter</alter>" else ""
        return "<pitch><step>$step</step>$alterXml<octave>$octave</octave></pitch>"
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/** Krumhansl–Schmuckler key finding -> key signature (number of sharps, negative = flats). */
object KeyFinder {
    private val MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    fun fifths(notes: List<NoteEvent>): Int {
        if (notes.isEmpty()) return 0
        val hist = DoubleArray(12)
        for (n in notes) hist[n.pitch % 12] += (n.endSec - n.startSec).coerceIn(0.05, 2.0)
        var bestScore = Double.NEGATIVE_INFINITY
        var bestMajorTonic = 0
        for (tonic in 0 until 12) for (minor in listOf(false, true)) {
            val prof = if (minor) MINOR else MAJOR
            val score = corr(hist) { i -> prof[(i - tonic + 12) % 12] }
            if (score > bestScore) {
                bestScore = score
                bestMajorTonic = if (minor) (tonic + 3) % 12 else tonic
            }
        }
        // Major tonic pitch class -> fifths, kept within -6..5 (prefer F# major as Gb).
        val f = (bestMajorTonic * 7) % 12
        return if (f > 5) f - 12 else f
    }

    private inline fun corr(x: DoubleArray, y: (Int) -> Double): Double {
        val mx = x.average()
        val ys = DoubleArray(12) { y(it) }
        val my = ys.average()
        var num = 0.0; var dx = 0.0; var dy = 0.0
        for (i in 0 until 12) {
            num += (x[i] - mx) * (ys[i] - my); dx += (x[i] - mx) * (x[i] - mx); dy += (ys[i] - my) * (ys[i] - my)
        }
        return if (dx == 0.0 || dy == 0.0) 0.0 else num / Math.sqrt(dx * dy)
    }
}
