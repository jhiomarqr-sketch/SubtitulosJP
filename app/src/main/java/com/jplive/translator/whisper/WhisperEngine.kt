package com.jplive.translator.whisper

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.jplive.translator.engine.AsrEngine
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil

/**
 * Envoltorio seguro de whisper.cpp: idioma fijo "ja", sin traducción interna.
 */
class WhisperEngine private constructor(
    private var handle: Long,
    override val name: String
) : AsrEngine {

    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

    /**
     * Transcribe un segmento de audio PCM float (16 kHz mono) a texto japonés.
     * @param context frase(s) anteriores: Whisper las usa como pista de vocabulario.
     * @param precise ventana de audio completa + búsqueda por haces (más lento, más exacto).
     */
    override suspend fun transcribe(pcm: FloatArray, context: String?, precise: Boolean): String = withContext(Dispatchers.Default) {
        if (closed.get()) return@withContext ""
        // whisper.cpp necesita al menos ~1 s de audio: se rellena con silencio.
        val input = if (pcm.size < MIN_SAMPLES) pcm.copyOf(MIN_SAMPLES) else pcm
        // audio_ctx proporcional a la duración: acelera mucho el encoder
        // (1500 = ventana completa de 30 s).
        val seconds = input.size / 16_000.0
        // Ventana proporcional a la duración (1500 = 30 s completos, muy lento en móvil).
        // En modo preciso se deja más margen para no perder el final de la frase.
        val audioCtx = if (precise) {
            (ceil(seconds * 50.0).toInt() + 192).coerceIn(PRECISE_MIN_AUDIO_CTX, 1500)
        } else {
            (ceil(seconds * 50.0).toInt() + 64).coerceIn(MIN_AUDIO_CTX, 1500)
        }

        lock.withLock {
            if (closed.get() || handle == 0L) return@withContext ""
            val bytes = WhisperNative.nativeTranscribe(handle, input, threads, audioCtx, NO_SPEECH_THOLD, context?.takeLast(MAX_PROMPT_CHARS), precise)
            WhisperTextFilter.clean(String(bytes, Charsets.UTF_8))
        }
    }

    /** Interrumpe la transcripción en curso (si la hay). */
    override fun abort() {
        if (!closed.get() && handle != 0L) WhisperNative.nativeAbort(handle)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val h = handle
        if (h != 0L) WhisperNative.nativeAbort(h)
        lock.withLock {
            if (handle != 0L) {
                WhisperNative.nativeFree(handle)
                handle = 0L
            }
        }
    }

    companion object {
        private const val TAG = "WhisperEngine"
        private const val MIN_SAMPLES = 16_000 + 1_600 // 1.1 s
        private const val MIN_AUDIO_CTX = 384
        private const val PRECISE_MIN_AUDIO_CTX = 640
        private const val NO_SPEECH_THOLD = 0.6f
        private const val MAX_PROMPT_CHARS = 60

        /** Carga el modelo (operación lenta: 1–5 s). Devuelve null si falla. */
        suspend fun load(model: File, displayName: String = model.name): WhisperEngine? =
            withContext(Dispatchers.IO) {
            try {
                val h = WhisperNative.nativeInit(model.absolutePath)
                if (h == 0L) null else WhisperEngine(h, displayName).also {
                    Log.i(TAG, "Whisper listo: ${WhisperNative.nativeSystemInfo()}")
                }
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "No se encontró la librería nativa", e)
                null
            }
        }
    }
}

/** Filtra alucinaciones típicas de Whisper en japonés y repeticiones en bucle. */
object WhisperTextFilter {
    private val hallucinations = listOf(
        "ご視聴ありがとうございました",
        "ご視聴ありがとうございます",
        "ご覧いただきありがとうございます",
        "チャンネル登録",
        "高評価",
        "最後までご視聴",
        "字幕作成",
        "次回もお楽しみに"
    )
    private val bracketNoise = Regex("[\\[(（【][^\\])）】]{0,20}[\\])）】]")
    private val charLoop = Regex("(.)\\1{6,}")
    private val phraseLoop = Regex("(.{2,12}?)\\1{3,}")
    private val onlyPunct = Regex("^[\\p{P}\\p{S}\\s]*$")

    fun clean(raw: String): String {
        var s = raw.replace('�', ' ').trim()
        s = s.replace(bracketNoise, "")          // (音楽) [拍手] 【笑】...
        s = s.replace(charLoop, "$1$1$1")
        s = s.replace(phraseLoop, "$1")
        s = s.trim()
        if (s.isEmpty() || onlyPunct.matches(s)) return ""
        if (hallucinations.any { s.contains(it) } && s.length <= 30) return ""
        return s
    }
}
