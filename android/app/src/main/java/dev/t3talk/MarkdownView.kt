package dev.t3talk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.gfm.alerts.Alert
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.ThematicBreak

/** Each horizontally scrollable element owns its own width. The surrounding conversation
 * always reflows at the phone's text scale, including nested lists and quotes. */
internal class MarkdownView @JvmOverloads constructor(context: Context, private val compact: Boolean = false) : LinearLayout(context) {
    private val size = if (compact) 15 else 16
    private val color = if (compact) 0xffe6deef.toInt() else light
    private val gap = if (compact) 8 else 12
    private var displayed: String? = null

    init { orientation = VERTICAL }

    fun show(document: Markdown) {
        if (displayed == document.source) return // retain text selection and table scroll on refresh
        removeAllViews()
        displayed = document.source
        val root = document.root
        if (root == null) add(words(document.source))
        else blocks(this, root, 0)
    }

    private fun words(content: CharSequence, sp: Int = size, tint: Int = color, bold: Boolean = false) =
        context.label("", sp, tint, bold).apply {
            text = content
            setLineSpacing(context.dp(4).toFloat(), 1f)
            if (Build.VERSION.SDK_INT >= 29) breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
            setTextIsSelectable(true)
            if (content is Spanned && content.getSpans(0, content.length, ClickableSpan::class.java).isNotEmpty()) {
                linksClickable = true
                movementMethod = LinkMovementMethod.getInstance()
            }
        }

    private fun space(box: LinearLayout, n: Int = gap) = if (box.childCount == 0) 0 else n

    /** Defer exceptional output such as a log with thousands of blocks or a very long checklist. */
    private fun page(box: LinearLayout, items: Iterator<Node>, render: (Node) -> Unit) {
        fun more() {
            var n = 0
            while (items.hasNext() && n++ < 60) render(items.next())
            if (items.hasNext()) {
                val next = context.button("Weiterlesen", false) {}
                next.setOnClickListener {
                    box.removeView(next)
                    more()
                }
                box.add(next, top = 10)
            }
        }
        more()
    }

    private fun blocks(box: LinearLayout, node: Node, depth: Int): Unit = with(context) {
        val content = node.children().filterNot { it is LinkReferenceDefinition || it is TaskListItemMarker }
        page(box, content.iterator()) { part ->
            when (part) {
                is ThematicBreak -> box.add(View(this).apply { setBackgroundColor(0x36dac2ff) }, WIDE, 1, top = space(box, 16))
                is Heading -> {
                    val sp = (when (part.level) { 1 -> 23; 2 -> 20; 3 -> 18; else -> 16 }) - if (compact) 1 else 0
                    val title = words(Markdown.inline(part), sp, if (part.level < 3) light else lilac, true)
                    if (Build.VERSION.SDK_INT >= 28) title.isAccessibilityHeading = true
                    box.add(title, top = space(box, if (compact) 14 else 20))
                }
                is FencedCodeBlock -> code(box, part.literal, part.info.orEmpty().trim().takeWhile { !it.isWhitespace() })
                is IndentedCodeBlock -> code(box, part.literal)
                is HtmlBlock -> code(box, part.literal, "HTML")
                is TableBlock -> table(box, part)
                is OrderedList, is BulletList -> list(box, part, depth)
                is FootnoteDefinition -> {
                    val foot = box.add(line(), top = space(box))
                    foot.gravity = Gravity.TOP
                    foot.add(words("[" + part.label + "]", 13, lilac), WRAP, end = 8)
                    blocks(foot.add(line(false), 0, WRAP, 1f), part, depth + 1)
                }
                is BlockQuote, is Alert -> {
                    val quote = box.add(line(false), top = space(box))
                    quote.background = rounded(0xff251f32.toInt(), 14)
                    quote.pad(13, 12)
                    val style = (part as? Alert)?.type?.lowercase()
                    val accent = when (style) {
                        "warning", "caution" -> pink
                        "tip" -> green
                        else -> lilac
                    }
                    val row = quote.add(line())
                    row.add(View(this).apply { background = rounded(accent, 2) }, 3, WIDE, end = 11)
                    val body = row.add(line(false), 0, WRAP, 1f)
                    if (style != null) {
                        val label = when (style) {
                            "note" -> "Hinweis"
                            "tip" -> "Tipp"
                            "important" -> "Wichtig"
                            "warning" -> "Warnung"
                            "caution" -> "Achtung"
                            else -> style
                        }
                        body.add(words(label, 14, accent, true))
                    }
                    blocks(body, part, depth + 1)
                }
                else -> box.add(words(Markdown.inline(part)), top = space(box, if (depth == 0) gap else 6))
            }
        }
    }

