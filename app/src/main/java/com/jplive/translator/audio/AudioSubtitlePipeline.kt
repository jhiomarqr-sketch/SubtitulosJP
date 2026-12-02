package com.jplive.translator.audio

import android.Manifest
import android.media.projection.MediaProjection
import java.util.concurrent.atomic.AtomicInteger
import android.util.Log
import androidx.annotation.RequiresPermission
import com.jplive.translator.overlay.SubtitleOverlay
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

/**
 * Módulo B: audio interno → VAD → whisper.cpp (ja) → ML Kit (ja→es) → subtítulo.
 *
 * Los segmentos van por un canal de capacidad 2 con DROP_OLDEST: si el móvil
 * no da abasto, se descartan frases viejas en lugar de acumular retraso.
 */
class AudioSubtitlePipeline(
    private val scope: CoroutineScope,
    projection: MediaProjection,
    private val whisper: WhisperEngine,
    private val translator: TranslatorManager,
    private val subtitles: SubtitleOverlay,
    private val onFatalError: (String) -> Unit
) {
    private val capture = InternalAudioCapture(projection)
    // Cola amplia: ninguna frase se descarta aunque Whisper vaya con retraso
    // (solo si se acumulan más de 8, señal de que el móvil no da abasto).
    private val segments = Channel<FloatArray>(capacity = QUEUE_CAPACITY)
    private val pending = AtomicInteger(0)
    private val segmenter = VoiceSegmenter { pcm ->
        if (segments.trySend(pcm).isSuccess) publishPending(pending.incrementAndGet())
    }
    private var lastJapanese = ""
    private var captureJob: Job? = null
    private var workerJob: Job? = null

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start() {
        if (captureJob != null) return
        captureJob = scope.launch(Dispatchers.IO) {
            try {
                capture.run { buf, n ->
                    if (AppState.paused.value) {
                        segmenter.reset()
                    } else {
                        segmenter.process(buf, n)
                    }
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
        workerJob = scope.launch(Dispatchers.Default) {
            for (pcm in segments) {
                if (AppState.paused.value) {
                    publishPending(pending.decrementAndGet())
                    continue
                }
                val ja = try {
                    // La frase anterior como contexto mejora la precisión (nombres, kanji).
                    whisper.transcribe(pcm, lastJapanese.ifEmpty { null })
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
                val es = translator.translate(ja)
                val left = pending.decrementAndGet()
                withContext(Dispatchers.Main) {
                    subtitles.addLine(ja, es)
                    subtitles.setPending(left)
                }
            }
        }
    }

    private fun publishPending(count: Int) {
        scope.launch(Dispatchers.Main) { subtitles.setPending(count.coerceAtLeast(0)) }
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        whisper.abort()
        workerJob?.cancel()
        workerJob = null
        segments.close()
        subtitles.clear()
    }

    private companion object {
        const val TAG = "AudioSubtitles"
        const val QUEUE_CAPACITY = 8
    }
}
