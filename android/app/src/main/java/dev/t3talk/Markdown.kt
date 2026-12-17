package dev.t3talk

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import android.view.View
import android.widget.Toast
import org.commonmark.ext.footnotes.FootnoteReference
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.github.GitHubExtensions
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.parser.Parser

internal fun Node.children() = generateSequence(firstChild) { it.next }

/**
 * CommonMark + GitHub extensions, parsed off the UI thread. A response is data, never a
 * web page. In particular no HTML, script, remote pixel or attachment loads on display.
 */
internal class Markdown private constructor(val source: String, val root: Node?) {
    companion object {
        private val parser by lazy {
            Parser.builder().extensions(GitHubExtensions.create())
                .maxOpenBlockParsers(32).maxInlineNesting(96).build()
        }

        fun read(source: String): Markdown {
            val parsed = if (source.isBlank()) null else runCatching { parser.parse(source) }.getOrNull()
            return Markdown(source, parsed)
        }

        /** Relative project paths can be copied, but must never resolve against the gateway. */
        fun target(raw: String): Uri? {
            if (raw.isBlank() || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
            val uri = Uri.parse(raw).normalizeScheme()
            return when (uri.scheme) {
                "https", "http" -> uri.takeUnless { it.host.isNullOrBlank() || it.userInfo != null }
                "t3-thread" -> uri.takeIf { it.host == "v2" && it.pathSegments.size >= 2 && it.userInfo == null }
                "mailto" -> uri.takeIf { !it.schemeSpecificPart.isNullOrBlank() }
                else -> null
            }
        }

        private fun Context.visit(uri: Uri) {
            val action = if (uri.scheme == "mailto") Intent.ACTION_SENDTO else Intent.ACTION_VIEW
            runCatching { startActivity(Intent(action, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
                .onFailure { Toast.makeText(this, "Keine App für diesen Link gefunden.", Toast.LENGTH_SHORT).show() }
        }

        internal class Reference(val destination: Uri) : ClickableSpan() {
            override fun onClick(widget: View) = widget.context.visit(destination)
            override fun updateDrawState(ds: TextPaint) {
                ds.color = lilac
                ds.isUnderlineText = true
            }
        }

        private fun SpannableStringBuilder.style(start: Int, vararg spans: Any) {
            if (length <= start) return
            spans.forEach { setSpan(it, start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }

        fun inline(container: Node): SpannedString {
            val result = SpannableStringBuilder()
            fun append(node: Node) {
                val start = result.length
                when (node) {
                    is Text -> result.append(node.literal)
                    is HardLineBreak -> result.append('\n')
                    is SoftLineBreak -> result.append(' ')
                    is HtmlInline -> {
                        if (node.literal.matches(Regex("(?i)<br\\s*/?>"))) result.append('\n')
                        else result.append(node.literal)
                    }
                    is Code -> {
                        result.append(node.literal)
                        result.style(start, TypefaceSpan("monospace"), RelativeSizeSpan(.92f),
                            ForegroundColorSpan(green), BackgroundColorSpan(0xff302a40.toInt()))
                    }
                    is FootnoteReference -> {
                        result.append("[").append(node.label).append("]")
                        result.style(start, SuperscriptSpan(), RelativeSizeSpan(.79f), ForegroundColorSpan(lilac))
                    }
                    else -> {
                        if (node is Image) result.append("Bild · ")
                        node.children().forEach(::append)
                        when (node) {
                            is StrongEmphasis -> result.style(start, StyleSpan(Typeface.BOLD))
                            is Emphasis -> result.style(start, StyleSpan(Typeface.ITALIC))
                            is Strikethrough -> result.style(start, StrikethroughSpan())
                            is Link, is Image -> {
                                val raw = if (node is Link) node.destination else (node as Image).destination
                                val uri = target(raw)
                                if (result.length == start || (node is Image && node.firstChild == null))
                                    result.append(uri?.host ?: raw)
                                if (uri != null) result.style(start, Reference(uri))
                                else if (raw.startsWith("/") || raw.startsWith("./") || raw.startsWith("../")) {
                                    // Keep the address of a file reference available even without a file viewer.
                                    val label = result.subSequence(start, result.length).toString()
                                    if (label != raw) result.append(" (").append(raw).append(")")
                                    result.style(start, ForegroundColorSpan(green), TypefaceSpan("monospace"), RelativeSizeSpan(.92f))
                                }
                            }
                        }
                    }
                }
            }
            container.children().forEach(::append)
            return SpannedString(result)
        }
    }
}
