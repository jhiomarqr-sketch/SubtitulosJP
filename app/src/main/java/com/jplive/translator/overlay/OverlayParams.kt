package com.jplive.translator.overlay

import com.jplive.translator.util.systemService
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.os.Build
import android.view.Gravity
import android.view.WindowManager

object OverlayParams {

    /**
     * Ventana a pantalla completa que NO recibe toques ni foco: los gestos
     * de scroll pasan directamente a la app de debajo.
     *
     * Android 12+ bloquea los toques que atraviesan una ventana superpuesta
     * de otra app si su opacidad supera el máximo permitido (0.8 por defecto).
     * Por eso el alpha de la ventana se limita a ese valor.
     */
    fun fullScreenPassThrough(context: Context): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "JPLive-Translations"
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(0)
            }
            alpha = maxPassThroughAlpha(context)
        }
    }

    /** Ventana pequeña que sí recibe toques (arrastre) pero nunca el foco/teclado. */
    fun touchableFloating(
        width: Int,
        height: Int,
        type: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    ): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            width,
            height,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

    private fun maxPassThroughAlpha(context: Context): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 1f
        val max = context.systemService<InputManager>().maximumObscuringOpacityForTouch
        return max.coerceIn(0.5f, 1f)
    }
}
