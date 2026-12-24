package com.anezium.rokidbus.lyrics.lyrics

import com.anezium.rokidbus.lyrics.contracts.LyricsLine
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal object LyricsMatching {
    private val TIMESTAMP_REGEX = Regex("""\[(\d+):(\d{2}(?:\.\d+)?)\](.*)""")
    private val PARENTHESIS_REGEX = Regex("""\([^)]*\)|\[[^\]]*]""")
    private val FEATURING_REGEX = Regex("""\b(feat|ft|featuring)\.?\b.*""", RegexOption.IGNORE_CASE)
    private val NON_ALPHANUMERIC_REGEX = Regex("""[^a-z0-9]+""")
    private val NON_TEXT_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val MULTISPACE_REGEX = Regex("""\s+""")

    fun textMatchScore(request: String, candidate: String, unicode: Boolean = false): Int {
        val normalizedRequest = normalizedComparable(request, unicode)
        val normalizedCandidate = normalizedComparable(candidate, unicode)
        if (normalizedRequest.isBlank() || normalizedCandidate.isBlank()) return 0
        if (normalizedRequest == normalizedCandidate) return 100
        if (normalizedCandidate.contains(normalizedRequest) || normalizedRequest.contains(normalizedCandidate)) {
            return 88
        }

        val requestTokens = normalizedRequest.split(' ').filter(String::isNotBlank)
        val candidateTokens = normalizedCandidate.split(' ').filter(String::isNotBlank)
        if (requestTokens.isEmpty() || candidateTokens.isEmpty()) return 0

        val sharedTokens = requestTokens.toSet().intersect(candidateTokens.toSet()).size
        if (sharedTokens == 0) return 0

        return ((sharedTokens.toDouble() / max(requestTokens.size, candidateTokens.size)) * 100.0).roundToInt()
    }

    fun normalizedComparable(value: String, unicode: Boolean = false): String =
        value
            .lowercase(Locale.ROOT)
            .replace(PARENTHESIS_REGEX, " ")
            .replace(FEATURING_REGEX, " ")
            .replace(if (unicode) NON_TEXT_REGEX else NON_ALPHANUMERIC_REGEX, " ")
            .trim()
            .replace(MULTISPACE_REGEX, " ")

    fun durationDeltaSeconds(requestDurationSeconds: Int?, candidateDurationSeconds: Int?): Int? {
        if (requestDurationSeconds == null || candidateDurationSeconds == null) return null
        return abs(requestDurationSeconds - candidateDurationSeconds)
    }

    fun parseLrcTimedLines(raw: String): List<LyricsLine> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .mapNotNull { line ->
                val match = TIMESTAMP_REGEX.matchEntire(line) ?: return@mapNotNull null
                val minutes = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val seconds = match.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
                val text = match.groupValues[3].trim().ifEmpty { "(instrumental)" }
                LyricsLine(
                    startTimeMs = minutes * 60_000L + (seconds * 1000).toLong(),
                    text = text,
                )
            }
            .toList()
    }
}

private fun parseJsonDocument(raw: String): Any? = runCatching {
    val reader = JSONTokener(raw)
    reader.nextValue().takeIf { reader.nextClean() == '\u0000' }
}.getOrNull()

internal fun parseJsonObjectOrNull(raw: String): JSONObject? = parseJsonDocument(raw) as? JSONObject

internal fun parseJsonArrayOrNull(raw: String): JSONArray? = parseJsonDocument(raw) as? JSONArray

internal fun JSONObject.objectOrNull(key: String): JSONObject? =
    opt(key) as? JSONObject

internal fun JSONObject.arrayOrNull(key: String): JSONArray? =
    opt(key) as? JSONArray

internal fun JSONObject.stringOrNull(key: String): String? = when (val value = opt(key)) {
    null, JSONObject.NULL, is JSONObject, is JSONArray -> null
    else -> value.toString()
}

internal fun JSONObject.strictStringOrNull(key: String): String? =
    opt(key) as? String

internal fun JSONObject.intOrNull(key: String): Int? = when (val value = opt(key)) {
    is Number -> value.toInt()
    is String -> value.toIntOrNull() ?: value.toDoubleOrNull()?.toInt()
    else -> null
}

internal fun JSONObject.longOrNull(key: String): Long? = when (val value = opt(key)) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull()
    else -> null
}

internal fun JSONObject.doubleOrNull(key: String): Double? = when (val value = opt(key)) {
    is Number -> value.toDouble()
    is String -> value.toDoubleOrNull()
    else -> null
}

internal fun JSONObject.booleanOrFalse(key: String): Boolean = when (val value = opt(key)) {
    is Boolean -> value
    is String -> value.equals("true", ignoreCase = true)
    else -> false
}

internal fun JSONObject.truthyOrFalse(key: String): Boolean = when (val value = opt(key)) {
    is Boolean -> value
    is Number -> value.toDouble() != 0.0
    is String -> value == "1" || value.equals("true", ignoreCase = true)
    else -> false
}

internal inline fun <T : Any> JSONArray.mapObjectsNotNull(transform: (JSONObject) -> T?): List<T> =
    buildList(length()) {
        for (index in 0 until length()) {
            val item = optJSONObject(index) ?: continue
            transform(item)?.let(::add)
        }
    }
