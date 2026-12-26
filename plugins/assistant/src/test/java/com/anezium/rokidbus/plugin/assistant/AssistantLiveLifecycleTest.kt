package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusAudioCallbacks
import com.anezium.rokidbus.client.plugin.NexusAudioFormat
import com.anezium.rokidbus.client.plugin.NexusAudioStopReason
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageRequestReason
import com.anezium.rokidbus.client.plugin.NexusPin
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.PageBody
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AssistantLiveLifecycleTest {
    @Test fun visibilityResumesAndFinalPageWaitsWhileCovered() {
        val pages = mutableListOf<NexusPage.Content>()
        val publisher = LivePagePublisher<String> { request, page ->
            assertEquals("lease", request)
            pages.add(page)
        }
        val hud = LiveHud()
        val status = LiveStatus(LiveState.LISTENING, LiveRoute.NO_PRIVATE_OUTPUT, false, true)
        publisher.open("lease", NexusPageRequestReason.OPEN, 1, 0, LIVE_PAGE)
        repeat(2) {
            publisher.visibility(true) { hud.page(status) }
            publisher.visibility(false) { error("covered") }
            publisher.publish(hud.page(status))
        }
        assertEquals(2, pages.size)
        publisher.end(hud.page(null))
        publisher.visibility(true) { error("ended") }
        publisher.visibility(true) { error("ended") }
        assertEquals(3, pages.size)
        assertTrue(pages.last().live)
        assertEquals("Live ended", (pages.last().body as PageBody.Conversation).caption)
        publisher.close()
        assertNull(publisher.request)
    }

    @Test fun refreshPreservesOnlyTheSameVisibleFrameAndPublishesTheFinalRevision() {
        val sent = mutableListOf<String>()
        val publisher = LivePagePublisher<String> { request, _ -> sent.add(request) }
        val hud = LiveHud()
        val open = NexusPageRequestReason.OPEN
        val refresh = NexusPageRequestReason.REFRESH
        publisher.open("a", open, 1, 0, LIVE_PAGE)
        publisher.visibility(true) { null }
        publisher.open("b", refresh, 1, 0, LIVE_PAGE)
        publisher.publish(hud.page(LiveStatus(LiveState.SPEAKING, LiveRoute.GLASSES_HALF_DUPLEX, false, true)))
        publisher.end(hud.page(null))
        assertEquals(listOf("b", "b"), sent)
        publisher.close()
        var called = false
        publisher.visibility(true) { called = true; null }
        assertTrue(called)
        publisher.open("c", open, 1, 0, LIVE_PAGE)
        publisher.visibility(true) { null }
        publisher.open("d", refresh, 1, 0, ASSISTANT_MAIN_PAGE)
        assertFalse(publisher.livePageVisible)
        publisher.visibility(true) { null }
        publisher.open("e", refresh, 1, 1, ASSISTANT_MAIN_PAGE)
        assertFalse(publisher.livePageVisible)
        publisher.visibility(true) { null }
        publisher.open("f", refresh, 2, 1, ASSISTANT_MAIN_PAGE)
        assertFalse(publisher.livePageVisible)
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
