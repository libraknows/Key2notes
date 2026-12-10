package com.libraknows.key2notes.transcribe

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

enum class EngineType { PIANO, BASIC_PITCH }

/** A transcription model: mono audio at [sampleRate] in, notes out. */
interface Engine : AutoCloseable {
    val sampleRate: Int
    /** True if note amplitudes are model confidence (so weak ones can be filtered). */
    val amplitudeIsConfidence: Boolean
    fun transcribe(audio: FloatArray, sensitivity: Float, onProgress: (Float) -> Unit): List<NoteEvent>
}

/** Memory-maps a model from assets (stored uncompressed), so big models don't fill the heap. */
fun mapAsset(context: Context, name: String): MappedByteBuffer {
    context.assets.openFd(name).use { fd ->
        FileInputStream(fd.fileDescriptor).use { stream ->
            return stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }
}

class BasicPitchEngine(context: Context) : Engine {
    private val model = BasicPitch(context)
    override val sampleRate = NoteExtractor.SAMPLE_RATE
    override val amplitudeIsConfidence = true

    override fun transcribe(audio: FloatArray, sensitivity: Float, onProgress: (Float) -> Unit): List<NoteEvent> {
        val out = model.predict(audio, onProgress)
        return NoteExtractor.extract(
            out.notes, out.onsets,
            onsetThresh = 0.8f - 0.4f * sensitivity,
            frameThresh = 0.5f - 0.25f * sensitivity,
            melodiaTrick = false, // notes without a clear onset were the main source of extra notes
        )
    }

    override fun close() = model.close()
}

/** Google Magenta's Onsets and Frames piano model (Apache 2.0). */
class OnsetsFramesEngine(context: Context) : Engine {
    private val interpreter = Interpreter(mapAsset(context, MODEL_FILE), Interpreter.Options().setNumThreads(4))
    override val sampleRate = 16000
    override val amplitudeIsConfidence = false

    private val windowLen = interpreter.getInputTensor(0).shape().fold(1) { a, b -> a * b } // 17920
    private val outFrames: Int
    private var iFrame = 0
    private var iOnset = 1
    private var iOffset = 2
    private var iVel = 3

    init {
        outFrames = interpreter.getOutputTensor(0).shape()[1] // 32
        for (i in 0 until interpreter.outputTensorCount) {
            val name = interpreter.getOutputTensor(i).name()
            when {
                name.contains("frame") -> iFrame = i
                name.contains("onset") -> iOnset = i
                name.contains("offset") -> iOffset = i
                name.contains("velocity") -> iVel = i
            }
        }
    }

    override fun transcribe(audio: FloatArray, sensitivity: Float, onProgress: (Float) -> Unit): List<NoteEvent> {
        val hop = 512
        val keep = outFrames / 2            // use only the 16 middle frames of each window
        val edge = (outFrames - keep) / 2   // 8 frames trimmed each side
        val pad = edge * hop
        val totalFrames = (audio.size + hop - 1) / hop
        val nWindows = (totalFrames + keep - 1) / keep

        val frame = Array(nWindows * keep) { FloatArray(88) }
        val onset = Array(nWindows * keep) { FloatArray(88) }
        val offset = Array(nWindows * keep) { FloatArray(88) }
        val vel = Array(nWindows * keep) { FloatArray(88) }

        val input = FloatArray(windowLen)
        val outs = HashMap<Int, Any>()
        for (i in 0 until interpreter.outputTensorCount) outs[i] = Array(1) { Array(outFrames) { FloatArray(88) } }

        for (w in 0 until nWindows) {
            val start = w * keep * hop - pad
            for (i in 0 until windowLen) {
                val idx = start + i
                input[i] = if (idx >= 0 && idx < audio.size) audio[idx] else 0f
            }
            interpreter.runForMultipleInputsOutputs(arrayOf<Any>(input), outs)
            @Suppress("UNCHECKED_CAST")
            fun get(i: Int) = (outs[i] as Array<Array<FloatArray>>)[0]
            val f = get(iFrame); val o = get(iOnset); val off = get(iOffset); val v = get(iVel)
            for (k in 0 until keep) {
                val g = w * keep + k
                f[edge + k].copyInto(frame[g]); o[edge + k].copyInto(onset[g])
                off[edge + k].copyInto(offset[g]); v[edge + k].copyInto(vel[g])
            }
            onProgress((w + 1).toFloat() / nWindows)
        }
        val n = totalFrames.coerceAtMost(frame.size)
        return OnsetsFramesDecoder.decode(
            frame.copyOf(n).requireNoNulls(), onset.copyOf(n).requireNoNulls(),
            offset.copyOf(n).requireNoNulls(), vel.copyOf(n).requireNoNulls(), sensitivity,
        )
    }

    override fun close() = interpreter.close()

    companion object {
        const val MODEL_FILE = "onsets_frames_wavinput.tflite"
    }
}
