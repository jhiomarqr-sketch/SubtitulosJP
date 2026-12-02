package com.jplive.translator.util

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("jplive_prefs", Context.MODE_PRIVATE)

    var showJapaneseLine: Boolean
        get() = sp.getBoolean(KEY_JP_LINE, true)
        set(v) = sp.edit().putBoolean(KEY_JP_LINE, v).apply()

    /** Posición vertical (px desde arriba) de la ventana de subtítulos. -1 = por defecto. */
    var subtitleY: Int
        get() = sp.getInt(KEY_SUB_Y, -1)
        set(v) = sp.edit().putInt(KEY_SUB_Y, v).apply()

    var bubbleX: Int
        get() = sp.getInt(KEY_BUBBLE_X, 0)
        set(v) = sp.edit().putInt(KEY_BUBBLE_X, v).apply()

    var bubbleY: Int
        get() = sp.getInt(KEY_BUBBLE_Y, 300)
        set(v) = sp.edit().putInt(KEY_BUBBLE_Y, v).apply()

    private companion object {
        const val KEY_JP_LINE = "show_jp_line"
        const val KEY_SUB_Y = "subtitle_y"
        const val KEY_BUBBLE_X = "bubble_x"
        const val KEY_BUBBLE_Y = "bubble_y"
    }
}
