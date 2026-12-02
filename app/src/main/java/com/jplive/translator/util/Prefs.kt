package com.jplive.translator.util

import android.content.Context
import android.content.SharedPreferences

class Prefs(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("jplive_prefs", Context.MODE_PRIVATE)

    var showJapaneseLine: Boolean
        get() = sp.getBoolean(KEY_JP_LINE, true)
        set(v) = sp.edit().putBoolean(KEY_JP_LINE, v).apply()

    /** Distancia (px) desde el borde inferior de la ventana de subtítulos. -1 = por defecto. */
    var subtitleBottom: Int
        get() = sp.getInt(KEY_SUB_BOTTOM, -1)
        set(v) = sp.edit().putInt(KEY_SUB_BOTTOM, v).apply()

    /** Cuántas frases recientes muestra la ventana de subtítulos (1–6). */
    var subtitleLines: Int
        get() = sp.getInt(KEY_SUB_LINES, 4)
        set(v) = sp.edit().putInt(KEY_SUB_LINES, v).apply()

    /** Modo precisión: Whisper más exhaustivo + TranslateGemma (más lento, más exacto). */
    var precisionMode: Boolean
        get() = sp.getBoolean(KEY_PRECISION, true)
        set(v) = sp.edit().putBoolean(KEY_PRECISION, v).apply()

    /** Umbral de probabilidad de voz del VAD (0.30–0.80). */
    var vadThreshold: Float
        get() = sp.getFloat(KEY_VAD_THR, 0.5f)
        set(v) = sp.edit().putFloat(KEY_VAD_THR, v).apply()

    /** Pausa de silencio que cierra una frase, en ms (300–900). */
    var vadPauseMs: Int
        get() = sp.getInt(KEY_VAD_PAUSE, 500)
        set(v) = sp.edit().putInt(KEY_VAD_PAUSE, v).apply()

    /** true = Silero VAD (red neuronal); false = VAD por energía (para comparar). */
    var useSileroVad: Boolean
        get() = sp.getBoolean(KEY_SILERO, true)
        set(v) = sp.edit().putBoolean(KEY_SILERO, v).apply()

    /** Frases previas que recibe el traductor LLM como contexto (0–3). */
    var llmContextLines: Int
        get() = sp.getInt(KEY_LLM_CTX, 2)
        set(v) = sp.edit().putInt(KEY_LLM_CTX, v).apply()

    /** Muestra bajo cada subtítulo los tiempos de ASR y traducción (modo pruebas). */
    var showTimings: Boolean
        get() = sp.getBoolean(KEY_TIMINGS, false)
        set(v) = sp.edit().putBoolean(KEY_TIMINGS, v).apply()

    /** Ocultar frases que son solo sonidos (risas, suspiros, jadeos) en vez de describirlas. */
    var hideSounds: Boolean
        get() = sp.getBoolean(KEY_HIDE_SOUNDS, false)
        set(v) = sp.edit().putBoolean(KEY_HIDE_SOUNDS, v).apply()

    /** Quitar tartamudeos/muletillas (えっと, あの…) y descartar frases que solo son balbuceo. */
    var ignoreBabble: Boolean
        get() = sp.getBoolean(KEY_IGNORE_BABBLE, true)
        set(v) = sp.edit().putBoolean(KEY_IGNORE_BABBLE, v).apply()

    /** Modo 3: puente con la Traducción instantánea de Google Traductor. */
    var bridgeEnabled: Boolean
        get() = sp.getBoolean(KEY_BRIDGE, false)
        set(v) = sp.edit().putBoolean(KEY_BRIDGE, v).apply()

    fun registerListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.registerOnSharedPreferenceChangeListener(l)

    fun unregisterListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.unregisterOnSharedPreferenceChangeListener(l)

    var bubbleX: Int
        get() = sp.getInt(KEY_BUBBLE_X, 0)
        set(v) = sp.edit().putInt(KEY_BUBBLE_X, v).apply()

    var bubbleY: Int
        get() = sp.getInt(KEY_BUBBLE_Y, 300)
        set(v) = sp.edit().putInt(KEY_BUBBLE_Y, v).apply()

    companion object {
        const val KEY_JP_LINE = "show_jp_line"
        const val KEY_SUB_BOTTOM = "subtitle_bottom"
        const val KEY_SUB_LINES = "subtitle_lines"
        const val KEY_PRECISION = "precision_mode"
        const val KEY_VAD_THR = "vad_threshold"
        const val KEY_VAD_PAUSE = "vad_pause_ms"
        const val KEY_SILERO = "vad_silero"
        const val KEY_LLM_CTX = "llm_context_lines"
        const val KEY_TIMINGS = "show_timings"
        const val KEY_HIDE_SOUNDS = "hide_sounds"
        const val KEY_IGNORE_BABBLE = "ignore_babble"
        const val KEY_BRIDGE = "bridge_enabled"
        const val KEY_BUBBLE_X = "bubble_x"
        const val KEY_BUBBLE_Y = "bubble_y"
    }
}
