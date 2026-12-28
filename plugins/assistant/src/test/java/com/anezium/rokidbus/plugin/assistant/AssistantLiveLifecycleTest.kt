package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusAudioCallbacks
import com.anezium.rokidbus.client.plugin.NexusAudioFormat
import com.anezium.rokidbus.client.plugin.NexusAudioStopReason
import com.anezium.rokidbus.client.plugin.NexusPin
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.PageBody
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AssistantLiveLifecycleTest {
    @Test fun coveredLiveFrameKeepsItsFinalTranscriptUntilItIsClosed() {
        val pages = AssistantPageState<String> { 10L }
        val key = AssistantPageState.Key(1, 0, LIVE_PAGE)
        val frame = pages.open(key, "a", false)
        val hud = LiveHud()
        hud.add(false, "Goodbye")
        pages.visibility(key, true, 500)
        pages.visibility(key, false, null)
        pages.update({ it.ended = hud.page(null); true }) { error("covered") }
        val visible = pages.visibility(key, true, 500)!!
        assertSame(frame, visible)
        assertTrue(visible.dirty)
        val body = visible.ended!!.body as PageBody.Conversation
        assertEquals("Live ended", body.caption)
        assertEquals("Goodbye", body.messages.single().text)
        assertNull(body.composer)
        pages.close(key)
        assertNull(pages.visible(key))
    }

    @Test fun refreshPreservesOnlyTheSameVisibleFrameAndExpiryEndsSuppression() {
        var clock = 0L
        val pages = AssistantPageState<String> { clock }
        val key = AssistantPageState.Key(1, 1, "assistant:thread:older")
        pages.open(key, "a", false)
        pages.visibility(key, true, 100)
        assertTrue(pages.reading("older"))
        assertFalse(pages.reading("other"))
        pages.open(key, "b", true)
        assertEquals("b", pages.visible(key)?.request)
        clock = 100
        assertFalse(pages.reading("older"))
        pages.visibility(key, true, 100)
        pages.open(key.copy(page = LIVE_PAGE), "c", true)
        assertFalse(pages.reading("older"))
        assertNull(pages.visible(key))
        assertEquals(51, pages.next(50))
        assertEquals(52, pages.next(1))
    }

    @Test fun failedHoldPreservesTapAndTaskAlertsUntilLiveOwnsTheSession() {
        val events = mutableListOf<String>()
        fun start(held: Boolean) = beginLiveSession(
            hold = { events += "hold"; held },
            attach = { events += "attach"; "live" },
            opened = { events += "opened" },
        )
        assertNull(start(false))
        assertEquals(listOf("hold"), events)
        events.clear()
        assertEquals("live", start(true))
        assertEquals(listOf("hold", "attach", "opened"), events)
    }

    @Test fun endingAfterDetachedReopenHidesTheReacquiredSurfaceBeforeSessionCleanup() {
        val events = mutableListOf<String>()
        fun end(open: Boolean, surface: String?) = endLiveSession(open, surface,
            { events.add("reacquire"); "main" }, { events.add("hide $it") }, { events.add("closed") })
        end(true, null)
        assertEquals(listOf("reacquire", "hide main", "closed"), events)
        events.clear()
        end(true, "existing")
        end(false, null)
        assertEquals(listOf("hide existing", "closed", "closed"), events)
    }

    private class Owner : NexusAudioCallbacks {
        var started = false
        var stopped = false
        override fun onAudioStarted(format: NexusAudioFormat) { started = true }
        override fun onAudioFrame(pcm: ByteArray, seq: Long, elapsedRealtimeMs: Long) = Unit
        override fun onAudioStopped(reason: NexusAudioStopReason) { stopped = true }
    }

    @Test fun pendingGrantTransfersToRetryOrReleasesWithoutAnOwner() {
        var requests = 0
        var releases = 0
        val format = NexusAudioFormat(16000, 1, "pcm16le")
        lateinit var lease: AssistantAudioLease
        lease = AssistantAudioLease({ requests++; NexusSdkResult.SENT }, {
            releases++
            lease.onAudioStopped(NexusAudioStopReason.RELEASED)
        })
        val first = Owner()
        val retry = Owner()
        lease.start(first)
        lease.stop(first)
        assertEquals(NexusSdkResult.SENT, lease.start(retry))
        assertEquals(1, requests)
        lease.onAudioStarted(format)
        assertFalse(first.started)
        assertTrue(retry.started)
        lease.stop(retry)
        assertTrue(retry.stopped)
        lease.start(first)
        lease.stop(first)
        lease.onAudioStarted(format)
        assertEquals(2, releases)
        assertFalse(first.started)
        assertNull(liveMicrophoneError(NexusAudioStopReason.RELEASED))
        assertNull(liveMicrophoneError(NexusAudioStopReason.REVOKED))
        assertNotNull(liveMicrophoneError(NexusAudioStopReason.DENIED_BUSY))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun micAndCameraShareOneRateLimitedPinBeforeCapture() = runTest {
        val pins = mutableListOf<NexusPin?>()
        val cue = LivePrivacyCue({ testScheduler.currentTime }, pins::add)
        cue.microphone(true)
        assertEquals("MIC", pins.single()?.title)
        assertEquals(5000L, pins.single()?.ttlMs)
        assertTrue(cue.camera(NexusPin("CAM", ttlMs = 9000)))
        assertTrue(cue.beforeCapture())
        assertEquals(650L, testScheduler.currentTime)
        assertEquals("MIC · CAM", pins.last()?.title)
        assertEquals(9000L, pins.last()?.ttlMs)
        cue.camera(null)
        cue.microphone(false)
        assertNull(pins.last())
    }

    @Test fun modelIdIsPrintableAsciiOrEmptyForDefault() {
        assertEquals("models/live-2.0", normalizedLiveModel("  models/live-2.0\n"))
        assertEquals("", normalizedLiveModel("   "))
        assertNull(normalizedLiveModel("two words"))
        assertTrue(validLiveModel(""))
        assertTrue(validLiveModel("models/live-2.0"))
        listOf("two words", "a\tb", "x\n", "é", "x".repeat(129)).forEach { assertFalse(validLiveModel(it)) }
    }
}
