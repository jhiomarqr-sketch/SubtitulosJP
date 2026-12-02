package com.jplive.translator.translate

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Traductor de alta precisión con TranslateGemma (Gemma 3 afinado para traducir)
 * ejecutado 100 % en el móvil con llama.cpp.
 *
 * Usa la plantilla oficial de TranslateGemma con el par fijo japonés → español.
 */
class LlmTranslator private constructor(private var handle: Long) : Closeable {

    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)

    suspend fun translate(japanese: String): String = withContext(Dispatchers.Default) {
        val text = japanese.trim()
        if (text.isEmpty() || closed.get()) return@withContext ""
        // Español ocupa ~2–3 tokens por carácter japonés como máximo.
        val maxTokens = (text.length * 3 + 24).coerceIn(32, 256)
        lock.withLock {
            if (closed.get() || handle == 0L) return@withContext ""
            val bytes = LlmNative.nativeGenerate(handle, PREFIX, text, SUFFIX, maxTokens)
            clean(String(bytes, Charsets.UTF_8))
        }
    }

    fun abort() {
        if (!closed.get() && handle != 0L) LlmNative.nativeAbort(handle)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val h = handle
        if (h != 0L) LlmNative.nativeAbort(h)
        lock.withLock {
            if (handle != 0L) {
                LlmNative.nativeFree(handle)
                handle = 0L
            }
        }
    }

    private fun clean(raw: String): String =
        raw.replace("<end_of_turn>", "")
            .replace('�', ' ')
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()

    companion object {
        private const val TAG = "LlmTranslator"

        // Plantilla oficial de TranslateGemma (dos líneas en blanco antes del texto).
        private const val PREFIX =
            "<start_of_turn>user\n" +
                "You are a professional Japanese (ja) to Spanish (es) translator. " +
                "Your goal is to accurately convey the meaning and nuances of the original " +
                "Japanese text while adhering to Spanish grammar, vocabulary, and cultural " +
                "sensitivities.\n" +
                "Produce only the Spanish translation, without any additional explanations " +
                "or commentary. Please translate the following Japanese text into Spanish:\n\n\n"
        private const val SUFFIX = "<end_of_turn>\n<start_of_turn>model\n"

        /** Carga el modelo GGUF (2–10 s la primera vez). Devuelve null si falla. */
        suspend fun load(model: File): LlmTranslator? = withContext(Dispatchers.IO) {
            try {
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                val h = LlmNative.nativeLoad(model.absolutePath, threads)
                if (h == 0L) null else LlmTranslator(h)
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "No se encontró la librería nativa", e)
                null
            }
        }
    }
}
