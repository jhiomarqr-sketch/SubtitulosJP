package com.jplive.translator.overlay

import com.jplive.translator.util.systemService
import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import com.jplive.translator.R
import com.jplive.translator.util.Prefs
import com.jplive.translator.util.ScreenMetrics
import kotlin.math.abs

/**
 * Burbuja flotante minimalista: un toque despliega
 * [Pausar/Reanudar] [Traducir ahora] [Cerrar]. Se puede arrastrar libremente.
 */
class ControlBubble(
    private val context: Context,
    private val prefs: Prefs,
    private val onTogglePause: () -> Unit,
    private val onScanNow: () -> Unit,
    private val onClose: () -> Unit
) {
    private val wm = context.systemService<WindowManager>()
    private var root: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var pauseBtn: TextView? = null
    private var mainBtn: TextView? = null

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun attach() {
        if (root != null) return
        val v = LayoutInflater.from(context).inflate(R.layout.overlay_bubble, null)
        val p = OverlayParams.touchableFloating(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            x = prefs.bubbleX
            y = prefs.bubbleY
            title = "JPLive-Bubble"
        }

        val main = v.requireViewById<TextView>(R.id.bubbleMain)
        val actions = v.requireViewById<View>(R.id.bubbleActions)
        val pause = v.requireViewById<TextView>(R.id.bubblePause)
        pause.setOnClickListener { onTogglePause() }
        v.requireViewById<View>(R.id.bubbleScan).setOnClickListener {
            actions.visibility = View.GONE
            onScanNow()
        }
        v.requireViewById<View>(R.id.bubbleClose).setOnClickListener { onClose() }

        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        main.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = p.x; startY = p.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val screen = ScreenMetrics.real(context)
                        p.x = (startX + dx.toInt()).coerceIn(0, (screen.width - v.width).coerceAtLeast(0))
                        p.y = (startY + dy.toInt()).coerceIn(0, (screen.height - v.height).coerceAtLeast(0))
                        safeUpdate(v, p)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        prefs.bubbleX = p.x
                        prefs.bubbleY = p.y
                    } else {
                        actions.visibility =
                            if (actions.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }

        try {
            wm.addView(v, p)
            root = v
            params = p
            pauseBtn = pause
            mainBtn = main
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo añadir la burbuja", e)
        }
    }

    fun setPaused(paused: Boolean) {
        pauseBtn?.text = if (paused) "▶" else "⏸"
        mainBtn?.alpha = if (paused) 0.55f else 1f
    }

    fun setHiddenForCapture(hidden: Boolean) {
        root?.alpha = if (hidden) 0f else 1f
    }

    fun detach() {
        val v = root ?: return
        root = null
        params = null
        pauseBtn = null
        mainBtn = null
        try {
            wm.removeViewImmediate(v)
        } catch (e: Exception) {
            Log.w(TAG, "removeView", e)
        }
    }

    private fun safeUpdate(view: View, p: WindowManager.LayoutParams) {
        try {
            wm.updateViewLayout(view, p)
        } catch (e: Exception) {
            Log.w(TAG, "updateViewLayout", e)
        }
    }

    private companion object {
        const val TAG = "ControlBubble"
    }
}
