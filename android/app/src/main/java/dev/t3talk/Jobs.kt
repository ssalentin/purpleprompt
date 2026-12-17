package dev.t3talk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class Jobs(private val host: MainActivity) {
    fun listJobs(): Unit = with(host) {
        val api = Talk.api ?: return
        val p = open("Aufträge")
        val box = p.column
        val search = box.add(field("Thread suchen"))
        search.imeOptions = EditorInfo.IME_ACTION_SEARCH
        val actions = box.add(line(), top = 10)
        actions.add(button("Schreiben", false) { write() }, 0, WRAP, 1f, end = 8)
        actions.add(button("Neuer Thread") {
            Talk.selectThread(null)
            p.dismiss()
            toast("Der nächste Auftrag startet im gewählten Projekt.")
        }, 0, WRAP, 1.25f)
        val results = box.add(line(false))
        var page = 0
        var query = ""
        var fetching = false
        var change = 0
        fun load(cursor: Int = 0) {
            val current = ++change
            val q = query
            fetching = true
            val old = results.childCount
            if (old == 0) results.add(label("Lade T3 …", 15, soft), top = 16)
            async({ api.threads(q, cursor = cursor) }) { res ->
                if (!p.isShowing || current != change) return@async
                fetching = false
                res.fold({ data ->
                    if (cursor == 0) results.removeAllViews() else if (old > 0) results.removeViewAt(old - 1)
                    page = cursor
                    if (q.isEmpty() && cursor == 0) {
                        Talk.activeCount = data.active
                        Talk.jobs = data.jobs
                        Talk.notifyUi()
                    }
                    val live = data.jobs.filter { it.live }
                    val rest = data.jobs.filterNot { it.live }
                    if (live.isNotEmpty()) section(results, "Aktiv", live)
                    if (rest.isNotEmpty()) section(results, if (q.isBlank()) "Zuletzt" else "Treffer", rest)
                    if (data.jobs.isEmpty()) results.add(label("Keine passenden Aufträge.", 15, soft), top = 22)
                    data.next?.let { next ->
                        results.add(button("Weitere laden", false) { if (!fetching) load(next) }, top = 12)
                    }
                }, {
                    if (old == 0) results.removeAllViews()
                    results.add(row(R.drawable.refresh, "Erneut versuchen", it.display()) { load() })
                })
            }
        }
        search.setOnEditorActionListener { _, _, _ ->
            query = search.text.toString().trim()
            results.removeAllViews()
            load()
            true
        }
        var update: Runnable? = null
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                update?.let { main.removeCallbacks(it) }
                update = Runnable {
                    if (p.isShowing && s.toString().trim() != query) {
                        query = s.toString().trim()
                        results.removeAllViews()
                        load()
                    }
                }.also { main.postDelayed(it, 425) }
            }
        })
        p.show()
        load()
        val refresh = object : Runnable {
            override fun run() {
                if (!p.isShowing) return
                if (page == 0 && query.isEmpty() && !fetching) load()
                main.postDelayed(this, 6000)
            }
        }
        main.postDelayed(refresh, 6000)
    }

    private fun section(body: LinearLayout, title: String, items: List<Job>) = with(host) {
        body.add(label(title, 14, lilac, true), top = 22)
        items.forEach { j ->
            val info = listOf(j.project, j.model, j.state, clock(j.updatedAt), if (j.children > 0) "+" + j.children else "")
                .filter { it.isNotBlank() }.joinToString(" · ")
            val entry = row(if (j.live) R.drawable.wave else R.drawable.thread, j.title, info) { detail(j) }
            val col = entry.getChildAt(1) as LinearLayout
            (col.getChildAt(0) as TextView).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            body.add(entry)
        }
    }

    internal fun detail(item: Job): Unit = with(host) {
        val api = Talk.api ?: return
        val p = open("Auftrag")
        val box = p.column
        box.add(label(item.title, 20, light, true)).apply { setTextIsSelectable(true) }
        val state = box.add(label(item.project, 14, lilac), top = 10)
        val info = box.add(line(false), top = 16)
        val actions = box.add(line(false))
        val log = box.add(line(false))
        val link = item.link?.substringAfter("](", "")?.removeSuffix(")")?.takeIf { it.startsWith("t3-thread://") }
        val refresh = object : Runnable {
            override fun run() {
                if (!p.isShowing) return
                async({ api.detail(item.id, full = true) }) { result ->
                    if (!p.isShowing) return@async
                    info.removeAllViews()
                    result.fold({ j ->
                        state.text = listOf(j.project, j.model, j.state, clock(j.updatedAt)).filter { it.isNotBlank() }.joinToString(" · ")
                        val text = if (j.waiting || j.answer.isBlank()) j.text else j.answer
                        val answer = info.add(label(text, 16, light))
                        answer.setTextIsSelectable(true)
                        actions.removeAllViews()
                        actions.add(button(if (j.waiting) "Mit Stimme antworten" else "Hier weitersprechen") {
                            Talk.selectThread(j)
                            p.dismiss()
                            nextCall()
                        }, top = 20)
                        actions.add(button("In diesem Thread schreiben", false) { write(j) }, top = 10)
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
                        if (text.isNotBlank()) actions.add(row(R.drawable.text_input, "Antwort kopieren") {
                            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("T3 Talk", text))
                            toast("Antwort kopiert.")
                        })
                        log.removeAllViews()
                        if (j.activity.isNotEmpty()) log.add(label("Aktivität", 14, lilac, true), top = 16)
                        j.activity.asReversed().forEach { line ->
                            log.add(row(if (line.kind == "assistant_message") R.drawable.thread else R.drawable.timer,
                                line.text, j.model + " · " + clock(line.time)))
                        }
                        if (j.live) main.postDelayed(this, 3500)
                    }, {
                        info.add(row(R.drawable.refresh, "Erneut versuchen", it.display()) { run() })
                    })
                }
            }
        }
        p.show()
        refresh.run()
    }

    fun write(job: Job? = Talk.target): Unit = with(host) {
        val api = Talk.api ?: return
        val selection = if (job != null) Selection(job.projectId, null, job.id) else Talk.current
        val c = Talk.catalog ?: return
        val p = open(if (job == null) "Neuer Auftrag" else "Nachricht")
        val box = p.column
        box.add(label(job?.title ?: (c.project(selection.projectId) + " · " + (selection.agent?.display ?: "Standard")), 15, lilac))
        val field = box.add(field("Was soll T3 tun?", 4), top = 18)
        if (Talk.lastHeard.isNotBlank()) box.add(row(R.drawable.mic, "Letztes Diktat einsetzen") {
            field.setText(Talk.lastHeard)
            field.setSelection(field.text.length)
        })
        val error = box.add(label("", 14, pink), top = 12)
        val key = id()
        val session = id()
        lateinit var send: TextView
        send = box.add(button("An T3 senden") {
            val message = field.text.toString().trim()
            if (message.isBlank()) { field.requestFocus(); return@button }
            val live = Talk.call
            if (live != null) {
                live.submit(message, selection)
                p.dismiss()
            } else {
                send.isEnabled = false
                send.setText(R.string.sending)
                async({ api.dispatch(session, key, selection, message, "", true) }) { result ->
                    Talk.refreshJobs()
                    if (!p.isShowing) return@async
                    result.fold({
                        p.dismiss()
                        toast(it.text)
                        listJobs()
                    }, {
                        error.text = it.display()
                        send.setText(R.string.retry)
                        send.isEnabled = true
                    })
                }
            }
        }, top = 8)
        p.show()
    }

    private fun clock(iso: String): String = runCatching {
        val local = Instant.parse(iso).atZone(ZoneId.systemDefault())
        val recent = local.toLocalDate() == java.time.LocalDate.now()
        local.format(DateTimeFormatter.ofPattern(if (recent) "HH:mm" else "dd.MM. HH:mm", Locale.GERMANY))
    }.getOrDefault("")
}
