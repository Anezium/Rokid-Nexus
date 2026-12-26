package com.anezium.rokidbus.plugin.assistant

import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test

class LiveAudioBridgeTest {
    internal class Playback(changed: () -> Unit = {}) : LivePlayback, LivePlayback.Stream {
        var time = 0L
        var opened = 0
        var released = 0
        var writes = 0
        var abandoned = 0
        var fail = false
        var flushes = 0
        var gain = 1f
        var paused = false
        override var paddingFrames = 0
        lateinit var focusChange: (Int) -> Unit
        override fun volume(value: Float) { gain = value }
        override fun pause(paused: Boolean) { this.paused = paused }
        override fun flush() { check(!fail); flushes++; head = 0 }
        lateinit var reroute: () -> Unit
        override var verified = false
        override var head = 0L
        override var route = LiveRoute.EARBUDS_FULL_DUPLEX
        val bridge = LiveAudioBridge(this, { time }, changed, false).apply { resumeAudio() }
        override fun focus(change: (Int) -> Unit): Boolean { focusChange = change; return true }
        override fun abandon() { abandoned++ }
        override fun open(rerouted: () -> Unit): LivePlayback.Stream {
            opened++
            reroute = rerouted
            return this
        }
        override fun post(callback: () -> Unit) = callback()
        override fun release() { released++ }
        override fun write(bytes: ByteArray, offset: Int, size: Int): Int {
            check(!fail)
            writes += size
            return size
        }
    }

    @Test fun verifiedFlushKeepsAdmissionAndClearsOverflowAndFallbacks() {
        var changes = 0
        with(Playback { changes++ }) {
            verified = true
            bridge.pump()
            assertTrue(bridge.play(ByteArray(960)))
            bridge.finishResponse { fail("flushed reply") }
            assertFalse(bridge.play(ByteArray(1_440_000)))
            bridge.flush()
            assertFalse(bridge.draining)
            assertEquals(1, changes)
            assertEquals(1, flushes)
            assertEquals(0, released)
            assertEquals(route, bridge.route)
            assertTrue(bridge.play(ByteArray(2)))
            bridge.pump()
            assertEquals(2, writes)
            fail = true
            bridge.flush()
            assertEquals(1, released)
            assertEquals(LiveRoute.NO_PRIVATE_OUTPUT, bridge.route)
        }
    }

    @Test fun shortReplyPrimesLegacyTrackAndSilenceDoesNotCountAsHeardSpeech() = with(Playback()) {
        route = LiveRoute.GLASSES_HALF_DUPLEX
        paddingFrames = 480
        verified = true
        bridge.pump()
        bridge.play(ByteArray(48))
        bridge.finishResponse(null)
        assertFalse(bridge.microphoneAllowed())
        repeat(2) { bridge.pump() }
        assertEquals(1008, writes)
        head = 504
        bridge.pump()
        assertFalse(bridge.draining)
        assertEquals(1L, bridge.playedMs)
        assertFalse(bridge.microphoneAllowed())
        time += 501
        assertTrue(bridge.microphoneAllowed())
        bridge.play(ByteArray(96))
        head += 24
        assertEquals(1L, bridge.playedMs)
    }

    @Test fun duckAndTransientLossRetainFocusAndResumeTheSameTrack() = with(Playback()) {
        verified = true
        bridge.pump()
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(0.25f, gain)
        assertTrue(bridge.microphoneAllowed())
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, gain)
        bridge.play(ByteArray(960))
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        bridge.pump()
        assertTrue(paused && bridge.transientLoss)
        assertEquals(0, writes)
        assertFalse(bridge.microphoneAllowed())
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        bridge.pump()
        assertFalse(paused || bridge.focusLost || bridge.transientLoss)
        assertTrue(bridge.microphoneAllowed())
        assertEquals(960, writes)
        assertEquals(0, abandoned)
        assertEquals(1, opened)
    }

    @Test fun delayedAdmissionTimeoutAndWriterRecovery() = with(Playback()) {
        bridge.pump()
        time = 2300
        bridge.pump()
        assertFalse(bridge.play(ByteArray(2)))
        assertEquals(0, released)
        time = 2500
        bridge.pump()
        assertEquals(1, released)
        time = 3000
        bridge.pump()
        verified = true
        time += 200
        bridge.pump()
        assertEquals(2, opened)
        assertTrue(bridge.play(ByteArray(2)))
        fail = true
        bridge.pump()
        assertEquals(LiveRoute.NO_PRIVATE_OUTPUT, bridge.route)
        fail = false
        time += 500
        bridge.pump()
        assertTrue(bridge.play(ByteArray(2)))
        bridge.pump()
        assertEquals(2, writes)
    }

    @Test fun burstOverflowPreservesQueuedPrefixUntilResponseBoundary() = with(Playback()) {
        verified = true
        bridge.pump()
        repeat(1500) { assertTrue(bridge.play(ByteArray(960))) }
        assertFalse(bridge.play(ByteArray(2)))
        bridge.pump()
        assertFalse(bridge.play(ByteArray(2)))
        assertEquals(0, released)
        bridge.finishResponse(null)
        assertTrue(bridge.play(ByteArray(2)))
        repeat(1500) { bridge.pump() }
        assertEquals(1_440_002, writes)
    }

    @Test fun measureHeardFramesAndReportOnlyLostDrainingReplies() = with(Playback()) {
        verified = true
        bridge.pump()
        assertTrue(bridge.play(ByteArray(960)))
        bridge.pump()
        head = 480
        assertEquals(20L, bridge.playedMs)
        var lostReplies = 0
        bridge.finishResponse { lostReplies++ }
        assertTrue(bridge.play(ByteArray(960)))
        bridge.pump()
        head += 240
        assertEquals(10L, bridge.playedMs)
        bridge.finishResponse { lostReplies++ }
        verified = false
        reroute()
        assertEquals(1, lostReplies)
        assertFalse(bridge.play(ByteArray(2)))
    }

    @Test fun focusLossBlocksMicrophoneAndPlaybackUntilExplicitResume() = with(Playback()) {
        verified = true
        bridge.pump()
        assertTrue(bridge.microphoneAllowed())
        focusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(bridge.microphoneAllowed())
        assertFalse(bridge.play(ByteArray(2)))
        assertTrue(bridge.focusLost)
        assertEquals(1, abandoned)
        assertTrue(bridge.resumeAudio())
        bridge.pump()
        assertTrue(bridge.play(ByteArray(2)))
        bridge.close()
        assertEquals(2, abandoned)
    }
}
