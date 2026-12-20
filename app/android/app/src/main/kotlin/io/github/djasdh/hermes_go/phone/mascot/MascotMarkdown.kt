package io.github.djasdh.hermes_go.phone.mascot

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import io.github.djasdh.hermes_go.phone.a11y.OverlayPalette

/** Markdown 行内样式片段；解析结果与 Android 渲染解耦，便于纯 Kotlin 单测。 */
internal data class MarkdownInline(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    val highlight: Boolean = false,
    val link: String? = null,
)

/** Markdown 块级结构。 */
internal sealed interface MarkdownBlock {
    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock

    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock

    data class CodeBlock(val language: String?, val code: String) : MarkdownBlock

    data class Quote(val blocks: List<MarkdownBlock>) : MarkdownBlock

    data class ListBlock(val ordered: Boolean, val start: Int, val items: List<Item>) : MarkdownBlock {
        data class Item(val number: Int?, val indent: Int, val inlines: List<MarkdownInline>)
    }

    data object Rule : MarkdownBlock

    data class Table(
        val header: List<List<MarkdownInline>>,
        val rows: List<List<List<MarkdownInline>>>,
    ) : MarkdownBlock
}

/**
 * 悬浮输入框使用的轻量 Markdown 解析与渲染。
 *
 * 对齐对话首页常用的 Markdown 语法：标题、段落、粗体/斜体/粗斜体、删除线、荧光笔、
 * 行内代码、围栏代码块、链接、列表、引用、分隔线和表格。解析层不依赖 Android，
 * 渲染层把结果转成 [SpannableStringBuilder] 供 [android.widget.TextView] 展示。
 */
