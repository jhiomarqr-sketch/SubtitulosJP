package com.jplive.translator.engine

import com.jplive.translator.translate.TranslatorManager

/** Motor base rápido: ML Kit Translate on-device (ja → es). Ignora el contexto. */
class MlKitTranslationEngine(private val manager: TranslatorManager = TranslatorManager.get()) :
    TranslationEngine {
    override val name = "ML Kit (rápido)"
    override val usesContext = false

    override suspend fun translate(japanese: String, history: List<HistoryLine>): String =
        manager.translate(japanese)
}
