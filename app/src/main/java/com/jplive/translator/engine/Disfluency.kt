package com.jplive.translator.engine

/**
 * Limpieza de balbuceos y muletillas del japonés hablado antes de traducir:
 *  - Tartamudeos: 「わ、わたし」→「わたし」, 「あ、あの」→「あの」.
 *  - Muletillas: えっと, えーと, あのー, えー, うーん, そのー, んー… (al inicio o entre comas).
 * Si después de limpiar no queda nada con significado, la frase se descarta.
 */
object Disfluency {

    // Sílaba repetida tras coma/pausa: 「わ、わたし」「そ、そんな」
    private val stutter = Regex("([\\u3040-\\u30FF])[、…‥・\\s]+(?=\\1)")

    // Muletillas (con alargamientos opcionales) seguidas de pausa o al final.
    private val fillers = Regex(
        "(?:^|(?<=[、。！？!?\\s]))" +
            "(?:えっ?と+|え[ーぇ〜]+と?|ええと|あの(?=[、…‥]|$)|あの[ーぉ〜]+|あのう|あのね[ー〜]*|" +
            "う[ーぅ〜]*ん[ーっ〜]*と?|ん[ーっ〜]+|その[ーぉ〜]+|まあ[ー〜]*(?=、)|なんか(?=、)|" +
            "うんと|あー+|え[ーっ]*と[ーっ]*)" +
            "[、…‥・〜ー\\s]*"
    )

    private val leadingPunct = Regex("^[、。…‥・\\s]+")
    private val repeatedPunct = Regex("([、。])[、。]+")
    private val meaningful = Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF]")

    /** Devuelve la frase limpia o "" si era solo balbuceo/muletillas. */
    fun clean(japanese: String): String {
        var s = japanese.trim()
        repeat(2) { s = s.replace(stutter, "") }
        repeat(2) { s = s.replace(fillers, "") }
        s = s.replace(repeatedPunct, "$1").replace(leadingPunct, "").trim()
        if (!meaningful.containsMatchIn(s)) return ""
        return s
    }
}
