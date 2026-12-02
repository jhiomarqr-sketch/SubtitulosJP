package com.jplive.translator.ocr

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.jplive.translator.engine.HistoryLine
import com.jplive.translator.engine.Onomatopoeia
import com.jplive.translator.engine.TranslationEngine
import com.jplive.translator.overlay.TranslatedBlock
import com.jplive.translator.overlay.TranslationOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Módulo A: captura → OCR japonés (ML Kit) → limpieza → agrupación de párrafos
 * → traducción rápida (al instante) → refinado preciso con LLM bloque a bloque.
 *
 * @param preciseProvider devuelve el traductor LLM (o null si el modo precisión está apagado).
 * @param hideOverlays oculta/muestra TODAS las capas propias durante la captura (~60 ms).
 */
class ScrollOcrController(
    private val scope: CoroutineScope,
    private val capturer: ScreenCapturer,
    private val overlay: TranslationOverlay,
    private val quick: TranslationEngine,
    private val preciseProvider: suspend () -> TranslationEngine?,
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
        val raw: List<OcrBlock> = try {
            withContext(NonCancellable) {
                val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
                result.textBlocks.mapNotNull { block ->
                    val box = block.boundingBox ?: return@mapNotNull null
                    val text = TextCleaner.clean(block.text)
                    if (text.isEmpty() || !TextCleaner.containsJapanese(text)) return@mapNotNull null
                    val heights = block.lines.mapNotNull { it.boundingBox?.height() }
                    val lh = if (heights.isEmpty()) box.height() else heights.sum() / heights.size
                    OcrBlock(box, text, lh)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "OCR falló", e)
            emptyList()
        } finally {
            bitmap.recycle()
        }
        currentCoroutineContext().ensureActive()
        if (raw.isEmpty()) return

        // 3. Unir líneas/bloques de un mismo párrafo antes de traducir.
        val blocks = BlockGrouper.group(raw)

        // 4. Traducción rápida en paralelo (ML Kit) → se muestra al instante.
        val precise = preciseProvider()
        val fast = coroutineScope {
            blocks.map { b -> async { quick.translate(b.text) } }.awaitAll()
        }
        currentCoroutineContext().ensureActive()
        val shown = blocks.indices.map { i ->
            TranslatedBlock(blocks[i].rect, fast[i].ifEmpty { "…" }, refining = precise != null)
        }.toMutableList()
        overlay.show(shown)
        if (precise == null) return

        // 5. Refinado preciso en orden de lectura, con los bloques anteriores como contexto.
        val history = ArrayList<HistoryLine>()
        for (i in blocks.indices) {
            currentCoroutineContext().ensureActive()
            if (Onomatopoeia.isOnlySound(blocks[i].text)) {
                shown[i] = TranslatedBlock(blocks[i].rect, Onomatopoeia.describe(blocks[i].text), refining = false)
                overlay.show(shown.toList())
                continue
            }
            val es = try {
                precise.translate(blocks[i].text, history.takeLast(2))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "Refinado falló", e)
                ""
            }
            currentCoroutineContext().ensureActive()
            val final = es.ifBlank { fast[i] }
            history += HistoryLine(blocks[i].text, final)
            shown[i] = TranslatedBlock(blocks[i].rect, final.ifEmpty { "…" }, refining = false)
            overlay.show(shown.toList())
        }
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
