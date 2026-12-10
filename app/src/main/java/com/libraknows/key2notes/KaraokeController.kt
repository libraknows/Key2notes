package com.libraknows.key2notes

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.libraknows.key2notes.audio.AudioDecoder
import com.libraknows.key2notes.audio.Resampler
import com.libraknows.key2notes.databinding.PageKaraokeBinding
import com.google.android.material.chip.Chip
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.libraknows.key2notes.midi.ArrangeChoice
import com.libraknows.key2notes.midi.DrumStyle
import com.libraknows.key2notes.midi.Instrument
import com.libraknows.key2notes.midi.Instruments
import com.libraknows.key2notes.midi.KarWriter
import com.libraknows.key2notes.midi.Presets
import com.libraknows.key2notes.midi.LyricLine
import com.libraknows.key2notes.midi.LyricTiming
import com.libraknows.key2notes.transcribe.Engine
import com.libraknows.key2notes.transcribe.EngineType
import com.libraknows.key2notes.transcribe.NoteEvent
import com.libraknows.key2notes.transcribe.PostProcess
import com.libraknows.key2notes.transcribe.TranscribeSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The Karaoke tab: MP3 -> backing MIDI, pasted lyrics tap-synced to the song, saved as .kar. */
class KaraokeController(
    private val activity: AppCompatActivity,
    private val b: PageKaraokeBinding,
    private val engineFor: (EngineType) -> Engine,
) {
    private var songUri: Uri? = null
    private var songName = "Karaoke"
    private var songDuration = 0.0

    private var backing: List<NoteEvent> = emptyList()
    private var bpm = 120.0
    private var downbeat = 0.0
    private var busy = false

    private var lines: List<LyricLine> = emptyList() // text + paragraph flag; startSec filled by sync
    private var times: Array<Double?> = emptyArray()
    private var syncIndex = 0
    private var syncPlayer: MediaPlayer? = null
    private var previewPlayer: MediaPlayer? = null
    private var karFile: File? = null

    private val handler = Handler(Looper.getMainLooper())
    private val prefs = activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
    private var choice = Presets.ALL[0].choice
    private var applyingPreset = false

    private val pickSong = activity.registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) setSong(uri)
    }

    private val saveKar = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("audio/midi")) { uri ->
        val f = karFile
        if (uri != null && f != null) {
            runCatching { activity.contentResolver.openOutputStream(uri)!!.use { it.write(f.readBytes()) } }
                .onSuccess { toast("Na-save ang karaoke file.") }
                .onFailure { toast("Hindi ma-save: ${it.message}") }
        }
    }

    init {
        b.btnPick.setOnClickListener { pickSong.launch("audio/*") }
        b.btnConvert.setOnClickListener { convert() }
        b.btnSync.setOnClickListener { startSync() }
        b.btnTap.setOnClickListener { tap() }
        b.btnUndo.setOnClickListener { undo() }
        b.btnSyncStop.setOnClickListener { stopSync(finished = false) }
        b.btnPreview.setOnClickListener { if (previewPlayer == null) preview() else stopPreview() }
        b.btnKShare.setOnClickListener { share() }
        b.btnKSave.setOnClickListener { if (buildKar()) saveKar.launch(safeName(songName) + ".kar") }
        setupInstruments()
        updateSyncInfo()
    }

    // ---------- Instruments ----------

    private fun setupInstruments() {
        choice = ArrangeChoice(
            prefs.getInt("k_bass", choice.bass).coerceIn(0, Instruments.BASS.size - 1),
            prefs.getInt("k_chords", choice.chords).coerceIn(0, Instruments.CHORDS.size - 1),
            prefs.getInt("k_lead", choice.lead).coerceIn(0, Instruments.LEAD.size - 1),
            runCatching { DrumStyle.valueOf(prefs.getString("k_drums", null) ?: "") }.getOrDefault(choice.drums),
        )
        for ((i, p) in Presets.ALL.withIndex()) {
            b.presetGroup.addView(Chip(activity).apply {
                id = View.generateViewId()
                text = p.label
                isCheckable = true
                tag = i
                setOnClickListener { applyPreset(i) }
            })
        }
        setupDrop(b.dropBass, Instruments.BASS) { choice = choice.copy(bass = it) }
        setupDrop(b.dropChords, Instruments.CHORDS) { choice = choice.copy(chords = it) }
        setupDrop(b.dropLead, Instruments.LEAD) { choice = choice.copy(lead = it) }
        b.dropDrums.setSimpleItems(DrumStyle.values().map { it.label }.toTypedArray())
        b.dropDrums.setOnItemClickListener { _, _, pos, _ -> choice = choice.copy(drums = DrumStyle.values()[pos]); onChoiceChanged() }
        showChoice()
    }

    private fun setupDrop(view: MaterialAutoCompleteTextView, list: List<Instrument>, set: (Int) -> Unit) {
        view.setSimpleItems(list.map { it.label }.toTypedArray())
        view.setOnItemClickListener { _, _, pos, _ -> set(pos); onChoiceChanged() }
    }

    private fun applyPreset(i: Int) {
        applyingPreset = true
        choice = Presets.ALL[i].choice
        showChoice()
        applyingPreset = false
        onChoiceChanged()
    }

    private fun showChoice() {
        b.dropBass.setText(Instruments.BASS[choice.bass].label, false)
        b.dropChords.setText(Instruments.CHORDS[choice.chords].label, false)
        b.dropLead.setText(Instruments.LEAD[choice.lead].label, false)
        b.dropDrums.setText(choice.drums.label, false)
        // Check the matching preset chip, if any.
        val match = Presets.ALL.indexOfFirst { it.choice == choice }
        for (k in 0 until b.presetGroup.childCount) {
            val c = b.presetGroup.getChildAt(k) as Chip
            c.isChecked = c.tag == match
        }
    }

    private fun onChoiceChanged() {
        if (applyingPreset) return
        karFile = null
        prefs.edit().putInt("k_bass", choice.bass).putInt("k_chords", choice.chords)
            .putInt("k_lead", choice.lead).putString("k_drums", choice.drums.name).apply()
        showChoice()
        if (previewPlayer != null) { stopPreview(); preview() }
    }

    // ---------- Song + backing ----------

    private fun setSong(uri: Uri) {
        stopAll()
        songUri = uri
        songName = displayName(uri)?.substringBeforeLast('.') ?: "Karaoke"
        backing = emptyList(); karFile = null
        times = emptyArray()
        b.txtSong.text = "🎵 $songName"
        b.btnConvert.isEnabled = true
        b.btnSync.isEnabled = true
        b.txtKStatus.text = ""
        updateSyncInfo(); updateSaveButtons()
    }

    private fun convert() {
        val uri = songUri ?: return
        if (busy) return
        busy = true
        stopAll()
        val reduce = b.switchReduce.isChecked
        setBusy(true)
        activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    status("Binabasa ang kanta…")
                    val d = AudioDecoder.decode(activity, uri, reduceVocals = reduce) { progress(it) }
                    val engine = engineFor(EngineType.BASIC_PITCH) // handles full band mixes
                    status("Inihahanda ang audio…")
                    val audio = Resampler.resample(d.samples, d.sampleRate, engine.sampleRate) { progress(it) }
                    status("Pinapakinggan ang tugtog…")
                    val raw = engine.transcribe(audio, 0.45f) { progress(it) }
                    status("Binubuo ang karaoke tugtog…")
                    val notes = PostProcess.clean(raw, TranscribeSettings(0.45f, quantize = false), true).notes
                    val tempo = if (notes.size >= 4) PostProcess.estimateTempo(notes) else 120.0
                    KResult(notes, tempo, PostProcess.downbeatTime(notes, tempo),
                        audio.size.toDouble() / engine.sampleRate, d.wasStereo)
                }
                backing = result.notes; bpm = result.bpm; downbeat = result.downbeat; songDuration = result.duration
                karFile = null
                val monoNote = if (reduce && !result.wasStereo) "\n⚠ Mono ang file, kaya hindi natanggal ang boses." else ""
                b.txtKStatus.text = "✓ Tapos! ${backing.size} nota · ${Math.round(bpm)} BPM$monoNote"
            } catch (e: Throwable) {
                b.txtKStatus.text = "May error: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy = false
                setBusy(false)
                updateSaveButtons()
            }
        }
    }

    private class KResult(val notes: List<NoteEvent>, val bpm: Double, val downbeat: Double, val duration: Double, val wasStereo: Boolean)

    // ---------- Lyrics sync ----------

    private fun parseLyrics(): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        var paragraph = true
        for (raw in (b.editLyrics.text?.toString() ?: "").lines()) {
            val t = raw.trim()
            if (t.isEmpty()) { paragraph = true; continue }
            out.add(LyricLine(t, 0.0, paragraph))
            paragraph = false
        }
        return out
    }

    private fun startSync() {
        val uri = songUri ?: return
        val parsed = parseLyrics()
        if (parsed.isEmpty()) { toast("I-paste muna ang lyrics."); return }
        stopAll()
        lines = parsed
        times = arrayOfNulls(parsed.size)
        syncIndex = 0
        try {
            syncPlayer = MediaPlayer().apply {
                setDataSource(activity, uri)
                setOnCompletionListener { stopSync(finished = syncIndex >= lines.size) }
                prepare()
                start()
            }
        } catch (e: Exception) {
            toast("Hindi ma-play ang kanta: ${e.message}"); return
        }
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.syncPanel.visibility = View.VISIBLE
        b.editLyrics.isEnabled = false
        b.btnSync.isEnabled = false
        showSyncLines()
        handler.post(syncTick)
    }

    private val syncTick = object : Runnable {
        override fun run() {
            val p = syncPlayer ?: return
            b.txtTime.text = fmt(p.currentPosition / 1000.0)
            handler.postDelayed(this, 200)
        }
    }

    private fun tap() {
        val p = syncPlayer ?: return
        if (syncIndex >= lines.size) return
        times[syncIndex] = p.currentPosition / 1000.0
        syncIndex++
        if (syncIndex >= lines.size) stopSync(finished = true) else showSyncLines()
    }

    private fun undo() {
        val p = syncPlayer ?: return
        if (syncIndex == 0) { p.seekTo(0); return }
        syncIndex--
        times[syncIndex] = null
        // Go back a bit before the line we're redoing.
        val back = if (syncIndex > 0) times[syncIndex - 1] ?: 0.0 else 0.0
        p.seekTo((back * 1000).toInt().coerceAtLeast(0))
        showSyncLines()
    }

    private fun showSyncLines() {
        b.txtPrev.text = if (syncIndex > 0) lines[syncIndex - 1].text else ""
        b.txtCurrent.text = if (syncIndex < lines.size) lines[syncIndex].text else ""
        b.txtNext.text = if (syncIndex + 1 < lines.size) lines[syncIndex + 1].text else ""
        b.btnUndo.isEnabled = true
    }

    private fun stopSync(finished: Boolean) {
        handler.removeCallbacks(syncTick)
        syncPlayer?.runCatching { stop(); release() }
        syncPlayer = null
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.syncPanel.visibility = View.GONE
        b.editLyrics.isEnabled = true
        b.btnSync.isEnabled = songUri != null
        karFile = null
        if (finished) toast("✓ Na-sync ang lahat ng linya!")
        updateSyncInfo(); updateSaveButtons()
    }

    private fun syncedLines(): List<LyricLine> =
        lines.indices.mapNotNull { i -> times.getOrNull(i)?.let { lines[i].copy(startSec = it) } }

    private fun updateSyncInfo() {
        val done = times.count { it != null }
        b.txtSyncInfo.text = when {
            lines.isEmpty() || times.isEmpty() -> "Hindi pa naka-sync ang lyrics."
            done == lines.size -> "✓ Naka-sync: $done/${lines.size} linya"
            else -> "Naka-sync: $done/${lines.size} linya (ise-save ang mga naka-sync lang)"
        }
    }

    // ---------- Build / preview / save ----------

    private fun buildKar(): Boolean {
        if (backing.isEmpty()) { toast("Gawin muna ang karaoke tugtog (hakbang 1)."); return false }
        if (karFile != null) return true
        val words = LyricTiming.words(syncedLines(), songDuration)
        val bytes = KarWriter.write(songName, backing, bpm, downbeat, choice, words)
        val dir = File(activity.filesDir, "karaoke").apply { mkdirs() }
        karFile = File(dir, safeName(songName) + ".kar").apply { writeBytes(bytes) }
        return true
    }

    private fun preview() {
        if (!buildKar()) return
        stopAll()
        // MediaPlayer picks the MIDI player from the extension, so preview a .mid copy.
        val copy = File(activity.cacheDir, "preview.mid").apply { writeBytes(karFile!!.readBytes()) }
        try {
            previewPlayer = MediaPlayer().apply {
                setDataSource(copy.absolutePath)
                setOnCompletionListener { stopPreview() }
                prepare(); start()
            }
            b.btnPreview.text = activity.getString(R.string.stop_play)
            handler.post(previewTick)
        } catch (e: Exception) {
            stopPreview(); toast("Hindi ma-play: ${e.message}")
        }
    }

    private val previewTick = object : Runnable {
        override fun run() {
            val p = previewPlayer ?: return
            val t = p.currentPosition / 1000.0
            val synced = syncedLines()
            b.txtPreviewLyric.text = synced.lastOrNull { it.startSec <= t + 0.05 }?.text ?: ""
            handler.postDelayed(this, 150)
        }
    }

    private fun stopPreview() {
        handler.removeCallbacks(previewTick)
        previewPlayer?.runCatching { stop(); release() }
        previewPlayer = null
        b.btnPreview.text = activity.getString(R.string.k_preview)
        b.txtPreviewLyric.text = ""
    }

    private fun share() {
        if (!buildKar()) return
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", karFile!!)
        activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "audio/midi"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, activity.getString(R.string.share)))
    }

    // ---------- Helpers ----------

    fun stopAll() {
        if (syncPlayer != null) stopSync(finished = false)
        stopPreview()
    }

    private fun updateSaveButtons() {
        val ok = backing.isNotEmpty() && !busy
        b.btnPreview.isEnabled = ok
        b.btnKShare.isEnabled = ok
        b.btnKSave.isEnabled = ok
    }

    private fun setBusy(isBusy: Boolean) {
        b.btnPick.isEnabled = !isBusy
        b.btnConvert.isEnabled = !isBusy && songUri != null
        b.btnSync.isEnabled = !isBusy && songUri != null
        b.kProgress.visibility = if (isBusy) View.VISIBLE else View.GONE
        if (isBusy) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun status(t: String) = activity.runOnUiThread { b.txtKStatus.text = t; b.kProgress.progress = 0 }
    private fun progress(p: Float) = activity.runOnUiThread { b.kProgress.setProgressCompat((p * 100).toInt(), false) }

    private fun displayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun safeName(s: String) = s.replace(Regex("[^A-Za-z0-9 ._-]"), "_").trim().ifEmpty { "Karaoke" }
    private fun fmt(sec: Double) = "%d:%02d".format(sec.toInt() / 60, sec.toInt() % 60)
    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
}
