package dev.t3talk

import android.text.TextUtils
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.TextView

/**
 * Choose a temporary destination without changing the project's saved main. A finished
 * run is still an open conversation until the thread itself has been settled in T3.
 */
internal class OpenThreads(private val host: MainActivity, private val jobs: Jobs) {
    fun show() = with(host) {
        val api = Talk.api ?: return@with
        val catalog = Talk.catalog ?: return@with
        val panel = open(ui("Offene Threads", "Open threads"))
        val filterBar = line()
        val chips = mutableMapOf<String?, TextView>()
        val scroll = HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(14))
            addView(filterBar)
        }
        panel.pin(scroll)
        val column = panel.column
        val current = Talk.target
        if (current != null || Talk.sideNext) {
            val name = catalog.project(Talk.projectId).let { if (Talk.projectId == "auto") callLabel(it) else it }
            column.add(row(R.drawable.refresh, ui("Zurück zu ", "Return to ") + name, current?.title) {
                Talk.selectThread(null)
                panel.dismiss()
            })
        }
        column.add(label(if (Talk.call == null)
            ui("Wähle einen Thread für dein nächstes Gespräch.", "Choose a thread for your next call.")
            else ui("Wechsle den Thread für dieses Gespräch.", "Switch threads for this call."), 14, soft))
        val results = column.add(line(false), top = 8)
        val footer = column.add(line(false))
        var revision = 0
        var filter: String? = null
        var busy = false
        val seen = mutableSetOf<String>()
        fun choose(job: Job, speak: Boolean) {
            if (!panel.isShowing || api !== Talk.api) return
            Talk.selectThread(job)
            panel.dismiss()
            if (speak && Talk.call == null) nextCall()
        }
        fun render(data: List<Job>) {
            for (j in data) {
                if (j.settled || (filter != null && j.projectId != filter) || !seen.add(j.id)) continue
                val selected = j.id == current?.id
                val onAir = Talk.call != null
                val work = WorkStatus.of(j, catalog)
                val entry = results.add(line(), top = 4)
                entry.background = rounded(if (selected) 0x20d3afff else 0x09ffffff, 16,
                    if (selected) 0x88d3afff.toInt() else 0x0affffff)
                val body = entry.add(line(false), 0, WRAP, 1f)
                body.apply {
                    pad(13, 12)
                    isSelected = selected
                    background = press(0, 16)
                    isFocusable = true
                    setOnClickListener { choose(j, false) }
                }
                val meta = body.add(line())
                val tone = if (selected) green else work.tone.color
                meta.add(image(if (selected) R.drawable.check else work.tone.icon, tone), 15, 15, end = 6)
                meta.add(label(j.project, 13, lilac, true).single(), 0, WRAP, 1f)
                meta.add(label(jobs.clock(j.updatedAt).substringBefore(' '), 12, soft), WRAP, start = 6)
                body.add(label(j.title, 16, light, true), top = 6).apply {
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                }
                val detail = listOfNotNull(
                    callLabel(j.state), when {
                        j.parent != null -> ui("Unteragent", "Subagent")
                        catalog.mainThreads?.get(j.projectId) == j.id -> ui("Hauptthread", "Main thread")
                        else -> null
                    }, work.actor.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                body.add(label(detail, 13, if (j.live) tone else soft).single(), top = 5)
                // Never turn on the microphone from a plain row tap. The mic is explicit.
                if (onAir) entry.add(circle(R.drawable.log, ui("Verlauf öffnen", "Open history") + " · " + j.title,
                    20, 48, lilac, 0) { jobs.detail(j) }, 48, 48, end = 4)
                else entry.add(circle(R.drawable.mic, ui("Hier sprechen", "Talk here") + " · " + j.title,
                    22, 48, lilac, quiet) { choose(j, true) }, 48, 48, end = 10)
            }
        }
        fun load(cursor: Int = 0) {
            val ticket = ++revision
            val wanted = filter
            busy = true
            if (cursor == 0) {
                results.removeAllViews()
                seen.clear()
                // Render the last snapshot instantly. The unfiltered API may also contain
                // settled threads, so always refresh the actual open page from T3 below.
                render(Talk.jobs)
            }
            footer.removeAllViews()
            footer.add(label(ui("Lade Threads …", "Loading threads…"), 14, soft), top = 16)
            async({ api.threads(project = wanted, cursor = cursor, settled = false) }) { reply ->
                if (!panel.isShowing || api !== Talk.api || revision != ticket) return@async
                busy = false
                footer.removeAllViews()
                reply.fold({ page ->
                    if (cursor == 0) {
                        seen.clear()
                        results.removeAllViews()
                        if (wanted == null) {
                            Talk.jobs = page.jobs
                            Talk.activeCount = page.active
                        }
                    }
                    render(page.jobs)
                    val more = page.next
                    if (more != null && more > cursor) {
                        footer.add(button(ui("Weitere Threads", "Load more threads"), false) {
                            if (!busy) load(more)
                        }, top = 12)
                    } else if (seen.isEmpty()) {
                        footer.add(label(ui("Keine offenen Threads.", "No open threads."), 16, light), top = 16)
                    }
                }, { error ->
                    footer.add(row(R.drawable.refresh, ui("Erneut versuchen", "Try again"), error.display()) {
                        if (!busy) load(cursor)
                    })
                })
            }
        }
        fun paint() {
            chips.forEach { (id, chip) ->
                val selected = id == filter
                chip.isSelected = selected
                chip.setTextColor(if (selected) ink else lilac)
                chip.background = press(if (selected) lilac else quiet)
            }
        }
        fun chip(id: String?, name: String) {
            val button = filterBar.add(label(name, 14, light, true).single(), WRAP, 46, end = 7)
            chips[id] = button
            button.apply {
                gravity = Gravity.CENTER
                pad(15, 6)
                maxWidth = dp(230)
                isFocusable = true
                setOnClickListener {
                    if (filter != id) {
                        filter = id
                        paint()
                        load()
                        panel.scrollToMessage(column.getChildAt(0))
                    }
                }
            }
        }
        chip(null, ui("Alle Projekte", "All projects"))
        val selectedProject = current?.projectId ?: Talk.projectId
        catalog.projects.sortedWith(compareBy<Project> { it.id != selectedProject }.thenBy {
            Talk.jobs.indexOfFirst { item -> item.projectId == it.id && !item.settled }.takeIf { n -> n >= 0 } ?: Int.MAX_VALUE
        }.thenBy { it.title.lowercase() }).forEach { chip(it.id, displayProject(it.title)) }
        paint()
        panel.show()
        load()
    }
}
