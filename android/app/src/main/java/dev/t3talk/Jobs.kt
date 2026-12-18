package dev.t3talk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class Jobs(private val host: MainActivity) {
    fun listJobs(): Unit = with(host) {
        val api = Talk.api ?: return
        val p = open(ui("Aufträge", "Tasks"))
        val box = p.column
        val conversation = Talk.conversation
        var here = conversation != null
        val filters = box.add(line())
        val local = filters.add(label(if (Talk.call == null) ui("Letztes Gespräch", "Last call") else ui("Gespräch", "This call"), 14, light, true), 0, 46, 1f)
        val global = filters.add(label(ui("Alle Projekte", "All projects"), 14, light, true), 0, 46, 1f, start = 6)
        filters.visibility = if (conversation == null) View.GONE else View.VISIBLE
        fun scope() {
            listOf(local, global).forEach {
                val selected = if (it === local) here else !here
                it.gravity = Gravity.CENTER
                it.isSelected = selected
                it.isFocusable = true
                it.setTextColor(if (selected) ink else lilac)
                it.background = press(if (selected) lilac else quiet)
            }
        }
        var page = 0
        var fetching = false
        var change = 0
        var revision = -1
        var showSettled = false
        val filter = box.add(button(ui("Abgelegte anzeigen", "Show settled tasks"), false) {}, top = 8)
        val results = box.add(line(false))
        fun load(cursor: Int = 0) {
            val current = ++change
            filter.visibility = if (here) View.GONE else View.VISIBLE
            val showArchive = showSettled
            if (here && conversation != null) {
                fetching = false
                page = 0
                revision = conversation.revision
                results.removeAllViews()
                val items = conversation.entries
                if (items.isEmpty()) {
                    results.add(label(ui("Hier erscheinen die Aufträge aus diesem Gespräch. Andere T3-Threads findest du unter „Alle Projekte“.", "Tasks from this call will appear here. See All projects for other T3 threads."), 15, soft), top = 18)
                } else {
                    results.add(label(summaryOf(conversation), 15, lilac, true), top = 16)
                    section(results, ui("In Arbeit", "Running"), items.filter { it.phase == JobPhase.RUNNING }, true)
                    section(results, ui("Wartet", "Waiting"), items.filter { it.phase == JobPhase.WAITING }, true)
                    section(results, ui("Abgeschlossen", "Completed"), items.filter { it.phase == JobPhase.FINISHED }, true)
                    section(results, ui("Weitere", "More"), items.filterNot { it.live || it.phase == JobPhase.FINISHED }, true)
                }
                return
            }
            fetching = true
            val old = results.childCount
            if (old == 0) results.add(label(ui("Lade T3 …", "Loading T3…"), 15, soft), top = 16)
            async({ api.threads(cursor = cursor, settled = showArchive) }) { res ->
                if (!p.isShowing || current != change) return@async
                fetching = false
                res.fold({ data ->
                    if (cursor == 0) results.removeAllViews() else if (old > 0) results.removeViewAt(old - 1)
                    page = cursor
                    if (cursor == 0 && !showArchive) {
                        Talk.activeCount = data.active
                        Talk.jobs = data.jobs
                        Talk.notifyUi()
                    }
                    val items = data.jobs.filter { (it.settled && !it.live) == showArchive }
                    if (showArchive) {
                        section(results, ui("Abgelegt", "Settled"), items)
                    } else {
                        val roots = items.filter { it.parent == null }
                        section(results, ui("In Arbeit", "Running"), roots.filter { it.phase == JobPhase.RUNNING })
                        section(results, ui("Wartet", "Waiting"), roots.filter { it.phase == JobPhase.WAITING })
                        section(results, ui("Unteragenten", "Subagents"), items.filter { it.parent != null })
                        section(results, ui("Zuletzt", "Recent"), roots.filterNot { it.live })
                    }
                    if (cursor == 0 && items.isEmpty() && data.next == null)
                        results.add(label(if (showArchive) ui("Keine abgelegten Aufträge.", "No settled tasks.") else ui("Keine passenden Aufträge.", "No matching tasks."), 15, soft), top = 22)
                    data.next?.let { next ->
                        results.add(button(ui("Weitere laden", "Load more"), false) { if (!fetching) load(next) }, top = 12)
                    }
                }, {
                    if (old == 0) results.removeAllViews()
                    results.add(row(R.drawable.refresh, ui("Erneut versuchen", "Try again"), it.display()) { load() })
                })
            }
        }
        filter.setOnClickListener {
            showSettled = !showSettled
            filter.text = if (showSettled) ui("Aktuelle anzeigen", "Show current tasks") else ui("Abgelegte anzeigen", "Show settled tasks")
            results.removeAllViews()
            load()
        }
        local.setOnClickListener { if (!here) { here = true; scope(); load() } }
        global.setOnClickListener { if (here) { here = false; scope(); results.removeAllViews(); load() } }
        scope()
        p.show()
        load()
        val refresh = object : Runnable {
            override fun run() {
                if (!p.isShowing) return
                if (here) {
                    if (revision != conversation?.revision) load()
                } else if (page == 0 && !fetching) load()
                main.postDelayed(this, if (here) 800 else 6000)
            }
        }
        main.postDelayed(refresh, if (here) 800 else 6000)
        p.setOnDismissListener { main.removeCallbacks(refresh) }
    }

    fun projectHistory(id: String): Unit = with(host) {
        val c = Talk.catalog ?: return
        val thread = c.mainThreads?.get(id)
        val p = open("Projektverlauf")
        val box = p.column
        val auto = id == "auto"
        val free = c.isFree(id)
        box.add(label(c.project(id), 20, lilac, true))
        box.add(label(when {
            free && Talk.androidVoice -> ui("Dein Gespräch hat kein festes Projekt. Purple Prompt behält den Thread nur für diesen Anruf.",
                "No project is selected. Purple Prompt uses this thread for the current call only.")
            free -> "Du sprichst frei mit GPT-Live. Konkrete Aufträge kann T3 übernehmen. Für No Project wird kein Hauptthread gespeichert."
            auto -> "Purple Prompt erkennt das Projekt und setzt dessen Hauptthread fort. Ohne Treffer gilt zunächst " +
                c.project(Talk.fallbackProject) + ". Wähle ein Projekt aus, um seinen Verlauf zu ändern."
            thread == null -> "Der erste Projektauftrag beginnt einen Hauptthread in T3. Beim nächsten Anruf geht es im selben Verlauf weiter."
            else -> "Dein Hauptthread bleibt über Anrufe hinweg erhalten. Der T3-Agent arbeitet im Projekt mit den dortigen Dateien und Anweisungen."
        }, 16, light), top = 14)
        if (!free && !auto) {
            if (thread != null) {
                val api = Talk.api ?: return
                box.add(row(R.drawable.thread, "Hauptthread öffnen", Talk.jobs.firstOrNull { it.id == thread }?.title) {
                    async({ api.detail(thread, full = true) }) { result ->
                        if (p.isShowing) result.fold({ detail(it) }, { toast(it.display()) })
                    }
                }, top = 16)
                box.add(row(R.drawable.plus, "Neuen Hauptthread beginnen", "Der bisherige bleibt in T3 erhalten.") {
                    confirmMain(id, null)
                })
            }
            box.add(row(R.drawable.log, "Anderen Thread auswählen", "Öffne einen Auftrag und wähle „Als Hauptthread verwenden“.") {
                chooseExisting(id)
            }, top = 8)
        }
        box.add(label("Für einen eigenen Auftrag sage „Mach das parallel“ oder wähle „Separater Auftrag“ unter „Offene Threads“.", 14, soft), top = 16)
        p.show()
    }

    private fun chooseExisting(projectId: String): Unit = with(host) {
        val api = Talk.api ?: return
        val p = open("Thread auswählen")
        val box = p.column
        val rows = box.add(line(false))
        val seen = mutableSetOf<String>()
        val more = box.add(button("Weitere Threads", false) {}, top = 12)
        fun page(cursor: Int) {
            more.setText(R.string.loading_threads)
            more.isEnabled = false
            async({ api.threads(project = projectId, cursor = cursor) }) { result ->
                if (!p.isShowing) return@async
                more.isEnabled = true
                result.fold({ data ->
                    data.jobs.filter { it.projectId == projectId && it.parent == null && seen.add(it.id) }.forEach { j ->
                        rows.add(row(R.drawable.thread, j.title, j.model + " · " + j.state, checked = Talk.mainId == j.id) {
                            detail(j)
                        })
                    }
                    val next = data.next
                    if (next != null && next > cursor) {
                        more.setText(R.string.more_threads)
                        more.setOnClickListener { page(next) }
                    } else {
                        more.visibility = View.GONE
                        if (seen.isEmpty()) rows.add(label("Noch keine Threads in diesem Projekt.", 16, soft))
                    }
                }, {
                    more.setText(R.string.retry)
                    more.setOnClickListener { page(cursor) }
                    toast(it.display())
                })
            }
        }
        p.show()
        page(0)
    }

    private fun confirmMain(projectId: String, job: Job?): Unit = with(host) {
        val p = open(if (job == null) "Neuer Hauptthread?" else "Hauptthread festlegen?")
        val name = Talk.catalog?.project(projectId).orEmpty()
        p.column.add(label(if (job == null)
            "Der nächste Projektauftrag beginnt einen neuen Verlauf in $name. Der alte Thread bleibt in T3 erhalten."
            else "Purple Prompt öffnet für $name ab jetzt „" + job.title + "“. Das gilt auch beim nächsten Anruf. Der vorherige Verlauf bleibt in T3.",
            16, light))
        val confirm = p.column.add(button(if (job == null) "Neu beginnen" else "Als Hauptthread festlegen") {}, top = 20)
        confirm.setOnClickListener {
            confirm.isEnabled = false
            Talk.setMain(projectId, job?.id) { error ->
                confirm.isEnabled = true
                if (error == null) {
                    p.dismiss()
                    toast(if (job == null) "Bereit für einen neuen Hauptthread" else "Hauptthread für $name gespeichert")
                } else toast(error.display())
            }
        }
        p.show()
    }

    private fun section(body: LinearLayout, title: String, items: List<Job>, byRun: Boolean = false) = with(host) {
        if (items.isEmpty()) return@with
        body.add(label(title, 14, lilac, true), top = 22)
        items.forEach { j ->
            val work = WorkStatus.of(j, Talk.catalog)
            val info = listOf(if (Talk.catalog?.mainThreads?.get(j.projectId) == j.id) "Hauptthread" else "",
                j.project, work.actor, if (j.live) "" else callLabel(j.state), clock(j.updatedAt), if (j.children > 0) "+" + j.children else "")
                .filter { it.isNotBlank() }.joinToString(" · ")
            val entry = row(work.tone.icon, if (byRun) work.title else j.title, info) { detail(j, byRun) }
            (entry.getChildAt(0) as android.widget.ImageView).setColorFilter(work.tone.color)
            val col = entry.getChildAt(1) as LinearLayout
            if (j.live) {
                col.add(label(callLabel(work.action), 15, work.tone.color, true), top = 7)
                work.note?.let { note ->
                    val extra = note.removePrefix(work.action + ".").trim()
                    if (extra.isNotEmpty() && extra != work.action)
                        col.add(MarkdownView(host, true).apply { show(Markdown.read(extra)) }, top = 5)
                }
            }
            body.add(entry)
        }
    }

    /** Replace a visible old conversation without creating a thread just to show it. */
    fun projectChat() = with(host) {
        val api = Talk.api ?: return@with
        val project = Talk.projectId
        val catalog = Talk.catalog ?: return@with
        val p = open(catalog.project(project))
        p.followsDestination = true
        var shown: String? = null
        val empty = if (Talk.free) ui("Freies Gespräch", "Open conversation")
            else ui("Deine erste Nachricht startet einen neuen Chat.", "Your first message starts a new chat.")
        p.column.add(label(empty, 16, soft))
        p.updateChat = update@{
            if (api !== Talk.api || project != Talk.projectId) return@update
            val thread = Talk.mainId ?: return@update
            if (shown == thread) return@update
            shown = thread
            p.column.removeAllViews()
            p.column.add(ThreadHistory(host, p, api, thread, ::clock)).open()
        }
        p.show()
        p.updateChat?.invoke()
    }

    internal fun detail(item: Job, byRun: Boolean = false): Unit = with(host) {
        val api = Talk.api ?: return
        val p = open("Auftrag")
        p.followsDestination = true
        val box = p.column
        val conversation = Talk.conversation.takeIf { byRun }
        fun subject() = (conversation?.subjectOf(item) ?: item.subject)?.takeIf { byRun && it.isNotBlank() }
        val heading = box.add(label(subject() ?: item.title, 20, light, true)).apply { setTextIsSelectable(true) }
        val state = box.add(label(item.project, 14, lilac), top = 10)
        val tabs = line()
        val answerTab = tabs.add(label("Antwort", 14, light, true), 0, 44, 1f)
        val historyTab = tabs.add(label("Verlauf", 14, light, true), 0, 44, 1f, start = 6)
        tabs.visibility = View.GONE
        p.pin(tabs)
        val response = box.add(line(false))
        val info = response.add(line(false), top = 16)
        val answer = info.add(MessageReader(host, p, api, item.id))
        val retry = info.add(line(false))
        val actions = response.add(line(false))
        val log = response.add(line(false))
        val history = box.add(ThreadHistory(host, p, api, item.id, ::clock))
        var previousActivity: List<ActivityLine>? = null
        fun select(viewHistory: Boolean) {
            for (tab in listOf(answerTab, historyTab)) {
                val selected = (tab === historyTab) == viewHistory
                tab.isSelected = selected
                tab.gravity = Gravity.CENTER
                tab.setTextColor(if (selected) ink else lilac)
                tab.background = press(if (selected) lilac else quiet)
                tab.isFocusable = true
            }
            response.visibility = if (viewHistory) View.GONE else View.VISIBLE
            if (viewHistory) history.open() else history.visibility = View.GONE
            p.scrollToMessage(heading)
        }
        answerTab.setOnClickListener { select(false) }
        historyTab.setOnClickListener { select(true) }
        select(false)
        state.text = getString(R.string.loading_answer, item.project)
        val link = item.link?.substringAfter("](", "")?.removeSuffix(")")?.takeIf { it.startsWith("t3-thread://") }
        val refresh = object : Runnable {
            override fun run() {
                if (!p.isShowing) return
                async({
                    val j = api.detail(item.id, item.runId.takeIf { byRun }, full = true)
                    val content = if (j.waiting) j.question ?: j.text else j.answer.ifBlank { j.text }
                    val activity = j.activity.filterNot { it.kind == "assistant_message" && it.text == content }
                    Triple(j, Markdown.read(content), activity.map { it to Markdown.read(it.text) })
                }) { result ->
                    if (!p.isShowing) return@async
                    retry.removeAllViews()
                    result.fold({ (j, markdown, activity) ->
                        heading.text = subject() ?: j.title
                        val work = WorkStatus.of(j, Talk.catalog)
                        state.text = listOf(j.project, work.actor, work.action, clock(j.updatedAt)).filter { it.isNotBlank() }.joinToString(" · ")
                        tabs.visibility = if (j.history) View.VISIBLE else View.GONE
                        answer.show(markdown, j.answerId.takeUnless { j.waiting }, j.answerNext.takeUnless { j.waiting })
                        actions.removeAllViews()
                        actions.add(button(if (j.waiting) "Mit Stimme antworten" else "Hier weitersprechen") {
                            Talk.selectThread(j)
                            p.dismiss()
                            nextCall()
                        }, top = 20)
                        if (Talk.hasMainSupport && j.parent == null && Talk.catalog?.isFree(j.projectId) == false &&
                            Talk.catalog?.mainThreads?.get(j.projectId) != j.id) {
                            actions.add(row(R.drawable.thread, "Als Hauptthread verwenden", j.project + " · Auch für künftige Anrufe") {
                                confirmMain(j.projectId, j)
                            })
                        }
                        if (j.live) actions.add(row(R.drawable.stop_icon, "Auftrag stoppen", color = pink) {
                            async({ api.interrupt(j) }) {
                                it.fold({ toast("Stopp an T3 gesendet.") }, { e -> toast(e.display()) })
                                Talk.refreshJobs()
                            }
                        })
                        if (link != null) actions.add(row(R.drawable.link, "In T3 Code öffnen") {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
                                .onFailure { toast("Auf diesem Gerät ist kein Handler für T3-Links installiert.") }
                        })
                        if (markdown.source.isNotBlank()) actions.add(row(R.drawable.copy, "Antwort kopieren") {
                            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Purple Prompt", answer.source))
                            toast("Antwort kopiert.")
                        })
                        val displayed = activity.map { it.first }
                        if (previousActivity != displayed) {
                            previousActivity = displayed
                            log.removeAllViews()
                            if (displayed.isNotEmpty()) log.add(label("Aktivität", 14, lilac, true), top = 18)
                            activity.asReversed().forEach { (entry, document) ->
                                val event = log.add(line(), top = 16)
                                event.gravity = Gravity.TOP
                                event.add(image(if (entry.kind == "assistant_message") R.drawable.thread else R.drawable.timer,
                                    lilac), 20, 20, end = 12)
                                val desc = event.add(line(false), 0, WRAP, 1f)
                                desc.add(MessageReader(host, p, api, item.id, true)).show(document, entry.id, entry.next)
                                desc.add(label(listOf(j.model, clock(entry.time)).filter(String::isNotEmpty)
                                    .joinToString(" · "), 13, soft), top = 5)
                            }
                        }
                        if (j.live) main.postDelayed(this, 3500)
                    }, {
                        state.text = item.project
                        retry.add(row(R.drawable.refresh, "Erneut versuchen", it.display()) { run() })
                    })
                }
            }
        }
        p.setOnDismissListener { main.removeCallbacks(refresh) }
        p.show()
        refresh.run()
    }

    internal fun clock(iso: String): String = runCatching {
        val local = Instant.parse(iso).atZone(ZoneId.systemDefault())
        val recent = local.toLocalDate() == java.time.LocalDate.now()
        local.format(DateTimeFormatter.ofPattern(if (recent) "HH:mm" else "dd.MM. HH:mm", Locale.GERMANY))
    }.getOrDefault("")
}
