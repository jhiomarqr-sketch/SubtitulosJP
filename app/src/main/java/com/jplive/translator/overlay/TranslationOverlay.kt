package com.jplive.translator.overlay

import com.jplive.translator.util.systemService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.WindowManager

/**
 * Bloque de texto traducido con su posición en coordenadas de pantalla.
 * refining = traducción rápida provisional (se mostrará en gris/cursiva).
 */
data class TranslatedBlock(val screenRect: Rect, val text: String, val refining: Boolean = false)

/**
 * Capa a pantalla completa (TYPE_APPLICATION_OVERLAY, no táctil) que dibuja
 * las traducciones sobre la posición original de cada bloque japonés.
 */
class TranslationOverlay(private val context: Context) {

    private val wm = context.systemService<WindowManager>()
    private var view: TranslationOverlayView? = null

    val isAttached: Boolean get() = view != null

    fun attach() {
        if (view != null) return
        val v = TranslationOverlayView(context)
        try {
            wm.addView(v, OverlayParams.fullScreenPassThrough(context))
            view = v
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo añadir la capa de traducción", e)
        }
    }

    fun detach() {
        val v = view ?: return
        view = null
        try {
            wm.removeViewImmediate(v)
        } catch (e: Exception) {
            Log.w(TAG, "removeView", e)
        }
    }

    fun show(blocks: List<TranslatedBlock>) {
        view?.setBlocks(blocks)
    }

    fun clear() {
        view?.setBlocks(emptyList())
    }

    /** Oculta momentáneamente la capa (para que el OCR no lea su propia traducción). */
    fun setHidden(hidden: Boolean) {
        view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    private companion object {
        const val TAG = "TranslationOverlay"
    }
}

@SuppressLint("ViewConstructor")
private class TranslationOverlayView(context: Context) : View(context) {

    private class Item(val rect: RectF, val layout: StaticLayout, val pad: Float)

    private val dm = context.resources.displayMetrics
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, dm)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 16, 16, 20) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 215, 38, 61)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val minText = sp(9f)
    private val maxText = sp(20f)
    private val minWidth = dp(72f)
    private val radius = dp(4f)

    private var pending: List<TranslatedBlock> = emptyList()
    private var items: List<Item> = emptyList()
    private val loc = IntArray(2)

    init {
        setWillNotDraw(false)
    }

    fun setBlocks(blocks: List<TranslatedBlock>) {
        pending = blocks
        items = emptyList()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        items = emptyList()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pending.isEmpty()) return
        if (items.isEmpty()) items = buildItems()
        for (item in items) {
            canvas.drawRoundRect(item.rect, radius, radius, bgPaint)
            canvas.drawRoundRect(item.rect, radius, radius, borderPaint)
            canvas.save()
            canvas.translate(item.rect.left + item.pad, item.rect.top + item.pad)
            item.layout.draw(canvas)
            canvas.restore()
        }
    }

    /** Convierte coordenadas de pantalla a coordenadas locales y ajusta el tamaño de letra. */
    private fun buildItems(): List<Item> {
        getLocationOnScreen(loc)
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val out = ArrayList<Item>(pending.size)
        for (b in pending) {
            val r = RectF(b.screenRect)
            r.offset(-loc[0].toFloat(), -loc[1].toFloat())
            if (r.width() < minWidth) {
                val extra = (minWidth - r.width()) / 2f
                r.left -= extra
                r.right += extra
            }
            if (r.left < 0f) r.offset(-r.left, 0f)
            if (r.right > viewW) r.offset(viewW - r.right, 0f)
            r.left = r.left.coerceAtLeast(0f)

            val pad = dp(3f)
            val innerW = (r.width() - 2 * pad).toInt().coerceAtLeast(1)
            val innerH = r.height() - 2 * pad

            // Tamaño inicial ≈ alto de una línea del original, y se reduce hasta que quepa.
            var size = innerH.coerceIn(minText, maxText)
            var layout = makeLayout(b.text, size, innerW, b.refining)
            while (layout.height > innerH && size > minText) {
                size = (size - sp(1f)).coerceAtLeast(minText)
                layout = makeLayout(b.text, size, innerW, b.refining)
            }
            // Si ni con el tamaño mínimo cabe, la caja crece hacia abajo.
            if (layout.height > innerH) {
                r.bottom = r.top + layout.height + 2 * pad
            }
            if (r.bottom > viewH) r.offset(0f, viewH - r.bottom)
            out += Item(r, layout, pad)
        }
        return out
    }

    private fun makeLayout(text: String, size: Float, width: Int, provisional: Boolean): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (provisional) Color.argb(190, 255, 255, 255) else Color.WHITE
            textSize = size
            if (provisional) textSkewX = -0.2f
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .build()
    }
}
