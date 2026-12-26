package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusActivityActivation
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageSurfaceAction
import com.anezium.rokidbus.shared.PageSurfaceValidationResult
import com.anezium.rokidbus.shared.PageTarget
import com.anezium.rokidbus.shared.PageTemplateContract
import org.junit.Assert.*
import org.junit.Test

class LiveHudTest {
    @Test fun tapEntryAndVoiceInstructionsAreExplicit() {
        assertEquals(listOf("Ask once", "Go Live"),
            assistantEntryPage(0, VoiceMode.TAP, true).actions.map { it.label })
        assertTrue(liveInstructions("", emptyList()).contains("end_live"))
    }

    private fun checkPage(page: NexusPage.Content, version: Int) {
        val decoded = PageTemplateContract.decode(page.body.template, PageTemplateContract.encode(page.body).toString(),
            page.actions.map { PageSurfaceAction(it.id, it.label, it.kind.wireValue, it.confirm) }, "assistant", version)
        assertTrue(decoded.toString(), decoded is PageSurfaceValidationResult.Valid)
        assertEquals(page.actions.map { PageTarget.Action(it.id) }, page.body.items.map { it.target })
    }

    @Test fun applicationsAndTranscriptWorkAcrossLauncherVersions() {
        val hud = LiveHud()
        val status = LiveStatus(LiveState.LISTENING, LiveRoute.NO_PRIVATE_OUTPUT, false, true)
        val card = hud.activity(status, null)
        assertEquals(NexusActivityActivation.COMMANDS, card.activation)
        assertEquals("Live · Listening", card.headline)
        assertEquals(status.route.title, card.wholeSecondary)
        assertEquals(listOf("Mute", "Photo", "End"), card.actions.map { it.label })
        val streaming = hud.activity(status.copy(supportsStream = true, cameraSeconds = 54), null)
        assertEquals("CAM 0:54", streaming.wholeSecondary)
        val capturing = hud.activity(status.copy(capturingPhoto = true), null)
        assertEquals("Listening · Photo…", capturing.secondary)
        assertEquals("Photo…", capturing.wholeSecondary)
        assertEquals("Listening · Photo… · ${status.route.title}",
            (hud.page(status.copy(capturingPhoto = true)).body as PageBody.Conversation).caption)
        assertEquals("controls stay put", card.actions, capturing.actions)
        assertEquals(listOf("Mute", "End"), hud.activity(status.copy(visionEnabled = false), null).actions.map { it.label })
        hud.add(false, "Hello")
        assertEquals("CAM 0:54 · Hello", hud.activity(status.copy(supportsStream = true, cameraSeconds = 54), null).wholeSecondary)
        for (version in 0..1) {
            for (mode in VoiceMode.entries) {
                val entry = assistantEntryPage(1, mode, configured = true)
                checkPage(entry, version)
                assertEquals(setOf("ask", "go-live"), entry.actions.map { it.id }.toSet())
                checkPage(assistantEntryPage(1, mode), version)
            }
            val page = hud.page(status, interactive = version > 0, supportsTools = false)
            checkPage(page, version)
            if (version == 0) {
                assertTrue((page.body as PageBody.Document).segments.last().text.contains("Hello"))
                assertEquals(card.actions.map { it.id }, page.actions.map { it.id })
            } else {
                assertTrue(page.body is PageBody.Conversation)
                assertTrue(page.actions.isEmpty())
            }
            val ended = hud.page(null, interactive = version > 0)
            checkPage(ended, version)
            assertTrue(ended.live && ended.revision > page.revision)
            assertTrue(PageTemplateContract.encode(ended.body).toString().contains("Live ended"))
        }
    }
}
