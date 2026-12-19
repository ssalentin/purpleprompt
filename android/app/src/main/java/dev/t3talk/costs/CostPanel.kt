package dev.t3talk.costs

import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.t3talk.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun MainActivity.showCostPanel() {
    val tracker = Talk.costs
    val policy = tracker.policy
    val activeKeyFp = Talk.openAiKeyFingerprint
    val activeKeyMask = Talk.openAiKeyMasked
    val liveCall = Talk.call?.takeIf { !Talk.androidVoice && Talk.catalog?.mode == "api" }
    val liveSnap = liveCall?.meterSnapshot()
    val statsKey = if (policy.currentKeyOnly) activeKeyFp else null
    val stats = tracker.summary(
        keyFingerprint = statsKey,
        extraLiveUsd = if (liveSnap != null && (statsKey == null || liveSnap.keyFingerprint == statsKey)) liveSnap.costUsd else 0.0,
        extraLiveActiveSec = if (liveSnap != null && (statsKey == null || liveSnap.keyFingerprint == statsKey)) liveSnap.activeSec else 0L,
        extraLiveVideoSec = if (liveSnap != null && (statsKey == null || liveSnap.keyFingerprint == statsKey)) liveSnap.videoSec else 0L,
    )

    val p = open(ui("Kosten & Kontrolle", "Costs & controls"))
    val box = p.column

    if (activeKeyMask != null) {
        val scopeRow = box.add(line(), top = 2)
        scopeRow.add(label(ui("Schlüssel: $activeKeyMask", "Key: $activeKeyMask"), 13, lilac, true).single(), 0, WRAP, 1f)
        val filterBtn = label(
            if (policy.currentKeyOnly) ui("Nur dieser Key", "This key only") else ui("Alle Keys", "All keys"),
            12,
            light,
            true,
        ).apply {
            background = press(quiet, 20, 0x20ffffff)
            pad(12, 6)
            isFocusable = true
            setOnClickListener {
                tracker.updatePolicy(policy.copy(currentKeyOnly = !policy.currentKeyOnly))
                showCostPanel()
            }
        }
        scopeRow.add(filterBtn, WRAP, WRAP, start = 8)
    }

    // Summary cards: Heute / 7 Tage / Monat
    val cards = box.add(line().apply { gravity = Gravity.TOP }, WIDE, WRAP, top = 12)
    fun summaryCard(title: String, amount: Double, detail: String, extra: String? = null, endMargin: Int = 0) {
        val card = line(false).apply {
            background = rounded(quiet, 18, 0x18ffffff)
            pad(11, 10)
            minimumHeight = dp(82)
            gravity = Gravity.TOP
        }
        card.add(label(title, 12, soft, true).single())
        card.add(label(CostTracker.formatUsd(amount), 17, light, true).single(), top = 4)
        card.add(label(detail, 11, soft).single(), top = 3)
        if (!extra.isNullOrBlank()) card.add(label(extra, 10, lilac).single(), top = 2)
        cards.add(card, 0, WRAP, 1f, end = endMargin)
    }
    summaryCard(
        ui("Heute", "Today"),
        stats.todayUsd,
        CostTracker.formatMinutes(stats.todayActiveSec),
        if (stats.todayVideoSec > 0L) "+ " + CostTracker.formatMinutes(stats.todayVideoSec) + " Video" else null,
        endMargin = 7,
    )
    summaryCard(
        ui("7 Tage", "7 days"),
        stats.last7DaysUsd,
        "${stats.callCount} " + ui("Anrufe", "calls"),
        endMargin = 7,
    )
    summaryCard(
        ui("Monat", "Month"),
        stats.monthUsd,
        CostTracker.formatMinutes(stats.monthActiveSec),
        if (stats.monthVideoSec > 0L) "+ " + CostTracker.formatMinutes(stats.monthVideoSec) + " Video" else null,
    )

    // Budget progress bars
    fun addBudgetBar(title: String, spent: Double, limit: Double?) {
        if (limit == null || limit <= 0.0) return
        val ratio = (spent / limit).coerceIn(0.0, 1.0)
        val pct = ((spent / limit) * 100.0).toInt()
        val barColor = when {
            spent >= limit -> pink
            ratio >= 0.80 -> 0xffffce87.toInt()
            else -> green
        }
        val rowHead = box.add(line(), WIDE, WRAP, top = 12)
        rowHead.add(label(title, 13, light, true).single(), 0, WRAP, 1f)
        rowHead.add(label("${CostTracker.formatUsd(spent)} / ${CostTracker.formatUsd(limit)} ($pct %)", 12, barColor, true).single(), WRAP, WRAP, start = 8)
        val fillWeight = if (spent > 0.0) ratio.toFloat().coerceAtLeast(0.03f) else 0f
        val emptyWeight = (1f - fillWeight).coerceAtLeast(0f)
        val track = line().apply {
            background = rounded(0xff2c2539.toInt(), 99)
            clipToOutline = true
        }
        if (fillWeight > 0f) {
            track.add(View(this).apply { background = rounded(barColor, 99) }, 0, 7, fillWeight)
        }
        if (emptyWeight > 0f) {
            track.add(View(this), 0, 7, emptyWeight)
        }
        box.add(track, WIDE, 7, top = 5)
    }
    addBudgetBar(ui("Tagesbudget", "Daily budget"), stats.todayUsd, policy.dailyLimitUsd)
    addBudgetBar(ui("Monatsbudget", "Monthly budget"), stats.monthUsd, policy.monthlyLimitUsd)

    // Intelligent controls
    box.add(label(ui("Intelligente Kontrolle", "Smart controls"), 14, lilac, true), top = 18)

    fun limitLabel(value: Double?) = value?.let(CostTracker::formatUsd) ?: ui("Aus", "Off")
    fun pickAmount(title: String, presets: List<Double?>, current: Double?, save: (Double?) -> Unit) {
        val sub = open(title)
        presets.forEach { preset ->
            sub.column.add(row(0, limitLabel(preset), checked = current == preset) {
                save(preset)
                showCostPanel()
            })
        }
        sub.show()
    }

    box.add(row(R.drawable.sliders, ui("Tageslimit", "Daily limit"), limitLabel(policy.dailyLimitUsd)) {
        pickAmount(ui("Tageslimit", "Daily limit"), CostTracker.DAILY_PRESETS, policy.dailyLimitUsd) {
            tracker.updatePolicy(policy.copy(dailyLimitUsd = it))
        }
    })
    box.add(row(R.drawable.sliders, ui("Monatslimit", "Monthly limit"), limitLabel(policy.monthlyLimitUsd)) {
        pickAmount(ui("Monatslimit", "Monthly limit"), CostTracker.MONTHLY_PRESETS, policy.monthlyLimitUsd) {
            tracker.updatePolicy(policy.copy(monthlyLimitUsd = it))
        }
    })
    box.add(row(R.drawable.key, ui("Bei Erreichen des Limits", "When limit is reached"), policy.limitAction.label) {
        val sub = open(ui("Bei Erreichen des Limits", "When limit is reached"))
        val hints = mapOf(
            LimitAction.WARN to ui("Hinweis anzeigen, Gespräch startet direkt.", "Show a warning and still start."),
            LimitAction.CONFIRM to ui("Vor dem Anruf nachfragen.", "Ask for confirmation before starting."),
            LimitAction.BLOCK_OR_FALLBACK to ui("GPT-Live sperren; Android-Stimme bleibt nutzbar.", "Block GPT-Live; Android voice stays available."),
        )
        LimitAction.entries.forEach { option ->
            sub.column.add(row(0, option.label, hints[option], checked = policy.limitAction == option) {
                tracker.updatePolicy(policy.copy(limitAction = option))
                showCostPanel()
            })
        }
        sub.show()
    })
    box.add(row(R.drawable.timer, ui("Stille-Standby (API)", "Idle standby (API)"),
        if (policy.standbyIdleSec == 0) ui("Aus", "Off") else "${policy.standbyIdleSec} s · 0,02 $/Min") {
        val sub = open(ui("Stille-Standby", "Idle standby"))
        CostTracker.STANDBY_PRESETS.forEach { sec ->
            val lbl = if (sec == 0) ui("Aus", "Off") else "${sec} s"
            val desc = if (sec == 0) ui("Sitzung bleibt durchgehend aktiv.", "Session stays active continuously.")
            else ui("Wechselt bei längerer Stille automatisch in Standby (0,02 $/Min).", "Requests standby after silence ($0.02/min).")
            sub.column.add(row(0, lbl, desc, checked = policy.standbyIdleSec == sec) {
                tracker.updatePolicy(policy.copy(standbyIdleSec = sec))
                Talk.invalidateInstantConnect()
                showCostPanel()
            })
        }
        sub.show()
    })
    box.add(row(R.drawable.call_end, ui("Auto-Auflegen bei Stille", "Auto-hangup on silence"),
        if (policy.autoHangupIdleMin == 0) ui("Aus", "Off") else ui("Nach ${policy.autoHangupIdleMin} Min", "After ${policy.autoHangupIdleMin} min")) {
        val sub = open(ui("Auto-Auflegen bei Stille", "Auto-hangup on silence"))
        CostTracker.HANGUP_PRESETS.forEach { mins ->
            val lbl = if (mins == 0) ui("Aus", "Off") else ui("Nach $mins Min", "After $mins min")
            sub.column.add(row(0, lbl, checked = policy.autoHangupIdleMin == mins) {
                tracker.updatePolicy(policy.copy(autoHangupIdleMin = mins))
                showCostPanel()
            })
        }
        sub.show()
    })
    box.add(row(R.drawable.video, ui("Kamera-Erinnerung", "Camera reminder"),
        if (policy.cameraReminderMin == 0) ui("Aus", "Off") else ui("Nach ${policy.cameraReminderMin} Min (+0,02 $/Min)", "After ${policy.cameraReminderMin} min (+$0.02/min)")) {
        val sub = open(ui("Kamera-Erinnerung", "Camera reminder"))
        CostTracker.CAMERA_REMINDER_PRESETS.forEach { mins ->
            val lbl = if (mins == 0) ui("Aus", "Off") else ui("Nach $mins Min", "After $mins min")
            sub.column.add(row(0, lbl, checked = policy.cameraReminderMin == mins) {
                tracker.updatePolicy(policy.copy(cameraReminderMin = mins))
                showCostPanel()
            })
        }
        sub.show()
    })

    // Recent calls
    val recent = tracker.recent(10, statsKey)
    box.add(label(ui("Letzte Gespräche", "Recent calls"), 14, lilac, true), top = 18)
    if (recent.isEmpty()) {
        box.add(label(ui("Noch keine API-Gespräche aufgezeichnet.", "No API calls recorded yet."), 13, soft), top = 6)
    } else {
        val dateFormat = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY)
        recent.forEach { r ->
            val timeText = dateFormat.format(Date(r.startedAtMs))
            val parts = mutableListOf<String>()
            parts += CostTracker.formatMinutes(r.activeSec)
            if (r.pausedSec > 0L) parts += ui("Standby ${CostTracker.formatMinutes(r.pausedSec)}", "Standby ${CostTracker.formatMinutes(r.pausedSec)}")
            if (r.videoSec > 0L) parts += ui("Video ${CostTracker.formatMinutes(r.videoSec)}", "Video ${CostTracker.formatMinutes(r.videoSec)}")
            if (r.instantConnect) parts += "Instant"
            parts += if (r.confirmed) ui("OpenAI bestätigt", "OpenAI confirmed") else ui("geschätzt", "estimated")
            val rowLine = box.add(line(), top = 7)
            val leftCol = rowLine.add(line(false), 0, WRAP, 1f)
            leftCol.add(label("$timeText · ${liveName(r.model)}", 14, light, true).single())
            leftCol.add(label(parts.joinToString(" · "), 12, soft), top = 2)
            rowLine.add(label(CostTracker.formatUsdPrecise(r.costUsd), 14, if (r.confirmed) green else lilac, true).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }, WRAP, WRAP, start = 8)
        }
    }

    // Transparent explanation of OpenAI billing API limits
    box.add(label(ui(
        "Hinweis: OpenAI erlaubt den Abruf von /v1/organization/costs nur mit einem organisationsweiten Admin-Schlüssel (Projekt-Keys erhalten HTTP 403). Purple Prompt erfasst daher aktive und pausierte Sekunden direkt aus den GPT-Live-Ereignissen (session.usage.updated / session.closed) sowie die lokale Kamerazeit — Tarife: 0,05 $/Min Audio, +0,02 $/Min Video, 0,02 $/Min Standby. Zusätzlich sendet jeder delegierte T3-Auftrag im OpenAI-API-Modus eine winzige Hintergrundanfrage an gpt-5.4-mini (store=false, Zugangsdaten ausgelassen, ~0,01 Cent/Auftrag), um prägnante Aufgabentitel zu erstellen.",
        "Note: OpenAI restricts /v1/organization/costs to org-wide Admin keys (project keys receive HTTP 403). Purple Prompt tracks active and paused seconds directly from GPT-Live events plus local camera uptime using published rates ($0.05/min audio, +$0.02/min video, $0.02/min standby). In OpenAI API mode, each delegated T3 task also sends one tiny background gpt-5.4-mini request (store=false, credentials skipped, ~$0.0001/task) to create concise task titles.",
    ), 12, soft), top = 16)

    box.add(button(ui("OpenAI-Abrechnung im Browser öffnen", "Open OpenAI usage in browser"), false) {
        val url = Uri.parse("https://platform.openai.com/usage")
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }.onFailure { toast(url.toString()) }
    }, top = 14)
    if (tracker.hasRecords()) {
        box.add(button(ui("Statistik zurücksetzen", "Reset statistics"), false) {
            val confirm = open(ui("Statistik zurücksetzen?", "Reset statistics?"))
            confirm.column.add(label(ui(
                "Löscht die lokale Gesprächs-Kostenliste auf diesem Handy. Limits und die OpenAI-Abrechnung bleiben unverändert.",
                "Clears the local call cost ledger on this phone. Limits and OpenAI billing remain unchanged.",
            ), 14, soft))
            confirm.column.add(button(ui("Löschen", "Clear")) {
                tracker.clearHistory()
                confirm.dismiss()
                showCostPanel()
            }, top = 18)
            confirm.show()
        }, top = 8)
    }
    p.show()
}
