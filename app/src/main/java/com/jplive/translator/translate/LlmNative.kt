package com.jplive.translator.translate

/** Declaraciones JNI implementadas en app/src/main/cpp/llama_jni.cpp */
object LlmNative {
    init {
        System.loadLibrary("jplive_native")
    }

    external fun nativeLoad(modelPath: String, threads: Int): Long

    /** prefix (se cachea en KV) + text + suffix → respuesta UTF-8 hasta fin de turno. */
    external fun nativeGenerate(
        handle: Long,
        prefix: String,
        text: String,
        suffix: String,
        maxTokens: Int,
        stopAtNewline: Boolean
    ): ByteArray

    /** Arquitectura GGUF ("gemma3", "qwen2", "qwen3"…). */
    external fun nativeArch(handle: Long): String

    external fun nativeAbort(handle: Long)

    external fun nativeFree(handle: Long)
}
