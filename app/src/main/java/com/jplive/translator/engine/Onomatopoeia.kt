package com.jplive.translator.engine

/**
 * Detecta frases que son SOLO sonidos vocales (risas, suspiros, jadeos, exclamaciones):
 * 「ふふっ」「はぁ…」「あぁっ」「んっ」「えっ？」.
 *
 * Whisper las transcribe como si fueran palabras y los traductores las convierten en
 * frases sin sentido. Aquí se sustituyen por una descripción breve (o se ocultan)
 * sin pasar por el traductor.
 *
 * Las palabras con significado (はい, うん, いや, ええ, おい, ねえ…) NO se tocan.
 */
object Onomatopoeia {

    /** Signos que se ignoran al analizar. */
    private val noise = Regex("[\\s、。，．,.!！?？…‥・〜～ー―\\-っッ♡♥☆★♪「」『』()（）\"]")

    /** Kana que forman sonidos vocales (vocales, ん, h-, f-, k- de risas/jadeos). */
    private val vocalKana = Regex(
        "^[あぁいぃうぅえぇおぉんはひふへほくきアァイィウゥエェオォンハヒフヘホクキ]+$"
    )

    /** Palabras cortas con significado real: se dejan al traductor. */
    private val meaningful = setOf(
        "はい", "うん", "ううん", "いや", "いいえ", "ええ", "おい", "ねえ", "ね", "ほら",
        "へえ", "ほう", "あい", "いい", "うい", "おう", "はあい", "ほい", "あの", "えー"
    )

    private val laugh = Regex("(ふふ|へへ|はは|ほほ|ひひ|くく|あはは|えへ|うふ|フフ|ヘヘ|ハハ|ホホ|ヒヒ|クク)")
    private val sigh = Regex("^(は+[あぁ]*|ふ+[うぅ]*|ほ+[うぅ]*|ハ+[アァ]*|フ+[ウゥ]*)$")

    /** true si [japanese] es únicamente un sonido vocal (sin palabras). */
    fun isOnlySound(japanese: String): Boolean {
        val raw = japanese.trim()
        val core = raw.replace(noise, "")
        if (core.isEmpty()) return raw.isNotEmpty()
        if (core in meaningful || raw.replace(noise, "") in meaningful) return false
        if (core.length > 10) return false
        return vocalKana.matches(core)
    }

    /** Descripción breve en español para un sonido vocal. */
    fun describe(japanese: String): String {
        val raw = japanese.trim()
        val core = raw.replace(noise, "")
        val question = raw.contains('?') || raw.contains('？')
        return when {
            laugh.containsMatchIn(core) -> "(risas)"
            sigh.matches(core) -> "(suspira)"
            core.startsWith("え") || core.startsWith("エ") -> if (question) "¿Eh?" else "¡Eh!"
            core.startsWith("お") || core.startsWith("オ") -> "¡Oh!"
            (core.startsWith("あ") || core.startsWith("ア")) && core.length <= 2 -> "¡Ah!"
            core.startsWith("う") || core.startsWith("ん") || core.startsWith("ウ") || core.startsWith("ン") ->
                if (question) "¿Mm?" else "(murmura)"
            else -> "(exclama)"
        }
    }
}
