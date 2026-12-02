package com.jplive.translator.audio

import android.Manifest
import android.media.projection.MediaProjection
import android.util.Log
import androidx.annotation.RequiresPermission
import com.jplive.translator.overlay.SubtitleOverlay
import com.jplive.translator.translate.LlmTranslator
import com.jplive.translator.translate.TranslatorManager
import com.jplive.translator.util.AppState
import com.jplive.translator.whisper.WhisperEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Módulo B: audio interno → VAD → whisper.cpp (ja) → traducción → subtítulo.
 *
 * Con traductor de alta precisión (TranslateGemma) el flujo va en dos etapas
 * que trabajan EN PARALELO:
 *   1. Whisper transcribe → se muestra al instante la traducción rápida de ML Kit
 *      (gris/cursiva, provisional).
 *   2. TranslateGemma traduce la misma frase → sustituye la provisional.
 * Así nunca te quedas sin subtítulo mientras se calcula la versión buena.
 */
class AudioSubtitlePipeline(
    private val scope: CoroutineScope,
    projection: MediaProjection,
    private val whisper: WhisperEngine,
    private val llm: LlmTranslator?,
    private val translator: TranslatorManager,
    private val subtitles: SubtitleOverlay,
    private val precise: Boolean,
    private val onFatalError: (String) -> Unit
) {
    private class RefineJob(val lineId: Long, val japanese: String)

    private val capture = InternalAudioCapture(projection)

    // Cola amplia: ninguna frase se descarta aunque Whisper vaya con retraso.
    private val segments = Channel<FloatArray>(capacity = QUEUE_CAPACITY)
    private val refineQueue = Channel<RefineJob>(capacity = Channel.UNLIMITED)
    private val pending = AtomicInteger(0)
    private val refinePending = AtomicInteger(0)

    private val segmenter = VoiceSegmenter(if (precise) 8000 else 5000) { pcm ->
        if (segments.trySend(pcm).isSuccess) publishPending(pending.incrementAndGet())
    }
    private var lastJapanese = ""
    private var captureJob: Job? = null
    private var whisperJob: Job? = null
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
        whisperJob = scope.launch(Dispatchers.Default) { transcribeLoop() }
        if (llm != null) {
            refineJob = scope.launch(Dispatchers.Default) { refineLoop(llm) }
        }
    }

    private suspend fun transcribeLoop() {
        for (pcm in segments) {
            if (AppState.paused.value) {
                publishPending(pending.decrementAndGet())
                continue
            }
            // Si se acumulan frases, se usa el modo rápido de Whisper para ponerse al día.
            val usePrecise = precise && pending.get() <= CATCH_UP_THRESHOLD
            val ja = try {
                whisper.transcribe(pcm, lastJapanese.ifEmpty { null }, usePrecise)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Transcripción fallida", e)
                ""
            }
            // Whisper a veces repite literalmente el contexto: se descarta.
            if (ja.isBlank() || ja == lastJapanese) {
                publishPending(pending.decrementAndGet())
                continue
            }
            lastJapanese = ja

            val quick = translator.translate(ja)
            val left = pending.decrementAndGet()
            val willRefine = llm != null
            val id = withContext(Dispatchers.Main) {
                subtitles.setPending(left)
                subtitles.addLine(ja, quick, refining = willRefine)
            }
            if (willRefine) {
                refinePending.incrementAndGet()
                refineQueue.trySend(RefineJob(id, ja))
            }
        }
    }

    private suspend fun refineLoop(engine: LlmTranslator) {
        for (job in refineQueue) {
            val backlog = refinePending.decrementAndGet()
            // Si hay mucho atraso, se refinan solo las frases más recientes.
            if (backlog >= MAX_REFINE_BACKLOG || AppState.paused.value) {
                withContext(Dispatchers.Main) { subtitles.refineLine(job.lineId, null) }
                continue
            }
            val es = try {
                engine.translate(job.japanese)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Traducción de alta precisión fallida", e)
                ""
            }
            withContext(Dispatchers.Main) { subtitles.refineLine(job.lineId, es.ifBlank { null }) }
        }
    }

    private fun publishPending(count: Int) {
        scope.launch(Dispatchers.Main) { subtitles.setPending(count.coerceAtLeast(0)) }
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        whisper.abort()
        llm?.abort()
        whisperJob?.cancel()
        whisperJob = null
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
