package com.jplive.translator.ocr

/**
 * Limpieza de texto japonés antes de traducir, pensada para guiones,
 * novelas visuales, chats y diálogos coloquiales.
 */
object TextCleaner {

    private val lineBreaks = Regex("[\\r\\n\\u2028\\u2029]+")
    private val decorative = Regex("[♡♥❤❣💕💖💗💓★☆♪♫♬✨※◆◇■□●○◎▼▽▲△]+")
    private val ellipsis = Regex("…+|‥+|・{2,}|\\.{3,}|。{2,}")
    private val spaces = Regex("[ \\t\\u3000]+")
    private val spaceAroundJa = Regex("(?<=[\\u3000-\\u30FF\\u4E00-\\u9FFF]) (?=[\\u3000-\\u30FF\\u4E00-\\u9FFF])")
    private val japanese = Regex("[\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uFF66-\\uFF9F]")
    private val onlyPunct = Regex("^[\\p{P}\\p{S}\\s]*$")

    fun clean(raw: String): String {
        var s = raw
        // 1. Unir líneas: en japonés no hay espacios entre palabras.
        s = s.replace(lineBreaks, "")
        // 2. Símbolos decorativos -> espacio.
        s = s.replace(decorative, " ")
        // 3. Puntos suspensivos (… / ‥ / ・・ / ...) -> 。
        s = s.replace(ellipsis, "。")
        // 4. Espacios normalizados y eliminados entre caracteres japoneses.
        s = s.replace(spaces, " ")
        s = s.replace(spaceAroundJa, "")
        s = s.trim().trimStart('。')
        return if (onlyPunct.matches(s)) "" else s
    }

    fun containsJapanese(text: String): Boolean = japanese.containsMatchIn(text)
}
