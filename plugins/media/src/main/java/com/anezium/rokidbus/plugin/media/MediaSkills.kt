package com.anezium.rokidbus.plugin.media

import com.anezium.rokidbus.media.session.MediaPlaybackPhase
import com.anezium.rokidbus.shared.skills.SkillErrorCodes
import com.anezium.rokidbus.shared.skills.SkillProviderChoice
import com.anezium.rokidbus.shared.skills.SkillProviderReference
import com.anezium.rokidbus.shared.skills.SkillLimits
import org.json.JSONObject

internal data class MediaSkillSession(
    val reference: String,
    val player: String,
    val state: String,
    val title: String? = null,
    val artist: String? = null,
    val canPlay: Boolean = state == "paused",
)

internal sealed interface MediaTransportOutcome {
    data class Confirmed(val phase: MediaPlaybackPhase) : MediaTransportOutcome
    data object ALREADY_AT_TARGET : MediaTransportOutcome
    data object ACCEPTED : MediaTransportOutcome
    data object STALE : MediaTransportOutcome
    data object SETUP_REQUIRED : MediaTransportOutcome
    data object UNSUPPORTED : MediaTransportOutcome
    data object DEADLINE : MediaTransportOutcome
    data object UNKNOWN : MediaTransportOutcome
    data object CANCELLED : MediaTransportOutcome
    data object UNAVAILABLE : MediaTransportOutcome
}

internal interface MediaSkillAccess {
    fun hasAccess(): Boolean
    fun sessions(includeMetadata: Boolean): List<MediaSkillSession>
    fun transport(operation: String, reference: String, remainingMs: () -> Long, cancelled: () -> Boolean): MediaTransportOutcome
}

internal sealed interface MediaSkillOutcome {
    data class Completed(val data: JSONObject) : MediaSkillOutcome
    data class Choice(val choices: List<SkillProviderChoice>) : MediaSkillOutcome
    data class Failed(val code: String) : MediaSkillOutcome
    data object Accepted : MediaSkillOutcome
    data object Unknown : MediaSkillOutcome
}

/** Selection is independent of the HUD's preferred-player heuristic and never retargets a ref. */
internal class MediaSkills(private val access: MediaSkillAccess) {
    fun run(operation: String, arguments: JSONObject, remainingMs: () -> Long, cancelled: () -> Boolean): MediaSkillOutcome {
        if (operation !in setOf(NOW_PLAYING, PAUSE, RESUME, NEXT, PREVIOUS)) return MediaSkillOutcome.Failed(SkillErrorCodes.UNSUPPORTED_OPERATION)
        if (cancelled()) return MediaSkillOutcome.Failed(SkillErrorCodes.CANCELLED)
        if (remainingMs() <= 0) return MediaSkillOutcome.Failed(SkillErrorCodes.DEADLINE_EXCEEDED)
        val sessions = try {
            if (!access.hasAccess()) return MediaSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED)
            access.sessions(includeMetadata = operation == NOW_PLAYING)
        } catch (_: SecurityException) {
            return MediaSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED)
        } catch (_: Exception) {
            return MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
        }
        val reference = arguments.optString("session").takeIf { arguments.has("session") }
        val selected = if (reference != null) {
            sessions.find { it.reference == reference }
                ?: return MediaSkillOutcome.Failed(SkillErrorCodes.STALE_REFERENCE)
        } else {
            val playing = sessions.filter { it.state == "playing" }
            val candidates = when (operation) {
                NOW_PLAYING -> playing
                RESUME -> sessions.filter { it.state == "playing" || it.canPlay }
                else -> playing.ifEmpty { sessions }
            }
            if (candidates.size > SkillLimits.MAX_CHOICES) return MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
            val labels = candidates.map { it.player.trim().ifBlank { "Media player" }.take(SkillLimits.MAX_CHOICE_LABEL_CHARS) }
            if (candidates.size > 1) return MediaSkillOutcome.Choice(candidates.mapIndexed { index, session ->
                val label = labels[index]
                val distinctLabel = if (labels.count { it == label } > 1)
                    label.take(SkillLimits.MAX_CHOICE_LABEL_CHARS - 4) + " #${index + 1}" else label
                SkillProviderChoice(distinctLabel, session.state, SkillProviderReference("media_session", session.reference))
            })
            candidates.singleOrNull()
        }
        if (selected == null) {
            return if (operation == NOW_PLAYING) MediaSkillOutcome.Completed(
                JSONObject().put("state", "no_session").put("focus", focus(null)),
            ) else MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
        }
        if (operation == NOW_PLAYING) return MediaSkillOutcome.Completed(
            JSONObject().put("session", selected.reference).put("player", selected.player.take(80))
                .put("state", selected.state).putOpt("title", selected.title?.take(240))
                .putOpt("artist", selected.artist?.take(160)).put("focus", focus(selected)),
        )
        if (cancelled()) return MediaSkillOutcome.Failed(SkillErrorCodes.CANCELLED)
        if (remainingMs() <= 0) return MediaSkillOutcome.Failed(SkillErrorCodes.DEADLINE_EXCEEDED)
        return when (val outcome = access.transport(operation, selected.reference, remainingMs, cancelled)) {
            is MediaTransportOutcome.Confirmed, MediaTransportOutcome.ALREADY_AT_TARGET -> {
                val data = JSONObject().put("session", selected.reference)
                val already = outcome == MediaTransportOutcome.ALREADY_AT_TARGET
                when (operation) {
                    PAUSE -> data.put("state", "paused").put("already_paused", already)
                        .put("focus", focus(selected.copy(state = "paused")))
                    RESUME -> data.put("state", "playing").put("already_playing", already)
                        .put("focus", focus(selected.copy(state = "playing")))
                    else -> {
                        val phase = (outcome as? MediaTransportOutcome.Confirmed)?.phase
                        data.put("focus", focus(selected.copy(state = phase?.let(::stateOf) ?: selected.state)))
                    }
                }
                MediaSkillOutcome.Completed(data)
            }
            MediaTransportOutcome.ACCEPTED -> MediaSkillOutcome.Accepted
            MediaTransportOutcome.STALE -> MediaSkillOutcome.Failed(SkillErrorCodes.STALE_REFERENCE)
            MediaTransportOutcome.SETUP_REQUIRED -> MediaSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED)
            MediaTransportOutcome.UNSUPPORTED -> MediaSkillOutcome.Failed(SkillErrorCodes.UNSUPPORTED_OPERATION)
            MediaTransportOutcome.DEADLINE -> MediaSkillOutcome.Failed(SkillErrorCodes.DEADLINE_EXCEEDED)
            MediaTransportOutcome.CANCELLED -> MediaSkillOutcome.Failed(SkillErrorCodes.CANCELLED)
            MediaTransportOutcome.UNAVAILABLE -> MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
            MediaTransportOutcome.UNKNOWN -> MediaSkillOutcome.Unknown
        }
    }

    private fun focus(session: MediaSkillSession?): JSONObject = JSONObject()
        .put("kind", "media_session_focus").put("state", session?.state ?: "no_session")
        .apply { session?.let { put("session", it.reference); put("player", it.player.take(80)) } }

    companion object {
        const val NOW_PLAYING = "get_now_playing"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val NEXT = "next"
        const val PREVIOUS = "previous"

        /** The catalog's state, from the one phase the surface, the activity and the page read. */
        fun stateOf(phase: MediaPlaybackPhase): String = when (phase) {
            MediaPlaybackPhase.PLAYING -> "playing"
            MediaPlaybackPhase.PAUSED -> "paused"
            MediaPlaybackPhase.STOPPED -> "stopped"
        }
    }
}
