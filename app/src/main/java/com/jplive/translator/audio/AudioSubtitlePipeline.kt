package com.jplive.translator.audio

import android.Manifest
import android.media.projection.MediaProjection
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresPermission
import com.jplive.translator.engine.AsrEngine
import com.jplive.translator.engine.Disfluency
import com.jplive.translator.engine.HistoryLine
import com.jplive.translator.engine.Onomatopoeia
import com.jplive.translator.engine.TranslationEngine
import com.jplive.translator.overlay.SubtitleOverlay
import com.jplive.translator.util.AppState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Módulo B: audio interno → VAD (Silero) → ASR (Whisper) → traducción → subtítulo.
 *
 * Con un traductor preciso (LLM) se trabaja en dos etapas EN PARALELO:
 *   1. ASR transcribe → se muestra al instante la traducción rápida (ML Kit),
 *      en gris/cursiva como provisional.
 *   2. El LLM traduce la misma frase con las 2–3 frases anteriores como contexto
 *      y sustituye la provisional.
 */
class AudioSubtitlePipeline(
    private val scope: CoroutineScope,
    projection: MediaProjection,
    private val detector: SpeechDetector,
    vadConfig: VadConfig,
    private val asr: AsrEngine,
    private val quick: TranslationEngine,
    private val precise: TranslationEngine?,
    private val subtitles: SubtitleOverlay,
    private val preciseAsr: Boolean,
    /** true = ocultar frases que solo son sonidos (risas, suspiros…); false = describirlas. */
    private val hideSounds: Boolean,
    /** Quitar tartamudeos/muletillas y descartar frases que solo son balbuceo. */
    private val ignoreBabble: Boolean,
    /** Avisos no fatales (p. ej. "el modelo es demasiado lento para tiempo real"). */
    private val onWarning: (String) -> Unit,
    private val onFatalError: (String) -> Unit
) {
    private class RefineJob(val lineId: Long, val japanese: String, val quick: String, val asrStats: String)

    private val capture = InternalAudioCapture(projection)
    private val segments = Channel<FloatArray>(capacity = QUEUE_CAPACITY)
    private val refineQueue = Channel<RefineJob>(capacity = Channel.UNLIMITED)
    private val pending = AtomicInteger(0)
    private val refinePending = AtomicInteger(0)

    private val segmenter = VadSegmenter(detector, vadConfig) { pcm ->
        if (segments.trySend(pcm).isSuccess) publishPending(pending.incrementAndGet())
    }

    /** Últimas frases ya traducidas (contexto para el LLM). Solo se usa desde el hilo del LLM. */
    private val history = ArrayDeque<HistoryLine>()
    private var lastJapanese = ""

    /** Media móvil de (tiempo de ASR / duración del audio). > 1 = no da abasto. */
    private var rtf = 0f
    private var rtfSamples = 0
    private var warnedSlow = false
    private var captureJob: Job? = null
    private var asrJob: Job? = null
    private var refineJob: Job? = null

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start() {
        if (captureJob != null) return
        captureJob = scope.launch(Dispatchers.IO) {
            try {
                capture.run { buf, n ->
                    if (AppState.paused.value) segmenter.reset() else segmenter.process(buf, n)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Captura de audio detenida", e)
                withContext(Dispatchers.Main) {
                    onFatalError("No se pudo capturar el audio interno: ${e.message}")
                }
            }
        }
        asrJob = scope.launch(Dispatchers.Default) { asrLoop() }
        precise?.let { engine -> refineJob = scope.launch(Dispatchers.Default) { refineLoop(engine) } }
    }

    private suspend fun asrLoop() {
        for (first in segments) {
            // Si hay frases esperando, se transcriben JUNTAS en una sola pasada (hasta ~10 s):
            // menos sobrecarga por llamada, más contexto y la cola se vacía mucho antes.
            var merged = 1
            var pcm = first
            while (pcm.size < MERGE_MAX_SAMPLES) {
                val next = segments.tryReceive().getOrNull() ?: break
                pcm = concat(pcm, next)
                merged++
                pending.decrementAndGet()
            }
            if (AppState.paused.value) {
                publishPending(pending.decrementAndGet())
                continue
            }
            val audioSec = pcm.size / VadConfig.SAMPLE_RATE.toFloat()
            // Muy atrasado: se descartan los fragmentos cortos (suelen ser balbuceos/ruido).
            if (pending.get() > DROP_SHORT_BACKLOG && audioSec < 1.5f) {
                publishPending(pending.decrementAndGet())
                continue
            }
            // Solo hay precisión extra si no hay nada esperando detrás (prioridad: ir en vivo).
            val usePrecise = preciseAsr && pending.get() <= 1
            val t0 = SystemClock.elapsedRealtime()
            val rawJa = try {
                asr.transcribe(pcm, lastJapanese.ifEmpty { null }, usePrecise)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Transcripción fallida", e)
                ""
            }
            val tAsr = SystemClock.elapsedRealtime() - t0
            trackSpeed(tAsr / 1000f, audioSec)
            val ja = if (ignoreBabble) Disfluency.clean(rawJa) else rawJa
            if (ja.isBlank() || ja == lastJapanese) {
                publishPending(pending.decrementAndGet())
                continue
            }
            lastJapanese = ja

            // Solo sonidos vocales (「ふふっ」「はぁ」「あぁっ」): no se traducen literalmente.
            if (Onomatopoeia.isOnlySound(ja)) {
                val left = pending.decrementAndGet()
                val desc = Onomatopoeia.describe(ja)
                val isBabble = desc == "(murmura)" || desc == "(exclama)" || desc == "¿Mm?"
                withContext(Dispatchers.Main) {
                    subtitles.setPending(left)
                    if (!hideSounds && !(ignoreBabble && isBabble)) subtitles.addLine(ja, desc)
                }
                continue
            }

            val t1 = SystemClock.elapsedRealtime()
            val fast = quick.translate(ja)
            val tQuick = SystemClock.elapsedRealtime() - t1
            val asrStats = String.format(
                Locale.US, "audio %.1fs · ASR %.1fs%s · rápida %.1fs",
                audioSec, tAsr / 1000f, if (usePrecise) " (preciso)" else "", tQuick / 1000f
            )

            val left = pending.decrementAndGet()
            val willRefine = precise != null
            val id = withContext(Dispatchers.Main) {
                subtitles.setPending(left)
                subtitles.addLine(ja, fast, refining = willRefine, stats = asrStats)
            }
            if (willRefine) {
                refinePending.incrementAndGet()
                refineQueue.trySend(RefineJob(id, ja, fast, asrStats))
            } else {
                remember(ja, fast)
            }
        }
    }

    private suspend fun refineLoop(engine: TranslationEngine) {
        for (job in refineQueue) {
            val backlog = refinePending.decrementAndGet()
            // Prioridad al reconocimiento en vivo: si Whisper tiene frases esperando,
            // o si hay mucho atraso de refinado, se mantiene la traducción rápida.
            if (backlog >= MAX_REFINE_BACKLOG || pending.get() >= 2 || AppState.paused.value) {
                remember(job.japanese, job.quick)
                withContext(Dispatchers.Main) { subtitles.refineLine(job.lineId, null) }
                continue
            }
            val t0 = SystemClock.elapsedRealtime()
            val es = try {
                engine.translate(job.japanese, synchronized(history) { history.toList() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Traducción precisa fallida", e)
                ""
            }
            val tLlm = (SystemClock.elapsedRealtime() - t0) / 1000f
            remember(job.japanese, es.ifBlank { job.quick })
            val stats = job.asrStats + String.format(Locale.US, " · precisa %.1fs", tLlm)
            withContext(Dispatchers.Main) { subtitles.refineLine(job.lineId, es.ifBlank { null }, stats) }
        }
    }

    private fun concat(a: FloatArray, b: FloatArray): FloatArray {
        // 150 ms de silencio entre frases para que Whisper note la pausa.
        val gap = VadConfig.SAMPLE_RATE * 150 / 1000
        val out = FloatArray(a.size + gap + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size + gap, b.size)
        return out
    }

    private fun trackSpeed(asrSec: Float, audioSec: Float) {
        if (audioSec <= 0.3f) return
        val r = asrSec / audioSec
        rtf = if (rtfSamples == 0) r else rtf * 0.7f + r * 0.3f
        rtfSamples++
        if (!warnedSlow && rtfSamples >= 5 && rtf > 0.9f) {
            warnedSlow = true
            scope.launch(Dispatchers.Main) {
                onWarning(
                    "El modelo de voz (${asr.name}) tarda más que el audio: los subtítulos " +
                        "se atrasarán. Prueba ggml-small-q5_1 o desactiva el Modo precisión."
                )
            }
        }
    }

    private fun remember(ja: String, es: String) {
        synchronized(history) {
            history.addLast(HistoryLine(ja, es))
            while (history.size > 3) history.removeFirst()
        }
    }

    private fun publishPending(count: Int) {
        scope.launch(Dispatchers.Main) { subtitles.setPending(count.coerceAtLeast(0)) }
    }

    fun stop() {
        val cj = captureJob
        captureJob = null
        if (cj == null) {
            detector.close()
        } else {
            // El detector (ONNX) se libera cuando el hilo de captura termina de usarlo.
            cj.invokeOnCompletion { detector.close() }
            cj.cancel()
        }
        asr.abort()
        asrJob?.cancel()
        asrJob = null
        refineJob?.cancel()
        refineJob = null
        segments.close()
        refineQueue.close()
        subtitles.clear()
    }

    private companion object {
        const val TAG = "AudioSubtitles"
        const val QUEUE_CAPACITY = 8
        const val DROP_SHORT_BACKLOG = 4
        const val MERGE_MAX_SAMPLES = VadConfig.SAMPLE_RATE * 10
        const val MAX_REFINE_BACKLOG = 3
    }
}
