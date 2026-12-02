package com.jplive.translator.ocr

import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min

/** Texto japonés ya limpio con su caja en pantalla y alto medio de línea. */
data class OcrBlock(val rect: Rect, val text: String, val lineHeight: Int)

/**
 * Une bloques consecutivos que pertenecen al mismo párrafo/oración cuando ML Kit
 * los separa (texto partido entre líneas o bloques), para traducir frases completas.
 *
 * Dos bloques A (arriba) y B (abajo) se unen si:
 *  - B empieza justo debajo de A (hueco < 0,9 × alto de línea),
 *  - se solapan horizontalmente al menos un 50 % del más estrecho, y
 *  - A NO termina en puntuación de fin de frase (。！？!?」』）) — así no se mezclan
 *    burbujas de chat o diálogos distintos.
 */
object BlockGrouper {

    private val sentenceEnd = Regex("[。．！？!?」』）)】]$")

    fun group(blocks: List<OcrBlock>): List<OcrBlock> {
        if (blocks.size < 2) return blocks
        // Orden de lectura: de arriba abajo, y de izquierda a derecha en la misma altura.
        val sorted = blocks.sortedWith(compareBy({ it.rect.top / max(1, it.lineHeight / 2) }, { it.rect.left }))
        val out = ArrayList<OcrBlock>(sorted.size)
        var current = sorted.first()
        for (next in sorted.drop(1)) {
            current = if (shouldMerge(current, next)) merge(current, next) else {
                out += current
                next
            }
        }
        out += current
        return out
    }

    private fun shouldMerge(a: OcrBlock, b: OcrBlock): Boolean {
        if (sentenceEnd.containsMatchIn(a.text)) return false
        val gap = b.rect.top - a.rect.bottom
        val lh = max(a.lineHeight, b.lineHeight).coerceAtLeast(8)
        if (gap < -lh / 2 || gap > lh * 0.9f) return false
        val overlap = min(a.rect.right, b.rect.right) - max(a.rect.left, b.rect.left)
        val narrower = min(a.rect.width(), b.rect.width()).coerceAtLeast(1)
        return overlap >= narrower * 0.5f
    }

    private fun merge(a: OcrBlock, b: OcrBlock): OcrBlock {
        val r = Rect(a.rect)
        r.union(b.rect)
        return OcrBlock(r, a.text + b.text, (a.lineHeight + b.lineHeight) / 2)
    }
}
