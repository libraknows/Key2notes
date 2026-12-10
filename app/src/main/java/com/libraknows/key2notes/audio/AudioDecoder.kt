package com.libraknows.key2notes.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder

class DecodedAudio(val samples: FloatArray, val sampleRate: Int, val wasStereo: Boolean = false)

/** Decodes any audio file Android supports (mp3, m4a, wav, ogg, flac...) to mono float PCM. */
object AudioDecoder {
    const val MAX_SECONDS = 6 * 60

    /**
     * @param reduceVocals for stereo files: removes what's in the center (usually the singer)
     *   while keeping the low end (bass), i.e. side + low-passed mid.
     */
    fun decode(context: Context, uri: Uri, reduceVocals: Boolean = false, onProgress: (Float) -> Unit = {}): DecodedAudio {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        try {
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i; format = f; break
                }
            }
            if (trackIndex < 0 || format == null) throw IllegalArgumentException("Walang audio sa file na ito.")
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmFloat = false

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val out = FloatBuilder(sampleRate * 30)
            var wasStereo = false
            var lp: Biquad? = null
            fun mix(l: Float, r: Float): Float {
                if (!reduceVocals) return (l + r) * 0.5f
                val f = lp ?: Biquad.lowPass(sampleRate, 160.0).also { lp = it }
                return (l - r) * 0.5f + f.process((l + r) * 0.5f)
            }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            try {
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)!!
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val t = extractor.sampleTime
                                codec.queueInputBuffer(inIdx, 0, size, t, 0)
                                extractor.advance()
                                if (durationUs > 0) onProgress((t.toFloat() / durationUs).coerceIn(0f, 1f))
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = codec.outputFormat
                            sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            pcmFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        }
                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)!!
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            buf.order(ByteOrder.nativeOrder())
                            if (channels >= 2) wasStereo = true
                            val frameVals = FloatArray(channels)
                            val fb = if (pcmFloat) buf.asFloatBuffer() else null
                            val sb = if (pcmFloat) null else buf.asShortBuffer()
                            val frames = (fb?.remaining() ?: sb!!.remaining()) / channels
                            for (i in 0 until frames) {
                                for (c in 0 until channels) frameVals[c] = fb?.get() ?: (sb!!.get() / 32768f)
                                if (channels >= 2) out.add(mix(frameVals[0], frameVals[1]))
                                else out.add(frameVals[0])
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                            if (out.size > sampleRate.toLong() * MAX_SECONDS) outputDone = true
                        }
                    }
                }
            } finally {
                codec.stop(); codec.release()
            }
            onProgress(1f)
            val samples = out.toArray()
            if (reduceVocals) normalize(samples)
            return DecodedAudio(samples, sampleRate, wasStereo)
        } finally {
            extractor.release()
        }
    }
}

private fun normalize(x: FloatArray) {
    var peak = 0f
    for (v in x) peak = maxOf(peak, kotlin.math.abs(v))
    if (peak > 1e-4f) { val g = 0.9f / peak; for (i in x.indices) x[i] *= g }
}

/** Simple RBJ biquad filter. */
class Biquad(private val b0: Double, private val b1: Double, private val b2: Double, private val a1: Double, private val a2: Double) {
    private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0

    fun process(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x.toDouble(); y2 = y1; y1 = y
        return y.toFloat()
    }

    companion object {
        fun lowPass(sampleRate: Int, freq: Double, q: Double = 0.707): Biquad {
            val w = 2 * Math.PI * freq / sampleRate
            val alpha = Math.sin(w) / (2 * q)
            val cosw = Math.cos(w)
            val a0 = 1 + alpha
            return Biquad((1 - cosw) / 2 / a0, (1 - cosw) / a0, (1 - cosw) / 2 / a0, -2 * cosw / a0, (1 - alpha) / a0)
        }
    }
}

/** Growable float array. */
class FloatBuilder(initial: Int = 1 shl 16) {
    private var data = FloatArray(initial.coerceAtLeast(16))
    var size = 0
        private set

    fun add(v: Float) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }

    fun toArray(): FloatArray = data.copyOf(size)
}