internal object MascotMarkdown {
    private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})[ \\t]*(.*)$")
    private val HEADING = Regex("^ {0,3}(#{1,6})[ \\t]+(.*)$")
    private val HEADING_TRAIL = Regex("[ \\t]+#+[ \\t]*$")
    private val RULE = Regex("^ {0,3}([-*_])(?:[ \\t]*\\1){2,}[ \\t]*$")
    private val QUOTE = Regex("^ {0,3}>[ \\t]?(.*)$")
    private val LIST = Regex("^(\\s*)([-*+]|\\d+[.)])[ \\t]+(.*)$")
    private val TABLE_SEPARATOR = Regex("^\\s*\\|?\\s*:?-{3,}:?\\s*(?:\\|\\s*:?-{3,}:?\\s*)+\\|?\\s*$")
    private const val ESCAPABLE = "\\`*_{}[]()#+-.!~=>|"

    private data class InlineStyle(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val strike: Boolean = false,
        val highlight: Boolean = false,
        val link: String? = null,
    ) {
        fun toInline(text: String, code: Boolean = false) =
            MarkdownInline(text, bold, italic, strike, code, highlight, link)
    }

    private data class RawListItem(val number: Int?, val indent: Int, val text: StringBuilder)

    private data class ParsedLink(val label: String, val url: String, val end: Int)

    fun parse(source: String): List<MarkdownBlock> {
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isBlank()) return emptyList()
        val lines = normalized.split('\n')
        val blocks = ArrayList<MarkdownBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }

            val fence = FENCE.matchEntire(line)
            if (fence != null) {
                val marker = fence.groupValues[1]
                val language = fence.groupValues[2].trim().substringBefore(' ').takeIf { it.isNotEmpty() }
                val code = StringBuilder()
                i++
                while (i < lines.size && !isFenceClose(lines[i], marker)) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i])
                    i++
                }
                if (i < lines.size) i++
                blocks.add(MarkdownBlock.CodeBlock(language, code.toString()))
                continue
            }

            val heading = HEADING.matchEntire(line)
            if (heading != null) {
                val text = heading.groupValues[2].replace(HEADING_TRAIL, "").trim()
                blocks.add(MarkdownBlock.Heading(heading.groupValues[1].length, parseInline(text)))
                i++
                continue
            }

            if (RULE.matches(line)) {
                blocks.add(MarkdownBlock.Rule)
                i++
                continue
            }

            if (QUOTE.matches(line)) {
                val quoted = ArrayList<String>()
                while (i < lines.size) {
                    val match = QUOTE.matchEntire(lines[i]) ?: break
                    quoted.add(match.groupValues[1])
                    i++
                }
                blocks.add(MarkdownBlock.Quote(parse(quoted.joinToString("\n"))))
                continue
            }

            val list = LIST.matchEntire(line)
            if (list != null) {
                val ordered = list.groupValues[2].first().isDigit()
                val start = if (ordered) list.groupValues[2].dropLast(1).toIntOrNull() ?: 1 else 1
                val rawItems = ArrayList<RawListItem>()
                var nextNumber = start
                while (i < lines.size) {
                    val match = LIST.matchEntire(lines[i]) ?: break
                    val marker = match.groupValues[2]
                    if (marker.first().isDigit() != ordered) break
                    val number = if (ordered) marker.dropLast(1).toIntOrNull() ?: nextNumber else null
                    val text = StringBuilder(match.groupValues[3])
                    val indent = match.groupValues[1].length
                    i++
                    while (i < lines.size) {
                        val next = lines[i]
                        if (next.isBlank() || LIST.matches(next) || startsBlock(lines, i)) break
                        if (next.firstOrNull()?.isWhitespace() != true) break
                        text.append('\n').append(next.trim())
                        i++
                    }
                    rawItems.add(RawListItem(number, indent, text))
                    if (ordered) nextNumber = (number ?: nextNumber) + 1
                }
                blocks.add(
                    MarkdownBlock.ListBlock(
                        ordered = ordered,
                        start = start,
                        items = rawItems.map {
                            MarkdownBlock.ListBlock.Item(it.number, it.indent, parseInline(it.text.toString()))
                        },
                    ),
                )
                continue
            }

            if (line.contains('|') && i + 1 < lines.size && TABLE_SEPARATOR.matches(lines[i + 1])) {
                val header = splitTableRow(line)
                if (header.isNotEmpty()) {
                    val rows = ArrayList<List<List<MarkdownInline>>>()
                    var j = i + 2
                    while (j < lines.size && lines[j].isNotBlank() && lines[j].contains('|')) {
                        val cells = splitTableRow(lines[j])
                        if (cells.isNotEmpty()) rows.add(cells.map { parseInline(it) })
                        j++
                    }
                    blocks.add(MarkdownBlock.Table(header.map { parseInline(it) }, rows))
                    i = j
                    continue
                }
            }

            val paragraph = ArrayList<String>()
            while (i < lines.size) {
                val current = lines[i]
                if (current.isBlank()) break
                if (paragraph.isNotEmpty() && startsBlock(lines, i)) break
                paragraph.add(current.trim())
                i++
            }
            val text = paragraph.joinToString("\n")
            if (text.isNotBlank()) blocks.add(MarkdownBlock.Paragraph(parseInline(text)))
        }
        return blocks
    }

    fun parseInline(source: String): List<MarkdownInline> {
        val out = ArrayList<MarkdownInline>()
        parseInlineInto(source, InlineStyle(), out)
        return merge(out)
    }

    /** 渲染为可直接设置到 TextView 的富文本；链接使用 URLSpan 可点击打开。 */
    fun render(source: String, palette: OverlayPalette, density: Float = 1f): CharSequence {
        val blocks = parse(source)
        if (blocks.isEmpty()) return ""
        return renderBlocks(blocks, palette, density)
    }

    private fun renderBlocks(blocks: List<MarkdownBlock>, palette: OverlayPalette, density: Float): CharSequence {
        val out = SpannableStringBuilder()
        blocks.forEachIndexed { index, block ->
            if (index > 0) out.append("\n\n")
            appendBlock(out, block, palette, density)
        }
        return out
    }

    private fun appendBlock(out: SpannableStringBuilder, block: MarkdownBlock, palette: OverlayPalette, density: Float) {
        when (block) {
            is MarkdownBlock.Paragraph -> appendInlines(out, block.inlines, palette)
            is MarkdownBlock.Heading -> {
                val start = out.length
                appendInlines(out, block.inlines, palette, forceBold = true)
                val end = out.length
                if (end > start) {
                    val scale = when (block.level) {
                        1 -> 1.32f
                        2 -> 1.22f
                        3 -> 1.14f
                        else -> 1.08f
                    }
                    out.setSpan(RelativeSizeSpan(scale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            is MarkdownBlock.CodeBlock -> {
                val language = block.language
                if (!language.isNullOrBlank()) {
                    val start = out.length
                    out.append(language)
                    val end = out.length
                    out.setSpan(RelativeSizeSpan(0.82f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(palette.muted), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.append('\n')
                }
                val start = out.length
                out.append(block.code.trimEnd('\n'))
                val end = out.length
                if (end > start) {
                    out.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(palette.field), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(palette.ink), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(0.88f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            is MarkdownBlock.Quote -> {
                val start = out.length
                out.append(renderBlocks(block.blocks, palette, density))
                val end = out.length
                if (end > start) {
                    out.setSpan(QuoteSpan(palette.accent), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(
                        LeadingMarginSpan.Standard((12f * density).toInt()),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
            is MarkdownBlock.ListBlock -> {
                block.items.forEachIndexed { index, item ->
                    if (index > 0) out.append('\n')
                    val level = (item.indent / 2).coerceIn(0, 4)
                    if (level > 0) out.append("  ".repeat(level))
                    val marker = if (block.ordered) "${item.number ?: (block.start + index)}. " else "• "
                    val markerStart = out.length
                    out.append(marker)
                    val markerEnd = out.length
                    out.setSpan(ForegroundColorSpan(palette.accent), markerStart, markerEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    appendInlines(out, item.inlines, palette)
                }
            }
            MarkdownBlock.Rule -> {
                val start = out.length
                out.append("────────")
                out.setSpan(ForegroundColorSpan(palette.outline), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            is MarkdownBlock.Table -> {
                block.header.forEachIndexed { index, cell ->
                    if (index > 0) out.append(" │ ")
                    appendInlines(out, cell, palette, forceBold = true)
                }
                block.rows.forEach { row ->
                    out.append('\n')
                    row.forEachIndexed { index, cell ->
                        if (index > 0) out.append(" │ ")
                        appendInlines(out, cell, palette)
                    }
                }
            }
        }
    }

    private fun appendInlines(
        out: SpannableStringBuilder,
        inlines: List<MarkdownInline>,
        palette: OverlayPalette,
        forceBold: Boolean = false,
    ) {
        for (inline in inlines) {
            if (inline.text.isEmpty()) continue
            val start = out.length
            out.append(inline.text)
            val end = out.length
            if (inline.code) {
                out.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(BackgroundColorSpan(palette.field), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(ForegroundColorSpan(palette.ink), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(0.92f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (inline.highlight) {
                out.setSpan(BackgroundColorSpan(palette.accentSoft), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(ForegroundColorSpan(palette.onAccentSoft), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (inline.bold && inline.italic) {
                out.setSpan(StyleSpan(Typeface.BOLD_ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (inline.bold || forceBold) {
                out.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (inline.italic) {
                out.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (inline.strike) {
                out.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val link = inline.link
            if (link != null) {
                out.setSpan(URLSpan(link), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(ForegroundColorSpan(palette.accent), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private fun parseInlineInto(text: String, style: InlineStyle, out: MutableList<MarkdownInline>) {
        val plain = StringBuilder()
        fun flush() {
            if (plain.isNotEmpty()) {
                out.add(style.toInline(plain.toString()))
                plain.clear()
            }
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && text[i + 1] in ESCAPABLE) {
                plain.append(text[i + 1])
                i += 2
                continue
            }
            if (c == '`') {
                val run = countRun(text, i, '`')
                val delimiter = "`".repeat(run)
                val close = text.indexOf(delimiter, i + run)
                if (close >= 0) {
                    flush()
                    var content = text.substring(i + run, close)
                    if (content.length >= 2 && content.startsWith(" ") && content.endsWith(" ") && content.isNotBlank()) {
                        content = content.substring(1, content.length - 1)
                    }
                    if (content.isNotEmpty()) out.add(style.toInline(content, code = true))
                    i = close + run
                    continue
                }
            }
            if (c == '!' && i + 1 < text.length && text[i + 1] == '[') {
                val link = parseLink(text, i + 1)
                if (link != null) {
                    flush()
                    val url = safeUrl(link.url)
                    parseInlineInto(link.label, if (url != null) style.copy(link = url) else style, out)
                    i = link.end
                    continue
                }
            }
            if (c == '[') {
                val link = parseLink(text, i)
                if (link != null) {
                    flush()
                    val url = safeUrl(link.url)
                    parseInlineInto(link.label, if (url != null) style.copy(link = url) else style, out)
                    i = link.end
                    continue
                }
            }
            val delimiter = when {
                text.startsWith("***", i) || text.startsWith("___", i) -> text.substring(i, i + 3)
                text.startsWith("**", i) || text.startsWith("__", i) -> text.substring(i, i + 2)
                text.startsWith("~~", i) -> "~~"
                text.startsWith("==", i) -> "=="
                c == '*' || c == '_' -> c.toString()
                else -> null
            }
            if (delimiter != null && isDelimiterOpen(text, i, delimiter)) {
                val close = findClosingDelimiter(text, i + delimiter.length, delimiter)
                if (close > i + delimiter.length) {
                    flush()
                    val next = when (delimiter) {
                        "***", "___" -> style.copy(bold = true, italic = true)
                        "**", "__" -> style.copy(bold = true)
                        "~~" -> style.copy(strike = true)
                        "==" -> style.copy(highlight = true)
                        else -> style.copy(italic = true)
                    }
                    parseInlineInto(text.substring(i + delimiter.length, close), next, out)
                    i = close + delimiter.length
                    continue
                }
            }
            if (c == 'h' &&
                (text.startsWith("http://", i) || text.startsWith("https://", i)) &&
                (i == 0 || !text[i - 1].isLetterOrDigit())
            ) {
                var end = i
                while (end < text.length && !text[end].isWhitespace() && text[end] != '<' && text[end] != '>') end++
                val url = text.substring(i, end).trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}', '。', '，', '、')
                if (url.length > 8) {
                    flush()
                    out.add(
                        MarkdownInline(
                            url,
                            bold = style.bold,
                            italic = style.italic,
                            strike = style.strike,
                            highlight = style.highlight,
                            link = url,
                        ),
                    )
                    i += url.length
                    continue
                }
            }
            plain.append(c)
            i++
        }
        flush()
    }

    private fun parseLink(text: String, start: Int): ParsedLink? {
        if (text.getOrNull(start) != '[') return null
        val close = findClosing(text, start + 1, '[', ']') ?: return null
        if (text.getOrNull(close + 1) != '(') return null
        val paren = findClosing(text, close + 2, '(', ')') ?: return null
        val label = text.substring(start + 1, close)
        val rawUrl = text.substring(close + 2, paren).trim()
        val url = rawUrl.substringBefore(' ').trim().trim('<', '>')
        return ParsedLink(label, url, paren + 1)
    }

    private fun findClosing(text: String, start: Int, open: Char, close: Char): Int? {
        var depth = 0
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == open) {
                depth++
            } else if (c == close) {
                if (depth == 0) return i
                depth--
            }
            i++
        }
        return null
    }

    private fun isDelimiterOpen(text: String, index: Int, delimiter: String): Boolean {
        if (delimiter.startsWith("_")) {
            val before = text.getOrNull(index - 1)
            val after = text.getOrNull(index + delimiter.length)
            if (before?.isLetterOrDigit() == true && after?.isLetterOrDigit() == true) return false
        }
        return true
    }

    private fun findClosingDelimiter(text: String, from: Int, delimiter: String): Int {
        var index = from
        while (index <= text.length - delimiter.length) {
            val found = text.indexOf(delimiter, index)
            if (found < 0) return -1
            if (delimiter.startsWith("_")) {
                val before = text.getOrNull(found - 1)
                val after = text.getOrNull(found + delimiter.length)
                if (before?.isLetterOrDigit() == true && after?.isLetterOrDigit() == true) {
                    index = found + delimiter.length
                    continue
                }
            }
            return found
        }
        return -1
    }

    private fun countRun(text: String, start: Int, ch: Char): Int {
        var end = start
        while (end < text.length && text[end] == ch) end++
        return end - start
    }

    private fun safeUrl(raw: String): String? {
        val url = raw.trim()
        if (url.isEmpty()) return null
        val lower = url.lowercase()
        return if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")) url else null
    }

    private fun merge(inlines: List<MarkdownInline>): List<MarkdownInline> {
        val merged = ArrayList<MarkdownInline>(inlines.size)
        for (inline in inlines) {
            if (inline.text.isEmpty()) continue
            val last = merged.lastOrNull()
            if (last != null &&
                last.bold == inline.bold &&
                last.italic == inline.italic &&
                last.strike == inline.strike &&
                last.code == inline.code &&
                last.highlight == inline.highlight &&
                last.link == inline.link
            ) {
                merged[merged.size - 1] = last.copy(text = last.text + inline.text)
            } else {
                merged.add(inline)
            }
        }
        return merged
    }

    private fun isFenceClose(line: String, fence: String): Boolean {
        val trimmed = line.trim()
        return trimmed.length >= fence.length && trimmed.all { it == fence[0] }
    }

    private fun startsBlock(lines: List<String>, index: Int): Boolean {
        val line = lines[index]
        if (FENCE.matches(line) || HEADING.matches(line) || RULE.matches(line) || QUOTE.matches(line) || LIST.matches(line)) {
            return true
        }
        return line.contains('|') && index + 1 < lines.size && TABLE_SEPARATOR.matches(lines[index + 1])
    }

    private fun splitTableRow(line: String): List<String> {
        var value = line.trim()
        if (value.startsWith("|")) value = value.substring(1)
        if (value.endsWith("|")) value = value.dropLast(1)
        if (value.isEmpty()) return emptyList()
        return value.split('|').map { it.trim() }
    }
}
