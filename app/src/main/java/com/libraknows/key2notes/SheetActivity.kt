package com.libraknows.key2notes

import android.annotation.SuppressLint
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.libraknows.key2notes.databinding.ActivitySheetBinding
import java.io.File
import java.util.Locale

/** Shows the score (OpenSheetMusicDisplay in a WebView) and follows MIDI playback with a cursor. */
class SheetActivity : AppCompatActivity() {

    private lateinit var b: ActivitySheetBinding
    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var zoom = 0.8f
    private var ready = false

    private lateinit var xml: String
    private lateinit var midiPath: String
    private var bpm = 120.0
    private var offset = 0.0

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            val sec = runCatching { p.currentPosition / 1000.0 }.getOrDefault(0.0)
            b.web.evaluateJavascript(String.format(Locale.US, "seek(%.3f)", sec), null)
            handler.postDelayed(this, 50)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySheetBinding.inflate(layoutInflater)
        setContentView(b.root)

        xml = File(intent.getStringExtra(EXTRA_XML)!!).readText()
        midiPath = intent.getStringExtra(EXTRA_MIDI)!!
        bpm = intent.getDoubleExtra(EXTRA_BPM, 120.0)
        offset = intent.getDoubleExtra(EXTRA_OFFSET, 0.0)
        b.txtTitle.text = intent.getStringExtra(EXTRA_TITLE) ?: ""
        zoom = prefs.getFloat("zoom", 0.8f)

        b.web.settings.javaScriptEnabled = true
        b.web.webViewClient = WebViewClient()
        b.web.addJavascriptInterface(Bridge(), "Android")
        b.web.loadUrl("file:///android_asset/sheet/index.html")

        b.btnBack.setOnClickListener { finish() }
        b.btnPlay.setOnClickListener { if (player == null) play() else stop() }
        b.btnZoomIn.setOnClickListener { setZoom(zoom + 0.1f) }
        b.btnZoomOut.setOnClickListener { setZoom(zoom - 0.1f) }
        b.btnPlay.isEnabled = false
    }

    private fun setZoom(z: Float) {
        zoom = z.coerceIn(0.4f, 1.6f)
        prefs.edit().putFloat("zoom", zoom).apply()
        b.web.evaluateJavascript(String.format(Locale.US, "setZoom(%.2f)", zoom), null)
    }

    private fun play() {
        try {
            player = MediaPlayer().apply {
                setDataSource(midiPath)
                setOnCompletionListener { stop() }
                prepare()
                start()
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            b.btnPlay.text = getString(R.string.stop_play)
            handler.post(tick)
        } catch (e: Exception) {
            stop()
            Toast.makeText(this, "Hindi ma-play: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stop() {
        handler.removeCallbacks(tick)
        player?.runCatching { stop(); release() }
        player = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.btnPlay.text = getString(R.string.play_short)
        if (ready) b.web.evaluateJavascript("stopCursor()", null)
    }

    override fun onStop() {
        super.onStop()
        stop()
    }

    override fun onDestroy() {
        b.web.destroy()
        super.onDestroy()
    }

    inner class Bridge {
        @JavascriptInterface fun getXml(): String = xml
        @JavascriptInterface fun getBpm(): String = bpm.toString()
        @JavascriptInterface fun getOffset(): String = offset.toString()
        @JavascriptInterface fun getZoom(): String = zoom.toString()
        @JavascriptInterface fun log(msg: String) { Log.d("Key2notesSheet", msg) }
        @JavascriptInterface fun onReady() {
            runOnUiThread { ready = true; b.btnPlay.isEnabled = true }
        }
    }

    companion object {
        const val EXTRA_XML = "xml"
        const val EXTRA_MIDI = "midi"
        const val EXTRA_BPM = "bpm"
        const val EXTRA_OFFSET = "offset"
        const val EXTRA_TITLE = "title"
    }
}
