package dev.t3talk

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.t3talk.direct.T3Login
import dev.t3talk.security.PairingData
import dev.t3talk.security.PairingInput
import java.util.Locale
import kotlin.math.min

class MainActivity : Activity() {
    private lateinit var screen: Home
    private var panel: Panel? = null
    private var pendingStart = false
    private var pendingMinimize = false
    private var returnedFromOverlaySettings = false
    private var compactStart = false
    private val speech by lazy { VoiceSettings(this) }
    private var resumed = false
    internal val cameraVisible get() = resumed && !isFinishing && !isDestroyed &&
        hasWindowFocus() && panel?.isShowing != true && Talk.foreground
    private var asking = false
    private var permissionAction = false
    private var pendingPair: PairingData? = null
    private var retriedCatalog = false
    private val updateUi: () -> Unit = ::render
    private var refreshed = 0L
    private val feed by lazy { Jobs(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Talk.initialize(this)
        screen = Home()
        if (state == null) consume(intent)
        else {
            pendingStart = state.getBoolean("pendingStart")
            permissionAction = state.getBoolean("permissionAction")
            asking = permissionAction
            pendingMinimize = state.getBoolean("pendingMinimize")
            returnedFromOverlaySettings = state.getBoolean("overlaySettings")
            compactStart = state.getBoolean("compactStart")
        }
        setIntent(Intent())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pendingStart", pendingStart)
        outState.putBoolean("permissionAction", permissionAction)
        outState.putBoolean("pendingMinimize", pendingMinimize)
        outState.putBoolean("overlaySettings", returnedFromOverlaySettings)
        outState.putBoolean("compactStart", compactStart)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consume(intent)
        setIntent(Intent())
        render()
    }

    private fun consume(incoming: Intent) {
        when {
            incoming.action == Intent.ACTION_VIEW -> {
                pendingStart = false
                val raw = incoming.dataString ?: return
                pendingPair = runCatching { PairingInput.parse(raw) }.getOrElse {
                    toast("Dieser Kopplungslink ist ungültig.")
                    null
                }
            }
            incoming.action == FULL && incoming.component?.className == MainActivity::class.java.name -> {
                compactStart = false
                pendingMinimize = false
                panel?.dismiss()
            }
            isAssistantIntent(incoming) -> {
                retriedCatalog = false
                compactStart = Talk.compact && Talk.floating && overlayAllowed()
                panel?.dismiss()
                if (Talk.call == null) pendingStart = true
            }
        }
    }

    internal fun isAssistantIntent(incoming: Intent): Boolean {
        val name = incoming.component?.className
        // Explicit intents to the public launcher must never switch on the microphone.
        if (name != MainActivity::class.java.name && name != AssistantComponent) return false
        return incoming.action in setOf(Intent.ACTION_ASSIST, "android.intent.action.VOICE_ASSIST", Intent.ACTION_VOICE_COMMAND)
    }

    override fun onStart() {
        super.onStart()
        Talk.foreground = true
        Talk.changed = updateUi
        Talk.meter = screen.orbit::level
        render()
        main.post(tick)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (returnedFromOverlaySettings) {
            returnedFromOverlaySettings = false
            if (overlayAllowed()) {
                Talk.layout(acrossApps = true)
                if (pendingMinimize && Talk.call != null) moveTaskToBack(true)
                else overlaySettings()
            } else toast("Die Karte erscheint nur beim Aufruf als Assistent. Audio läuft im Hintergrund weiter.")
            pendingMinimize = false
        }
        render()
        if (Talk.api != null && !Talk.loading && !Talk.starting && Talk.call == null && Talk.catalog == null) Talk.refresh()
    }

    override fun onPause() {
        resumed = false
        screen.camera.obscure()
        super.onPause()
    }

    override fun onStop() {
        screen.camera.detach()
        if (Talk.changed === updateUi) {
            if (!isChangingConfigurations) Talk.foreground = false
            Talk.changed = null
            Talk.meter = null
        }
        main.removeCallbacks(tick)
        super.onStop()
    }

    override fun onDestroy() { panel?.dismiss(); super.onDestroy() }

    private val tick = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            val now = SystemClock.elapsedRealtime()
            if (pendingStart) render() else if (Talk.call != null) screen.renderStatus()
            if (Talk.paired && Talk.catalog != null && now - refreshed > if (Talk.call == null) 21000 else 8000) {
                refreshed = now
                Talk.refreshJobs()
            }
            main.postDelayed(this, 750)
        }
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        screen.render()
        if (!resumed || Talk.loading || Talk.pairing) return
        pendingPair?.let { data ->
            pendingPair = null
            confirmPair(data)
            return
        }
        if (compactStart && Talk.call != null && overlayAllowed()) {
            compactStart = false
            moveTaskToBack(true)
            return
        }
        if (pendingStart && !asking && !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            if (Talk.paired && Talk.catalog == null && !retriedCatalog) {
                retriedCatalog = true
                Talk.refresh()
                return
            }
            pendingStart = false
            if (!Talk.paired) connect()
            else if (Talk.call == null && Talk.catalog != null) startConversation()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::screen.isInitialized) return
        if (hasFocus) render() else screen.camera.obscure()
    }

    private fun startConversation() {
        if (!Talk.paired) { connect(); return }
        if (Talk.catalog == null) { pendingStart = true; Talk.refresh(); return }
        if (Talk.call != null || Talk.pairing || asking || !resumed) return
        if (Talk.starting) return
        val permissions = mutableListOf<String>()
        val firstAsk = !getSharedPreferences("onboarding", MODE_PRIVATE).getBoolean("asked", false)
        if (!granted(Manifest.permission.RECORD_AUDIO)) permissions += Manifest.permission.RECORD_AUDIO
        if (firstAsk && Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
            permissions += Manifest.permission.POST_NOTIFICATIONS
        if (permissions.isNotEmpty()) {
            asking = true
            permissionAction = true
            getSharedPreferences("onboarding", MODE_PRIVATE).edit().putBoolean("asked", true).apply()
            requestPermissions(permissions.toTypedArray(), REQ_AUDIO)
            return
        }
        runCatching { Talk.start(this) }.onFailure {
            Talk.error = "Android hat den Start verhindert. Bitte die App erneut öffnen."
            screen.render()
        }
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == REQUEST_CAMERA) return screen.camera.permissionResult()
        asking = false
        if (code == REQ_AUDIO && permissionAction) {
            permissionAction = false
            if (granted(Manifest.permission.RECORD_AUDIO)) {
                pendingStart = true
                render()
            } else {
                val p = open("Mikrofon freigeben")
                p.column.add(label("Erlaube Purple Prompt den Mikrofonzugriff während der Nutzung, um ein Gespräch zu starten.", 16, soft))
                p.column.add(button("App-Berechtigungen öffnen") {
                    p.dismiss()
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }, top = 24)
                p.show()
            }
        } else if (code == REQ_BT) settings()
    }

    internal fun open(title: String): Panel {
        screen.camera.obscure()
        panel?.dismiss()
        return Panel(this, title).also { panel = it }
    }

    internal fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    internal fun nextCall() { if (Talk.call == null) startConversation() }

    private fun openSetup() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.DEFAULT_SERVER + "/"))) }
            .onFailure { toast("Bitte öffne die Einrichtungsseite in deinem Browser.") }
    }

    private fun connect() {
        if (Talk.awaitingBrowser) { Talk.cancelLogin(); return }
        if (Talk.pairing || Talk.loading || Talk.starting) return
        if (Talk.call != null) {
            toast(ui("Beende vor dem Wechsel das Gespräch.", "End this call before switching connections."))
            return
        }
        val p = open(ui("Purple Prompt einrichten", "Set up Purple Prompt"))
        val box = p.column
        box.add(label(ui("Sprich mit den Agenten in deinen T3 Code-Projekten. Purple Prompt ist eine unabhängige, inoffizielle App.",
            "Talk to the agents in your T3 Code projects. Purple Prompt is an independent, unofficial app."), 14, soft), end = 4)
        val primary = box.add(line(false).apply { background = rounded(0xff302342.toInt(), 22); pad(17, 16) }, top = 14)
        primary.add(label(ui("GPT-Live  ·  Empfohlen", "GPT-Live  ·  Recommended"), 17, lilac, true))
        if (BuildConfig.DEFAULT_SERVER.isNotBlank()) {
            primary.add(label(ui("Öffne die Einrichtungsseite in deinem privaten Netz und bestätige die Kopplung.",
                "Open the setup page on your private network and confirm pairing."), 15, light), top = 8)
            primary.add(button(ui("Einrichtungsseite öffnen", "Open pairing page")) { openSetup() }, top = 14)
        } else {
            primary.add(label(ui("Installiere den Sprachdienst auf dem Rechner mit T3 Code. Scanne dann den QR-Code mit der Handykamera.",
                "Install the voice service on your T3 Code computer. Then scan its QR code with your phone’s camera."), 15, light), top = 8)
            primary.add(label(ui("Tailscale für Handy und Rechner empfohlen", "Tailscale recommended on both devices"), 13, soft), top = 9)
            primary.add(button(ui("Installationsanleitung", "View installation guide")) {
                val guide = Uri.parse("https://github.com/ssalentin/purpleprompt#connect-your-phone")
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, guide)) }
                    .onFailure { toast(guide.toString()) }
            }, top = 15)
        }
        val error = primary.add(label("", 14, pink), top = 8)
        error.visibility = View.GONE
        primary.add(button(ui("Kopplungslink einfügen", "Paste pairing link"), false) {
            runCatching { PairingInput.parse(pastedText()) }.fold(::confirmPair) {
                error.visibility = View.VISIBLE
                error.text = ui("Kopiere den vollständigen Link, den der Installer anzeigt.",
                    "Copy the complete pairing link from the installer.")
            }
        }, top = 9)
        box.add(label(ui("Android-Stimme", "Android voice"), 17, light, true), top = 22)
        box.add(label(ui("Ohne Sprachdienst direkt mit T3 verbinden. Kopiere dafür die MCP-Adresse aus T3 Code.",
            "No voice service? Copy the MCP URL from T3 Code to connect directly. Android takes turns listening and speaking."), 15, soft), top = 6)
        val fallbackError = box.add(label("", 14, pink), top = 8)
        fallbackError.visibility = View.GONE
        box.add(button(ui("MCP-Adresse einfügen", "Paste MCP URL"), false) {
            runCatching { T3Login.canonical(pastedText()) }.fold(::confirmLogin) {
                fallbackError.visibility = View.VISIBLE
                fallbackError.text = ui("Kopiere die vollständige HTTPS-Adresse mit /mcp am Ende.",
                    "Copy the full HTTPS URL ending in /mcp.")
            }
        }, top = 12)
        p.show()
    }

    private fun voiceMode() {
        val p = open(ui("Sprachmodus", "Voice mode"))
        val direct = Talk.directConnection
        p.column.add(row(R.drawable.wave, "GPT-Live", if (direct)
            ui("Empfohlen · Sprachdienst einrichten", "Recommended · Set up the voice service")
            else ui("Empfohlen · Natürlich sprechen und unterbrechen", "Recommended · Talk and interrupt naturally"),
            checked = !Talk.androidVoice) {
            if (direct) connect() else {
                Talk.usePhoneVoice(false)
                settings()
            }
        })
        p.column.add(row(R.drawable.phone, ui("Android-Stimme", "Android voice"),
            ui("Abwechselnd sprechen und zuhören. Android kann Sprache online verarbeiten.",
                "Take turns speaking and listening. Android speech services may use the network."),
            checked = Talk.androidVoice) {
            if (!direct) Talk.usePhoneVoice(true)
            settings()
        }, top = 8)
        if (!direct) p.column.add(label(ui(
            "Deine Kopplung und deine Threads bleiben für beide Sprachmodi erhalten. Die Wahl gilt ab dem nächsten Anruf.",
            "Both modes keep your pairing and threads. The selection applies to your next call."), 14, soft), top = 14)
        p.show()
    }

    private fun confirmLogin(url: String) {
        val p = open(ui("Bei T3 anmelden", "Sign in to T3"))
        p.column.add(label(url, 18, lilac, true))
        p.column.add(label(ui("Prüfe die Adresse und wähle in T3 die Rechte dieses Handys. Android kann Sprache je nach Anbieter online verarbeiten.",
            "Check the address and choose this phone’s access in T3. Your Android speech provider may process audio online."), 15, soft), top = 16)
        if (Talk.paired) p.column.add(label(ui("Nach erfolgreicher Anmeldung ersetzt diese Verbindung die bisherige auf diesem Gerät.",
            "This replaces the current connection on this phone once sign-in succeeds."), 14, light), top = 16)
        p.column.add(button(ui("Im Browser anmelden", "Continue in browser")) {
            pendingStart = false
            p.dismiss()
            Talk.signIn(url) { endpoint ->
                check(!isDestroyed && !isFinishing)
                val approval = Intent(Intent.ACTION_VIEW, Uri.parse(endpoint)).addCategory(Intent.CATEGORY_BROWSABLE)
                // No real browser sign-in, credentials or external navigation on the disposable AVD.
                if (BuildConfig.TEST_TONE && endpoint.startsWith("http://127.0.0.1:19131/oauth/mcp/authorize?"))
                    approval.setPackage("dev.t3talk.probe")
                startActivity(approval)
            }
        }, top = 20)
        p.show()
    }

    private fun confirmPair(data: PairingData) {
        if (Talk.call != null) { toast("Beende vor dem Serverwechsel das Gespräch."); return }
        val p = open(if (Talk.paired) ui("Server wechseln?", "Switch servers?") else ui("Handy koppeln", "Pair this phone"))
        p.column.add(label(data.baseUrl, 18, lilac, true))
        p.column.add(label(if (Talk.paired)
            ui("Die neue Adresse ersetzt deine bestehende Verbindung. Prüfe, ob sie zu deinem Server gehört.",
                "This replaces your current connection. Check that the address belongs to your server.")
            else ui("Dieser Server verbindet GPT-Live mit deinen Projekten in T3 Code. Prüfe kurz die Adresse.",
                "This server connects GPT-Live to your T3 Code projects. Check the address before pairing."), 15, soft), top = 15)
        p.column.add(button(ui("Mit diesem Server verbinden", "Pair with this server")) {
            p.dismiss()
            Talk.pair(data)
        }, top = 22)
        p.show()
    }

    private fun freeDescription() = if (Talk.androidVoice)
        ui("Freies Gespräch · Kein Hauptthread", "Open conversation · No main thread")
        else ui("Freies Gespräch mit GPT-Live", "Talk freely with GPT-Live")

    private fun projects() {
        val c = Talk.catalog ?: return connect()
        val p = open("Projekt wählen")
        Talk.target?.let { job ->
            p.column.add(row(R.drawable.thread, job.title, "Nur in diesem Gespräch · " + job.project, checked = true) { p.dismiss() })
        }
        if (Talk.target != null || Talk.sideNext) {
            p.column.add(row(R.drawable.refresh, "Zurück zu " + c.project(Talk.projectId), "Temporäre Auswahl lösen") {
                Talk.selectThread(null)
                p.dismiss()
            })
        }
        if (Talk.hasMainSupport && Talk.projectId != "auto" && !c.isFree(Talk.projectId)) {
            p.column.add(row(R.drawable.thread, "Hauptthread", c.project(Talk.projectId) +
                if (Talk.mainId != null) " · Fortsetzen" else " · Beginnt beim ersten Auftrag") {
                feed.projectHistory()
            })
        }
        p.column.add(row(R.drawable.auto, "Automatisch", "Projektnamen erkennen · Standard " + c.project(Talk.fallbackProject),
            checked = Talk.projectId == "auto" && Talk.target == null && !Talk.sideNext) { Talk.chooseProject("auto"); p.dismiss() })
        c.projects.sortedWith(compareBy<Project> { it.id != Talk.fallbackProject }.thenBy { !it.free }.thenBy { it.title }).forEach { project ->
            val linked = c.mainThreads?.contains(project.id) == true
            val note = when {
                project.free -> freeDescription()
                linked -> ui("Hauptthread fortsetzen", "Continue main thread")
                project.id == Talk.startProject -> "Standard"
                else -> null
            }
            p.column.add(row(when {
                project.free -> R.drawable.wave
                linked -> R.drawable.thread
                project.id == c.defaultProject -> R.drawable.person
                else -> R.drawable.folder
            }, displayProject(project.title), note,
                checked = project.id == Talk.projectId && Talk.target == null && !Talk.sideNext) {
                Talk.chooseProject(project.id)
                p.dismiss()
            })
        }
        p.show()
    }

    private fun isDefault(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)
    else VoiceInteractionService.isActiveService(this, ComponentName(this, TalkAssistant::class.java))

    private fun assistantSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = getSystemService(RoleManager::class.java)
            if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !isDefault()) {
                if (runCatching { startActivity(roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)) }.isSuccess) return
            }
        }
        if (runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }.isFailure)
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
    }

    private fun defaultProject(c: Catalog) {
        val p = open("Standardprojekt")
        val box = p.column
        box.add(label("Hier starten neue Gespräche und Threads, auch über die Seitentaste. Ein laufendes Gespräch behält sein Projekt.", 15, soft))
        if (c.projects.any { !it.free }) {
            val toggle = android.widget.Switch(this).apply {
                text = "Projektnamen erkennen"
                setTextColor(light)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                switchPadding = dp(12)
                minimumHeight = dp(50)
                isChecked = Talk.autoRoute
                setOnCheckedChangeListener { _, enabled ->
                    val id = if (enabled && c.isFree(Talk.configuredProject)) Talk.autoDestination
                        else Talk.preferredProject
                    Talk.chooseDefault(id, automatic = enabled)
                    defaultProject(c)
                }
            }
            box.add(toggle, top = 10)
            box.add(label(if (Talk.autoRoute)
                "Ohne eindeutigen Namen gilt das letzte Projekt im Gespräch oder die Auswahl unten."
                else "Für andere Projekte wechselst du oben in der App.", 13, soft))
        }
        fun select(id: String?) {
            Talk.chooseDefault(id)
            settings()
        }
        box.add(row(R.drawable.refresh, "Servervorgabe", c.project(c.defaultProject), checked = Talk.preferredProject == null) {
            select(null)
        }, top = 14)
        c.projects.sortedWith(compareBy<Project> { it.id != c.defaultProject }.thenBy { !it.free }.thenBy { it.title }).forEach { project ->
            box.add(row(if (project.free) R.drawable.wave else R.drawable.folder, displayProject(project.title),
                if (project.free) freeDescription() else null,
                checked = project.id == Talk.preferredProject) { select(project.id) })
        }
        p.show()
    }

    private fun agents(c: Catalog) {
        val p = open("Modell für neue Threads")
        p.column.add(row(R.drawable.auto, "Standard", "Vorgabe des Servers oder Projekts", checked = Talk.agent == null) {
            Talk.chooseAgent(null); p.dismiss()
        })
        c.models.forEach { agent ->
            val selected = Talk.agent?.let { it.model == agent.model && it.provider == agent.provider } == true
            p.column.add(row(R.drawable.wave, agent.label, agent.provider, checked = selected) {
                if (agent.levels.isEmpty()) {
                    Talk.chooseAgent(agent)
                    p.dismiss()
                } else {
                    val levels = open("Denkstufe")
                    levels.column.add(label(agent.label, 16, lilac, true))
                    levels.column.add(row(R.drawable.auto, "Standard", agent.defaultLevel, checked = !selected || Talk.agent?.effort == null) {
                        Talk.chooseAgent(agent)
                        levels.dismiss()
                    })
                    agent.levels.forEach { effort ->
                        levels.column.add(row(R.drawable.wave, effort, checked = selected && Talk.agent?.effort == effort) {
                            Talk.chooseAgent(agent.copy(effort = effort))
                            levels.dismiss()
                        })
                    }
                    levels.show()
                }
            })
        }
        p.show()
    }

    private fun minimize() {
        if (Talk.call == null) return
        if (overlayAllowed()) {
            Talk.layout(acrossApps = true)
            moveTaskToBack(true)
        } else overlaySettings(minimize = true)
    }

    private fun overlaySettings(minimize: Boolean = false) {
        val p = open("Kompaktansicht")
        val box = p.column
        val allowed = overlayAllowed()
        box.add(label("Mit der Seitentaste öffnet sich die kleine Karte direkt über deiner aktuellen App. Ziehe sie an eine freie Stelle. Tippe auf die Karte für Vollbild.", 15, soft))
        box.add(row(R.drawable.overlay, "Beim Assistentenstart",
            if (Talk.compact) "Kompakt" else "Vollbild") {
            Talk.layout(small = !Talk.compact)
            overlaySettings(minimize)
        }, top = 14)
        box.add(row(R.drawable.phone, "Beim Appwechsel anzeigen",
            if (!allowed) "Android-Freigabe erforderlich" else if (Talk.floating) "An" else "Aus",
            checked = allowed && Talk.floating) {
            if (allowed) {
                Talk.layout(acrossApps = !Talk.floating)
                overlaySettings(minimize)
            } else requestOverlay(p, minimize)
        })
        box.add(label("Das Gespräch läuft bei einem Appwechsel auch ohne Karte weiter. Über die Benachrichtigung kannst du es öffnen oder beenden.", 14, soft), top = 8)
        if (!allowed) {
            box.add(label("Damit die Karte auch nach einem Wechsel sichtbar bleibt, wähle Purple Prompt in Android und erlaube „Über anderen Apps einblenden“.", 14, lilac), top = 16)
            box.add(button("Android-Freigabe öffnen") { requestOverlay(p, minimize) }, top = 18)
        } else if (Talk.call != null) {
            box.add(button("Kompakt anzeigen") { p.dismiss(); minimize() }, top = 18)
        }
        p.show()
    }

    private fun requestOverlay(panel: Panel, minimize: Boolean) {
        panel.dismiss()
        pendingMinimize = minimize
        returnedFromOverlaySettings = true
        val request = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        if (runCatching { startActivity(request) }.isFailure &&
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) }.isFailure) {
            returnedFromOverlaySettings = false
            pendingMinimize = false
            toast("Öffne in Android die App-Einstellungen für Purple Prompt und erlaube das Einblenden.")
        }
    }

    private fun autoSettle() {
        val p = open("Auto-Settle")
        p.column.add(label(if (Talk.hasMainSupport)
            "Betrifft separate Aufträge und No Project. Hauptthreads bleiben erhalten. Sage zum Beispiel „Schau parallel nach, was heute im Kalender steht“."
            else "T3 legt erledigte Threads ab. Sie bleiben im Verlauf und lassen sich wieder öffnen.", 15, soft))
        val explanations = listOf(
            "Nur neu gestartete, einfache Fragen wie „Was steht heute im Kalender?“",
            "Alle neuen Sprachaufträge, sobald sie erfolgreich abgeschlossen sind.",
            "Ich lege meine Threads selbst ab.",
        )
        settleModes.entries.forEachIndexed { index, (id, name) ->
            p.column.add(row(0, name, explanations[index], checked = Talk.autoSettle == id) {
                Talk.settle(id)
                settings()
            }, top = 9)
        }
        p.column.add(label("Bestehende Threads, laufende Arbeiten, Fehler und offene Rückfragen bleiben sichtbar.", 14, lilac), top = 18)
        p.show()
    }

    private fun audioBoost() {
        val p = open("Audio-Boost")
        val box = p.column
        box.add(label("Verstärkt nur die Stimme von Purple Prompt am Handylautsprecher. Die Änderung ist sofort hörbar.", 16, light))
        SpeakerBoost.entries.forEach { level ->
            box.add(row(R.drawable.speaker, level.title, level.detail, checked = level == Talk.boost) {
                Talk.chooseBoost(level)
                settings()
            }, top = 8)
        }
        box.add(label("Am Hörer, mit Kopfhörern und über Bluetooth bleibt die Lautstärke normal. Klingt die Stimme verzerrt, wähle eine niedrigere Stufe.", 14, soft), top = 16)
        p.show()
    }

    private fun settings() {
        val p = open(ui("Einstellungen", "Settings"))
        val box = p.column
        val c = Talk.catalog
        if (c != null) {
            if (Talk.call == null && !Talk.starting) box.add(row(R.drawable.speaker,
                ui("Sprachmodus", "Voice mode"), if (Talk.androidVoice) ui("Android-Stimme", "Android voice") else "GPT-Live") { voiceMode() })
            box.add(row(R.drawable.wave, "Stimme & Gespräch", listOfNotNull(Talk.speech.languageName,
                Talk.voiceName.takeUnless { Talk.androidVoice }, if (Talk.androidVoice) "Android" else styles[Talk.speech.style]).joinToString(" · ")) { speech.show() })
            val boost = Talk.boost
            val boostState = when {
                boost == SpeakerBoost.OFF -> "Aus"
                Talk.call?.boosted == true -> boost.title + " · Aktiv"
                else -> boost.title + " · Handylautsprecher"
            }
            val defaultName = c.project(Talk.configuredProject)
            box.add(row(R.drawable.folder, "Standardprojekt",
                if (Talk.autoRoute) "Automatisch · sonst " + defaultName else defaultName) { defaultProject(c) })
            if (!Talk.androidVoice) box.add(row(R.drawable.speaker, "Audio-Boost", boostState) { audioBoost() })
            box.add(row(R.drawable.overlay, "Kompaktansicht",
                if (overlayAllowed() && Talk.floating) "Über anderen Apps" else if (Talk.compact) "Beim Assistentenstart" else "Vollbild") { overlaySettings() })
        }
        box.add(row(R.drawable.phone, "Digitaler Assistent", if (isDefault()) "Purple Prompt ist als Standard gewählt" else "Purple Prompt als Standard wählen") {
            p.dismiss()
            assistantSettings()
        })
        box.add(label("Bei vielen Geräten kannst du unter „Gesten“ oder „Tasten“ langes Drücken der Einschalttaste dem digitalen Assistenten zuweisen.", 14, soft))
        if (Build.VERSION.SDK_INT >= 31) {
            box.add(row(R.drawable.bluetooth, "Bluetooth-Headsets",
                if (granted(Manifest.permission.BLUETOOTH_CONNECT)) "Für Gespräche aktiviert" else "Optional · Headset freigeben") {
                if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
                    requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
                } else startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }, top = 8)
        }
        if (c != null) {
            box.add(row(R.drawable.auto, "Modell für neue Threads", Talk.agent?.display ?: "Standard") { agents(c) })
            if (Talk.hasMainSupport) {
                box.add(row(R.drawable.thread, "Projektverlauf", when {
                    Talk.free -> "No Project · Freies Gespräch"
                    Talk.projectId == "auto" -> "Eigener Hauptthread je Projekt"
                    else -> c.project(Talk.projectId) + " · Hauptthread"
                }) { feed.projectHistory() })
            } else if (c.mode == "chatgpt") {
                box.add(row(R.drawable.thread, "Übergabe an T3",
                    if (Talk.forwardAll) "Jeden Redebeitrag direkt senden" else "Im Gespräch bei Bedarf") {
                    val choice = open("Übergabe an T3")
                    choice.column.add(row(R.drawable.wave, "Im Gespräch", "GPT-Live spricht mit dir und übergibt Aufgaben an T3.",
                        checked = !Talk.forwardAll) {
                        Talk.forwardEveryTurn(false)
                        choice.dismiss()
                    })
                    choice.column.add(row(R.drawable.thread, "Direkt an T3",
                        "Jeder abgeschlossene Redebeitrag geht als Auftrag an T3. Für einen festen Gesprächsverlauf vorher einen Thread wählen.",
                        checked = Talk.forwardAll) {
                        Talk.forwardEveryTurn(true)
                        choice.dismiss()
                    })
                    choice.column.add(label("Gilt ab dem nächsten Gespräch.", 14, soft), top = 14)
                    choice.show()
                })
            }
            box.add(row(R.drawable.settle, "Auto-Settle", settleModes[Talk.autoSettle]) { autoSettle() })
            box.add(row(R.drawable.key, "T3 Code", if (c.access == "full-access") "Full Access" else c.access))
        }
        if (Talk.call == null) box.add(row(R.drawable.link, when {
            !Talk.paired -> ui("Purple Prompt einrichten", "Set up Purple Prompt")
            c?.mode == "android" -> "T3 Code · MCP"
            else -> ui("GPT-Live-Sprachdienst", "GPT-Live voice service")
        }, Talk.api?.address) { connect() })
        if (Talk.paired) {
            box.add(row(R.drawable.refresh, "Verbindung aktualisieren") { p.dismiss(); Talk.refresh(fresh = true) })
            if (Talk.call == null) box.add(row(R.drawable.close, "Kopplung aufheben", color = pink) {
                val q = open("Kopplung aufheben?")
                q.column.add(label(if (c?.mode == "android")
                    ui("Die Anmeldung auf diesem Gerät und die Zuordnung der Hauptthreads werden entfernt. Die Threads bleiben in T3.",
                        "Removes the sign-in and main thread choices on this phone. Your threads stay in T3.")
                    else ui("Der Server widerruft den Zugang dieses Handys. Zum erneuten Verbinden brauchst du einen neuen Kopplungslink.",
                        "Revokes this phone’s access. To connect again, create a new pairing link."), 15, soft))
                q.column.add(button("Kopplung aufheben") { q.dismiss(); Talk.disconnect() }, top = 20)
                q.show()
            })
        }
        box.add(row(R.drawable.wave, ui("Diagnose", "Diagnostics"),
            ui("Mikrofon, Sprache und T3-Zugriff", "Microphone, voice and T3 access")) { diagnostics() })
        box.add(row(R.drawable.down, ui("Updates", "Updates"), "Purple Prompt " + BuildConfig.VERSION_NAME) { updates() })
        box.add(label(ui("Inoffizielle App für T3 Code. Purple Prompt ist unabhängig von T3 Tools, Inc. und wird von diesem Unternehmen weder unterstützt noch betreut.",
            "Unofficial app for T3 Code. Not affiliated with, endorsed by or maintained by T3 Tools, Inc."), 13, soft), top = 14)
        p.show()
    }

    private inner class Home {
        val orbit = Orbit(this@MainActivity)
        val camera = CameraStage(this@MainActivity, orbit)
        private val back = Backdrop(this@MainActivity)
        private val project = label("", 15, light, true).single()
        private val projectIcon = image(R.drawable.person)
        private val status = label("", 29, light, true).single()
        private val sub = label("", 15, soft).single()
        private val power: ImageView
        private val left: ImageView
        private val right: ImageView
        private val cameraButton: ImageView
        private val compactButton: ImageView
        private var wideControls = false
        private val shrink = circle(R.drawable.minimize, "Kompakt anzeigen", 23, 48, lilac, Color.TRANSPARENT, ::minimize)
        private val projectButton = line()
        private val threadsButton = line()
        private val listButton = WorkPanel(this@MainActivity) { feed.listJobs() }
        private val buttons = line()
        private val beginSetup = button("Handy koppeln") {
            when {
                Talk.awaitingBrowser -> Talk.cancelLogin()
                Talk.paired -> Talk.refresh(fresh = true)
                else -> connect()
            }
        }
        private val setupError = label("", 14, pink)
        private var lastMode = ""
        private var lastError: String? = null
        init {
            val root = line(false)
            val compact = resources.configuration.screenHeightDp < 640
            val horizontal = resources.configuration.screenWidthDp > resources.configuration.screenHeightDp
            val gutter = if (compact) 18 else 24
            if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
            back.setOnApplyWindowInsetsListener { _, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    back.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                }
                insets
            }
            val width = if (resources.configuration.screenWidthDp < if (horizontal) 910 else 520)
                WIDE else dp(if (horizontal) 910 else 520)
            back.addView(root, FrameLayout.LayoutParams(width, WIDE, Gravity.CENTER))
            root.setPadding(dp(gutter), dp(if (compact) 3 else 12), dp(gutter), dp(if (compact) 8 else 22))
            root.gravity = Gravity.CENTER_HORIZONTAL
            val top = root.add(line(), WIDE, 48)
            top.add(image(R.drawable.brand).apply { clearColorFilter() }, 25, 25, end = 7)
            top.add(label(getString(R.string.app_name), 21, light, true).apply {
                maxLines = 1
                letterSpacing = -.05f
                fontVariationSettings = "'wght' 800"
                setAutoSizeTextTypeUniformWithConfiguration(11, 21, 1, TypedValue.COMPLEX_UNIT_DIP)
            }, 0, 46, 1f, end = 4)
            threadsButton.apply {
                contentDescription = ui("Offene Threads", "Open threads")
                isFocusable = true
                background = press(0, 24)
                gravity = Gravity.CENTER
                add(image(R.drawable.thread, light), 22, 22)
                setOnClickListener { OpenThreads(this@MainActivity, feed).show() }
            }
            top.add(threadsButton, 48, 48)
            top.add(shrink, 48, 48)
            top.add(circle(R.drawable.gear, "Einstellungen", 24, 48, light, Color.TRANSPARENT, ::settings), 48, 48)

            val row = if (horizontal) root.add(line(), WIDE, 0, 1f) else root
            val upper = if (horizontal) row.add(line(false), 0, WIDE, 1f).apply { gravity = Gravity.CENTER_HORIZONTAL } else root
            val lower = if (horizontal) row.add(line(false), 0, WIDE, 1.08f).apply { gravity = Gravity.CENTER } else root
            projectButton.apply {
                background = press(0x0dffffff, 30, 0x20ffffff)
                pad(16, 8)
                isFocusable = true
                minimumHeight = dp(46)
                setOnClickListener { projects() }
            }
            projectButton.add(projectIcon, 18, 18, end = 10)
            project.maxWidth = dp(min(if (horizontal) 210 else 270, (resources.configuration.screenWidthDp * .55f).toInt()))
            projectButton.add(project, WRAP)
            projectButton.add(image(R.drawable.down, soft), 17, 17, start = 10)
            upper.add(projectButton, WRAP, WRAP, top = if (compact) 5 else 22)
            upper.add(camera, WIDE, 0, 1f)
            orbit.contentDescription = "Gespräch starten"
            orbit.setOnClickListener { if (Talk.call == null) startConversation() }
            status.gravity = Gravity.CENTER
            status.letterSpacing = -.03f
            status.setAutoSizeTextTypeUniformWithConfiguration(17, 29, 1, TypedValue.COMPLEX_UNIT_SP)
            status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            lower.add(status, WIDE, 40)
            sub.gravity = Gravity.CENTER
            lower.add(sub, WIDE, WRAP, top = 5)
            if (!horizontal) lower.gap(if (compact) 14 else 32)
            lower.add(listButton, top = if (horizontal) 14 else 0)
            lower.add(buttons, WIDE, WRAP, top = if (compact) 14 else 24)
            setupError.gravity = Gravity.CENTER
            lower.add(setupError, top = 12)
            lower.add(beginSetup, top = if (horizontal) 18 else 8)
            buttons.gravity = Gravity.CENTER
            val panelWidth = (min(resources.configuration.screenWidthDp, if (horizontal) 910 else 520) -
                2 * gutter) * (if (horizontal) .51f else 1f)
            val mainSize = if (compact || panelWidth < 300) 66 else 78
            val sideSize = min(if (compact) 50 else 56, ((panelWidth - mainSize - 16) / 4).toInt().coerceAtLeast(48))
            left = buttons.add(circle(R.drawable.wave, "Stimme und Gespräch", 24, sideSize) {
                if (Talk.call != null) CallService.action(this@MainActivity, CallService.MUTE)
                else if (Talk.catalog != null) speech.show() else connect()
            }, sideSize, sideSize)
            cameraButton = buttons.add(circle(R.drawable.video, "", 24, sideSize) {
                val live = Talk.call?.camera ?: return@circle
                live.command(when {
                    live.active -> CameraCommand.OFF
                    Lens.FRONT in live.lenses -> CameraCommand.FRONT
                    else -> CameraCommand.BACK
                }, voice = false)
            }, sideSize, sideSize)
            cameraButton.visibility = View.GONE
            power = buttons.add(circle(R.drawable.mic, "Gespräch starten", 32, mainSize, ink, lilac) {
                if (Talk.call != null) CallService.action(this@MainActivity, CallService.END)
                else startConversation()
            }, mainSize, mainSize, start = gutter, end = gutter)
            right = buttons.add(circle(R.drawable.speaker, "Audioausgabe", 24, sideSize) {
                if (Talk.call == null) Talk.catalog?.let(::agents) ?: settings() else {
                    val route = Talk.call?.route.orEmpty()
                    if (route in listOf("Hörer", "Lautsprecher")) CallService.action(this@MainActivity, CallService.ROUTE)
                    else toast("Audio über $route")
                }
            }, sideSize, sideSize)
            compactButton = buttons.add(circle(R.drawable.minimize, "Kompakt anzeigen", 23, sideSize, action = ::minimize),
                sideSize, sideSize)
            compactButton.visibility = View.GONE
            buttons.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
                if (r - l != oldR - oldL) spaceControls(r - l)
            }
            setContentView(back)
        }

        private fun spaceControls(width: Int) {
            val spare = width - power.layoutParams.width - left.layoutParams.width * 4
            val gap = if (wideControls) (spare / 4).coerceIn(0, dp(20)) else dp(22)
            for (button in listOf(cameraButton, power, compactButton)) {
                val params = button.layoutParams as LinearLayout.LayoutParams
                params.marginStart = gap
                params.marginEnd = if (button === power) gap else 0
                button.layoutParams = params
            }
        }

        private fun renderCamera(call: LiveCall?) {
            val video = call?.camera
            val show = video?.enabled == true
            shrink.visibility = if (call != null && !show) View.VISIBLE else View.GONE
            if (show != wideControls) {
                wideControls = show
                compactButton.visibility = if (show) View.VISIBLE else View.GONE
                cameraButton.visibility = compactButton.visibility
                spaceControls(buttons.width)
            }
            if (!show) return
            val live = video.active
            cameraButton.setImageResource(if (live) R.drawable.video_off else R.drawable.video)
            cameraButton.background = press(if (live) lilac else quiet, 99)
            cameraButton.setColorFilter(if (live) ink else light)
            cameraButton.isEnabled = video.available || live
            cameraButton.alpha = if (cameraButton.isEnabled) 1f else .42f
            cameraButton.contentDescription = when {
                live -> ui("Kamera aus", "Camera off")
                !video.available -> ui("Kamera nicht verfügbar", "Camera unavailable")
                Lens.FRONT in video.lenses -> ui("Frontkamera einschalten", "Turn on front camera")
                else -> ui("Rückkamera einschalten", "Turn on rear camera")
            }
        }

        // A ticking clock should never rebind the project, jobs and control row.
        fun renderStatus() {
            val call = Talk.call
            val catalog = Talk.catalog
            val connected = catalog != null
            val seconds = if (call != null && call.began != 0L) (SystemClock.elapsedRealtime() - call.began) / 1000 else 0L
            val duration = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
            val title = when {
                call != null -> call.status
                Talk.awaitingBrowser -> ui("Anmeldung läuft", "Signing in")
                Talk.pairing -> "Kopple Gerät …"
                Talk.loading && !connected -> "Verbinde …"
                connected -> "Bereit"
                Talk.paired -> "Verbindung prüfen"
                else -> "Willkommen"
            }
            val state = callLabel(title)
            if (status.text != state) status.text = state
            val subtitle = when {
                Talk.awaitingBrowser -> ui("Im Browser bestätigen", "Approve in your browser")
                call != null && call.began != 0L -> callLabel(when {
                    Talk.sideNext -> "Separater Auftrag"
                    Talk.target != null -> Talk.target?.project ?: "Ausgewählter Thread"
                    Talk.free -> "Freies Gespräch"
                    Talk.hasMainSupport && Talk.projectId != "auto" -> "Hauptthread"
                    Talk.hasMainSupport -> "Automatisch"
                    call.directMode -> "Direkt an T3"
                    else -> "GPT-Live"
                }) + "  ·  $duration" +
                    if (call.boosted) "  ·  " + Talk.boost.title else ""
                call?.buffered == true -> ui("GPT-Live wird verbunden …", "Connecting to GPT-Live…")
                call != null && Talk.androidVoice -> ui("Android-Sprachdienste", "Android speech")
                call != null -> "GPT-Live  ·  " + catalog?.source
                connected && Talk.androidVoice && Talk.target == null ->
                    ui("Android-Stimme", "Android voice") + "  ·  " + (if (Talk.directConnection) "T3 MCP" else "Purple Prompt")
                connected && Talk.free -> freeDescription()
                connected && Talk.target != null -> Talk.target?.project.orEmpty() + "  ·  " + ui("Hier weitersprechen", "Continue in this thread")
                connected && Talk.mainId != null -> ui("Hauptthread fortsetzen", "Continue main thread")
                connected -> ui("Tippe auf das Mikrofon", "Tap the microphone")
                Talk.loading || Talk.pairing -> "Purple Prompt"
                Talk.paired -> ui("Tippe für einen neuen Versuch", "Tap to try again")
                else -> ui("Speziell für T3 Code entwickelt · Inoffiziell", "Built specifically for T3 Code · Unofficial")
            }
            if (sub.text.toString() != subtitle) {
                val text = android.text.SpannableString(subtitle)
                val start = subtitle.indexOf(duration)
                if (call != null && start >= 0) text.setSpan(
                    TimerFont(resources.getFont(R.font.plex_mono)), start, start + duration.length, 0)
                sub.text = text
            }
            orbit.mode = when {
                call?.muted == true || call?.navigation == true -> Orbit.Mode.MUTED
                call?.finishing == true -> Orbit.Mode.SPEAKING
                call != null && !call.listening -> Orbit.Mode.CONNECTING
                title == "Ich antworte" -> Orbit.Mode.SPEAKING
                call != null -> Orbit.Mode.LISTENING
                else -> Orbit.Mode.STILL
            }
        }

        fun render() {
            val call = Talk.call
            camera.render(call?.camera)
            val stream = if (call == null) android.media.AudioManager.USE_DEFAULT_STREAM_TYPE else android.media.AudioManager.STREAM_VOICE_CALL
            if (volumeControlStream != stream) volumeControlStream = stream
            val catalog = Talk.catalog
            val connected = catalog != null
            renderCamera(call)
            val mode = when {
                call != null && call.muted -> "muted"
                call != null -> "live"
                connected -> "idle"
                else -> "pair"
            }
            val waiting = Talk.loading || Talk.pairing
            projectButton.visibility = if (connected) View.VISIBLE else View.GONE
            threadsButton.visibility = projectButton.visibility
            listButton.visibility = projectButton.visibility
            buttons.visibility = projectButton.visibility
            beginSetup.visibility = if (Talk.awaitingBrowser || !connected && !waiting) View.VISIBLE else View.GONE
            if (Talk.awaitingBrowser) buttons.visibility = View.GONE
            beginSetup.text = when {
                Talk.awaitingBrowser -> ui("Anmeldung abbrechen", "Cancel sign-in")
                Talk.paired -> ui("Erneut versuchen", "Try again")
                else -> ui("Purple Prompt einrichten", "Set up Purple Prompt")
            }
            setupError.text = Talk.error.orEmpty()
            setupError.visibility = if (!connected && !waiting && Talk.error != null) View.VISIBLE else View.GONE
            val dest = Talk.target
            project.text = dest?.title ?: catalog?.project(Talk.projectId) ?: if (Talk.loading) "Verbindung …" else "Server verbinden"
            projectIcon.setImageResource(when {
                dest != null -> R.drawable.thread
                !connected -> R.drawable.link
                Talk.projectId == "auto" -> R.drawable.auto
                Talk.free -> R.drawable.wave
                Talk.mainId != null -> R.drawable.thread
                Talk.projectId == catalog?.defaultProject -> R.drawable.person
                else -> R.drawable.folder
            })
            if (mode != lastMode) {
                power.setImageResource(if (call != null) R.drawable.call_end else if (connected) R.drawable.mic else R.drawable.link)
                power.background = press(if (call != null) 0xffff7587.toInt() else lilac, 99)
                power.setColorFilter(if (call != null) 0xff310914.toInt() else 0xff30184b.toInt())
                power.contentDescription = if (call != null) "Auflegen" else if (connected) "Gespräch starten" else "Server verbinden"
                left.setImageResource(if (call == null) R.drawable.wave else if (call.muted) R.drawable.mic else R.drawable.mic_off)
                left.background = press(if (call?.muted == true) 0xff78405e.toInt() else quiet, 99)
                left.contentDescription = if (call == null) "Stimme und Gespräch" else if (call.muted) "Mikrofon einschalten" else "Stummschalten"
                left.visibility = if (connected) View.VISIBLE else View.INVISIBLE
                right.visibility = left.visibility
                orbit.isClickable = connected && call == null
                orbit.isFocusable = orbit.isClickable
                orbit.contentDescription = if (orbit.isClickable) power.contentDescription else null
                lastMode = mode
            }
            right.setImageResource(when {
                call == null -> R.drawable.auto
                call.route == "Hörer" -> R.drawable.phone
                call.route.startsWith("Bluetooth") -> R.drawable.bluetooth
                call.route == "Lautsprecher" -> R.drawable.speaker
                else -> R.drawable.headset
            })
            right.contentDescription = if (call == null) "Modell wählen" else
                "Audioausgabe · " + call.route + (if (call.boosted) " · " + Talk.boost.title else "")
            right.setColorFilter(if (call?.boosted == true) lilac else light)
            renderStatus()
            listButton.render(call, Talk.conversation, Talk.error)
            if (connected && Talk.error != null && Talk.error != lastError && resumed) toast(Talk.error!!)
            lastError = Talk.error
        }
    }

    companion object {
        const val AssistantComponent = "dev.t3talk.Assistant"
        private const val REQ_AUDIO = 10
        private const val REQ_BT = 11
    }
}
