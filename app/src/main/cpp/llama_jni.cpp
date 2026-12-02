// Puente JNI entre Kotlin y llama.cpp para traducción con TranslateGemma.
// Clase Kotlin: com.jplive.translator.translate.LlmNative (object)
//
// Optimización clave: el prompt de instrucciones (fijo) se evalúa UNA vez y su
// caché KV se reutiliza; en cada frase solo se procesan los tokens nuevos.

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LLOG_TAG "JPLiveLlm"
#define LLOGI(...) __android_log_print(ANDROID_LOG_INFO, LLOG_TAG, __VA_ARGS__)
#define LLOGE(...) __android_log_print(ANDROID_LOG_ERROR, LLOG_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define LLOGI(...) do { std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define LLOGE(...) do { std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace {

struct JniLlm {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    llama_sampler *sampler = nullptr;
    const llama_vocab *vocab = nullptr;
    std::string prefix;                  // instrucciones fijas ya evaluadas
    int32_t n_prefix = 0;                // nº de tokens del prefijo en la caché KV
    std::atomic<bool> abort{false};
    std::mutex mutex;
};

std::once_flag g_backend_once;

void quiet_log(enum ggml_log_level level, const char *text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) LLOGE("%s", text);
}

bool abort_cb(void *data) {
    return static_cast<JniLlm *>(data)->abort.load(std::memory_order_relaxed);
}

std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text, bool add_bos) {
    int32_t n = -llama_tokenize(vocab, text.data(), (int32_t) text.size(), nullptr, 0, add_bos, true);
    if (n <= 0) return {};
    std::vector<llama_token> out(n);
    const int32_t got = llama_tokenize(vocab, text.data(), (int32_t) text.size(),
                                       out.data(), n, add_bos, true);
    if (got < 0) return {};
    out.resize(got);
    return out;
}

std::string piece(const llama_vocab *vocab, llama_token tok) {
    char buf[256];
    const int32_t n = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, false);
    return n > 0 ? std::string(buf, n) : std::string();
}

// Evalúa tokens por lotes (respeta n_batch). Devuelve false si falla o se aborta.
bool eval_tokens(llama_context *ctx, std::vector<llama_token> &toks, int32_t n_batch) {
    for (size_t i = 0; i < toks.size(); i += n_batch) {
        const int32_t n = (int32_t) std::min<size_t>(n_batch, toks.size() - i);
        if (llama_decode(ctx, llama_batch_get_one(toks.data() + i, n)) != 0) return false;
    }
    return true;
}

jbyteArray to_jbytes(JNIEnv *env, const std::string &s) {
    jbyteArray arr = env->NewByteArray((jsize) s.size());
    if (arr != nullptr && !s.empty()) {
        env->SetByteArrayRegion(arr, 0, (jsize) s.size(), reinterpret_cast<const jbyte *>(s.data()));
    }
    return arr;
}

