package dev.t3talk

import android.content.Context

/** Translate UI chrome only. T3 projects, messages, questions and model labels belong to the user. */
internal val Context.english get() = resources.configuration.locales[0].language == "en"
internal fun Context.ui(de: String, en: String): String = if (english) en else de

internal fun Context.callLabel(label: String): String {
    if (!english) return label
    return when (label) {
        "Verbinde erneut" -> "Reconnecting"
        "Ansage läuft" -> "Navigation"
        "Bis bald" -> "Goodbye"
        "Stummgeschaltet" -> "Muted"
        "Verbinde …" -> "Connecting…"
        "Mikrofon startet" -> "Starting mic"
        "Ich antworte" -> "Speaking"
        "Ich höre zu" -> "Listening"
        "Kopple Gerät …" -> "Connecting…"
        "Bereit" -> "Ready"
        "Verbindung prüfen" -> "Check connection"
        "Willkommen" -> "Welcome"
        "Separater Auftrag" -> "Side task"
        "Ausgewählter Thread" -> "Selected thread"
        "Freies Gespräch" -> "Open conversation"
        "Hauptthread" -> "Main thread"
        "Automatisch" -> "Automatic"
        "Direkt an T3" -> "Send to T3"
        "Rückfrage an dich", "Rückfrage" -> "Needs your input"
        "Freigabe nötig" -> "Needs approval"
        "Gestoppt" -> "Stopped"
        "Läuft" -> "Running"
        "Fertig" -> "Done"
        "Erledigt · abgelegt" -> "Done · settled"
        "Wartet" -> "Waiting"
        "Wartet auf eine Aufgabe" -> "Waiting on a task"
        "Warteschlange" -> "Queued"
        "Fehler" -> "Failed"
        "Status offen" -> "Status unknown"
        "Startet" -> "Starting"
        "In Arbeit" -> "Working"
        "Formuliert Antwort" -> "Writing a reply"
        "Zwischenstand da" -> "Progress update"
        "Ändert Dateien" -> "Editing files"
        "Dateien geändert" -> "Files updated"
        "Liest Dateien" -> "Reading files"
        "Dateien gelesen" -> "Files read"
        "Durchsucht das Web" -> "Searching the web"
        "Suche beendet" -> "Search complete"
        "Führt Befehl aus" -> "Running a command"
        "Befehl ausgeführt" -> "Command finished"
        "Prüft eine Webseite" -> "Checking a website"
        "Webseite geprüft" -> "Website checked"
        "Delegiert Aufgabe" -> "Delegating work"
        "Unterauftrag beendet" -> "Subtask done"
        "Erstellt einen Plan" -> "Planning"
        "Plan erstellt" -> "Plan ready"
        "Verdichtet Kontext" -> "Compacting context"
        "Kontext verdichtet" -> "Context compacted"
        "Erstellt ein Bild" -> "Creating an image"
        "Bild erstellt" -> "Image ready"
        "Nutzt Werkzeug" -> "Using a tool"
        "Werkzeug ausgeführt" -> "Tool finished"
        "Übergabe an T3" -> "Sending to T3"
        "Auftrag wird übermittelt" -> "Sending request"
        "Aufträge und Verlauf" -> "Tasks and history"
        "Neuer Auftrag" -> "New task"
        else -> label
    }
}

internal fun Context.summaryOf(jobs: ConversationJobs): String {
    if (!english) return jobs.threadSummary
    val counts = jobs.threads.groupingBy { it.phase }.eachCount()
    val labels = mapOf(JobPhase.RUNNING to "running", JobPhase.WAITING to "waiting", JobPhase.FINISHED to "done",
        JobPhase.STOPPED to "stopped", JobPhase.FAILED to "failed", JobPhase.UNKNOWN to "unknown")
    return labels.mapNotNull { (phase, word) -> counts[phase]?.let { "$it $word" } }
        .joinToString(" · ").ifEmpty { "No tasks yet" }
}
