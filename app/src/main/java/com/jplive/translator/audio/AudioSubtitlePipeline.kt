package com.jplive.translator.audio

import android.Manifest
import android.media.projection.MediaProjection
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresPermission
import com.jplive.translator.engine.AsrEngine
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
        for (pcm in segments) {
            if (AppState.paused.value) {
                publishPending(pending.decrementAndGet())
                continue
            }
            // Si se acumulan frases, ASR en modo rápido para ponerse al día.
            val usePrecise = preciseAsr && pending.get() <= CATCH_UP_THRESHOLD
            val t0 = SystemClock.elapsedRealtime()
            val ja = try {
                asr.transcribe(pcm, lastJapanese.ifEmpty { null }, usePrecise)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Transcripción fallida", e)
                ""
            }
            val tAsr = SystemClock.elapsedRealtime() - t0
            if (ja.isBlank() || ja == lastJapanese) {
                publishPending(pending.decrementAndGet())
                continue
            }
            lastJapanese = ja

            // Solo sonidos vocales (「ふふっ」「はぁ」「あぁっ」): no se traducen literalmente.
            if (Onomatopoeia.isOnlySound(ja)) {
                val left = pending.decrementAndGet()
                withContext(Dispatchers.Main) {
                    subtitles.setPending(left)
                    if (!hideSounds) subtitles.addLine(ja, Onomatopoeia.describe(ja))
                }
                continue
            }

            val t1 = SystemClock.elapsedRealtime()
            val fast = quick.translate(ja)
            val tQuick = SystemClock.elapsedRealtime() - t1
            val audioSec = pcm.size / VadConfig.SAMPLE_RATE.toFloat()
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
            // Con mucho atraso se refinan solo las frases más recientes.
            if (backlog >= MAX_REFINE_BACKLOG || AppState.paused.value) {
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
        const val CATCH_UP_THRESHOLD = 2
        const val MAX_REFINE_BACKLOG = 3
    }
}
