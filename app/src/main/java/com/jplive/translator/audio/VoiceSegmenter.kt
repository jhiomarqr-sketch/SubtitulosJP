package com.jplive.translator.audio

import kotlin.math.max
import kotlin.math.sqrt

/**
 * VAD por energía (RMS) con umbral adaptativo al ruido de fondo.
 *
 * Segmenta el flujo en frases de 1.5–5 s:
 *  - Inicio: 2 tramas seguidas de voz (40 ms) + 200 ms de pre-roll para no comerse
 *    la primera sílaba.
 *  - Fin: ≥ 450 ms de silencio y duración ≥ 1.5 s.
 *  - Frase corta (< 1.5 s): se espera hasta 1 s de silencio por si continúa; si no,
 *    se emite igual cuando hay al menos 300 ms de voz (p. ej. 「はい」).
 *  - Límite de 5 s: se corta en la trama de menor energía de los últimos 800 ms
 *    para no partir palabras; el resto pasa al siguiente segmento.
 *
 * Trabaja con tramas de 20 ms (320 muestras a 16 kHz). No es thread-safe:
 * llamarlo siempre desde el mismo hilo de captura.
 */
class VoiceSegmenter(
    maxSegmentMs: Int = 5000,
    private val onSegment: (FloatArray) -> Unit
) {
    // Frases más largas = más contexto para Whisper y el traductor (modo precisión: 8 s).
    private val maxFrames = (maxSegmentMs / FRAME_MS).coerceAtLeast(MIN_FRAMES + 10)


    private class Frame(val pcm: FloatArray, val rms: Float)

    private val preRoll = ArrayDeque<Frame>()
    private val frames = ArrayList<Frame>(maxFrames + 8)
    private var inSegment = false
    private var onsetCount = 0
    private var silenceRun = 0
    private var speechFrames = 0
    private var noiseFloor = 0.004f

    fun reset() {
        preRoll.clear()
        frames.clear()
        inSegment = false
        onsetCount = 0
        silenceRun = 0
        speechFrames = 0
    }

    fun process(samples: ShortArray, count: Int) {
        var offset = 0
        while (offset + FRAME_SAMPLES <= count) {
            processFrame(samples, offset)
            offset += FRAME_SAMPLES
        }
    }

    private fun processFrame(src: ShortArray, offset: Int) {
        val pcm = FloatArray(FRAME_SAMPLES)
        var sum = 0.0
        for (i in 0 until FRAME_SAMPLES) {
            val v = src[offset + i] / 32768f
            pcm[i] = v
            sum += v * v
        }
        val rms = sqrt(sum / FRAME_SAMPLES).toFloat()
        val frame = Frame(pcm, rms)

        val startThreshold = max(ABS_MIN_RMS, noiseFloor * START_FACTOR)
        // Histéresis: dentro de una frase se usa un umbral más bajo para no cortar finales suaves.
        val keepThreshold = max(ABS_MIN_RMS * 0.7f, noiseFloor * KEEP_FACTOR)
        val isSpeech = rms > (if (inSegment) keepThreshold else startThreshold)

        if (!isSpeech) {
            noiseFloor = (noiseFloor * 0.97f + rms * 0.03f).coerceIn(0.0005f, 0.05f)
        }

        if (!inSegment) {
            preRoll.addLast(frame)
            while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
            onsetCount = if (isSpeech) onsetCount + 1 else 0
            if (onsetCount >= ONSET_FRAMES) {
                inSegment = true
                frames.clear()
                frames.addAll(preRoll)
                preRoll.clear()
                speechFrames = onsetCount
                silenceRun = 0
                onsetCount = 0
            }
            return
        }

        frames.add(frame)
        if (isSpeech) {
            speechFrames++
            silenceRun = 0
        } else {
            silenceRun++
        }

        val len = frames.size
        when {
            len >= maxFrames -> cutAtQuietestPoint()
            silenceRun >= END_SILENCE_FRAMES && len >= MIN_FRAMES -> {
                emit(len - (silenceRun - TAIL_KEEP_FRAMES).coerceAtLeast(0))
                endSegment()
            }
            silenceRun >= MAX_WAIT_SILENCE_FRAMES -> {
                if (speechFrames >= MIN_SPEECH_FRAMES) {
                    emit(len - (silenceRun - TAIL_KEEP_FRAMES).coerceAtLeast(0))
                }
                endSegment()
            }
        }
    }

    private fun cutAtQuietestPoint() {
        val searchFrom = (frames.size - SEARCH_BACK_FRAMES).coerceAtLeast(MIN_FRAMES)
        var cut = frames.size
        var minRms = Float.MAX_VALUE
        for (i in searchFrom until frames.size) {
            if (frames[i].rms < minRms) {
                minRms = frames[i].rms
                cut = i + 1
            }
        }
        emit(cut)
        // El resto se convierte en el inicio del siguiente segmento.
        val remainder = ArrayList(frames.subList(cut, frames.size))
        frames.clear()
        frames.addAll(remainder)
        speechFrames = remainder.count { it.rms > noiseFloor * KEEP_FACTOR }
        silenceRun = 0
        if (frames.isEmpty()) endSegment()
    }

    private fun emit(frameCount: Int) {
        val n = frameCount.coerceIn(0, frames.size)
        if (n == 0) return
        val out = FloatArray(n * FRAME_SAMPLES)
        for (i in 0 until n) {
            System.arraycopy(frames[i].pcm, 0, out, i * FRAME_SAMPLES, FRAME_SAMPLES)
        }
        onSegment(out)
    }

    private fun endSegment() {
        frames.clear()
        inSegment = false
        speechFrames = 0
        silenceRun = 0
        onsetCount = 0
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_MS = 20
        const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000      // 320

        private const val MIN_FRAMES = 1500 / FRAME_MS                // 1.5 s
        private const val END_SILENCE_FRAMES = 450 / FRAME_MS + 1     // ~450 ms
        private const val MAX_WAIT_SILENCE_FRAMES = 1000 / FRAME_MS   // 1 s
        private const val MIN_SPEECH_FRAMES = 300 / FRAME_MS          // 300 ms
        private const val PRE_ROLL_FRAMES = 200 / FRAME_MS            // 200 ms
        private const val TAIL_KEEP_FRAMES = 150 / FRAME_MS           // 150 ms de cola
        private const val SEARCH_BACK_FRAMES = 800 / FRAME_MS         // 800 ms
        private const val ONSET_FRAMES = 2

        private const val ABS_MIN_RMS = 0.008f
        private const val START_FACTOR = 3.0f
        private const val KEEP_FACTOR = 2.0f
    }
}
