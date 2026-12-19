package com.anezium.rokidbus.lyrics.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class LrcLibLyricsClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(NETWORK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(NETWORK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(NETWORK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(NETWORK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build(),
) : LyricsProvider {
    override val providerName: String = "LRCLIB"

    override suspend fun fetch(request: LyricsLookupRequest): LyricsProviderAttempt = withContext(Dispatchers.IO) {
        val exact = fetchTrack("/api/get-cached", request)
            ?: fetchTrack("/api/get", request)
            ?: fetchSearchFallback(request)
            ?: return@withContext LyricsProviderAttempt.NoMatch(
                provider = providerName,
                reason = "No lyrics found on LRCLIB for ${request.title} by ${request.artist}.",
            )
        val parsed = parseTrack(exact, request)
        if (!parsed.synced || parsed.lines.isEmpty()) {
            return@withContext LyricsProviderAttempt.NoMatch(
                provider = providerName,
                reason = "No lyrics found on LRCLIB for ${request.title} by ${request.artist}.",
            )
        }
        LyricsProviderAttempt.Success(parsed)
    }

    private fun fetchTrack(path: String, request: LyricsLookupRequest): JSONObject? {
        val httpUrl = baseUrl(path, request)
        val httpRequest = Request.Builder()
            .url(httpUrl)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        client.newCall(httpRequest).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string()?.takeIf { it.isNotBlank() } ?: return null
            return parseJsonObjectOrNull(body)
        }
    }

    private fun fetchSearchFallback(request: LyricsLookupRequest): JSONObject? {
        val urlBuilder = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", request.title.trim())
            .addQueryParameter("artist_name", request.artist.trim())
        request.album.trim().takeIf { it.isNotEmpty() }?.let { urlBuilder.addQueryParameter("album_name", it) }
        val httpRequest = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        client.newCall(httpRequest).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string()?.takeIf { it.isNotBlank() } ?: return null
            val candidates = parseJsonArrayOrNull(body) ?: return null
            return pickSearchCandidate(candidates, request)
        }
    }

    internal fun pickSearchCandidate(candidates: JSONArray, request: LyricsLookupRequest): JSONObject? =
        candidates
            .objectList()
            .mapNotNull { candidate ->
                candidateScore(candidate, request)?.let { score -> candidate to score }
            }
            .maxByOrNull { (_, score) -> score }
            ?.first

    private fun candidateScore(candidate: JSONObject, request: LyricsLookupRequest): Int? {
        val titleScore = LyricsMatching.textMatchScore(request.title, candidate.stringOrNull("trackName").orEmpty())
        val artistScore = LyricsMatching.textMatchScore(request.artist, candidate.stringOrNull("artistName").orEmpty())
        if (titleScore < MIN_TITLE_MATCH_SCORE || artistScore < MIN_ARTIST_MATCH_SCORE) {
            return null
        }

        var score = titleScore * 3 + artistScore * 2

        val album = request.album.trim()
        if (album.isNotBlank()) {
            score += LyricsMatching.textMatchScore(album, candidate.stringOrNull("albumName").orEmpty()) / 2
        }

        if (!candidate.stringOrNull("syncedLyrics").isNullOrBlank()) {
            score += 35
        } else if (!candidate.stringOrNull("plainLyrics").isNullOrBlank()) {
            score += 10
        } else {
            score -= 25
        }

        val durationDelta = LyricsMatching.durationDeltaSeconds(request.durationSeconds, candidate.intOrNull("duration"))
        score += when {
            durationDelta == null -> 0
            durationDelta <= 1 -> 25
            durationDelta <= 3 -> 15
            durationDelta <= 6 -> 5
            durationDelta >= 20 -> -40
            else -> -10
        }

        if (LyricsMatching.normalizedComparable(request.title) == LyricsMatching.normalizedComparable(candidate.stringOrNull("trackName").orEmpty())) {
            score += 40
        }
        if (LyricsMatching.normalizedComparable(request.artist) == LyricsMatching.normalizedComparable(candidate.stringOrNull("artistName").orEmpty())) {
            score += 30
        }

        return score
    }

    private fun parseTrack(track: JSONObject, request: LyricsLookupRequest): LyricsFetchResult {
        val syncedLyrics = track.stringOrNull("syncedLyrics").orEmpty()
        val plainLyrics = track.stringOrNull("plainLyrics").orEmpty()
        val instrumental = track.booleanOrFalse("instrumental")
        val lines = LyricsMatching.parseLrcTimedLines(syncedLyrics)
        val trackTitle = track.stringOrNull("trackName") ?: request.title
        val artistName = track.stringOrNull("artistName") ?: request.artist
        val albumName = track.stringOrNull("albumName") ?: request.album
        val duration = track.intOrNull("duration") ?: request.durationSeconds
        val synced = lines.isNotEmpty()
        val summary = when {
            instrumental -> "Instrumental track reported by LRCLIB."
            synced -> "Synced lyrics loaded from LRCLIB with ${lines.size} timed lines."
            plainLyrics.isNotBlank() -> "Plain lyrics loaded from LRCLIB."
            else -> "Track resolved on LRCLIB, but no lyrics payload was returned."
        }
        return LyricsFetchResult(
            trackTitle = trackTitle,
            artistName = artistName,
            albumName = albumName,
            durationSeconds = duration,
            provider = "LRCLIB",
            synced = synced,
            lines = lines,
            plainLyrics = plainLyrics,
            sourceSummary = summary,
        )
    }

    private fun baseUrl(path: String, request: LyricsLookupRequest) =
        "https://lrclib.net$path".toHttpUrl().newBuilder().apply {
            addQueryParameter("track_name", request.title.trim())
            addQueryParameter("artist_name", request.artist.trim())
            request.album.trim().takeIf { it.isNotEmpty() }?.let { addQueryParameter("album_name", it) }
            request.durationSeconds?.takeIf { it > 0 }?.let { addQueryParameter("duration", it.toString()) }
        }.build()

    private companion object {
        private const val MIN_TITLE_MATCH_SCORE = 55
        private const val MIN_ARTIST_MATCH_SCORE = 40
        private const val NETWORK_TIMEOUT_SECONDS = 15L
        private const val USER_AGENT = "Rokid-Lyrics/0.1"
    }
}
