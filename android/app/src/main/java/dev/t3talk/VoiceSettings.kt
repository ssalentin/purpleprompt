package dev.t3talk

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.widget.ImageView
import android.widget.TextView

/** Per-phone choices. Only the explicit account button can change the ChatGPT voice. */
internal class VoiceSettings(private val host: MainActivity) {
    private val current get() = Talk.speech

    fun show(): Unit = with(host) {
        val catalog = Talk.catalog ?: return
        if (Talk.androidVoice) return phoneSettings()
        val s = current
        val models = catalog.liveModels.associateWith(::liveName)
        val p = open("Stimme & Gespräch")
        val box = p.column
        val headline = box.add(line().apply { background = rounded(0xff2b203d.toInt(), 22); pad(11, 12) })
        headline.add(Orbit(host), 56, 56)
        val words = headline.add(line(false), 0, WRAP, 1f, start = 6)
        val name = words.add(label(Talk.voiceName ?: if (catalog.mode == "chatgpt") "ChatGPT-Stimme" else Talk.voice,
            18, light, true).single())
        words.add(label(s.languageName + "  ·  " + (styles[s.style] ?: ""), 14, lilac).single(), top = 4)
        headline.add(image(R.drawable.arrow, lilac), 20, 20, end = 7)
        headline.isFocusable = true
        headline.contentDescription = "Stimme wählen und anhören"
        headline.setOnClickListener { voices() }
        val model = s.model ?: catalog.liveModels.firstOrNull()
        box.add(row(R.drawable.language, "Sprache", s.languageName) {
            select("Sprache", if (LIVE_12 in models) liveLanguages else languages, s.language) { s.copy(language = it) }
        }, top = 8)
        box.add(row(R.drawable.wave, "Live-Modell", listOfNotNull(model?.let(::liveName), catalog.source).joinToString(" · "),
            action = if (models.size < 2) null else ({
                select("Live-Modell", models, model.orEmpty()) { s.copy(model = it) }
            })))
        if (model == LIVE_12 && catalog.liveVideo) {
            val label = when (Talk.cameraControl(catalog.mode)) {
                CameraControl.VOICE -> ui("Mit Sprache und Taste", "Voice and touch")
                CameraControl.TOUCH -> ui("Nur per Taste", "Touch only")
                CameraControl.ASK -> ui("Beim ersten Mal fragen", "Ask on first use")
            }
            box.add(row(R.drawable.video, ui("Kamera", "Camera"), label) {
                cameraChoices(catalog.mode, catalog.frameCheck, dismiss = { show() })
            })
        }
        box.add(row(R.drawable.chat, "Begrüßung", if (s.greeting == "personal") s.salutation else greetings[s.greeting]) {
            welcome()
        })
        box.add(label("Gesprächsfluss", 14, lilac, true), top = 20)
        if (model == LIVE_12) {
            box.add(row(R.drawable.timer, "Antwortbeginn", replyTiming[s.eagerness]) {
                select("Antwortbeginn", replyTiming, s.eagerness, mapOf(
                    "low" to "Lässt dir bei Pausen mehr Zeit, etwa für längere Diktate oder Zahlen.",
                    "medium" to "Wartet auf eine natürliche Gesprächspause.",
                    "high" to "Antwortet schon bei kurzen Pausen. Kann dich beim Nachdenken unterbrechen.",
                )) { s.copy(eagerness = it) }
            })
            if (catalog.mode == "chatgpt") box.add(label(
                "Über Codex gilt der Antwortbeginn als Gesprächswunsch. Die OpenAI API bietet dafür eine feste Einstellung.",
                13, soft))
        }
        box.add(row(R.drawable.mic, "Beim Zuhören", reactions[s.reactions]) {
            select("Beim Zuhören", reactions, s.reactions, mapOf(
                "quiet" to "Lass mich ohne hörbare Reaktionen erzählen.",
                "natural" to "Ab und zu ein „Mhm“ oder eine kleine Denkpause.",
                "lively" to "Öfter ein „Ach so“, „Mhm“ oder ein spontanes „Ähm“, passend zum Gespräch.",
            )) { s.copy(reactions = it) }
        })
        box.add(row(R.drawable.thread, "Zwischenfragen", if (s.interject) "Darf einhaken" else "Lässt mich ausreden") {
            select("Zwischenfragen", linkedMapOf("no" to "Lässt mich ausreden", "yes" to "Darf einhaken"),
                if (s.interject) "yes" else "no", mapOf(
                    "no" to "Kurze Zuhörreaktionen sind möglich. Antworten warten bis zur Sprechpause.",
                    "yes" to "Darf bei Unklarheiten oder wichtigen Hinweisen kurz ins Wort fallen.",
                )) { s.copy(interject = it == "yes") }
        })
        box.add(label("Sprechweise", 14, lilac, true), top = 20)
        box.add(row(R.drawable.sliders, "Stil", styles[s.style]) {
            select("Sprechstil", styles, s.style) { s.copy(style = it) }
        })
        box.add(row(R.drawable.timer, "Tempo", speeds[s.pace]) {
            select("Tempo", speeds, s.pace) { s.copy(pace = it) }
        })
        box.add(row(R.drawable.speaker, "Stimmlage", pitches[s.pitch]) {
            select("Stimmlage", pitches, s.pitch) { s.copy(pitch = it) }
        })
        box.add(row(R.drawable.chat, "Eigene Wünsche", s.custom.take(95).ifEmpty { "Dialekt, Ausdruck und persönliche Vorlieben" }) {
            personalize("Eigene Wünsche", "Zum Beispiel „Duze mich und antworte in kurzen Sätzen.“",
                s.custom, 800) { s.copy(custom = it) }
        })
        box.add(label("Deine Wünsche gelten ab dem nächsten Gespräch. GPT-Live setzt Tempo, Stimmlage und Reaktionen nach Gehör um. Das Ergebnis kann variieren.", 14, soft), top = 12)
        box.add(button("Fertig") { p.dismiss() }, top = 18)
        p.show()
        if (catalog.mode == "chatgpt" && Talk.voiceName == null) {
            val api = Talk.api ?: return
            async({ api.voices(s.language) }) { result ->
                if (!p.isShowing || Talk.api !== api) return@async
                result.onSuccess { data ->
                    data.voices.find { it.id == data.selected }?.let {
                        Talk.voiceName = it.name
                        name.text = it.name
                    }
                }
            }
        }
    }