    private fun list(box: LinearLayout, list: Node, depth: Int): Unit = with(context) {
        var index = (list as? OrderedList)?.markerStartNumber ?: 1
        val entries = box.add(line(false), top = space(box, if (depth > 0) 6 else gap))
        page(entries, list.children().filterIsInstance<ListItem>().iterator()) { item ->
            val task = item.firstChild as? TaskListItemMarker
            val number = index++
            val mark = when {
                task != null -> if (task.isChecked) "☑" else "☐"
                list is OrderedList -> "$number."
                else -> if (depth == 0) "•" else "◦"
            }
            val row = entries.add(line(), top = space(entries, 6))
            row.gravity = Gravity.TOP
            val marker = label(mark, if (task != null) size + 1 else size, if (task?.isChecked == true) green else lilac, true)
            if (task != null) marker.contentDescription = if (task.isChecked) "Erledigt" else "Offen"
            marker.minWidth = dp(if (depth < 3) 18 else 8)
            row.add(marker, WRAP, end = 6)
            blocks(row.add(line(false), 0, WRAP, 1f), item, depth + 1)
        }
    }

    private fun code(box: LinearLayout, body: String, language: String = "") = with(context) {
        val raw = body.removeSuffix("\n")
        val surface = box.add(line(false), top = space(box))
        surface.background = rounded(ink, 15, 0x32eadbff)
        val header = surface.add(line(), start = 13, end = 2)
        header.add(label(language.take(30).ifBlank { "Code" }, 13, lilac, true).single(), 0, WRAP, 1f)
        header.add(circle(R.drawable.copy, "Code kopieren", 18, 46, lilac, 0) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Code", raw))
            Toast.makeText(this, "Code kopiert.", Toast.LENGTH_SHORT).show()
        }, 46, 46)
        val content = words(raw, 14, light).apply {
            typeface = Typeface.MONOSPACE
            setPadding(dp(13), 0, dp(13), dp(14))
        }
        surface.add(HorizontalScrollView(this).apply { addView(content) })
    }

    private fun table(box: LinearLayout, node: TableBlock) = with(context) {
        val table = android.widget.TableLayout(this).apply { isStretchAllColumns = true }
        val scroll = HorizontalScrollView(this).apply {
            background = rounded(0xff211c2c.toInt(), 14, 0x27e1c5ff)
            clipToOutline = true
            isFillViewport = true
            addView(table)
        }
        box.add(scroll, top = space(box))
        val rows = node.children().flatMap { it.children() }.iterator()
        var index = 0
        fun more() {
            var n = 0
            while (rows.hasNext() && n++ < 36) {
                val row = android.widget.TableRow(this)
                val shade = index++ % 2 == 0
                rows.next().children().filterIsInstance<TableCell>().forEach { cell ->
                    val heading = cell.isHeader
                    if (heading) row.setBackgroundColor(0xff3a2f4d.toInt())
                    else if (shade) row.setBackgroundColor(0x0affffff)
                    val value = words(Markdown.inline(cell), if (compact) 14 else 15, if (heading) lilac else light, heading)
                    value.pad(12, 10)
                    value.maxWidth = dp(224)
                    value.gravity = Gravity.CENTER_VERTICAL or when (cell.alignment) {
                        TableCell.Alignment.CENTER -> Gravity.CENTER_HORIZONTAL
                        TableCell.Alignment.RIGHT -> Gravity.END
                        else -> Gravity.START
                    }
                    row.addView(value)
                }
                table.addView(row)
            }
            if (rows.hasNext()) {
                val next = button("Weitere Zeilen anzeigen", false) {}
                next.setOnClickListener {
                    box.removeView(next)
                    more()
                }
                box.addView(next, box.indexOfChild(scroll) + 1)
            }
        }
        more()
    }
}
