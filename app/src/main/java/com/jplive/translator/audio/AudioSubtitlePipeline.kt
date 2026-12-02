package com.jplive.translator.audio

import android.Manifest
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.media.projection.MediaProjection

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
    private val segments = Channel<FloatArray>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val segmenter = VoiceSegmenter { pcm -> segments.trySend(pcm) }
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
                if (AppState.paused.value) continue
                val ja = try {
                    whisper.transcribe(pcm)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Transcripción fallida", e)
                    ""
                }
                if (ja.isBlank()) continue
                val es = translator.translate(ja)
                withContext(Dispatchers.Main) { subtitles.show(ja, es) }
            }
        }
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
    }
}
