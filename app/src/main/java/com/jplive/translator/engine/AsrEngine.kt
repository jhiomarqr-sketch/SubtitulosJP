package com.jplive.translator.engine

import java.io.Closeable

/**
 * Motor de reconocimiento de voz japonés (ASR) local.
 * Implementación actual: [com.jplive.translator.whisper.WhisperEngine] (whisper.cpp),
 * compatible con cualquier modelo ggml: small, medium, large-v3-turbo, kotoba-whisper…
 */
interface AsrEngine : Closeable {
    /** Nombre visible del modelo cargado (para comparar en pruebas). */
    val name: String

    /**
     * Transcribe PCM float 16 kHz mono a texto japonés.
     * @param context frase(s) anteriores como pista de vocabulario.
     * @param precise búsqueda más exhaustiva (más lenta, más exacta).
     */
    suspend fun transcribe(pcm: FloatArray, context: String?, precise: Boolean): String

    /** Interrumpe la transcripción en curso. */
    fun abort()
}
