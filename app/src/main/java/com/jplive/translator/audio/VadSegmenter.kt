package com.jplive.translator.audio

/** Parámetros del VAD (ajustables desde la app para comparar precisión/latencia). */
data class VadConfig(
    /** Probabilidad mínima de voz para empezar una frase (Silero: 0.5 recomendado). */
    val threshold: Float = 0.5f,
    /** Silencio que cierra una frase (pausa natural ~450–600 ms). */
    val pauseMs: Int = 500,
    /** Audio previo que se conserva para no comerse la primera sílaba. */
    val preRollMs: Int = 200,
    /** Silencio que se deja al final de la frase. */
    val postRollMs: Int = 150,
    /** Frases más cortas se acumulan con la siguiente para dar contexto. */
    val minSegmentMs: Int = 1200,
    /** Cuánto se espera a una continuación antes de emitir una frase corta. */
    val shortMergeWaitMs: Int = 1200,
    /** Duración máxima: se corta en el punto de menor probabilidad de voz. */
    val maxSegmentMs: Int = 8000,
    /** Voz mínima para emitir algo (descarta golpes/ruidos sueltos). */
    val minSpeechMs: Int = 250
) {
    companion object {
        const val SAMPLE_RATE = 16_000
    }
}

/**
 * Segmentador de frases basado en un [SpeechDetector] (Silero VAD o energía).
 *
 * - Inicio con 2 tramas de voz seguidas + pre-roll.
 * - Histéresis: dentro de una frase basta con threshold − 0.15 para seguir en "voz".
 * - Cierre tras [VadConfig.pauseMs] de silencio, dejando [VadConfig.postRollMs] de cola.
 * - Frases < [VadConfig.minSegmentMs]: se espera una continuación y se unen.
 * - Límite [VadConfig.maxSegmentMs]: corte en la trama más silenciosa del último segundo;
 *   el resto pasa a la frase siguiente (no se parten palabras).
 *
 * No es thread-safe: llamarlo siempre desde el hilo de captura.
 */
class VadSegmenter(
    private val detector: SpeechDetector,
    private val cfg: VadConfig,
    private val onSegment: (FloatArray) -> Unit
) {
    private class Frame(val pcm: FloatArray, val prob: Float)

    private val n = detector.frameSamples
    private val frameMs = n * 1000 / VadConfig.SAMPLE_RATE           // 32 ms con Silero
    private fun frames(ms: Int) = (ms + frameMs - 1) / frameMs

    private val pauseFrames = frames(cfg.pauseMs)
    private val preRollFrames = frames(cfg.preRollMs)
    private val postRollFrames = frames(cfg.postRollMs)
    private val minFrames = frames(cfg.minSegmentMs)
    private val maxFrames = frames(cfg.maxSegmentMs).coerceAtLeast(minFrames + 4)
    private val shortWaitFrames = frames(cfg.pauseMs + cfg.shortMergeWaitMs)
    private val minSpeechFrames = frames(cfg.minSpeechMs)
    private val searchBackFrames = frames(1000)

    private val pendingSamples = FloatArray(n)
    private var pendingCount = 0

    private val preRoll = ArrayDeque<Frame>()
    private val frames = ArrayList<Frame>(maxFrames + 8)
    private var inSegment = false
    private var onset = 0
    private var silenceRun = 0
    private var speechFrames = 0

    fun reset() {
        detector.reset()
        pendingCount = 0
        preRoll.clear()
        endSegment()
    }

    /** Recibe PCM 16-bit de cualquier tamaño y lo reparte en tramas del detector. */
    fun process(samples: ShortArray, count: Int) {
        var i = 0
        while (i < count) {
            val take = minOf(n - pendingCount, count - i)
            for (k in 0 until take) pendingSamples[pendingCount + k] = samples[i + k] / 32768f
            pendingCount += take
            i += take
            if (pendingCount == n) {
                processFrame(pendingSamples.copyOf())
                pendingCount = 0
            }
        }
    }

    private fun processFrame(pcm: FloatArray) {
        val prob = detector.speechProbability(pcm)
        val frame = Frame(pcm, prob)
        val isSpeech = prob >= if (inSegment) (cfg.threshold - 0.15f) else cfg.threshold

        if (!inSegment) {
            preRoll.addLast(frame)
            while (preRoll.size > preRollFrames + 2) preRoll.removeFirst()
            onset = if (isSpeech) onset + 1 else 0
            if (onset >= 2) {
                inSegment = true
                frames.clear()
                frames.addAll(preRoll)
                preRoll.clear()
                speechFrames = onset
                silenceRun = 0
                onset = 0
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
            // Pausa natural y frase suficientemente larga → emitir.
            silenceRun >= pauseFrames && len - silenceRun >= minFrames -> emitAndEnd()
            // Frase corta: se espera una posible continuación; si no llega, se emite igual.
            silenceRun >= shortWaitFrames -> {
                if (speechFrames >= minSpeechFrames) emitAndEnd() else endSegment()
            }
        }
    }

    private fun emitAndEnd() {
        val keep = frames.size - (silenceRun - postRollFrames).coerceAtLeast(0)
        emit(keep)
        endSegment()
    }

    private fun cutAtQuietestPoint() {
        val from = (frames.size - searchBackFrames).coerceAtLeast(minFrames)
        var cut = frames.size
        var best = Float.MAX_VALUE
        for (i in from until frames.size) {
            if (frames[i].prob < best) {
                best = frames[i].prob
                cut = i + 1
            }
        }
        emit(cut)
        val rest = ArrayList(frames.subList(cut, frames.size))
        frames.clear()
        frames.addAll(rest)
        speechFrames = rest.count { it.prob >= cfg.threshold - 0.15f }
        silenceRun = 0
        if (frames.isEmpty()) endSegment()
    }

    private fun emit(count: Int) {
        val c = count.coerceIn(0, frames.size)
        if (c == 0) return
        val out = FloatArray(c * n)
        for (i in 0 until c) System.arraycopy(frames[i].pcm, 0, out, i * n, n)
        onSegment(out)
    }

    private fun endSegment() {
        frames.clear()
        inSegment = false
        speechFrames = 0
        silenceRun = 0
        onset = 0
    }
}
