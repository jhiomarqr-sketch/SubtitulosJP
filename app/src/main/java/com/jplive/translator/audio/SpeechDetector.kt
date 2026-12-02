package com.jplive.translator.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.Closeable
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.max
import kotlin.math.sqrt

/** Detector de voz por tramas: devuelve la probabilidad (0..1) de que haya habla. */
interface SpeechDetector : Closeable {
    /** Muestras por trama que espera [speechProbability]. */
    val frameSamples: Int
    val name: String
    fun speechProbability(frame: FloatArray): Float
    fun reset()
}

/**
 * Silero VAD v5 (ONNX, ~2 MB, incluido en assets) ejecutado con ONNX Runtime.
 * Tramas de 512 muestras (32 ms) a 16 kHz + 64 muestras de contexto previo.
 * Distingue voz de música/efectos mucho mejor que un umbral de energía.
 */
class SileroSpeechDetector private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession
) : SpeechDetector {

    override val frameSamples = 512
    override val name = "Silero VAD"

    private val contextSize = 64
    private val input = FloatArray(contextSize + frameSamples)
    private var state = FloatArray(2 * 1 * 128)
    private val srTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(16_000L)), longArrayOf())

    override fun speechProbability(frame: FloatArray): Float {
        // [contexto(64) | trama(512)]
        System.arraycopy(frame, 0, input, contextSize, frameSamples)
        val inT = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong()))
        val stT = OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128))
        try {
            session.run(mapOf("input" to inT, "state" to stT, "sr" to srTensor)).use { res ->
                @Suppress("UNCHECKED_CAST")
                val prob = (res.get(0).value as Array<FloatArray>)[0][0]
                val newState = (res.get(1) as OnnxTensor).floatBuffer
                val copy = FloatArray(state.size)
                newState.get(copy)
                state = copy
                // El contexto de la siguiente trama son las últimas 64 muestras de esta.
                System.arraycopy(input, input.size - contextSize, input, 0, contextSize)
                return prob
            }
        } finally {
            inT.close()
            stT.close()
        }
    }

    override fun reset() {
        state = FloatArray(state.size)
        input.fill(0f)
    }

    override fun close() {
        try {
            srTensor.close()
            session.close()
        } catch (e: Exception) {
            Log.w(TAG, "close", e)
        }
    }

    companion object {
        private const val TAG = "SileroVAD"
        private const val ASSET = "silero_vad.onnx"

        /** Carga el modelo de assets. Devuelve null si ONNX Runtime falla. */
        fun create(context: Context): SileroSpeechDetector? = try {
            val bytes = context.assets.open(ASSET).use { it.readBytes() }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            SileroSpeechDetector(env, env.createSession(bytes, opts))
        } catch (e: Throwable) {
            Log.e(TAG, "No se pudo iniciar Silero VAD, se usará el VAD por energía", e)
            null
        }
    }
}

/**
 * Respaldo sin red neuronal: energía RMS con umbral adaptativo al ruido de fondo,
 * convertida a una "probabilidad" 0..1 comparable con Silero.
 */
class RmsSpeechDetector : SpeechDetector {
    override val frameSamples = 512
    override val name = "Energía (RMS)"
    private var noiseFloor = 0.004f

    override fun speechProbability(frame: FloatArray): Float {
        var sum = 0.0
        for (v in frame) sum += v * v
        val rms = sqrt(sum / frame.size).toFloat()
        val ratio = rms / max(noiseFloor, 0.0025f)
        if (ratio < 2f) noiseFloor = (noiseFloor * 0.97f + rms * 0.03f).coerceIn(0.0005f, 0.05f)
        // ratio 1.5 → ~0.2 ; ratio 3 → ~0.6 ; ratio ≥ 5 → ~1
        return ((ratio - 1f) / 4f).coerceIn(0f, 1f)
    }

    override fun reset() {
        noiseFloor = 0.004f
    }

    override fun close() = Unit
}
