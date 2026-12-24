package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusSdkResult

internal class AssistantAnswerSpeaker(
    private val enabled: () -> Boolean,
    private val speak: (text: String, utteranceId: String) -> NexusSdkResult,
) {
    private var utteranceCounter = 0L

    fun speakCompletedAnswer(text: String): NexusSdkResult? {
        if (!enabled()) return null
        val spoken = speakableAnswerText(text)
        if (spoken.isBlank()) return null
        utteranceCounter += 1
        return speak(spoken, "answer-$utteranceCounter")
    }
}

internal fun speakableAnswerText(text: String): String =
    stripSpokenSources(stripHudMarkdown(stripCitationMarkup(text)))

/** Drops web references only at the speech boundary. A link's ordinary label is still useful. */
internal fun stripSpokenSources(text: String): String {
    if (!WEB_HINT.containsMatchIn(text) && '【' !in text) return text
    val definitions = REFERENCE_DEFINITION.findAll(text)
        .map { referenceKey(it.groupValues[1]) }
        .toSet()
    val spoken = withoutWebSourceSections(text)
        .replace(REFERENCE_DEFINITION, "")
        .replace(PARENTHESISED_SOURCES, "")
        .replace(MARKDOWN_LINK, ::spokenLinkLabel)
        .replace(REFERENCE_LINK) { match ->
            val key = match.groupValues[4].ifEmpty { match.groupValues[3] }
            if (referenceKey(key) in definitions) spokenLinkLabel(match) else match.value
        }
        .replace(REFERENCE_MARKER) { match ->
            if (referenceKey(match.groupValues[1]) in definitions) "" else match.value
        }
        .replace(AUTOLINK, "")
        .replace(RAW_URL) { it.value.takeLastWhile { character -> character in ".,;:!?\"'" } }
        .replace(LENTICULAR_CITATION, "")
    if (spoken == text) return text
    return spoken
        .replace(BULLET_ONLY_LINE, "")
        .replace(SPACE_BEFORE_PUNCTUATION, "")
        .replace(MULTI_SPACE, " ")
        .replace(TRAILING_LINE_SPACE, "\n")
        .replace(MULTI_NEWLINE, "\n\n")
        .trim()
}

private fun withoutWebSourceSections(text: String): String {
    val lines = text.split('\n')
    val kept = mutableListOf<String>()
    var index = 0
    while (index < lines.size) {
        val heading = SOURCE_HEADING.matchEntire(lines[index])
        val inline = heading?.groupValues?.get(1)?.trim().orEmpty()
        if (heading == null || (inline.isNotEmpty() && !WEB_SOURCE_LIST.matches(inline))) {
            kept += lines[index++]
            continue
        }
        var end = index + 1
        var sawWeb = inline.isNotEmpty()
        while (end < lines.size) {
            val row = lines[end].trim()
            if (row.isEmpty() && !sawWeb) {
                end++
                continue
            }
            if (WEB_SOURCE_ROW.matches(row)) {
                sawWeb = true
            } else if (!BULLET_ROW.containsMatchIn(row)) {
                // A new heading, paragraph or blank after the list belongs to the answer.
                break
            }
            end++
        }
        if (sawWeb) {
            index = end
        } else {
            kept += lines[index++]
        }
    }
    return kept.joinToString("\n")
}

private fun referenceKey(value: String): String =
    value.trim().replace(REF_SPACES, " ").lowercase()

private fun spokenLinkLabel(match: MatchResult): String {
    val label = match.groupValues[3].trim()
    return if (
        match.groupValues[2].isEmpty() && label.isNotEmpty() &&
        !label.matches(NUMERIC_CITATION) && !WEB_HINT.containsMatchIn(label)
    ) {
        match.groupValues[1] + label
    } else {
        ""
    }
}

private val MULTI_SPACE = Regex("[ \t]{2,}")
private val TRAILING_LINE_SPACE = Regex("[ \t]+\n")
private val MULTI_NEWLINE = Regex("\n{3,}")
private val REF_SPACES = Regex("[ \t]+")
private const val WEB_START = """(?:https?://|www\.)"""
private const val URL_BODY = """$WEB_START(?:[^\s<>\[\]()]|\([^\s<>\[\]()]*\))+"""
private const val AUTOLINK_BODY = """<$URL_BODY>"""
private const val WEB_TARGET = """(?:$AUTOLINK_BODY|$URL_BODY)"""
private const val LINK_TITLE = """(?:[ \t]+(?:"[^"\r\n]*"|'[^'\r\n]*'|\([^()\r\n]*\)))?"""
private const val LINK_TAIL = """\([ \t]*$WEB_TARGET$LINK_TITLE[ \t]*\)"""
private const val LINK = """!?\[[^\[\]\n]*\]$LINK_TAIL"""
private const val SOURCE_ITEM = "(?:$LINK|$WEB_TARGET)"
private const val BULLET = """(?:[-*+•]|\d{1,3}[.)])[ \t]+"""
private const val SOURCE_LABEL = """(?:sources?|references?|références?|citations?)"""

private val WEB_HINT = Regex("(?i)$WEB_START")
private val SOURCE_HEADING = Regex("""(?i)^[ \t]*(?:#{1,6}[ \t]+)?$SOURCE_LABEL[ \t]*(?::(.*))?$""")
private val WEB_SOURCE_LIST = Regex("""(?i)^$SOURCE_ITEM(?:[ 	]*[,;][ 	]*$SOURCE_ITEM)*[.,;:]?$""")
private val BULLET_ROW = Regex("^$BULLET")
private val WEB_SOURCE_ROW = Regex("""(?i)^(?:$BULLET(?:.*$WEB_START.*)|$SOURCE_ITEM[.,;:]?)$""")
private val REFERENCE_DEFINITION =
    Regex("""(?im)^[ \t]{0,3}\[([^\]\n]+)\]:[ \t]*$WEB_TARGET$LINK_TITLE[ \t]*(?:\n|$)""")
private val PARENTHESISED_SOURCES =
    Regex("""(?i)[ \t]*(?<!\])\([ \t]*$SOURCE_ITEM(?:[ \t]*[,;]?[ \t]*$SOURCE_ITEM)*[ \t]*\)""")
private val MARKDOWN_LINK = Regex("""(?i)([ \t]*)(!?)\[([^\[\]\n]*)\]$LINK_TAIL""")
private val REFERENCE_LINK = Regex("""([ \t]*)(!?)\[([^\[\]\n]+)\]\[([^\[\]\n]*)\]""")
private val REFERENCE_MARKER = Regex("""[ \t]*(?<![\w\]])\[(\^?\d{1,3})\]""")
private val NUMERIC_CITATION = Regex("""\^?\d{1,3}""")
private val AUTOLINK = Regex("""(?i)[ \t]*$AUTOLINK_BODY""")
private val RAW_URL = Regex("""(?i)[ \t]*(?<![\w@./-])$URL_BODY""")
private val LENTICULAR_CITATION = Regex("""[ \t]*【\d+†[^】\n]+】""")
private val BULLET_ONLY_LINE = Regex("""(?m)^[ \t]*(?:[-*+•]|\d{1,3}[.)])[ \t]*[.,;:]?[ \t]*(?:\n|$)""")
private val SPACE_BEFORE_PUNCTUATION = Regex("""[ \t]+(?=[.,;:!?])""")
