package com.anezium.rokidbus.plugin.media

import android.media.session.PlaybackState
import com.anezium.rokidbus.media.session.AndroidMediaSkillAccess
import com.anezium.rokidbus.media.session.AndroidMediaSkillAccess.Track
import com.anezium.rokidbus.shared.skills.SkillCatalogParseResult
import com.anezium.rokidbus.shared.skills.SkillCatalogParser
import com.anezium.rokidbus.shared.skills.SkillErrorCodes
import com.anezium.rokidbus.shared.skills.SkillSchemaValidator
import com.anezium.rokidbus.shared.skills.SkillValidation
import com.anezium.rokidbus.shared.skills.SkillLimits
import com.anezium.rokidbus.media.session.MediaPlaybackPhase
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MediaSkillsTest {
    private class Access : MediaSkillAccess {
        var enabled = true
        var available = listOf(MediaSkillSession("session-1", "Player A", "playing", "Private title", "Private artist"))
        var metadataRead = false
        var transportResult: MediaTransportOutcome = MediaTransportOutcome.Confirmed(MediaPlaybackPhase.PLAYING)
        var readFailure: Exception? = null
        val commands = mutableListOf<String>()
        val targets = mutableListOf<String>()
        override fun hasAccess() = enabled
        override fun sessions(includeMetadata: Boolean): List<MediaSkillSession> {
            readFailure?.let { throw it }
            metadataRead = includeMetadata
            return available
        }
        override fun transport(operation: String, reference: String, remainingMs: () -> Long, cancelled: () -> Boolean): MediaTransportOutcome {
            commands += operation
            targets += reference
            return transportResult
        }
    }
    private val access = Access()
    private val skills = MediaSkills(access)
    private fun run(operation: String, arguments: JSONObject = JSONObject()) =
        skills.run(operation, arguments, { 10_000L }, { false })
    private fun data(operation: String, arguments: JSONObject = JSONObject()): JSONObject {
        val result = (run(operation, arguments) as MediaSkillOutcome.Completed).data
        val catalog = (SkillCatalogParser.parse(File("src/main/res/raw/nexus_skills.json").readText())
            as SkillCatalogParseResult.Valid).catalog
        assertEquals(SkillValidation.Valid, SkillSchemaValidator.validate(result, catalog.operation(operation)!!.output))
        return result
    }

    @Test fun `read returns metadata and focus without a HUD session`() {
        val result = data(MediaSkills.NOW_PLAYING)
        assertEquals("Private title", result.getString("title"))
        assertEquals("session-1", result.getJSONObject("focus").getString("session"))
        assertTrue(access.metadataRead)
        assertTrue(access.targets.isEmpty())
    }

    @Test fun `pause without metadata permission reads no metadata and returns none`() {
        val result = data(MediaSkills.PAUSE)
        assertFalse(access.metadataRead)
        assertFalse(result.toString().contains("Private"))
        assertEquals(listOf("session-1"), access.targets)
        assertFalse(result.getBoolean("already_paused"))
    }

    @Test fun `two playing sessions require a choice without transport or title disclosure`() {
        access.available += MediaSkillSession("session-2", "Player B", "playing", "Other private title")
        val choice = run(MediaSkills.PAUSE) as MediaSkillOutcome.Choice
        assertEquals(listOf("Player A", "Player B"), choice.choices.map { it.label })
        assertEquals(listOf("session-1", "session-2"), choice.choices.map { it.reference.value })
        assertFalse(choice.toString().contains("private", true))
        assertTrue(access.targets.isEmpty())
        assertTrue(run(MediaSkills.NOW_PLAYING) is MediaSkillOutcome.Choice)
    }

    @Test fun `a selected player is used exactly even if another player is playing`() {
        access.available += MediaSkillSession("session-2", "Player B", "paused")
        access.transportResult = MediaTransportOutcome.ALREADY_AT_TARGET
        val result = data(MediaSkills.PAUSE, JSONObject().put("session", "session-2"))
        assertTrue(result.getBoolean("already_paused"))
        assertEquals(listOf("session-2"), access.targets)
    }

    @Test fun `a destroyed or unknown ref is never redirected to the remaining player`() {
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.STALE_REFERENCE),
            run(MediaSkills.PAUSE, JSONObject().put("session", "destroyed")))
        assertTrue(access.targets.isEmpty())
    }

    @Test fun `missing access fails before reading sessions or sending pause`() {
        access.enabled = false
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED), run(MediaSkills.PAUSE))
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED), run(MediaSkills.NOW_PLAYING))
        assertTrue(access.targets.isEmpty())
    }

    @Test fun `sent but unconfirmed and lost confirmation never claim completed`() {
        access.transportResult = MediaTransportOutcome.ACCEPTED
        assertEquals(MediaSkillOutcome.Accepted, run(MediaSkills.PAUSE))
        access.transportResult = MediaTransportOutcome.UNKNOWN
        assertEquals(MediaSkillOutcome.Unknown, run(MediaSkills.PAUSE))
        access.transportResult = MediaTransportOutcome.STALE
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.STALE_REFERENCE), run(MediaSkills.PAUSE))
        access.transportResult = MediaTransportOutcome.UNSUPPORTED
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNSUPPORTED_OPERATION), run(MediaSkills.PAUSE))
    }

    @Test fun `an empty read clears focus while pause without a session fails`() {
        access.available = emptyList()
        val result = data(MediaSkills.NOW_PLAYING)
        assertEquals("no_session", result.getString("state"))
        assertFalse(result.getJSONObject("focus").has("session"))
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE), run(MediaSkills.PAUSE))
    }

    @Test fun `only a unique playing session is selected when paused players also exist`() {
        access.available += MediaSkillSession("session-2", "Player B", "paused")
        data(MediaSkills.PAUSE)
        assertEquals(listOf("session-1"), access.targets)
    }

    @Test fun `an expired or cancelled call cannot dispatch`() {
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.DEADLINE_EXCEEDED),
            skills.run(MediaSkills.PAUSE, JSONObject(), { 0 }, { false }))
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.CANCELLED),
            skills.run(MediaSkills.PAUSE, JSONObject(), { 10_000 }, { true }))
        assertTrue(access.targets.isEmpty())
    }

    @Test fun `long blank and duplicate player labels remain selectable within contract limits`() {
        access.available = listOf(
            MediaSkillSession("one", "x".repeat(80), "playing"),
            MediaSkillSession("two", "x".repeat(80), "playing"),
            MediaSkillSession("three", " ", "playing"),
        )
        val choice = run(MediaSkills.PAUSE) as MediaSkillOutcome.Choice
        assertTrue(choice.choices.all { it.label.isNotBlank() && it.label.length <= SkillLimits.MAX_CHOICE_LABEL_CHARS })
        assertEquals(3, choice.choices.map { it.label }.distinct().size)
        assertTrue(access.targets.isEmpty())
    }

    @Test fun `too many playing sessions fail without hiding an ambiguous target`() {
        access.available = (1..9).map { MediaSkillSession("ref-$it", "Player $it", "playing") }
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE), run(MediaSkills.PAUSE))
        assertTrue(access.targets.isEmpty())
    }

    @Test fun `exceptions while selecting a target are known failures before dispatch`() {
        access.readFailure = SecurityException("access revoked")
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED), run(MediaSkills.PAUSE))
        access.readFailure = IllegalStateException("too many sessions")
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE), run(MediaSkills.PAUSE))
        assertTrue(access.targets.isEmpty())
    }

    @Test fun `paused players alone mean nothing is playing without asking for a choice`() {
        access.available = listOf(MediaSkillSession("one", "Player A", "paused"), MediaSkillSession("two", "Player B", "paused"))
        assertEquals("no_session", data(MediaSkills.NOW_PLAYING).getString("state"))
        assertTrue(run(MediaSkills.PAUSE) is MediaSkillOutcome.Choice)
    }

    @Test fun `existing approvals and transport retry semantics remain stable`() {
        val catalog = (SkillCatalogParser.parse(File("src/main/res/raw/nexus_skills.json").readBytes())
            as SkillCatalogParseResult.Valid).catalog
        assertEquals("f27bee1dcd52ce7d8e63a7a6d063a5c4c30c59095219b56af90889bd2791fd99", catalog.operation("get_now_playing")!!.digest)
        assertEquals("6fac1683a5d89b697c619818c94ea8e3427f5279f654abba8dfd7f103513ca79", catalog.operation("pause")!!.digest)
        assertTrue(catalog.operation("resume")!!.deduplicates)
        assertFalse(catalog.operation("next")!!.deduplicates)
        assertFalse(catalog.operation("previous")!!.deduplicates)
    }

    @Test fun `resume excludes zombies but explicit references still reach validation`() {
        val idle = MediaSkillSession("idle", "Player B", "stopped")
        access.available += idle
        access.transportResult = MediaTransportOutcome.ALREADY_AT_TARGET
        assertTrue(data("resume").getBoolean("already_playing"))
        assertEquals(listOf("session-1"), access.targets)
        access.transportResult = MediaTransportOutcome.UNSUPPORTED
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNSUPPORTED_OPERATION),
            run("resume", JSONObject().put("session", "idle")))
        access.available = listOf(idle)
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE), run("resume"))
        assertEquals(listOf("session-1", "idle"), access.targets)
    }

    @Test fun `resume asks before starting another player and transports refresh focus`() {
        for (state in listOf("paused", "stopped")) {
            val idle = MediaSkillSession("idle", "Player B", state, canPlay = true)
            access.available = access.available.take(1) + idle
            assertEquals(2, (run("resume") as MediaSkillOutcome.Choice).choices.size)
        }
        assertTrue(access.targets.isEmpty())
        access.available = access.available.takeLast(1)
        for (op in listOf("resume", "next", "previous")) {
            val phase = if (op == "resume") MediaPlaybackPhase.PLAYING else MediaPlaybackPhase.PAUSED
            access.transportResult = MediaTransportOutcome.Confirmed(phase)
            val focus = data(op).getJSONObject("focus")
            assertEquals("media_session_focus", focus.getString("kind"))
            assertEquals("idle", focus.getString("session"))
            assertEquals("Player B", focus.getString("player"))
            assertEquals(MediaSkills.stateOf(phase), focus.getString("state"))
        }
    }

    @Test fun `Android resume eligibility uses both playback state and advertised actions`() {
        for (state in listOf(null, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR)) {
            assertFalse(AndroidMediaSkillAccess.canPlay(state, PlaybackState.ACTION_PLAY))
        }
        for (state in listOf(PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED)) {
            assertFalse(AndroidMediaSkillAccess.canPlay(state, PlaybackState.ACTION_PAUSE))
            assertTrue(AndroidMediaSkillAccess.canPlay(state, PlaybackState.ACTION_PLAY_PAUSE))
        }
        for (state in listOf(PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING)) {
            assertTrue(AndroidMediaSkillAccess.atTarget("resume", state))
        }
        access.transportResult = MediaTransportOutcome.UNAVAILABLE
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE), run("resume"))
        access.transportResult = MediaTransportOutcome.CANCELLED
        assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.CANCELLED), run("resume"))
    }

    @Test fun `skips prefer playing and require a choice for multiple idle players`() {
        access.available += MediaSkillSession("idle", "Player B", "paused")
        for (command in listOf("next", "previous")) {
            assertEquals("session-1", data(command).getString("session"))
        }
        assertEquals(listOf("next", "previous"), access.commands)
        access.available = access.available.map { it.copy(state = "paused") }
        assertTrue(run("next") is MediaSkillOutcome.Choice)
        assertTrue(run("previous") is MediaSkillOutcome.Choice)
        access.available = access.available.takeLast(1)
        assertEquals("idle", data("previous").getString("session"))
    }

    @Test fun `new transports never retarget or claim unobserved completion`() {
        for (op in listOf("resume", "next", "previous")) {
            val before = access.commands.size
            assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.STALE_REFERENCE), run(op, JSONObject().put("session", "lost")))
            for (cancel in listOf(false, true)) {
                assertEquals(MediaSkillOutcome.Failed(if (cancel) SkillErrorCodes.CANCELLED else SkillErrorCodes.DEADLINE_EXCEEDED),
                    skills.run(op, JSONObject(), { if (cancel) 5000 else 0 }, { cancel }))
            }
            assertEquals(before, access.commands.size)
            access.transportResult = MediaTransportOutcome.UNSUPPORTED
            assertEquals(MediaSkillOutcome.Failed(SkillErrorCodes.UNSUPPORTED_OPERATION), run(op))
            access.transportResult = MediaTransportOutcome.ACCEPTED
            assertEquals(MediaSkillOutcome.Accepted, run(op))
            assertFalse(access.metadataRead)
        }
    }

    @Test fun `only advertised actions and observable track changes count`() {
        assertTrue(AndroidMediaSkillAccess.supports("resume", PlaybackState.ACTION_PLAY))
        assertTrue(AndroidMediaSkillAccess.supports("resume", PlaybackState.ACTION_PLAY_PAUSE))
        assertFalse(AndroidMediaSkillAccess.supports("resume", PlaybackState.ACTION_PAUSE))
        assertTrue(AndroidMediaSkillAccess.supports("next", PlaybackState.ACTION_SKIP_TO_NEXT))
        assertTrue(AndroidMediaSkillAccess.supports("previous", PlaybackState.ACTION_SKIP_TO_PREVIOUS))
        assertFalse(AndroidMediaSkillAccess.supports("previous", PlaybackState.ACTION_SKIP_TO_NEXT))
        assertFalse(AndroidMediaSkillAccess.supports("next", PlaybackState.ACTION_PLAY_PAUSE))
        assertFalse(Track("1", "Song").changedTo(Track("1", "Updated")))
        assertFalse(Track(null, null).changedTo(Track("1", "Song")))
        assertTrue(Track("1", "Song").changedTo(Track("2", "Song")))
        assertTrue(Track(null, "One").changedTo(Track(null, "Two")))
    }
}
