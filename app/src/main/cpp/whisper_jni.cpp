// Puente JNI entre Kotlin y whisper.cpp
// Clase Kotlin: com.jplive.translator.whisper.WhisperNative (object)

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#include "whisper.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "JPLiveWhisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) do { std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define LOGE(...) do { std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace {

struct JniWhisper {
    whisper_context *ctx = nullptr;
    std::atomic<bool> abort{false};
    std::mutex mutex;  // whisper_full no es reentrante sobre el mismo contexto
};

void quiet_log(enum ggml_log_level level, const char *text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) {
        LOGE("%s", text);
    }
}

bool abort_cb(void *user_data) {
    auto *w = static_cast<JniWhisper *>(user_data);
    return w->abort.load(std::memory_order_relaxed);
}

jbyteArray to_jbytes(JNIEnv *env, const std::string &s) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
    if (arr != nullptr && !s.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()),
                                reinterpret_cast<const jbyte *>(s.data()));
    }
    return arr;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_jplive_translator_whisper_WhisperNative_nativeInit(
        JNIEnv *env, jobject /*thiz*/, jstring jModelPath) {
    whisper_log_set(quiet_log, nullptr);

    const char *path = env->GetStringUTFChars(jModelPath, nullptr);
    if (path == nullptr) return 0;

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = true;   // atención más rápida y con menos memoria en CPU

    whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(jModelPath, path);

    if (ctx == nullptr) {
        LOGE("No se pudo cargar el modelo de Whisper");
        return 0;
    }

    auto *holder = new JniWhisper();
    holder->ctx = ctx;
    LOGI("Modelo Whisper cargado. %s", whisper_print_system_info());
    return reinterpret_cast<jlong>(holder);
}

/**
 * Transcribe audio PCM float [-1, 1] a 16 kHz mono.
 * Devuelve el texto como bytes UTF-8 (se decodifica en Kotlin para tolerar
 * secuencias UTF-8 incompletas que a veces genera el tokenizador).
 */
JNIEXPORT jbyteArray JNICALL
Java_com_jplive_translator_whisper_WhisperNative_nativeTranscribe(
        JNIEnv *env, jobject /*thiz*/, jlong handle, jfloatArray jSamples,
        jint nThreads, jint audioCtx, jfloat noSpeechThreshold, jstring jPrompt, jboolean precise) {
    auto *w = reinterpret_cast<JniWhisper *>(handle);
    if (w == nullptr || w->ctx == nullptr || jSamples == nullptr) {
        return to_jbytes(env, "");
    }

    const jsize n = env->GetArrayLength(jSamples);
    if (n <= 0) return to_jbytes(env, "");

    std::vector<float> pcm(static_cast<size_t>(n));
    env->GetFloatArrayRegion(jSamples, 0, n, pcm.data());

    // Texto previo como contexto (mejora nombres, kanji y continuidad entre frases).
    std::string prompt;
    if (jPrompt != nullptr) {
        const char *cp = env->GetStringUTFChars(jPrompt, nullptr);
        if (cp != nullptr) {
            prompt = cp;
            env->ReleaseStringUTFChars(jPrompt, cp);
        }
    }

    std::lock_guard<std::mutex> lock(w->mutex);
    w->abort.store(false);

    // Modo precisión: búsqueda por haces (compara varias hipótesis) en vez de voraz.
    whisper_full_params p = whisper_full_default_params(
            precise ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    if (precise) {
        p.beam_search.beam_size = 2;  // 2 haces: casi toda la mejora con la mitad de coste
    }
    p.n_threads        = std::max(1, static_cast<int>(nThreads));
    p.language         = "ja";
    p.translate        = false;
    p.detect_language  = false;
    p.no_context       = true;
    p.no_timestamps    = true;
    p.single_segment   = true;
    p.print_special    = false;
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_timestamps = false;
    p.suppress_blank   = true;
    p.suppress_nst     = true;
    p.temperature      = 0.0f;
    // Sin "temperature fallback" en modo rápido: evita re-decodificar 2–5 veces la
    // misma frase cuando hay música o ruido (era la principal causa de picos de lentitud).
    p.temperature_inc  = precise ? 0.2f : 0.0f;
    // Límite de tokens según la duración: corta los bucles de alucinación (~10 tokens/s de habla).
    {
        const float secs = (float) pcm.size() / 16000.0f;
        p.max_tokens = std::min(224, std::max(32, (int) (secs * 15.0f) + 16));
    }
    p.greedy.best_of   = 1;
    p.audio_ctx        = std::max(0, static_cast<int>(audioCtx));
    p.no_speech_thold  = noSpeechThreshold;
    p.initial_prompt   = prompt.empty() ? nullptr : prompt.c_str();
    p.carry_initial_prompt = false;
    p.abort_callback   = abort_cb;
    p.abort_callback_user_data = w;

    const int rc = whisper_full(w->ctx, p, pcm.data(), static_cast<int>(pcm.size()));
    if (rc != 0) {
        if (!w->abort.load()) LOGE("whisper_full falló: %d", rc);
        return to_jbytes(env, "");
    }

    std::string out;
    const int segments = whisper_full_n_segments(w->ctx);
    for (int i = 0; i < segments; ++i) {
        if (whisper_full_get_segment_no_speech_prob(w->ctx, i) > noSpeechThreshold) {
            continue;  // el modelo considera que no hay voz en este segmento
        }
        const char *text = whisper_full_get_segment_text(w->ctx, i);
        if (text != nullptr) out += text;
    }
    return to_jbytes(env, out);
}

JNIEXPORT void JNICALL
Java_com_jplive_translator_whisper_WhisperNative_nativeAbort(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto *w = reinterpret_cast<JniWhisper *>(handle);
    if (w != nullptr) w->abort.store(true);
}

JNIEXPORT void JNICALL
Java_com_jplive_translator_whisper_WhisperNative_nativeFree(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto *w = reinterpret_cast<JniWhisper *>(handle);
    if (w == nullptr) return;
    w->abort.store(true);
    {
        std::lock_guard<std::mutex> lock(w->mutex);  // espera a que termine una transcripción en curso
        if (w->ctx != nullptr) {
            whisper_free(w->ctx);
            w->ctx = nullptr;
        }
    }
    delete w;
}

JNIEXPORT jstring JNICALL
Java_com_jplive_translator_whisper_WhisperNative_nativeSystemInfo(
        JNIEnv *env, jobject /*thiz*/) {
    return env->NewStringUTF(whisper_print_system_info());
}

}  // extern "C"
