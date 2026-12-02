package com.jplive.translator.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.jplive.translator.overlay.SubtitleOverlay
import com.jplive.translator.util.AppState
import com.jplive.translator.util.Prefs

/**
 * Modo 3 (experimental): "puente" con la Traducción instantánea de Google Traductor.
 *
 * Google Traductor escucha y traduce (con internet) en su propia ventana; aquí se lee,
 * con el servicio de accesibilidad, el texto japonés/español que va mostrando y se
 * presenta en nuestra ventana de subtítulos (con historial). Sugerencia: abrir Google
 * Traductor en ventana emergente pequeña o pantalla dividida mientras se ve el video.
 *
 * Solo lee ventanas del paquete de Google Traductor; nada se guarda ni se envía.
 */
class TranslateBridge(private val service: AccessibilityService, private val prefs: Prefs) {

    private val main = Handler(Looper.getMainLooper())
    private val overlay = SubtitleOverlay(
        service, prefs, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    )
    private var scanScheduled = false
    private var lastSignature = ""

    fun start() {
        overlay.attach()
        overlay.setInfo("Modo 3: abre la Traducción instantánea de Google Traductor y pulsa Iniciar")
        scheduleScan()
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        scanScheduled = false
        overlay.detach()
    }

    fun onEvent(event: AccessibilityEvent) {
        if (event.packageName?.toString() != TRANSLATE_PKG) return
        scheduleScan()
    }

    /** Agrupa ráfagas de eventos: como mucho una lectura cada 250 ms. */
    private fun scheduleScan() {
        if (scanScheduled) return
        scanScheduled = true
        main.postDelayed({
            scanScheduled = false
            try {
                scan()
            } catch (e: Exception) {
                Log.w(TAG, "Lectura de Google Traductor fallida", e)
            }
        }, SCAN_DELAY_MS)
    }

    private fun scan() {
        val roots = service.windows.mapNotNull { it.root }
            .filter { it.packageName?.toString() == TRANSLATE_PKG }
        if (roots.isEmpty()) return

        val texts = ArrayList<TextNode>()
        val dump = StringBuilder()
        for (root in roots) collect(root, 0, texts, dump)
        AppState.bridgeDump.value = dump.toString().take(DUMP_LIMIT)

        val pairs = pair(texts.filter { isContent(it) })
        val signature = pairs.joinToString("|") { it.first + "→" + it.second }
        if (signature == lastSignature) return
        lastSignature = signature
        if (pairs.isNotEmpty()) overlay.replaceAll(pairs)
    }

    private class TextNode(val text: String, val clickable: Boolean, val viewId: String, val bounds: Rect)

    private fun collect(node: AccessibilityNodeInfo, depth: Int, out: MutableList<TextNode>, dump: StringBuilder) {
        val text = node.text?.toString()?.trim().orEmpty()
        val id = node.viewIdResourceName.orEmpty()
        if (dump.length < DUMP_LIMIT) {
            dump.append("  ".repeat(depth.coerceAtMost(12)))
                .append(node.className?.toString()?.substringAfterLast('.') ?: "?")
            if (id.isNotEmpty()) dump.append(" #").append(id.substringAfter(":id/"))
            if (node.isClickable) dump.append(" [click]")
            if (text.isNotEmpty()) dump.append(" \"").append(text.take(80)).append('"')
            dump.append('\n')
        }
        if (text.isNotEmpty()) {
            val r = Rect()
            node.getBoundsInScreen(r)
            out += TextNode(text, node.isClickable, id, r)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, depth + 1, out, dump)
        }
    }

    /** Descarta botones y etiquetas de la interfaz; se queda con el texto hablado/traducido. */
    private fun isContent(n: TextNode): Boolean {
        if (n.clickable) return false
        if (n.text.length < 2) return false
        if (n.text in uiLabels) return false
        if (uiPrefixes.any { n.text.startsWith(it) }) return false
        return true
    }

    /**
     * Empareja en orden de lectura: un texto japonés abre una línea y el texto en
     * español que le sigue es su traducción.
     */
    private fun pair(nodes: List<TextNode>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var ja: String? = null
        for (n in nodes) {
            if (japanese.containsMatchIn(n.text)) {
                ja?.let { out += it to "" }
                ja = n.text
            } else if (latin.containsMatchIn(n.text)) {
                out += (ja ?: "") to n.text
                ja = null
            }
        }
        ja?.let { out += it to "" }
        return out
    }

    companion object {
        const val TRANSLATE_PKG = "com.google.android.apps.translate"
        private const val TAG = "TranslateBridge"
        private const val SCAN_DELAY_MS = 250L
        private const val DUMP_LIMIT = 12_000

        private val japanese = Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF]")
        private val latin = Regex("[A-Za-zÁÉÍÓÚÑáéíóúñ]{2,}")

        private val uiLabels = setOf(
            "Japonés", "Español", "Su idioma", "Tu idioma", "Traducción instantánea",
            "Iniciar", "Detener", "Pausar", "Reanudar", "Escucha", "Conversación",
            "Solo texto", "Traductor", "Google Traductor", "Escuchando…", "Escuchando...",
            "Cerrar", "Más opciones", "Configuración", "Japanese", "Spanish"
        )
        private val uiPrefixes = listOf(
            "Colócate el teléfono", "Túrnense para hablar", "Lee las traducciones",
            "Toca para", "Habla ahora", "Di algo"
        )
    }
}
