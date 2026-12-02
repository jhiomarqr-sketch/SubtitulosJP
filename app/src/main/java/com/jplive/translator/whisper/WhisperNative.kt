package com.jplive.translator.whisper

/** Declaraciones JNI implementadas en app/src/main/cpp/whisper_jni.cpp */
object WhisperNative {
    init {
        System.loadLibrary("jplive_native")
    }

    /** Carga un modelo ggml. Devuelve 0 si falla. */
    external fun nativeInit(modelPath: String): Long

    /** Transcribe PCM float 16 kHz mono (idioma fijo "ja"). Devuelve bytes UTF-8. */
    external fun nativeTranscribe(
        handle: Long,
        samples: FloatArray,
        threads: Int,
        audioCtx: Int,
        noSpeechThreshold: Float,
        prompt: String?,
        precise: Boolean
    ): ByteArray

    /** Pide abortar la transcripción en curso (no bloquea). */
    external fun nativeAbort(handle: Long)

    /** Libera el contexto (espera a que termine una transcripción en curso). */
    external fun nativeFree(handle: Long)

    external fun nativeSystemInfo(): String
}