std::string jstr(JNIEnv *env, jstring s) {
    if (s == nullptr) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

constexpr int32_t N_CTX = 1024;
constexpr int32_t N_BATCH = 256;

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_jplive_translator_translate_LlmNative_nativeLoad(
        JNIEnv *env, jobject, jstring jPath, jint nThreads) {
    std::call_once(g_backend_once, [] {
        llama_log_set(quiet_log, nullptr);
        llama_backend_init();
    });

    const std::string path = jstr(env, jPath);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.load_mode = LLAMA_LOAD_MODE_MMAP;  // el modelo se lee del disco bajo demanda: menos RAM

    llama_model *model = llama_model_load_from_file(path.c_str(), mp);
    if (model == nullptr) {
        LLOGE("No se pudo cargar el modelo GGUF");
        return 0;
    }

    auto *h = new JniLlm();
    h->model = model;
    h->vocab = llama_model_get_vocab(model);

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = N_CTX;
    cp.n_batch = N_BATCH;
    cp.n_ubatch = N_BATCH;
    cp.n_threads = std::max(1, (int) nThreads);
    cp.n_threads_batch = std::max(1, (int) nThreads);
    cp.no_perf = true;
    cp.abort_callback = abort_cb;
    cp.abort_callback_data = h;

    h->ctx = llama_init_from_model(model, cp);
    if (h->ctx == nullptr) {
        LLOGE("No se pudo crear el contexto de llama");
        llama_model_free(model);
        delete h;
        return 0;
    }

    h->sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(h->sampler, llama_sampler_init_greedy());  // traducción determinista
    LLOGI("Modelo de traducción cargado");
    return reinterpret_cast<jlong>(h);
}

/**
 * Traduce usando: prefix (fijo, se cachea) + text + suffix.
 * Devuelve bytes UTF-8 de la respuesta (hasta fin de turno).
 */
JNIEXPORT jbyteArray JNICALL
Java_com_jplive_translator_translate_LlmNative_nativeGenerate(
        JNIEnv *env, jobject, jlong handle, jstring jPrefix, jstring jText, jstring jSuffix,
        jint maxTokens, jboolean stopAtNewline) {
    auto *h = reinterpret_cast<JniLlm *>(handle);
    if (h == nullptr || h->ctx == nullptr) return to_jbytes(env, "");

    const std::string prefix = jstr(env, jPrefix);
    const std::string body = jstr(env, jText) + jstr(env, jSuffix);

    std::lock_guard<std::mutex> lock(h->mutex);
    h->abort.store(false);
    llama_memory_t mem = llama_get_memory(h->ctx);

    // 1. Prefijo: solo se evalúa si cambió (normalmente una vez por sesión).
    if (prefix != h->prefix || h->n_prefix == 0) {
        llama_memory_clear(mem, true);
        h->n_prefix = 0;
        h->prefix.clear();
        std::vector<llama_token> ptoks = tokenize(h->vocab, prefix, true);
        if (ptoks.empty() || !eval_tokens(h->ctx, ptoks, N_BATCH)) {
            llama_memory_clear(mem, true);
            return to_jbytes(env, "");
        }
        h->n_prefix = (int32_t) ptoks.size();
        h->prefix = prefix;
    } else {
        // Borrar la frase anterior y conservar el prefijo en caché.
        llama_memory_seq_rm(mem, 0, h->n_prefix, -1);
    }

    // 2. Frase nueva.
    std::vector<llama_token> btoks = tokenize(h->vocab, body, false);
    const int32_t budget = N_CTX - h->n_prefix - 8;
    if (btoks.empty() || (int32_t) btoks.size() >= budget) return to_jbytes(env, "");
    if (!eval_tokens(h->ctx, btoks, N_BATCH)) {
        llama_memory_seq_rm(mem, 0, h->n_prefix, -1);
        return to_jbytes(env, "");
    }

    // 3. Generación voraz hasta fin de turno.
    std::string out;
    const int32_t limit = std::min<int32_t>(std::max(8, (int) maxTokens),
                                            budget - (int32_t) btoks.size());
    llama_sampler_reset(h->sampler);
    for (int32_t i = 0; i < limit; ++i) {
        if (h->abort.load()) break;
        llama_token tok = llama_sampler_sample(h->sampler, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, tok)) break;
        const std::string p = piece(h->vocab, tok);
        if (p == "<end_of_turn>" || p == "<|im_end|>") break;
        // Subtítulos: una sola línea. Se corta al primer salto tras haber texto.
        if (stopAtNewline && p.find('\n') != std::string::npos) {
            bool has_text = out.find_first_not_of(" \t\r\n") != std::string::npos;
            if (has_text) break;
        }
        out += p;
        if (llama_decode(h->ctx, llama_batch_get_one(&tok, 1)) != 0) break;
    }
    return to_jbytes(env, out);
}

/** Arquitectura del modelo (metadato GGUF "general.architecture"), p. ej. "gemma3", "qwen2". */
JNIEXPORT jstring JNICALL
Java_com_jplive_translator_translate_LlmNative_nativeArch(JNIEnv *env, jobject, jlong handle) {
    auto *h = reinterpret_cast<JniLlm *>(handle);
    char buf[128] = {0};
    if (h != nullptr && h->model != nullptr) {
        llama_model_meta_val_str(h->model, "general.architecture", buf, sizeof(buf));
    }
    return env->NewStringUTF(buf);
}

JNIEXPORT void JNICALL
Java_com_jplive_translator_translate_LlmNative_nativeAbort(JNIEnv *, jobject, jlong handle) {
    auto *h = reinterpret_cast<JniLlm *>(handle);
    if (h != nullptr) h->abort.store(true);
}

JNIEXPORT void JNICALL
Java_com_jplive_translator_translate_LlmNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *h = reinterpret_cast<JniLlm *>(handle);
    if (h == nullptr) return;
    h->abort.store(true);
    {
        std::lock_guard<std::mutex> lock(h->mutex);
        if (h->sampler) llama_sampler_free(h->sampler);
        if (h->ctx) llama_free(h->ctx);
        if (h->model) llama_model_free(h->model);
        h->sampler = nullptr;
        h->ctx = nullptr;
        h->model = nullptr;
    }
    delete h;
}

}  // extern "C"
