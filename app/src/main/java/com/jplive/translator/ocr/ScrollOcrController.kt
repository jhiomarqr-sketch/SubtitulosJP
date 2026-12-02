package com.jplive.translator.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.jplive.translator.overlay.TranslatedBlock
import com.jplive.translator.overlay.TranslationOverlay
import com.jplive.translator.translate.TranslatorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Módulo A: captura → OCR japonés (ML Kit) → limpieza → traducción → overlay.
 *
 * @param hideOverlays oculta/muestra TODAS las capas propias durante la captura (~60 ms).
 */
class ScrollOcrController(
    private val scope: CoroutineScope,
    private val capturer: ScreenCapturer,
    private val overlay: TranslationOverlay,
    private val translator: TranslatorManager,
    private val hideOverlays: (Boolean) -> Unit
) {
    private val recognizer: TextRecognizer =
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())

    private var job: Job? = null

    /** Nuevo scroll: cancelar el trabajo en curso y limpiar traducciones al instante. */
    fun onScrollStarted() {
        job?.cancel()
        job = null
        overlay.clear()
    }

    /** El dedo se detuvo (debounce cumplido) o el usuario pidió "Traducir ahora". */
    fun onScrollSettled() {
        job?.cancel()
        job = scope.launch { runOnce() }
    }

    fun clear() {
        job?.cancel()
        job = null
        overlay.clear()
    }

    private suspend fun runOnce() {
        // 1. Ocultar capas propias, esperar un frame limpio y capturar.
        overlay.clear()
        hideOverlays(true)
        val bitmap: Bitmap? = try {
            delay(HIDE_BEFORE_CAPTURE_MS)
            withContext(Dispatchers.Default) { capturer.captureBitmap() }
        } finally {
            hideOverlays(false)
        }
        if (bitmap == null) {
            Log.d(TAG, "Sin frame disponible todavía")
            return
        }

        // 2. OCR. NonCancellable: el Bitmap no puede reciclarse mientras ML Kit lo lee.
        val rawBlocks: List<Pair<Rect, String>> = try {
            withContext(NonCancellable) {
                val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
                result.textBlocks.mapNotNull { block ->
                    val box = block.boundingBox ?: return@mapNotNull null
                    val text = TextCleaner.clean(block.text)
                    if (text.isEmpty() || !TextCleaner.containsJapanese(text)) null
                    else box to text
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "OCR falló", e)
            emptyList()
        } finally {
            bitmap.recycle()
        }

        coroutineContextEnsureActive()
        if (rawBlocks.isEmpty()) return

        // 3. Traducción en paralelo (ML Kit encola internamente).
        val translated = coroutineScope {
            rawBlocks.map { (rect, ja) ->
                async {
                    val es = translator.translate(ja)
                    if (es.isEmpty()) null else TranslatedBlock(rect, es)
                }
            }.awaitAll().filterNotNull()
        }

        coroutineContextEnsureActive()
        overlay.show(translated)
    }

    private suspend fun coroutineContextEnsureActive() {
        kotlin.coroutines.coroutineContext.ensureActive()
    }

    fun release() {
        job?.cancel()
        job = null
        overlay.clear()
        try {
            recognizer.close()
        } catch (e: Exception) {
            Log.w(TAG, "recognizer.close", e)
        }
    }

    private companion object {
        const val TAG = "ScrollOcr"
        const val HIDE_BEFORE_CAPTURE_MS = 60L
    }
}
