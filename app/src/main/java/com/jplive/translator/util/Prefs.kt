package com.jplive.translator.util

import android.content.Context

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

    var bubbleX: Int
        get() = sp.getInt(KEY_BUBBLE_X, 0)
        set(v) = sp.edit().putInt(KEY_BUBBLE_X, v).apply()

    var bubbleY: Int
        get() = sp.getInt(KEY_BUBBLE_Y, 300)
        set(v) = sp.edit().putInt(KEY_BUBBLE_Y, v).apply()

    private companion object {
        const val KEY_JP_LINE = "show_jp_line"
        const val KEY_SUB_BOTTOM = "subtitle_bottom"
        const val KEY_SUB_LINES = "subtitle_lines"
        const val KEY_PRECISION = "precision_mode"
        const val KEY_BUBBLE_X = "bubble_x"
        const val KEY_BUBBLE_Y = "bubble_y"
    }
}
