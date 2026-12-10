package com.libraknows.key2notes.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread
import kotlin.math.abs

/** Records mono 16-bit audio from the mic, keeps it in memory and can save it as WAV. */
class Recorder(
    private val onLevel: (level: Float, seconds: Float) -> Unit,
    private val onAutoStop: () -> Unit,
) {
    val sampleRate = 44100
    private val samples = FloatBuilder(sampleRate * 60)
    @Volatile private var running = false
    private var worker: Thread? = null

    val isRecording get() = running

    @SuppressLint("MissingPermission") // checked by the caller
    fun start() {
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            (minBuf * 4).coerceAtLeast(8192),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Hindi mabuksan ang mikropono.")
        }
        running = true
        record.startRecording()
        worker = thread(name = "recorder") {
            val buf = ShortArray(2048)
            try {
                while (running) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var peak = 0
                    synchronized(samples) {
                        for (i in 0 until n) {
                            samples.add(buf[i] / 32768f)
                            peak = maxOf(peak, abs(buf[i].toInt()))
                        }
                    }
                    val secs = samples.size.toFloat() / sampleRate
                    onLevel(peak / 32768f, secs)
                    if (secs >= AudioDecoder.MAX_SECONDS) {
                        running = false
                        onAutoStop()
                    }
                }
            } finally {
                record.stop()
                record.release()
            }
        }
    }

    /** Stops recording and returns the recorded samples. */
    fun stop(): FloatArray {
        running = false
        worker?.join()
        worker = null
        return synchronized(samples) { samples.toArray() }
    }

    companion object {
        fun writeWav(file: File, samples: FloatArray, sampleRate: Int) {
            RandomAccessFile(file, "rw").use { f ->
                f.setLength(0)
                val dataLen = samples.size * 2
                val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
                header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                    .putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
                header.put("data".toByteArray()).putInt(dataLen)
                f.write(header.array())
                val bytes = java.nio.ByteBuffer.allocate(dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (s in samples) bytes.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                f.write(bytes.array())
            }
        }
    }
}
