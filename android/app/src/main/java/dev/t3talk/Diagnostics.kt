package dev.t3talk

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import javax.net.ssl.SSLException

// Never surface raw provider or proxy errors here. The panel should be safe to screenshot.
internal fun Context.accessHint(failure: Throwable, direct: Boolean): String {
    val code = (failure as? Problem)?.code
    return when {
        code == "unpaired" -> if (direct) ui("Bitte erneut bei T3 Code anmelden.", "Sign in to T3 Code again.")
            else ui("Zugang ungültig. Mit einem neuen Link koppeln.", "Access expired. Pair with a new link.")
        code == "no_projects" -> ui("Lege in T3 Code ein Projekt an.", "Add a project in T3 Code.")
        code in setOf("t3_auth", "t3_forbidden") ->
            ui("Prüfe die MCP-Freigabe in T3 Code.", "Check MCP permissions in T3 Code.")
        code?.startsWith("t3_") == true && !direct ->
            ui("Talk ist erreichbar. Prüfe T3 Code und den MCP-Dienst.", "Talk is reachable. Check T3 Code and its MCP service.")
        failure is SSLException -> ui("HTTPS fehlgeschlagen. Prüfe Adresse und Zertifikat.", "HTTPS failed. Check the address and certificate.")
        direct -> ui("Prüfe die MCP-Adresse und dein Netzwerk.", "Check the MCP address and your network.")
        else -> ui("Prüfe das private Netz und starte ./install.sh --check auf dem Server.",
            "Check the private network and run ./install.sh --check on the server.")
    }
}

