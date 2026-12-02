package com.jplive.translator.util

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager

/** Tamaño físico real de la pantalla (incluye barras de estado y navegación). */
data class ScreenSize(val width: Int, val height: Int, val densityDpi: Int)

object ScreenMetrics {
    fun real(context: Context): ScreenSize {
        val wm = context.systemService<WindowManager>()
        val dpi = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            ScreenSize(b.width(), b.height(), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            ScreenSize(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }
}
