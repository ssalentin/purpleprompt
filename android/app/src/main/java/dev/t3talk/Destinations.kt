package dev.t3talk

import android.text.TextUtils
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.TextView

/** One destination chooser. Project changes and one-call thread overrides are separate actions. */
internal class Destinations(private val host: MainActivity, private val jobs: Jobs) {
    private var revision = 0
    private var updateFilters: ((Catalog) -> Unit)? = null

    fun show() = with(host) {
        var catalog = Talk.catalog ?: return@with
        val panel = open(ui("Projekt & Thread", "Project & thread"))
        val tabs = line().apply { background = rounded(quiet, 26); pad(4) }
        panel.pin(tabs)
        fun tab(title: String) = tabs.add(label(title, 14, light, true), 0, 44, 1f).apply {
            isFocusable = true
            gravity = Gravity.CENTER
        }
        val projectTab = tab(ui("Projekte", "Projects"))
        val threadTab = tab(ui("Offene Threads", "Open threads"))
        fun select(threads: Boolean) {
            revision++
            for (button in listOf(projectTab, threadTab)) {
                val selected = (button === threadTab) == threads
                button.isSelected = selected
                button.background = press(if (selected) lilac else 0, 23)
                button.setTextColor(if (selected) ink else soft)
            }
            panel.column.removeAllViews()
            if (Talk.target != null || Talk.sideNext) {
                val previous = Talk.target?.takeIf { Talk.sideNext }
                val name = previous?.title ?: catalog.project(Talk.projectId).let { if (Talk.projectId == "auto") callLabel(it) else it }
                panel.column.add(row(R.drawable.refresh, ui("Zurück zu ", "Return to ") + name,
                    ui("Temporäre Auswahl aufheben", "Clear temporary selection")) {
                    Talk.selectThread(previous)
                    panel.dismiss()
                })
            }
            if (threads) threads(panel, catalog) else projects(panel, catalog)
            panel.column.getChildAt(0)?.let(panel::scrollToMessage)
        }
        projectTab.setOnClickListener { if (!it.isSelected) select(false) }
        threadTab.setOnClickListener { if (!it.isSelected) select(true) }
        panel.show()
        select(Talk.target != null || Talk.sideNext)
        watchProjects(catalog) {
            catalog = it
            if (threadTab.isSelected) updateFilters?.invoke(it) else select(false)
        }
    }

    private fun projects(panel: Panel, catalog: Catalog) = with(host) {
        val box = panel.column
        val base = Talk.target == null && !Talk.sideNext
        box.add(label(ui("Wähle ein Projekt für dieses Gespräch. Dein Standard bleibt erhalten.",
            "Choose a project for this call. Your default stays the same."), 14, soft))
        fun choose(id: String) {
            if (Talk.catalog === catalog || Talk.catalog?.projects?.any { it.id == id } == true || id == "auto")
                Talk.chooseProject(id)
            panel.dismiss()
        }
        val fallback = catalog.project(Talk.fallbackProject)
        box.add(row(R.drawable.auto, ui("Automatisch", "Automatic"),
            ui("Projekt erkennen · sonst $fallback", "Detect project · otherwise $fallback"),
            checked = base && Talk.projectId == "auto") { choose("auto") }, top = 8)
        catalog.projects.sortedWith(compareBy<Project> { it.id != Talk.projectId }
            .thenBy { it.id != Talk.fallbackProject }.thenBy { !it.free }.thenBy { it.title.lowercase() }).forEach { project ->
            val linked = catalog.mainThreads?.get(project.id)
            val note = when {
                project.free -> ui("Freies Gespräch ohne Hauptthread", "Open conversation without a main thread")
                linked != null -> ui("Hauptthread fortsetzen", "Continue main thread")
                project.id == Talk.startProject -> ui("Standardprojekt", "Default project")
                else -> null
            }
            val icon = when {
                project.free -> R.drawable.wave
                project.id == catalog.defaultProject -> R.drawable.person
                else -> R.drawable.folder
            }
            val active = base && project.id == Talk.projectId
            box.add(row(icon, displayProject(project.title), note, checked = active) { choose(project.id) })
        }
    }

    private fun threads(panel: Panel, initial: Catalog) = with(host) {
        var catalog = initial
        val api = Talk.api ?: return@with
        val current = Talk.target?.takeUnless { Talk.sideNext }
        val selectedProject = Talk.destinationProject.takeIf { id -> catalog.projects.any { it.id == id } }
        val filterBar = line()
        val chips = mutableMapOf<String?, TextView>()
        val scroll = HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(14))
            addView(filterBar)
        }
        val column = panel.column
        column.add(scroll)
        val actions = column.add(line(false), top = 6)
        column.add(label(ui("Die Auswahl gilt nur für dieses Gespräch.", "A selection applies to this call only."), 14, soft), top = 12)
        val results = column.add(line(false), top = 8)
        val footer = column.add(line(false))
        var filter: String? = selectedProject
        var busy = false
        val seen = mutableSetOf<String>()
        fun choose(job: Job, speak: Boolean) {
            if (!panel.isShowing || api !== Talk.api) return
            if (job.id == Talk.mainId && job.projectId == Talk.projectId) Talk.selectThread(null)
            else Talk.selectThread(job)
            panel.dismiss()
            if (speak && Talk.call == null) nextCall()
        }
        fun render(data: List<Job>) {
            for (j in data) {
                if (j.settled || (filter != null && j.projectId != filter) || !seen.add(j.id)) continue
                val selected = j.id == (current?.id ?: if (Talk.sideNext) null else Talk.mainId)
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
            actions.removeAllViews()
            val id = filter ?: Talk.projectId.takeIf { it == "auto" }
            if (id != null) {
                val tools = actions.add(line())
                fun tool(icon: Int, title: String, onTap: () -> Unit) {
                    val button = tools.add(line(), 0, 48, 1f)
                    button.apply {
                        gravity = Gravity.CENTER
                        isFocusable = true
                        background = press(0, 16)
                        add(image(icon, lilac), 18, 18, end = 7)
                        add(label(title, 14, lilac, true).single(), WRAP)
                        setOnClickListener { onTap() }
                    }
                }
                if (id != "auto" && !catalog.isFree(id) && catalog.mainThreads != null)
                    tool(R.drawable.sliders, ui("Hauptthread", "Main thread")) { jobs.projectHistory(id) }
                if (catalog.mainThreads != null) tool(R.drawable.plus, ui("Separater Auftrag", "Side task")) {
                    Talk.newSideJob(id)
                    panel.dismiss()
                } else tool(R.drawable.mic, ui("Neuer Sprachauftrag", "New voice task")) {
                    Talk.chooseProject(id)
                    panel.dismiss()
                    if (Talk.call == null) nextCall()
                }
            }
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
        fun filters() {
            filterBar.removeAllViews()
            chips.clear()
            selectedProject?.takeIf { id -> catalog.projects.any { it.id == id } }?.let { chip(it, catalog.project(it)) }
            chip(null, ui("Alle Projekte", "All projects"))
            catalog.projects.filter { it.id != selectedProject }.sortedWith(compareBy<Project> {
                Talk.jobs.indexOfFirst { item -> item.projectId == it.id && !item.settled }.takeIf { n -> n >= 0 } ?: Int.MAX_VALUE
            }.thenBy { it.title.lowercase() }).forEach { chip(it.id, displayProject(it.title)) }
            if (filter !in chips) {
                filter = null
                load()
            }
            paint()
        }
        updateFilters = { catalog = it; filters() }
        filters()
        load()
    }
}