    private fun phoneSettings(): Unit = with(host) {
        val s = current
        val p = open(ui("Stimme & Gespräch", "Voice and conversation"))
        val box = p.column
        box.add(row(R.drawable.wave, ui("Android-Stimme", "Android voice"),
            ui("Stimme und Sprachdaten auf dem Handy verwalten", "Manage voices and language data on this phone")) {
            runCatching { startActivity(android.content.Intent("com.android.settings.TTS_SETTINGS")) }
                .recoverCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { toast(ui("Öffne die Android-Sprachausgabe in den Einstellungen.", "Open text-to-speech in Android settings.")) }
        })
        box.add(row(R.drawable.language, ui("Sprache", "Language"), s.languageName) {
            select(ui("Sprache", "Language"), languages, s.language) { s.copy(language = it) }
        })
        box.add(row(R.drawable.chat, ui("Begrüßung", "Greeting"),
            if (s.greeting == "personal") s.salutation else greetings[s.greeting]) { welcome() })
        box.add(row(R.drawable.timer, ui("Tempo", "Speed"), speeds[s.pace]) {
            select(ui("Tempo", "Speed"), speeds, s.pace) { s.copy(pace = it) }
        })
        box.add(row(R.drawable.speaker, ui("Stimmlage", "Pitch"), pitches[s.pitch]) {
            select(ui("Stimmlage", "Pitch"), pitches, s.pitch) { s.copy(pitch = it) }
        })
        box.add(label(ui("Android hört nach jeder Antwort wieder zu. Je nach Sprachdienst kann die Erkennung online erfolgen. Änderungen gelten ab dem nächsten Gespräch.",
            "Android listens again after each reply. Recognition may use your speech provider’s online service. Changes apply on your next call."), 14, soft), top = 14)
        box.add(button(ui("Fertig", "Done")) { p.dismiss() }, top = 18)
        p.show()
    }

    private fun select(title: String, options: Map<String, String>, selected: String,
                       descriptions: Map<String, String> = emptyMap(), change: (String) -> Speech): Unit = with(host) {
        val p = open(title)
        options.forEach { (id, name) ->
            p.column.add(row(0, name, descriptions[id], checked = selected == id) {
                Talk.chooseSpeech(change(id))
                show()
            })
        }
        p.show()
    }

    private fun welcome(): Unit = with(host) {
        val p = open("Begrüßung")
        val s = current
        greetings.forEach { (id, name) ->
            val sub = when (id) {
                "natural" -> "Kurz und passend zur gewählten Sprache."
                "personal" -> s.salutation.ifBlank { "Gib einen Satz vor. Die Formulierung kann variieren." }
                else -> "Purple Prompt wartet, bis du etwas sagst."
            }
            p.column.add(row(0, name, sub, checked = s.greeting == id) {
                if (id == "personal") {
                    personalize("Eigener Gruß", "Zum Beispiel „Hey, was liegt an?“", s.salutation, 80) {
                        s.copy(salutation = it, greeting = if (it.isBlank()) "natural" else "personal")
                    }
                } else {
                    Talk.chooseSpeech(s.copy(greeting = id))
                    show()
                }
            })
        }
        p.show()
    }

