package dev.t3talk

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/** Retain the source for copying. Parse a continued answer again as a single document
 * because a link, table, or fenced block can cross T3's per-message page boundary. */
@android.annotation.SuppressLint("ViewConstructor") // Built with a live Panel, never inflated from XML.
internal class MessageReader(
    private val host: MainActivity,
    private val panel: Panel,
    private val api: TalkApi,
    private val thread: String,
    compact: Boolean = false,
) : LinearLayout(host) {
    private val body = add(MarkdownView(host, compact))
    private val more = add(host.button("", false) {}, top = 12)
    var source = ""
        private set
    private var initial: String? = null
    private var revision = 0

    init { orientation = VERTICAL }

    fun show(content: Markdown, id: String? = null, next: Int? = null) {
        if (initial == content.source) return
        initial = content.source
        val current = ++revision
        fun display(doc: Markdown, offset: Int?) {
            source = doc.source
            body.show(doc)
            more.isEnabled = true
            if (id == null || offset == null) {
                more.visibility = GONE
                more.text = null
                more.setOnClickListener(null)
                return
            }
            more.visibility = VISIBLE
            more.setText(R.string.continue_reading)
            more.setOnClickListener {
                more.isEnabled = false
                more.setText(R.string.loading_message)
                async({
                    val part = api.history(thread, item = id, offset = offset).messages.singleOrNull()
                    if (part == null || part.id != id || part.next != null && part.next <= offset)
                        throw Problem("chunk", "Die Nachricht hat sich geändert. Bitte öffne den Verlauf erneut.")
                    Markdown.read(doc.source + part.text) to part.next
                }) { result ->
                    if (!panel.isShowing || current != revision) return@async
                    result.fold({ display(it.first, it.second) }, {
                        more.isEnabled = true
                        more.setText(R.string.retry)
                        host.toast(it.display())
                    })
                }
            }
        }
        display(content, next)
    }
}

/** Full ordered conversation only when requested. Preserve the reader's place when inserting older messages. */
@android.annotation.SuppressLint("ViewConstructor") // Built with a live Panel, never inflated from XML.
internal class ThreadHistory(
    private val host: MainActivity, private val panel: Panel, private val api: TalkApi,
    private val thread: String, private val clock: (String) -> String,
) : LinearLayout(host) {
    private val older = add(host.button("Ältere Nachrichten", false) {})
    private val entries = add(host.line(false))
    private val seen = mutableSetOf<String>()
    private var loaded = false

    init { orientation = VERTICAL }

    fun open() {
        visibility = VISIBLE
        if (!loaded) load(null)
    }

    private fun load(before: Int?) {
        loaded = true
        older.isEnabled = false
        older.setText(R.string.loading_history)
        async({
            val page = api.history(thread, before)
            page.messages.map { it to Markdown.read(it.text) } to page.earlier
        }) { result ->
            if (!panel.isShowing) return@async
            older.isEnabled = true
            result.fold({ (rows, earlier) ->
                older.visibility = if (earlier == null) GONE else VISIBLE
                older.setText(R.string.earlier)
                older.setOnClickListener { load(earlier) }
                val batch = host.line(false)
                var lastRequest: View? = null
                for ((item, markdown) in rows) {
                    if (!seen.add(item.id)) continue
                    val line = batch.add(host.line(false), top = 18, start = if (item.user) 22 else 0)
                    if (item.user) {
                        lastRequest = line
                        line.background = host.rounded(quiet, 18)
                        line.pad(14, 12)
                    }
                    val author = if (item.user) "Du" else "T3 Code"
                    val heading = line.add(host.label(listOf(author, clock(item.time)).filter(String::isNotEmpty)
                        .joinToString("  ·  "), 13, if (item.user) lilac else green, true))
                    heading.gravity = Gravity.START
                    line.add(MessageReader(host, panel, api, thread, item.user), top = 7)
                        .show(markdown, item.id, item.next)
                }
                if (before == null && seen.isEmpty() && earlier == null)
                    batch.add(host.label("Noch keine Nachrichten.", 15, soft), top = 16)
                entries.addView(batch, 0)
                // Begin at the most recent request, with the answer immediately beneath it.
                if (before == null && visibility == VISIBLE) {
                    val anchor = lastRequest ?: batch.getChildAt(batch.childCount - 1)
                    if (anchor != null && batch.childCount > 2) panel.scrollToMessage(anchor)
                }
            }, {
                older.setText(R.string.reload_history)
                older.setOnClickListener { load(before) }
                host.toast(it.display())
            })
        }
    }
}
