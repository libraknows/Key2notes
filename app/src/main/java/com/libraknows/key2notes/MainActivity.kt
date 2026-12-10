package com.libraknows.key2notes

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.libraknows.key2notes.audio.AudioDecoder
import com.libraknows.key2notes.audio.Recorder
import com.libraknows.key2notes.audio.Resampler
import com.libraknows.key2notes.databinding.ActivityMainBinding
import com.libraknows.key2notes.midi.MidiWriter
import com.libraknows.key2notes.notation.MusicXmlWriter
import com.libraknows.key2notes.transcribe.BasicPitchEngine
import com.libraknows.key2notes.transcribe.Engine
import com.libraknows.key2notes.transcribe.EngineType
import com.libraknows.key2notes.transcribe.NoteEvent
import com.libraknows.key2notes.transcribe.OnsetsFramesEngine
import com.libraknows.key2notes.transcribe.PostProcess
import com.libraknows.key2notes.transcribe.TranscribeSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var recorder: Recorder? = null
    private val engines = HashMap<EngineType, Engine>()
    private var lastAudio: Pair<FloatArray, Int>? = null
    private var lastName = ""
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var player: MediaPlayer? = null
    private var busy = false

    private var resultFile: File? = null
    private lateinit var karaoke: KaraokeController
    private var sheetFile: File? = null
    private var sheetBpm = 120.0
    private var sheetOffset = 0.0
    private var resultTitle = ""

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startRecording() else toast("Kailangan ng permiso sa mikropono para mag-record.")
    }

    private val pickAudio = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) transcribeUri(uri)
    }

    private val saveMidi = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/midi")) { uri ->
        val src = resultFile
        if (uri != null && src != null) {
            runCatching {
                contentResolver.openOutputStream(uri)!!.use { it.write(src.readBytes()) }
            }.onSuccess { toast("Na-save ang MIDI file.") }
                .onFailure { toast("Hindi ma-save: ${it.message}") }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        karaoke = KaraokeController(this, b.karaoke, ::engineFor)
        b.bottomNav.setOnItemSelectedListener { item ->
            stopPlayback()
            karaoke.stopAll()
            val isKaraoke = item.itemId == R.id.nav_karaoke
            b.pianoPage.visibility = if (isKaraoke) View.GONE else View.VISIBLE
            b.karaoke.root.visibility = if (isKaraoke) View.VISIBLE else View.GONE
            true
        }

        b.btnRecord.setOnClickListener {
            if (recorder?.isRecording == true) stopRecording()
            else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startRecording()
            else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        b.btnImport.setOnClickListener { pickAudio.launch("audio/*") }
        b.btnPlay.setOnClickListener { togglePlay() }
        b.btnSheet.setOnClickListener { openSheet() }
        b.btnShare.setOnClickListener { shareMidi() }
        b.btnSave.setOnClickListener { resultFile?.let { saveMidi.launch(it.name) } }
        b.btnRedo.setOnClickListener {
            val audio = lastAudio ?: return@setOnClickListener
            lifecycleScope.launch { transcribe(lastName) { audio } }
        }

        // Settings (remembered between app launches)
        val engine = runCatching { EngineType.valueOf(prefs.getString("engine", null) ?: "") }.getOrDefault(EngineType.PIANO)
        b.engineGroup.check(if (engine == EngineType.PIANO) R.id.btnEnginePiano else R.id.btnEngineBasic)
        b.sliderSensitivity.value = prefs.getFloat("sensitivity", 0.5f)
        b.switchQuantize.isChecked = prefs.getBoolean("quantize", true)
        b.engineGroup.addOnButtonCheckedListener { _, _, _ -> saveSettings() }
        b.sliderSensitivity.addOnChangeListener { _, _, _ -> saveSettings() }
        b.switchQuantize.setOnCheckedChangeListener { _, _ -> saveSettings() }

        setIdle()
    }

    private fun selectedEngine() =
        if (b.engineGroup.checkedButtonId == R.id.btnEngineBasic) EngineType.BASIC_PITCH else EngineType.PIANO

    private fun currentSettings() = TranscribeSettings(b.sliderSensitivity.value, b.switchQuantize.isChecked)

    private fun saveSettings() {
        prefs.edit()
            .putString("engine", selectedEngine().name)
            .putFloat("sensitivity", b.sliderSensitivity.value)
            .putBoolean("quantize", b.switchQuantize.isChecked)
            .apply()
    }

    @Synchronized
    private fun engineFor(type: EngineType): Engine = engines.getOrPut(type) {
        when (type) {
            EngineType.PIANO -> OnsetsFramesEngine(this)
            EngineType.BASIC_PITCH -> BasicPitchEngine(this)
        }
    }

    // ---------- Recording ----------

    private fun startRecording() {
        if (busy) return
        stopPlayback()
        val r = Recorder(
            onLevel = { level, secs ->
                runOnUiThread {
                    b.levelBar.progress = (level * 100).toInt()
                    b.txtTimer.text = formatTime(secs.toDouble())
                }
            },
            onAutoStop = { runOnUiThread { stopRecording() } },
        )
        try {
            r.start()
        } catch (e: Exception) {
            toast(e.message ?: "Error sa mikropono"); return
        }
        recorder = r
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.btnRecord.text = getString(R.string.stop)
        b.btnImport.isEnabled = false
        b.recordingPanel.visibility = View.VISIBLE
        b.resultCard.visibility = View.GONE
        b.txtStatus.text = getString(R.string.recording_hint)
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        val samples = r.stop()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.btnRecord.text = getString(R.string.record)
        b.recordingPanel.visibility = View.GONE
        if (samples.size < r.sampleRate) {
            setIdle(); toast("Masyadong maikli ang recording."); return
        }
        val name = "Recording " + SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date())
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val dir = File(filesDir, "recordings").apply { mkdirs() }
                runCatching { Recorder.writeWav(File(dir, "$name.wav"), samples, r.sampleRate) }
            }
            transcribe(name) { samples to r.sampleRate }
        }
    }

    // ---------- Transcription ----------

    private fun transcribeUri(uri: Uri) {
        val name = displayName(uri)?.substringBeforeLast('.') ?: "Audio"
        lifecycleScope.launch {
            transcribe(name) {
                stage(getString(R.string.stage_decode))
                val d = AudioDecoder.decode(this@MainActivity, uri) { p -> progress(p) }
                d.samples to d.sampleRate
            }
        }
    }

    private suspend fun transcribe(name: String, load: suspend () -> Pair<FloatArray, Int>) {
        if (busy) return
        busy = true
        stopPlayback()
        setBusyUi(true)
        val type = selectedEngine()
        val settings = currentSettings()
        try {
            val (result, seconds) = withContext(Dispatchers.Default) {
                val (raw, rate) = load()
                lastAudio = raw to rate
                lastName = name

                stage(getString(R.string.stage_loading_model))
                val engine = engineFor(type)

                stage(getString(R.string.stage_resample))
                val audio = Resampler.resample(raw, rate, engine.sampleRate) { p -> progress(p) }

                stage(getString(R.string.stage_model))
                val notes = engine.transcribe(audio, settings.sensitivity) { p -> progress(p) }

                stage(getString(R.string.stage_notes))
                progress(1f)
                // Clean first, then always snap a copy to the beat for the sheet music.
                val cleaned = PostProcess.clean(notes, settings.copy(quantize = false), engine.amplitudeIsConfidence).notes
                val bpm = if (cleaned.size >= 4) PostProcess.estimateTempo(cleaned) else 120.0
                val sheetNotes = if (cleaned.isNotEmpty()) PostProcess.quantize(cleaned, bpm) else emptyList()
                val midiNotes = if (settings.quantize) sheetNotes else cleaned
                val offset = if (settings.quantize || cleaned.isEmpty()) 0.0
                    else cleaned.minOf { it.startSec } - sheetNotes.minOf { it.startSec }
                Triple(midiNotes, sheetNotes, bpm to offset) to audio.size.toDouble() / engine.sampleRate
            }
            val (midiNotes, sheetNotes, tempo) = result
            val (bpm, offset) = tempo

            withContext(Dispatchers.IO) {
                val dir = File(filesDir, "midi").apply { mkdirs() }
                val base = safeName(name)
                resultFile = File(dir, "$base.mid").apply { writeBytes(MidiWriter.write(midiNotes, bpm)) }
                sheetFile = if (sheetNotes.isEmpty()) null
                    else File(dir, "$base.musicxml").apply { writeText(MusicXmlWriter.write(sheetNotes, bpm, name)) }
            }
            sheetBpm = bpm
            sheetOffset = offset
            resultTitle = name
            showResult(name, midiNotes, seconds, bpm)
        } catch (e: Throwable) {
            setIdle()
            b.txtStatus.text = getString(R.string.error_prefix) + " " + (e.message ?: e.javaClass.simpleName)
        } finally {
            busy = false
            setBusyUi(false)
        }
    }

    private fun stage(text: String) = runOnUiThread {
        b.txtStatus.text = text
        b.progress.progress = 0
    }

    private fun progress(p: Float) = runOnUiThread {
        b.progress.setProgressCompat((p * 100).toInt(), false)
    }

    // ---------- Result ----------

    private fun showResult(name: String, notes: List<NoteEvent>, seconds: Double, bpm: Double?) {
        b.resultCard.visibility = View.VISIBLE
        b.txtResultTitle.text = name
        if (notes.isEmpty()) {
            b.txtResultInfo.text = getString(R.string.no_notes)
        } else {
            val lo = notes.minOf { it.pitch }
            val hi = notes.maxOf { it.pitch }
            b.txtResultInfo.text = getString(
                R.string.result_info, notes.size, formatTime(seconds), noteName(lo), noteName(hi),
            ) + (if (bpm != null && notes.size >= 4) getString(R.string.result_tempo, Math.round(bpm).toInt()) else "")
        }
        b.txtStatus.text = getString(R.string.done)
        b.btnPlay.isEnabled = notes.isNotEmpty()
        b.btnSheet.isEnabled = sheetFile != null
        b.btnPlay.text = getString(R.string.play)
    }

    private fun togglePlay() {
        if (player != null) { stopPlayback(); return }
        val f = resultFile ?: return
        try {
            player = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                setOnCompletionListener { stopPlayback() }
                prepare()
                start()
            }
            b.btnPlay.text = getString(R.string.stop_play)
        } catch (e: Exception) {
            stopPlayback(); toast("Hindi ma-play: ${e.message}")
        }
    }

    private fun stopPlayback() {
        player?.runCatching { stop(); release() }
        player = null
        if (::b.isInitialized) b.btnPlay.text = getString(R.string.play)
    }

    private fun openSheet() {
        val xml = sheetFile ?: return
        val midi = resultFile ?: return
        stopPlayback()
        startActivity(Intent(this, SheetActivity::class.java).apply {
            putExtra(SheetActivity.EXTRA_XML, xml.absolutePath)
            putExtra(SheetActivity.EXTRA_MIDI, midi.absolutePath)
            putExtra(SheetActivity.EXTRA_BPM, sheetBpm)
            putExtra(SheetActivity.EXTRA_OFFSET, sheetOffset)
            putExtra(SheetActivity.EXTRA_TITLE, resultTitle)
        })
    }

    private fun shareMidi() {
        val f = resultFile ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "audio/midi"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    // ---------- UI helpers ----------

    private fun setIdle() {
        b.progress.visibility = View.GONE
        b.recordingPanel.visibility = View.GONE
        b.txtStatus.text = getString(R.string.idle_hint)
    }

    private fun setBusyUi(isBusy: Boolean) {
        b.btnRecord.isEnabled = !isBusy
        b.btnImport.isEnabled = !isBusy
        b.btnRedo.isEnabled = !isBusy
        b.progress.visibility = if (isBusy) View.VISIBLE else View.GONE
        if (isBusy) b.resultCard.visibility = View.GONE
        window.apply {
            if (isBusy) addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun safeName(s: String) = s.replace(Regex("[^A-Za-z0-9 ._-]"), "_").trim().ifEmpty { "Key2notes" }

    private fun formatTime(sec: Double): String {
        val s = sec.toInt()
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun noteName(p: Int): String {
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        return names[p % 12] + (p / 12 - 1)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    override fun onStop() {
        super.onStop()
        stopPlayback()
        if (::karaoke.isInitialized) karaoke.stopAll()
    }

    override fun onDestroy() {
        recorder?.stop()
        engines.values.forEach { runCatching { it.close() } }
        super.onDestroy()
    }
}