internal fun MainActivity.diagnostics() {
    val panel = open(ui("Diagnose", "Diagnostics"))
    val box = panel.column
    val client = Talk.api
    val direct = Talk.directConnection
    val phone = Talk.androidVoice
    val language = Talk.speech.language
    val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    box.add(label("Purple Prompt ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE}", 14, soft))
    val microphone = ui("Mikrofon", "Microphone")
    if (mic) box.add(row(R.drawable.check, microphone, ui("Zugriff erlaubt", "Permission granted"), green))
    else box.add(row(R.drawable.mic_off, microphone, ui("In den App-Einstellungen erlauben", "Allow in app settings"), pink) {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            .onFailure { toast(ui("Öffne die Android-App-Einstellungen.", "Open Android app settings.")) }
    })

    if (!phone && Talk.catalog != null) {
        val catalog = checkNotNull(Talk.catalog)
        val call = Talk.call
        val model = call?.liveModel ?: Talk.speech.model ?: catalog.liveModels.firstOrNull()
        val settings = call?.sessionSettings
        val report = when {
            call == null -> null
            settings?.model == null -> ui("Angefragt · Keine Modell-ID gemeldet", "Requested · No model ID reported")
            else -> ui("Bestätigt", "Confirmed")
        }
        box.add(row(R.drawable.wave, ui("Live-Modell", "Live model"),
            listOfNotNull(settings?.model ?: model?.let(::liveName), catalog.source, report).joinToString(" · ")))
        settings?.eagerness?.let {
            box.add(row(R.drawable.timer, ui("Bestätigter Antwortbeginn", "Confirmed reply timing"),
                ui(replyTiming.getValue(it), it)))
        }
        val permission = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val video = when {
            !catalog.liveVideo -> ui("Sprachdienst für Video aktualisieren", "Update the voice service for video")
            model == null || !supportsVideo(model) -> ui("GPT-Live 1.2 auswählen", "Select GPT-Live 1.2")
            !packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> ui("Keine Kamera gefunden", "No camera found")
            settings != null && !call.camera.negotiated -> ui("Kein H.264-Kanal in diesem Gespräch", "No H.264 channel in this call")
            settings != null && permission -> ui("H.264 verbunden · Freigabe erteilt", "H.264 connected · Access granted")
            permission -> ui("Zugriff erlaubt · Start im Gespräch", "Permission granted · Start during a call")
            else -> ui("Optional · Freigabe beim Einschalten", "Optional · Allow when switching on")
        }
        box.add(row(R.drawable.video, ui("Kamera", "Camera"), video))
        if (direct && catalog.mode == "api") {
            val mask = Talk.openAiKeyMasked
            box.add(row(R.drawable.key, "OpenAI API-Schlüssel",
                mask ?: ui("Nicht hinterlegt", "Not configured"),
                if (mask != null) green else pink))
            val instantLabel = when (Talk.instantStatus) {
                dev.t3talk.live.InstantStatus.READY -> ui("Bereit · 0 HTTP-Hops · WARP dcid=4", "Ready · 0 HTTP hops · WARP dcid=4")
                dev.t3talk.live.InstantStatus.PREPARING -> ui("Wird vorbereitet …", "Preparing…")
                dev.t3talk.live.InstantStatus.FAILED -> ui("Kaltstart beim nächsten Anruf", "Cold start on next call")
                dev.t3talk.live.InstantStatus.IDLE -> if (Talk.instantConnectEnabled) ui("Aktiv · Wartet", "On · Idle") else ui("Aus", "Off")
                dev.t3talk.live.InstantStatus.OFF -> ui("Aus", "Off")
            }
            box.add(row(R.drawable.timer, "Instant Connect", instantLabel))
        }
    }

    if (phone) {
        val asr = AndroidPhoneSpeechPlatform(this).isAsrAvailable()
        val tts = packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()
        box.add(row(R.drawable.mic, ui("Android-Spracherkennung", "Android recognition"),
            if (asr) ui("Dienst gefunden", "Service found") else ui("Spracherkennung installieren oder aktivieren.", "Install or enable speech recognition."),
            if (asr) green else pink))
        box.add(row(R.drawable.speaker, ui("Android-Sprachausgabe", "Android text-to-speech"),
            if (tts) ui("Dienst gefunden", "Service found") else ui("Sprachausgabe installieren oder aktivieren.", "Install or enable text-to-speech."),
            if (tts) green else pink))
        if (direct) {
            if (!Talk.hasOpenAiKey) {
                box.add(row(R.drawable.key, "OpenAI API-Schlüssel",
                    ui("Nicht hinterlegt · Tippen für GPT-Live & Kamera", "Not configured · Tap for GPT-Live & camera"),
                    pink) { openAiKeyPanel { diagnostics() } })
            } else {
                box.add(row(R.drawable.key, "OpenAI API-Schlüssel",
                    ui("${Talk.openAiKeyMasked} · Android-Stimme aktiv (kein Kamera-Button)",
                        "${Talk.openAiKeyMasked} · Android voice active (no camera button)"),
                    lilac) { voiceMode() })
            }
        }
    }
    if (client == null) {
        box.add(row(R.drawable.link, ui("Keine Verbindung eingerichtet", "No connection set up"),
            ui("Wähle „Purple Prompt einrichten“ auf der Startseite.", "Choose Set up Purple Prompt on the home screen.")))
        box.add(button(ui("Erneut prüfen", "Check again")) { diagnostics() }, top = 14)
    } else {
        val target = if (direct) ui("T3 Code · Direkt", "T3 Code · Direct") else ui("Sprachdienst und T3 Code", "voice service and T3 Code")
        val description = if (phone) ui("Ruft die Projektliste neu ab. Kein Anruf, keine Aufnahme.",
            "Fetches a fresh project list. No call or recording.")
        else ui("Ruft die Projektliste neu ab. Bei ChatGPT wird auch die Stimmenliste geprüft. Kein Anruf, keine Aufnahme.",
            "Fetches a fresh project list and, for ChatGPT, checks the voice list. No call or recording.")
        box.add(label(description, 14, soft), top = 10)
        val results = box.add(line(false), top = 8)
        lateinit var check: android.widget.TextView
        fun finish() {
            check.isEnabled = true
            check.text = ui("Erneut prüfen", "Check again")
        }
        check = box.add(button(ui("Verbindung prüfen", "Check connection")) {
            if (client !== Talk.api || mic != (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)) {
                diagnostics()
                return@button
            }
            check.isEnabled = false
            check.text = ui("Prüfe Verbindung …", "Checking connection…")
            results.removeAllViews()
            async({ client.checkAccess() }) access@{ result ->
                if (!panel.isShowing) return@access
                if (client !== Talk.api) return@access diagnostics()
                val mode = result.getOrElse {
                    results.add(row(R.drawable.close, target, accessHint(it, direct), pink))
                    return@access finish()
                }
                results.add(row(R.drawable.check, target, ui("Projektliste abgerufen", "Project list received"), green))
                if (phone) return@access finish()
                if (mode == "api") {
                    if (direct) results.add(row(R.drawable.check, "GPT-Live · OpenAI API",
                        ui("API-Schlüssel gültig (gpt-live-1.2). Audio bleibt ungeprüft.",
                            "API key valid (gpt-live-1.2). Audio has not been tested."), green))
                    else results.add(row(R.drawable.speaker, "GPT-Live · OpenAI API",
                        ui("Konfiguriert. API-Schlüssel und Audio bleiben ungeprüft.",
                            "Configured. API key and audio have not been tested.")))
                    return@access finish()
                }
                check.text = ui("Prüfe Stimmen …", "Checking voices…")
                async({ client.voices(language).voices.isNotEmpty() }) voices@{ response ->
                    if (!panel.isShowing) return@voices
                    if (client !== Talk.api) return@voices diagnostics()
                    if (response.getOrDefault(false)) results.add(row(R.drawable.check, "GPT-Live · ChatGPT",
                        ui("Stimmen abgerufen. Audio bleibt ungeprüft.", "Voices received. Audio has not been tested."), green))
                    else results.add(row(R.drawable.close, "GPT-Live · ChatGPT",
                        ui("Stimmen nicht abrufbar. Prüfe die Codex-Anmeldung auf dem Server.",
                            "Voices unavailable. Check Codex sign-in on the server."), pink))
                    finish()
                }
            }
        }, top = 12)
    }

    val assistantDefault = isDefault()
    box.add(label(ui("Assistent & Seitentaste", "Assistant & side button"), 15, lilac, true), top = 18)
    box.add(row(
        if (assistantDefault) R.drawable.check else R.drawable.phone,
        ui("Digitaler Assistent", "Digital assistant"),
        if (assistantDefault) ui("Purple Prompt ist als Standard gewählt", "Purple Prompt is the default assistant")
        else ui("Nicht als Standard gewählt · Tippen zum Einstellen", "Not set as default · Tap to configure"),
        if (assistantDefault) green else pink,
    ) {
        panel.dismiss()
        assistantSettings()
    })
    val overlayOk = overlayAllowed()
    val layoutSummary = listOf(
        if (Talk.compact) ui("Start: Kompakt", "Launch: Compact") else ui("Start: Vollbild", "Launch: Full screen"),
        if (overlayOk && Talk.floating) ui("Appwechsel: An", "Across apps: On")
        else if (overlayOk) ui("Appwechsel: Aus", "Across apps: Off")
        else ui("Overlay nicht erlaubt", "Overlay not allowed"),
    ).joinToString(" · ")
    box.add(row(
        if (overlayOk) R.drawable.check else R.drawable.overlay,
        ui("Kompaktansicht", "Compact view"),
        layoutSummary,
        if (overlayOk) green else soft,
    ))
    val batteryOk = AssistantTrace.isBatteryUnrestricted(this)
    box.add(row(
        if (batteryOk) R.drawable.check else R.drawable.sliders,
        ui("Akku-Optimierung", "Battery optimization"),
        if (batteryOk) ui("Keine Beschränkungen", "Unrestricted")
        else ui("Optimiert · Kann Hintergrund-Start bremsen", "Optimized · May block background launch"),
        if (batteryOk) green else lilac,
    ) { AssistantTrace.openAppDetails(this) })
    if (AssistantTrace.isXiaomiFamily(this)) {
        val bgPopup = AssistantTrace.xiaomiBackgroundPopupAllowed(this)
        box.add(row(
            if (bgPopup == true) R.drawable.check else R.drawable.sliders,
            ui("HyperOS / MIUI · Hintergrundfenster", "HyperOS / MIUI · Background windows"),
            when (bgPopup) {
                true -> ui("Erlaubt · Auch Autostart prüfen", "Allowed · Also check Autostart")
                false -> ui("Blockiert · In „Weitere Berechtigungen“ erlauben", "Blocked · Allow in Other permissions")
                null -> ui("Prüfe „Pop-up-Fenster im Hintergrund“ & Autostart", "Check background pop-ups & Autostart")
            },
            if (bgPopup == true) green else pink,
        ) { AssistantTrace.openXiaomiPermissions(this) })
    }
    val traceLines = AssistantTrace.lines(this)
    val traceBox = box.add(line(false).apply {
        background = rounded(quiet, 16, 0x1bffffff)
        pad(12, 10)
    }, top = 8)
    traceBox.add(label(ui("Letzte Assistenten-Ereignisse (lokal)", "Recent assistant events (local)"), 12, soft, true))
    val traceText = traceBox.add(label(
        if (traceLines.isEmpty()) ui("Noch keine Ereignisse erfasst. Drücke die Seitentaste und öffne Diagnose danach erneut.",
            "No events recorded yet. Press the side button, then reopen Diagnostics.")
        else traceLines.joinToString("\n"),
        11,
        light,
    ).apply {
        typeface = resources.getFont(R.font.plex_mono)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
    }, top = 6)
    val traceActions = box.add(line(), WIDE, WRAP, top = 8)
    traceActions.add(button(ui("Diagnose kopieren", "Copy diagnostics"), positive = false) {
        val report = AssistantTrace.report(this, assistantDefault)
        runCatching {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Purple Prompt Assistant Diagnostics", report))
            toast(ui("Assistenten-Diagnose in die Zwischenablage kopiert.", "Assistant diagnostics copied to clipboard."))
        }.onFailure {
            toast(ui("Kopieren fehlgeschlagen.", "Copy failed."))
        }
    }, 0, WRAP, weight = 1f, end = 8)
    traceActions.add(button(ui("Leeren", "Clear"), positive = false) {
        AssistantTrace.clear(this)
        traceText.text = ui("Protokoll geleert.", "Log cleared.")
    }, WRAP, WRAP)

    panel.show()
}
