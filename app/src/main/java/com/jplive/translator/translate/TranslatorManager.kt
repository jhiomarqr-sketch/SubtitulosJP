package com.jplive.translator.translate

import android.util.Log
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/**
 * Traductor único Japonés -> Español con ML Kit (on-device).
 * No hay selector de idiomas: el par está fijo por diseño.
 */
class TranslatorManager private constructor() {

    enum class ModelState { UNKNOWN, NOT_DOWNLOADED, DOWNLOADING, READY, ERROR }

    private val translator: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.SPANISH)
            .build()
    )

    private val _state = MutableStateFlow(ModelState.UNKNOWN)
    val state: StateFlow<ModelState> = _state

    private val cache = LruCache<String, String>(512)
    private val downloadMutex = Mutex()

    /** Comprueba si los modelos JA y ES ya están en el dispositivo (sin descargar nada). */
    suspend fun refreshState(): ModelState {
        return try {
            val mgr = RemoteModelManager.getInstance()
            val ja = mgr.isModelDownloaded(
                TranslateRemoteModel.Builder(TranslateLanguage.JAPANESE).build()
            ).await()
            val es = mgr.isModelDownloaded(
                TranslateRemoteModel.Builder(TranslateLanguage.SPANISH).build()
            ).await()
            val s = if (ja && es) ModelState.READY else ModelState.NOT_DOWNLOADED
            if (_state.value != ModelState.DOWNLOADING) _state.value = s
            s
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo consultar el estado del modelo", e)
            _state.value
        }
    }

    /** Descarga (una sola vez) los modelos offline. Devuelve true si quedan listos. */
    suspend fun ensureModel(): Boolean = downloadMutex.withLock {
        if (refreshState() == ModelState.READY) return@withLock true
        _state.value = ModelState.DOWNLOADING
        try {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            _state.value = ModelState.READY
            true
        } catch (e: Exception) {
            Log.e(TAG, "Fallo al descargar el modelo JA->ES", e)
            _state.value = ModelState.ERROR
            false
        }
    }

    val isReady: Boolean get() = _state.value == ModelState.READY

    /** Traduce un texto japonés a español. Devuelve "" si falla o está vacío. */
    suspend fun translate(japanese: String): String {
        val text = japanese.trim()
        if (text.isEmpty()) return ""
        cache.get(text)?.let { return it }
        return try {
            val out = translator.translate(text).await().trim()
            if (out.isNotEmpty()) cache.put(text, out)
            out
        } catch (e: Exception) {
            Log.w(TAG, "Error traduciendo: ${e.message}")
            ""
        }
    }

    companion object {
        private const val TAG = "TranslatorManager"

        @Volatile
        private var instance: TranslatorManager? = null

        fun get(): TranslatorManager =
            instance ?: synchronized(this) {
                instance ?: TranslatorManager().also { instance = it }
            }
    }
}
