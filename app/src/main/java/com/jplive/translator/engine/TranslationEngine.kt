package com.jplive.translator.engine

/** Línea ya traducida que sirve de contexto para la siguiente. */
data class HistoryLine(val japanese: String, val spanish: String)

/** Motor de traducción japonés → español local. */
interface TranslationEngine {
    val name: String

    /** true si aprovecha [HistoryLine] (frases previas) para resolver sujetos omitidos, etc. */
    val usesContext: Boolean

    /** Traduce [japanese]. Devuelve "" si falla. */
    suspend fun translate(japanese: String, history: List<HistoryLine> = emptyList()): String
}
