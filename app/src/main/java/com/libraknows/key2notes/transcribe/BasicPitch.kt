package com.libraknows.key2notes.transcribe

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * Runs Spotify's Basic Pitch model (nmp.tflite, Apache 2.0) fully on-device.
 * Input: mono audio at 22050 Hz. Output: note list.
 */
class BasicPitch(context: Context) : AutoCloseable {
    private val interpreter: Interpreter
    private val signatureKey: String?
    private val inputName: String?
    private val outputNames: List<String>

    init {
        val bytes = context.assets.open(MODEL_FILE).use { it.readBytes() }
        val model = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        model.put(bytes); model.rewind()
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(4))

        val keys = runCatching { interpreter.signatureKeys }.getOrNull() ?: emptyArray()
        if (keys.isNotEmpty()) {
            val key: String = keys[0]
            signatureKey = key
            inputName = interpreter.getSignatureInputs(key)[0]
            outputNames = interpreter.getSignatureOutputs(key).toList()
        } else {
            signatureKey = null; inputName = null; outputNames = emptyList()
        }
    }

    /** Raw model output for the whole recording, [frames][88] each. */
    class Output(val notes: Array<FloatArray>, val onsets: Array<FloatArray>)

    fun predict(audio22k: FloatArray, onProgress: (Float) -> Unit): Output {
        val nSamples = NoteExtractor.AUDIO_N_SAMPLES
        val overlapLen = N_OVERLAP_FRAMES * NoteExtractor.FFT_HOP
        val hop = nSamples - overlapLen
        val padded = FloatArray(overlapLen / 2 + audio22k.size)
        System.arraycopy(audio22k, 0, padded, overlapLen / 2, audio22k.size)

        val nWindows = (padded.size + hop - 1) / hop
        val noteFrames = ArrayList<FloatArray>()
        val onsetFrames = ArrayList<FloatArray>()
        val nOlap = N_OVERLAP_FRAMES / 2

        val input = Array(1) { Array(nSamples) { FloatArray(1) } }
        for (w in 0 until nWindows) {
            val start = w * hop
            for (i in 0 until nSamples) {
                val idx = start + i
                input[0][i][0] = if (idx < padded.size) padded[idx] else 0f
            }
            val (note, onset) = runWindow(input)
            for (t in nOlap until note.size - nOlap) {
                noteFrames.add(note[t]); onsetFrames.add(onset[t])
            }
            onProgress((w + 1).toFloat() / nWindows)
        }

        val nOriginal = floor(audio22k.size * (NoteExtractor.ANNOTATIONS_FPS.toDouble() / NoteExtractor.SAMPLE_RATE)).toInt()
            .coerceAtMost(noteFrames.size)
        return Output(
            Array(nOriginal) { noteFrames[it] },
            Array(nOriginal) { onsetFrames[it] },
        )
    }

    private fun runWindow(input: Array<Array<FloatArray>>): Pair<Array<FloatArray>, Array<FloatArray>> {
        if (signatureKey != null && inputName != null) {
            val outs = HashMap<String, Any>()
            val shapes = HashMap<String, IntArray>()
            for (name in outputNames) {
                val shape = interpreter.getOutputTensorFromSignature(name, signatureKey).shape()
                shapes[name] = shape
                outs[name] = Array(1) { Array(shape[1]) { FloatArray(shape[2]) } }
            }
            interpreter.runSignature(mapOf(inputName to input), outs, signatureKey)
            @Suppress("UNCHECKED_CAST")
            fun get(n: String) = (outs[n] as Array<Array<FloatArray>>)[0]

            val noteName = outputNames.firstOrNull { it.contains("note", true) }
            val onsetName = outputNames.firstOrNull { it.contains("onset", true) }
            if (noteName != null && onsetName != null) return get(noteName) to get(onsetName)
            // Fallback: the two 88-wide outputs in name order are (note, onset).
            val pitched = outputNames.filter { shapes[it]!![2] == NoteExtractor.N_PITCHES }.sorted()
            return get(pitched[0]) to get(pitched[1])
        }

        // No signature in the model: use raw output tensors.
        val outs = HashMap<Int, Any>()
        val pitched = ArrayList<Pair<Int, String>>()
        for (i in 0 until interpreter.outputTensorCount) {
            val t = interpreter.getOutputTensor(i)
            val shape = t.shape()
            outs[i] = Array(1) { Array(shape[1]) { FloatArray(shape[2]) } }
            if (shape[2] == NoteExtractor.N_PITCHES) pitched.add(i to t.name())
        }
        interpreter.runForMultipleInputsOutputs(arrayOf<Any>(input), outs)
        @Suppress("UNCHECKED_CAST")
        fun get(i: Int) = (outs[i] as Array<Array<FloatArray>>)[0]
        val note = pitched.firstOrNull { it.second.contains("note", true) } ?: pitched[0]
        val onset = pitched.firstOrNull { it.second.contains("onset", true) } ?: pitched[1]
        return get(note.first) to get(onset.first)
    }

    override fun close() = interpreter.close()

    companion object {
        const val MODEL_FILE = "nmp.tflite"
        private const val N_OVERLAP_FRAMES = 30
    }
}
