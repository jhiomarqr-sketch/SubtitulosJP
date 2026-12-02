package com.jplive.translator.engine

import android.util.Log
import com.jplive.translator.translate.LlmNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Traductor preciso con un LLM local (llama.cpp, archivo .gguf).
 *
 * Familias soportadas (se detecta con el metadato general.architecture y el nombre):
 *  - TranslateGemma (Gemma 3 afinado para traducir): plantilla oficial; sin contexto,
 *    porque el modelo está entrenado para traducir todo el texto que recibe.
 *  - Gemma 2/3 instruct (p. ej. gemma-3-1b-it, gemma-3-4b-it): con contexto.
 *  - Qwen 2/2.5/3 instruct (ChatML; en Qwen3 se desactiva el modo "thinking"): con contexto.
 *  - Otros: ChatML genérico, con contexto.
 *
 * El prefijo fijo (instrucciones) se queda en la caché KV: cada frase solo procesa
 * los tokens nuevos.
 */
class LlmTranslationEngine private constructor(
    private var handle: Long,
    private val family: Family,
    displayName: String,
    private val maxContextLines: Int
) : TranslationEngine, Closeable {

    enum class Family { TRANSLATE_GEMMA, GEMMA, QWEN3, CHATML }

    override val name = "LLM: $displayName"
    override val usesContext = family != Family.TRANSLATE_GEMMA && maxContextLines > 0

    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)

    override suspend fun translate(japanese: String, history: List<HistoryLine>): String =
        withContext(Dispatchers.Default) {
            val text = japanese.trim()
            if (text.isEmpty() || closed.get()) return@withContext ""
            val ctx = if (usesContext) history.takeLast(maxContextLines) else emptyList()
            val (prefix, body, suffix) = buildPrompt(text, ctx)
            val maxTokens = (text.length * 3 + 24).coerceIn(32, 256)
            lock.withLock {
                if (closed.get() || handle == 0L) return@withContext ""
                val bytes = LlmNative.nativeGenerate(handle, prefix, body, suffix, maxTokens, true)
                clean(String(bytes, Charsets.UTF_8))
            }
        }

    private fun buildPrompt(text: String, history: List<HistoryLine>): Triple<String, String, String> {
        if (family == Family.TRANSLATE_GEMMA) {
            return Triple(TG_PREFIX, text, TG_SUFFIX)
        }
        val body = buildString {
            if (history.isNotEmpty()) {
                append("Previous lines (context only, do NOT translate them again):\n")
                // Solo la última incluye su traducción: menos tokens = más rápido.
                history.forEachIndexed { i, h ->
                    append("JA: ").append(h.japanese).append('\n')
                    if (i == history.lastIndex) append("ES: ").append(h.spanish).append('\n')
                }
                append('\n')
            }
            append("Current Japanese line to translate:\n").append(text)
        }
        return when (family) {
            Family.GEMMA -> Triple(
                "<start_of_turn>user\n$SYSTEM_PROMPT\n\n",
                body,
                "<end_of_turn>\n<start_of_turn>model\n"
            )
            Family.QWEN3 -> Triple(
                "<|im_start|>system\n$SYSTEM_PROMPT<|im_end|>\n<|im_start|>user\n",
                body,
                "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
            )
            else -> Triple(
                "<|im_start|>system\n$SYSTEM_PROMPT<|im_end|>\n<|im_start|>user\n",
                body,
                "<|im_end|>\n<|im_start|>assistant\n"
            )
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

    private fun clean(raw: String): String {
        var s = raw.replace("<end_of_turn>", "").replace("<|im_end|>", "").replace('�', ' ')
        s = s.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        // Algunos modelos repiten la etiqueta del formato.
        s = s.removePrefix("ES:").removePrefix("Español:").removePrefix("Spanish:").trim()
        return s.trim('"', '«', '»', ' ')
    }

    companion object {
        private const val TAG = "LlmTranslation"

        /** Instrucciones estrictas: fiel, natural, con tono/registro y sin inventar ni censurar. */
        const val SYSTEM_PROMPT =
            "You are a professional Japanese-to-Spanish subtitle translator. " +
                "Translate the CURRENT Japanese line into natural, fluent Spanish, faithfully " +
                "preserving its meaning, tone, register (casual, polite, rude), emotion and " +
                "speaker intent. Use the previous lines only as context to resolve omitted " +
                "subjects, pronouns, names and references. Do not add, omit, explain, soften " +
                "or censor anything. Keep proper names as they are. Japanese onomatopoeia and " +
                "interjections (e.g. ああ, えっ, ふふ, はぁ, ドキドキ, ぎゅっ) must be rendered as their " +
                "natural Spanish equivalent (¡Ah!, ¿Eh?, risas, suspiro…) or omitted if they add " +
                "nothing; never translate them literally as words. Output ONLY the Spanish " +
                "translation of the current line, on a single line."

        // Plantilla oficial de TranslateGemma (dos líneas en blanco antes del texto).
        private const val TG_PREFIX =
            "<start_of_turn>user\n" +
                "You are a professional Japanese (ja) to Spanish (es) translator. " +
                "Your goal is to accurately convey the meaning and nuances of the original " +
                "Japanese text while adhering to Spanish grammar, vocabulary, and cultural " +
                "sensitivities.\n" +
                "Produce only the Spanish translation, without any additional explanations " +
                "or commentary. Please translate the following Japanese text into Spanish:\n\n\n"
        private const val TG_SUFFIX = "<end_of_turn>\n<start_of_turn>model\n"

        fun familyOf(arch: String, fileName: String): Family {
            val a = arch.lowercase()
            val f = fileName.lowercase()
            return when {
                f.contains("translategemma") || f.contains("translate-gemma") -> Family.TRANSLATE_GEMMA
                a.startsWith("gemma") -> Family.GEMMA
                a.startsWith("qwen3") -> Family.QWEN3
                else -> Family.CHATML
            }
        }

        /** Carga el modelo .gguf (2–10 s). Devuelve null si falla. */
        suspend fun load(model: File, displayName: String, contextLines: Int): LlmTranslationEngine? =
            withContext(Dispatchers.IO) {
                try {
                    // 3 hilos: deja núcleos rápidos libres para Whisper, que va en paralelo.
                    val threads = (Runtime.getRuntime().availableProcessors() / 2 - 1).coerceIn(2, 3)
                    val h = LlmNative.nativeLoad(model.absolutePath, threads)
                    if (h == 0L) return@withContext null
                    val arch = LlmNative.nativeArch(h)
                    val fam = familyOf(arch, displayName)
                    Log.i(TAG, "LLM cargado: $displayName arch=$arch familia=$fam")
                    LlmTranslationEngine(h, fam, displayName, contextLines.coerceIn(0, 3))
                } catch (e: UnsatisfiedLinkError) {
                    Log.e(TAG, "No se encontró la librería nativa", e)
                    null
                }
            }
    }
}
