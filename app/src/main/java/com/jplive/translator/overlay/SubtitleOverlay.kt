package com.jplive.translator.overlay

import com.jplive.translator.util.systemService
import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.jplive.translator.R
import com.jplive.translator.util.Prefs
import com.jplive.translator.util.ScreenMetrics
import kotlin.math.abs

/**
 * Ventana flotante tipo subtítulo de cine, arrastrable verticalmente.
 * Fondo #CC000000 con esquinas redondeadas, texto blanco con sombra
 * y línea superior opcional con la transcripción japonesa.
 */
class SubtitleOverlay(private val context: Context, private val prefs: Prefs) {

    private val wm = context.systemService<WindowManager>()
    private val main = Handler(Looper.getMainLooper())
    private var root: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var jaView: TextView? = null
    private var esView: TextView? = null
    private val autoHide = Runnable { root?.visibility = View.GONE }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun attach() {
        if (root != null) return
        val screen = ScreenMetrics.real(context)
        val v = LayoutInflater.from(context).inflate(R.layout.overlay_subtitle, null)
        val width = (minOf(screen.width, screen.height) * 0.94f).toInt()
            .coerceAtLeast((screen.width * 0.6f).toInt())
        val p = OverlayParams.touchableFloating(width, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            x = (screen.width - width) / 2
            y = prefs.subtitleY.takeIf { it >= 0 } ?: (screen.height * 0.72f).toInt()
            title = "JPLive-Subtitles"
        }
        jaView = v.requireViewById(R.id.subtitleJa)
        esView = v.requireViewById(R.id.subtitleEs)
        v.visibility = View.GONE

        // Arrastre vertical.
        var startRawY = 0f
        var startY = 0
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = ev.rawY
                    startY = p.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxY = ScreenMetrics.real(context).height - view.height
                    p.y = (startY + (ev.rawY - startRawY).toInt()).coerceIn(0, maxY.coerceAtLeast(0))
                    safeUpdate(view, p)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (abs(ev.rawY - startRawY) > 4f) prefs.subtitleY = p.y
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(v, p)
            root = v
            params = p
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo añadir la ventana de subtítulos", e)
        }
    }

    fun detach() {
        main.removeCallbacks(autoHide)
        val v = root ?: return
        root = null
        params = null
        jaView = null
        esView = null
        try {
            wm.removeViewImmediate(v)
        } catch (e: Exception) {
            Log.w(TAG, "removeView", e)
        }
    }

    /** Muestra una nueva línea de subtítulos. Debe llamarse en el hilo principal. */
    fun show(japanese: String, spanish: String) {
        val v = root ?: return
        val showJa = prefs.showJapaneseLine && japanese.isNotBlank()
        jaView?.text = japanese
        jaView?.visibility = if (showJa) View.VISIBLE else View.GONE
        esView?.text = spanish.ifBlank { "…" }
        v.visibility = View.VISIBLE
        main.removeCallbacks(autoHide)
        val ms = (AUTO_HIDE_BASE_MS + spanish.length * 45L).coerceAtMost(12_000L)
        main.postDelayed(autoHide, ms)
    }

    fun clear() {
        main.removeCallbacks(autoHide)
        root?.visibility = View.GONE
    }

    /** Oculta (sin perder el texto) durante la captura OCR. */
    fun setHiddenForCapture(hidden: Boolean) {
        root?.alpha = if (hidden) 0f else 1f
    }

    private fun safeUpdate(view: View, p: WindowManager.LayoutParams) {
        try {
            wm.updateViewLayout(view, p)
        } catch (e: Exception) {
            Log.w(TAG, "updateViewLayout", e)
        }
    }

    private companion object {
        const val TAG = "SubtitleOverlay"
        const val AUTO_HIDE_BASE_MS = 4_000L
    }
}
