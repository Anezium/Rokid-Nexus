package com.anezium.rokidbus.plugin.assistant

/** A run of report text with one style. */
internal data class ReportSpan(val text: String, val bold: Boolean = false, val url: String? = null)

internal sealed interface ReportBlock {
    val spans: List<ReportSpan>

    data class Heading(override val spans: List<ReportSpan>) : ReportBlock
    data class Paragraph(override val spans: List<ReportSpan>) : ReportBlock
    data class Item(val marker: String, override val spans: List<ReportSpan>) : ReportBlock
}

internal data class ReportSource(val label: String, val url: String)

/** A sub-agent report ready to draw: its text, and the pages it names, each listed once. */
internal data class AgentReport(val blocks: List<ReportBlock>, val sources: List<ReportSource>)

private val HEADING_LINE = Regex("^\\s{0,3}#{1,6}\\s+(.+?)\\s*#*\\s*$")
private val BOLD_LINE = Regex("^\\s*\\*\\*([^*]+)\\*\\*:?\\s*$")
private val ITEM_LINE = Regex("^\\s*(?:([-*•])|(\\d{1,3})[.)])\\s+(.+)$")
private val RULE_LINE = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val TABLE_LINE = Regex("^\\s*\\|.+\\|\\s*$")
private val TABLE_RULE = Regex("^\\s*\\|(?:\\s*:?-+:?\\s*\\|)+\\s*$")
private val SOURCES_TITLE = Regex("(?i)^(?:sources?|references?|links)(?:\\s+(?:consulted|used|checked))?\\s*:?$")
private val INLINE = Regex(
    "\\*\\*(?!\\s)(.+?)(?<!\\s)\\*\\*" +
        "|\\[([^\\]\\n]+)]\\((https?://[^\\s)]+)\\)" +
        "|(https?://[^\\s<>\\[\\]\"]+)" +
        "|`([^`\\n]+)`",
)

/**
 * Reads the small amount of markdown a report uses: headings, bold, lists and links. A table
 * becomes one block per row, because a phone column has no room for one, and a closing list of
 * sources leaves the text for [AgentReport.sources]. Anything else stays as it was written.
 */
internal fun parseAgentReport(report: String): AgentReport {
    val blocks = mutableListOf<ReportBlock>()
    val sources = LinkedHashMap<String, ReportSource>()
    val paragraph = mutableListOf<String>()
    var tableHeader: List<String>? = null
    var inSources = false

    fun spans(text: String) = reportSpans(text).also { all ->
        all.forEach { span -> span.url?.let { sources.putIfAbsent(it, ReportSource(span.text, it)) } }
    }

    fun flush() {
        if (paragraph.isNotEmpty()) blocks += ReportBlock.Paragraph(spans(paragraph.joinToString("\n")))
        paragraph.clear()
    }

    report.replace("\r\n", "\n").lines().forEach { line ->
        val isTable = TABLE_LINE.matches(line)
        if (!isTable) tableHeader = null
        val title = (HEADING_LINE.find(line) ?: BOLD_LINE.find(line))?.groupValues?.get(1)
        val bareTitle = (title ?: line).replace("**", "").trim()
        val item = ITEM_LINE.find(line)
        when {
            SOURCES_TITLE.matches(bareTitle) -> {
                flush()
                inSources = true
            }
            title != null -> {
                flush()
                inSources = false
                blocks += ReportBlock.Heading(spans(title.replace("**", "")))
            }
            inSources -> {
                val found = reportSpans(line).filter { it.url != null }
                found.forEach { span ->
                    // The words around a bare address are its title: "Les Numériques: https://…".
                    val words = reportSpans(item?.groupValues?.get(3) ?: line)
                        .filter { it.url == null }.joinToString("") { it.text }.trim(' ', ':', '-', '–', '—', '(', ')', '.', ',')
                    val label = if (found.size == 1 && words.isNotEmpty()) words else span.text
                    sources[span.url!!] = ReportSource(label, span.url)
                }
                // A source without an address is still a source the wearer should see.
                if (found.isEmpty() && line.isNotBlank()) {
                    blocks += item?.let { ReportBlock.Item("•", spans(it.groupValues[3])) }
                        ?: ReportBlock.Paragraph(spans(line.trim()))
                }
            }
            line.isBlank() || RULE_LINE.matches(line) -> flush()
            TABLE_RULE.matches(line) -> Unit
            isTable -> {
                flush()
                val cells = line.trim().trim('|').split('|').map(String::trim)
                val header = tableHeader
                if (header == null) {
                    tableHeader = cells
                } else {
                    blocks += ReportBlock.Heading(spans(cells.first().replace("**", "")))
                    cells.drop(1).forEachIndexed { index, cell ->
                        val name = header.getOrNull(index + 1)?.replace("**", "").orEmpty()
                        if (cell.any(Char::isLetterOrDigit)) {
                            blocks += ReportBlock.Item("•", spans(if (name.isEmpty()) cell else "$name: $cell"))
                        }
                    }
                }
            }
            item != null -> {
                flush()
                val number = item.groupValues[2]
                blocks += ReportBlock.Item(if (number.isEmpty()) "•" else "$number.", spans(item.groupValues[3].trim()))
            }
            else -> paragraph += line.trim()
        }
    }
    flush()
    return AgentReport(blocks, sources.values.toList())
}

internal fun reportSpans(text: String): List<ReportSpan> = buildList {
    var from = 0
    INLINE.findAll(text).forEach { match ->
        if (match.range.first > from) add(ReportSpan(text.substring(from, match.range.first)))
        from = match.range.last + 1
        val (bold, linkLabel, linkUrl, rawUrl, code) = match.destructured
        when {
            bold.isNotEmpty() -> reportSpans(bold).forEach { add(it.copy(bold = true)) }
            linkUrl.isNotEmpty() -> add(ReportSpan(linkLabel, url = linkUrl))
            rawUrl.isNotEmpty() -> {
                val url = trimUrl(rawUrl)
                add(ReportSpan(siteName(url), url = url))
                if (url.length < rawUrl.length) add(ReportSpan(rawUrl.substring(url.length)))
            }
            else -> add(ReportSpan(code))
        }
    }
    if (from < text.length) add(ReportSpan(text.substring(from)))
}

/** Sentence punctuation after an address, and a bracket it never opened, are not part of it. */
private fun trimUrl(raw: String): String {
    var url = raw.trimEnd('.', ',', ';', ':', '!', '?', '*', '\'')
    while (url.endsWith(')') && url.count { it == ')' } > url.count { it == '(' }) {
        url = url.dropLast(1).trimEnd('.', ',', ';', ':')
    }
    return url
}

private fun siteName(url: String): String =
    url.substringAfter("://").substringBefore('/').substringBefore('?').removePrefix("www.").ifEmpty { url }

private val REPORT_HEADING = Regex("(?m)^[ \\t]{0,3}#{1,6}[ \\t]+")
private val REPORT_BOLD = Regex("\\*\\*(?!\\s)([^\\n]+?)(?<!\\s)\\*\\*")
private val REPORT_CODE = Regex("`([^`\\n]+)`")

/** A report without its markdown, for the clipboard. Underscores stay: source URLs use them. */
internal fun plainReportText(report: String): String = report
    .replace(REPORT_HEADING, "")
    .replace(REPORT_BOLD, "$1")
    .replace(REPORT_CODE, "$1")
