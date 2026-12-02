package com.jplive.translator.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import com.jplive.translator.R
import com.jplive.translator.util.Prefs
import com.jplive.translator.util.ScreenMetrics
import com.jplive.translator.util.systemService
import kotlin.math.abs

/**
 * Ventana flotante tipo subtítulo de cine con HISTORIAL de frases:
 * muestra las últimas N líneas (la más reciente abajo, las anteriores atenuadas),
 * así no se pierde ninguna frase aunque la transcripción vaya con retraso.
 *
 * Anclada por abajo: al llegar más líneas crece hacia arriba, como un chat.
 * Arrastrable verticalmente.
 */
class SubtitleOverlay(
    private val context: Context,
    private val prefs: Prefs,
    /** TYPE_APPLICATION_OVERLAY (servicio) o TYPE_ACCESSIBILITY_OVERLAY (puente con Google Traductor). */
    private val windowType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
) {

    /** refining = traducción rápida provisional, a la espera de la de alta precisión. */
    private class Entry(val id: Long, val ja: String, var es: String, var refining: Boolean, var stats: String = "")

    private var nextId = 1L

    private val wm = context.systemService<WindowManager>()
    private val main = Handler(Looper.getMainLooper())
    private val inflater = LayoutInflater.from(context)
    private val history = ArrayDeque<Entry>()

    private var root: View? = null
    private var linesBox: ViewGroup? = null
    private var statusView: TextView? = null
    private var infoText: String? = null
    private var pending = 0

    private val autoHide = Runnable {
        history.clear()
        renderLines()
        updateVisibility()
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun attach() {
        if (root != null) return
        val screen = ScreenMetrics.real(context)
        val v = inflater.inflate(R.layout.overlay_subtitle, null)
        val width = (minOf(screen.width, screen.height) * 0.94f).toInt()
            .coerceAtLeast((screen.width * 0.6f).toInt())
        val p = OverlayParams.touchableFloating(width, WindowManager.LayoutParams.WRAP_CONTENT, windowType).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (screen.width - width) / 2
            // y = distancia desde el borde inferior de la pantalla
            y = prefs.subtitleBottom.takeIf { it >= 0 } ?: (screen.height * 0.12f).toInt()
            title = "JPLive-Subtitles"
        }
        linesBox = v.requireViewById(R.id.subtitleLines)
        statusView = v.requireViewById(R.id.subtitleStatus)
        v.visibility = View.GONE

        // Arrastre vertical (hacia arriba = y mayor, porque y se mide desde abajo).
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
                    p.y = (startY - (ev.rawY - startRawY).toInt()).coerceIn(0, maxY.coerceAtLeast(0))
                    safeUpdate(view, p)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (abs(ev.rawY - startRawY) > 4f) prefs.subtitleBottom = p.y
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(v, p)
            root = v
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo añadir la ventana de subtítulos", e)
        }
    }

    fun detach() {
        main.removeCallbacks(autoHide)
        history.clear()
        val v = root ?: return
        root = null
        linesBox = null
        statusView = null
        try {
            wm.removeViewImmediate(v)
        } catch (e: Exception) {
            Log.w(TAG, "removeView", e)
        }
    }

    /**
     * Añade una frase al historial y devuelve su id (para refinarla luego).
     * Debe llamarse en el hilo principal.
     */
    fun addLine(japanese: String, spanish: String, refining: Boolean = false, stats: String = ""): Long {
        val id = nextId++
        if (root == null) return id
        history.addLast(Entry(id, japanese, spanish.ifBlank { "…" }, refining, stats))
        val max = prefs.subtitleLines.coerceIn(1, MAX_LINES)
        while (history.size > max) history.removeFirst()
        infoText = null
        renderLines()
        updateVisibility()
        main.removeCallbacks(autoHide)
        main.postDelayed(autoHide, AUTO_HIDE_MS)
        return id
    }

    /** Sustituye la traducción provisional por la de alta precisión (si la frase sigue visible). */
    fun refineLine(id: Long, spanish: String?, stats: String? = null) {
        val e = history.firstOrNull { it.id == id } ?: return
        if (!spanish.isNullOrBlank()) e.es = spanish
        if (stats != null) e.stats = stats
        e.refining = false
        renderLines()
        main.removeCallbacks(autoHide)
        main.postDelayed(autoHide, AUTO_HIDE_MS)
    }

    /**
     * Sustituye todo el historial (lo usa el puente con Google Traductor, cuyo texto
     * se va corrigiendo mientras la persona habla).
     */
    fun replaceAll(lines: List<Pair<String, String>>) {
        if (root == null) return
        val max = prefs.subtitleLines.coerceIn(1, MAX_LINES)
        history.clear()
        lines.takeLast(max).forEach { (ja, es) ->
            history.addLast(Entry(nextId++, ja, es.ifBlank { "…" }, refining = es.isBlank()))
        }
        infoText = null
        renderLines()
        updateStatus()
        updateVisibility()
        main.removeCallbacks(autoHide)
        if (history.isNotEmpty()) main.postDelayed(autoHide, AUTO_HIDE_MS)
    }

    /** Mensaje informativo pequeño (p. ej. "Cargando Whisper…"). null = ocultar. */
    fun setInfo(text: String?) {
        infoText = text
        updateStatus()
        updateVisibility()
    }

    /** Número de frases detectadas que aún se están transcribiendo/traduciendo. */
    fun setPending(count: Int) {
        pending = count
        updateStatus()
        updateVisibility()
    }

    fun clear() {
        main.removeCallbacks(autoHide)
        history.clear()
        pending = 0
        renderLines()
        updateStatus()
        updateVisibility()
    }

    /** Oculta (sin perder el texto) durante la captura OCR. */
    fun setHiddenForCapture(hidden: Boolean) {
        root?.alpha = if (hidden) 0f else 1f
    }

    private fun renderLines() {
        val box = linesBox ?: return
        box.removeAllViews()
        val showJa = prefs.showJapaneseLine
        val last = history.size - 1
        history.forEachIndexed { i, e ->
            val row = inflater.inflate(R.layout.item_subtitle_line, box, false)
            val ja = row.requireViewById<TextView>(R.id.lineJa)
            val es = row.requireViewById<TextView>(R.id.lineEs)
            ja.text = e.ja
            ja.visibility = if (showJa && e.ja.isNotBlank()) View.VISIBLE else View.GONE
            es.text = e.es
            val st = row.requireViewById<TextView>(R.id.lineStats)
            st.text = e.stats
            st.visibility = if (prefs.showTimings && e.stats.isNotEmpty()) View.VISIBLE else View.GONE
            if (e.refining) {
                // Traducción rápida provisional: gris y en cursiva hasta que llegue la precisa.
                es.setTypeface(es.typeface, android.graphics.Typeface.BOLD_ITALIC)
                es.setTextColor(0xB3FFFFFF.toInt())
            }
            // La frase más reciente resalta; las anteriores quedan atenuadas y algo más pequeñas.
            if (i != last) {
                row.alpha = 0.6f
                es.textSize = 15f
            }
            box.addView(row)
        }
    }

    private fun updateStatus() {
        val sv = statusView ?: return
        val text = when {
            pending > 0 -> if (pending == 1) "🎧 Transcribiendo…" else "🎧 Transcribiendo… ($pending en cola)"
            else -> infoText
        }
        sv.text = text.orEmpty()
        sv.gravity = if (history.isEmpty()) Gravity.CENTER else Gravity.END
        sv.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateVisibility() {
        val v = root ?: return
        val hasStatus = statusView?.visibility == View.VISIBLE
        v.visibility = if (history.isNotEmpty() || hasStatus) View.VISIBLE else View.GONE
    }

    private fun safeUpdate(view: View, p: WindowManager.LayoutParams) {
        try {
            wm.updateViewLayout(view, p)
        } catch (e: Exception) {
            Log.w(TAG, "updateViewLayout", e)
        }
    }

    companion object {
        private const val TAG = "SubtitleOverlay"
        const val MAX_LINES = 6
        private const val AUTO_HIDE_MS = 15_000L
    }
}