    private fun personalize(title: String, hint: String, value: String, max: Int, save: (String) -> Speech): Unit = with(host) {
        val p = open(title)
        val example = p.column.add(label(value.ifEmpty { hint }, 17, light))
        p.column.add(label("Du kannst einen Satz aus der Zwischenablage übernehmen. Maximal $max Zeichen.", 14, soft), top = 12)
        var pending = value
        val apply = button("Übernehmen") {
            Talk.chooseSpeech(save(pending))
            show()
        }
        apply.visibility = if (pending.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
        p.column.add(button("Aus Zwischenablage einfügen", false) {
            val text = pastedText()
            if (text.isEmpty() || text.length > max) {
                toast("Bitte kopiere einen Satz mit bis zu $max Zeichen.")
            } else {
                pending = text
                example.text = text
                apply.visibility = android.view.View.VISIBLE
            }
        }, top = 18)
        p.column.add(apply, top = 12)
        if (value.isNotEmpty()) p.column.add(button("Zurücksetzen", false) {
            Talk.chooseSpeech(save(""))
            show()
        }, top = 10)
        p.show()
    }

    private fun voices(): Unit = with(host) {
        val api = Talk.api ?: return
        val lang = current.language
        val p = open("Stimme wählen")
        val box = p.column
        val preview = Preview()
        p.setOnDismissListener { preview.stop() }
        box.add(label("Stimmen werden geladen …", 15, soft))
        p.show()
        async({ api.voices(lang) }) { result ->
            if (!p.isShowing || Talk.api !== api) return@async
            box.removeAllViews()
            result.fold({ data ->
                val selected = if (data.account) data.selected else Talk.voice
                if (data.account) {
                    box.add(label("Hörproben von OpenAI. Die gewählte Stimme gilt für dein ChatGPT-Konto, auch außerhalb von Purple Prompt.", 14, soft))
                    if (Talk.call != null) box.add(label("Hörproben sind nach dem Gespräch verfügbar.", 14, lilac), top = 8)
                }
                val accent = if (current.language.startsWith("de")) "Deutsch" else current.languageName.substringBefore(" ·")
                data.voices.sortedBy { when {
                    it.id == selected -> 0
                    it.accent == current.languageName -> 1
                    it.accent.startsWith(accent) -> 2
                    else -> 3
                } }.forEach { voice ->
                    val entry = box.add(line(), top = 6)
                    if (voice.preview != null && Talk.call == null) {
                        lateinit var play: ImageView
                        play = entry.add(circle(R.drawable.play, voice.name + " anhören", 21, 48, lilac) {
                            if (Talk.call == null) preview.toggle(voice, play)
                        }, 48, 48, end = 10)
                    }
                    val desc = if (selected == voice.id) voice.accent + " · Ausgewählt" else voice.accent
                    entry.add(row(0, voice.name, desc, checked = selected == voice.id) {
                        preview.stop()
                        if (selected == voice.id) show()
                        else if (data.account) chooseAccount(api, voice, lang)
                        else {
                            Talk.chooseVoice(voice.id)
                            Talk.voiceName = voice.name
                            show()
                        }
                    }, 0, WRAP, 1f)
                }
            }, {
                box.add(row(R.drawable.refresh, "Erneut versuchen", it.display()) { voices() })
            })
        }
    }

    private fun chooseAccount(api: TalkApi, voice: SpokenVoice, language: String): Unit = with(host) {
        val p = open("Stimme übernehmen")
        p.column.add(label(voice.name, 24, lilac, true))
        p.column.add(label("Ab dem nächsten Gespräch verwendet auch dein ChatGPT-Konto diese Stimme. Deine Sprache und Sprechweise bleiben Einstellungen von Purple Prompt.", 15, soft), top = 12)
        lateinit var accept: TextView
        accept = p.column.add(button("Im ChatGPT-Konto übernehmen") {
            if (Talk.api !== api || !accept.isEnabled) return@button
            accept.isEnabled = false
            accept.setText(R.string.saving)
            async({ api.voices(language, voice.id) }) { result ->
                if (Talk.api !== api) return@async
                result.fold({
                    Talk.voiceName = it.voices.firstOrNull { v -> v.id == it.selected }?.name
                    if (p.isShowing) show()
                }, {
                    if (p.isShowing) {
                        accept.setText(R.string.retry)
                        accept.isEnabled = true
                        toast(it.display())
                    }
                })
            }
        }, top = 20)
        p.column.add(button("Zurück zu den Stimmen", false) { voices() }, top = 10)
        p.show()
    }

    private inner class Preview {
        private var player: MediaPlayer? = null
        private var button: ImageView? = null

        fun stop() {
            player?.release()
            player = null
            button?.setImageResource(R.drawable.play)
            button = null
        }
        fun toggle(voice: SpokenVoice, control: ImageView) {
            val same = button === control
            stop()
            if (same) return
            button = control
            control.setImageResource(R.drawable.pause)
            fun fail() { stop(); host.toast("Hörprobe gerade nicht verfügbar.") }
            runCatching {
                val audio = MediaPlayer()
                player = audio
                audio.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                audio.setOnCompletionListener { if (player === it) stop() }
                audio.setOnErrorListener { failed, _, _ -> if (player === failed) fail(); true }
                audio.setOnPreparedListener {
                    if (player === it && Talk.call == null && !host.isDestroyed && !host.isFinishing) it.start()
                    else if (player === it) stop()
                }
                audio.setDataSource(requireNotNull(voice.preview))
                audio.prepareAsync()
            }.onFailure { fail() }
        }
    }
}
