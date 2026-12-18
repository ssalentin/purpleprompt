package dev.t3talk

import org.json.JSONObject

internal data class SpokenVoice(val id: String, val name: String, val accent: String, val preview: String?)
internal data class VoiceList(val account: Boolean, val selected: String, val voices: List<SpokenVoice>)

internal const val LIVE_12 = "gpt-live-1.2"
private val videoModel = Regex("""gpt-live-1\.2(?:-codex)?(?:-\d{4}-\d{2}-\d{2})?""")
internal fun supportsVideo(model: String) = videoModel.matches(model)
internal val replyTiming = linkedMapOf("low" to "Länger warten", "medium" to "Ausgewogen", "high" to "Früh antworten")

internal val languages = linkedMapOf(
    "de" to "Deutsch", "de-AT" to "Deutsch · Österreich", "de-CH" to "Schweizerdeutsch",
    "auto" to "Automatisch", "en" to "Englisch", "fr" to "Französisch", "es" to "Spanisch",
    "it" to "Italienisch", "nl" to "Niederländisch", "pt" to "Portugiesisch", "pl" to "Polnisch",
    "tr" to "Türkisch", "hi" to "Hindi", "ja" to "Japanisch", "ko" to "Koreanisch",
)
internal val liveLanguages = languages + linkedMapOf(
    "zh" to "Chinesisch · Mandarin", "ar-EG" to "Arabisch · Ägypten", "es-ES" to "Spanisch · Spanien",
    "en-GB" to "Englisch · UK", "en-IN" to "Englisch · Indien",
    "en-IE" to "Englisch · Irland", "en-AU" to "Englisch · Australien",
)

internal val styles = linkedMapOf(
    "natural" to "Natürlich", "warm" to "Herzlich", "calm" to "Ruhig", "lively" to "Lebhaft", "concise" to "Kurz & direkt",
)
internal val speeds = linkedMapOf("slow" to "Langsamer", "normal" to "Normal", "fast" to "Schneller")
internal val pitches = linkedMapOf("low" to "Tiefer", "normal" to "Natürlich", "high" to "Höher")
internal val reactions = linkedMapOf("quiet" to "Still zuhören", "natural" to "Natürlich", "lively" to "Gesprächig")
internal val greetings = linkedMapOf("natural" to "Spontan", "personal" to "Eigener Gruß", "off" to "Ohne Begrüßung")
internal val settleModes = linkedMapOf("lookups" to "Kurze Auskünfte", "all" to "Alle neuen Aufträge", "off" to "Aus")

internal fun liveName(model: String) = when (model) {
    LIVE_12 -> "GPT-Live 1.2"
    "gpt-live-1.1", "gpt-live-1.1-codex" -> "GPT-Live 1.1"
    "gpt-live-1" -> "GPT-Live 1"
    else -> if (supportsVideo(model)) "GPT-Live 1.2" else model
}

/** The account voice is not a per-session preference. It has a separate, explicit write path. */
internal data class Speech(
    val language: String = "de",
    val style: String = "natural",
    val pace: String = "normal",
    val pitch: String = "normal",
    val reactions: String = "natural",
    val interject: Boolean = false,
    val greeting: String = "natural",
    val salutation: String = "",
    val custom: String = "",
    val model: String? = null,
    val eagerness: String = "medium",
) {
    val languageName get() = liveLanguages.getValue(language)

    fun forSession(): JSONObject = JSONObject()
        .put("language", language).put("style", style).put("pace", pace).put("pitch", pitch)
        .put("reactions", reactions).put("interject", interject).put("model", model)
        .put("custom", custom).apply { if (model == LIVE_12) put("eagerness", eagerness) }

    fun save(): String = forSession().put("greeting", greeting).put("salutation", salutation)
        .put("eagerness", eagerness).put("modelVersion", 2).toString()

    fun phoneGreeting(farewell: Boolean = false): String {
        if (!farewell && greeting == "off") return ""
        if (!farewell && greeting == "personal" && salutation.isNotBlank()) return salutation
        val pair = when (language.substringBefore('-')) {
            "en" -> "Hi, how can I help?" to "Bye, talk to you soon!"
            "fr" -> "Bonjour, je t’écoute." to "Au revoir, à bientôt !"
            "es" -> "Hola, te escucho." to "¡Hasta pronto!"
            "it" -> "Ciao, ti ascolto." to "Ciao, a presto!"
            "nl" -> "Hallo, ik luister." to "Tot ziens!"
            "pt" -> "Olá, estou ouvindo." to "Até logo!"
            "pl" -> "Cześć, słucham." to "Do usłyszenia!"
            "tr" -> "Merhaba, seni dinliyorum." to "Görüşürüz!"
            "hi" -> "नमस्ते, बताइए।" to "फिर मिलेंगे!"
            "ja" -> "こんにちは。どうぞ。" to "またね。"
            "ko" -> "안녕하세요. 말씀하세요." to "또 만나요."
            "zh" -> "你好，有什么可以帮你？" to "再见！"
            "ar" -> "أهلًا، أقدر أساعدك إزاي؟" to "مع السلامة!"
            else -> "Hallo, ich höre zu." to "Tschüss, bis bald!"
        }
        return if (farewell) pair.second else pair.first
    }

    fun welcome(): String? = when (greeting) {
        "off" -> null
        "personal" -> "Greet the caller now. Say just these words and then listen: " + JSONObject.quote(salutation)
        else -> "Greet the caller now with one short, spontaneous and friendly line in " +
            (if (language == "auto") "Deutsch" else languageName) +
            ". Vary your wording. Then pause and listen. Give way immediately if the caller starts speaking."
    }

    companion object {
        fun read(encoded: String?, models: List<String>): Speech {
            val obj = runCatching { JSONObject(encoded.orEmpty()) }.getOrNull() ?: JSONObject()
            fun option(name: String, options: Map<String, String>, fallback: String) =
                obj.optString(name).takeIf { it in options } ?: fallback
            val salutation = obj.optString("salutation").take(80).trim()
            // Older versions saved the sole Codex option and the default API model
            // even when only the greeting changed. Keep later explicit downgrades.
            val saved = obj.optString("model").takeIf { it in models }
            val migrate = LIVE_12 in models && obj.optInt("modelVersion") < 2 &&
                saved in setOf("gpt-live-1.1", "gpt-live-1.1-codex")
            return Speech(
                language = option("language", if (LIVE_12 in models) liveLanguages else languages, "de"),
                style = option("style", styles, "natural"),
                pace = option("pace", speeds, "normal"), pitch = option("pitch", pitches, "normal"),
                reactions = option("reactions", dev.t3talk.reactions, "natural"),
                interject = obj.optBoolean("interject"),
                greeting = option("greeting", greetings, "natural")
                    .takeUnless { it == "personal" && salutation.isBlank() } ?: "natural",
                salutation = salutation, custom = obj.optString("custom").take(800).trim(),
                model = if (migrate) LIVE_12 else saved ?: models.firstOrNull(),
                eagerness = option("eagerness", replyTiming, "medium"),
            )
        }
    }
}
