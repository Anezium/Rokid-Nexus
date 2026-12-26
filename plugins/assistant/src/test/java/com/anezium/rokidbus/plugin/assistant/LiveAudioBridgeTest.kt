package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.*
import org.junit.Test

class LiveAudioBridgeTest {
    private class Playback : LivePlayback, LivePlayback.Stream {
        var time = 0L
        var opened = 0
        var released = 0
        var writes = 0
        var abandoned = 0
        var fail = false
        lateinit var lost: () -> Unit
        lateinit var reroute: () -> Unit
        override var verified = false
        override var head = 0L
        override val route = LiveRoute.EARBUDS_FULL_DUPLEX
        val bridge = LiveAudioBridge(this, { time }, {}, false).apply { resumeAudio() }
        override fun focus(lost: () -> Unit): Boolean { this.lost = lost; return true }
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
        lost()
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
