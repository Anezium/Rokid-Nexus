package com.anezium.rokidbus.phone.debugaudio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class DebugAudioInjectorTest {
    private class FakeSink : DebugAudioSink {
        @Volatile var attached = true
        @Volatile var activeLease = false
        @Volatile var activeVirtualLease = false
        @Volatile var leaseSummary: String? = null
        @Volatile var suppressing = false
        @Volatile var virtualMic = false
        @Volatile var observer: ((Boolean) -> Unit)? = null
        @Volatile var closeAfterFrames: Int? = null

        val frames = CopyOnWriteArrayList<ByteArray>()
        val suppressingDuringFrames = CopyOnWriteArrayList<Boolean>()

        fun setLease(
            active: Boolean,
            virtual: Boolean = false,
            summary: String? = if (active) (if (virtual) "virtual:internal:stt" else "internal:stt") else null,
        ) {
            activeLease = active
            activeVirtualLease = active && virtual
            leaseSummary = summary
            observer?.invoke(active)
        }

        override fun isAttached(): Boolean = attached
        override fun hasActiveAudioLease(): Boolean = activeLease
        override fun hasActiveVirtualMicLease(): Boolean = activeVirtualLease
        override fun activeLeaseSummary(): String? = leaseSummary
        override fun isSuppressingHardwareMic(): Boolean = suppressing
        override fun setSuppressingHardwareMic(enabled: Boolean) {
            suppressing = enabled
        }
        override fun isVirtualMicEnabled(): Boolean = virtualMic
        override fun setVirtualMicEnabled(enabled: Boolean) {
            virtualMic = enabled
        }
        override fun setLeaseObserver(observer: ((Boolean) -> Unit)?) {
            this.observer = observer
        }
        override fun injectPcmFrame(data: ByteArray, offset: Int, length: Int): Boolean {
            if (!activeLease) return false
            val limit = closeAfterFrames
            if (limit != null && frames.size >= limit) {
                activeLease = false
                activeVirtualLease = false
                return false
            }
            suppressingDuringFrames += suppressing
            frames += data.copyOfRange(offset, offset + length)
            return true
        }
    }

    @Test
    fun `streams paced frames suppresses hardware mic during stream and restores after`() {
        val sink = FakeSink().apply { setLease(true) }
        val now = AtomicLong(1_000L)
        val injector = DebugAudioInjector(
            sink = sink,
            clockMs = { now.get() },
            sleepMs = { ms -> now.addAndGet(ms) },
            log = {},
        )
        // 250 ms of 16 kHz mono PCM16LE = 8,000 bytes
        val speech = ByteArray(8_000) { 0x22 }
        val jobId = injector.startJob(
            source = "tts",
            options = DebugAudioOptions(leadSilenceMs = 100L, trailSilenceMs = 200L, frameMs = 100),
        ) { speech }

        val finalStatus = awaitTerminal(injector, jobId)
        assertEquals(DebugAudioState.DONE, finalStatus.state)
        assertFalse(sink.suppressing)
        // 100 ms lead (3200) + 250 ms speech (8000) + 200 ms trail (6400) = 17,600 bytes -> 6 frames (5*3200 + 1600)
        assertEquals(6, finalStatus.framesSent)
        assertEquals(17_600, finalStatus.bytesSent)
        assertEquals(6, sink.frames.size)
        assertTrue(sink.suppressingDuringFrames.all { it })
    }

    @Test
    fun `waits for lease when waitForLease enabled and starts immediately on activation`() {
        val sink = FakeSink()
        val now = AtomicLong(0L)
        val injector = DebugAudioInjector(
            sink = sink,
            clockMs = { now.get() },
            sleepMs = { ms -> now.addAndGet(ms) },
            log = {},
        )
        val jobId = injector.startJob(
            source = "tts",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 0L, waitForLease = true, waitTimeoutMs = 5_000L),
        ) { ByteArray(6_400) { 0x11 } }

        awaitState(injector, DebugAudioState.WAITING_LEASE)
        sink.setLease(true, virtual = false, summary = "local:assistant")

        val done = awaitTerminal(injector, jobId)
        assertEquals(DebugAudioState.DONE, done.state)
        assertEquals(2, done.framesSent)
        assertEquals(6_400, done.bytesSent)
    }

    @Test
    fun `fails cleanly when no active lease and waitForLease is false`() {
        val sink = FakeSink()
        val injector = DebugAudioInjector(sink = sink, clockMs = { 0L }, sleepMs = {}, log = {})
        val jobId = injector.startJob(
            source = "file:a.wav",
            options = DebugAudioOptions(waitForLease = false),
        ) { ByteArray(3_200) { 1 } }

        val err = awaitTerminal(injector, jobId)
        assertEquals(DebugAudioState.ERROR, err.state)
        assertEquals("no_active_audio_lease", err.error)
        assertFalse(sink.suppressing)
    }

    @Test
    fun `stops early with DONE when lease closes during trailing silence and ERROR when mid-speech`() {
        val sinkTrail = FakeSink().apply {
            setLease(true)
            closeAfterFrames = 2
        }
        val nowTrail = AtomicLong(0L)
        val injectorTrail = DebugAudioInjector(
            sink = sinkTrail,
            clockMs = { nowTrail.get() },
            sleepMs = { ms -> nowTrail.addAndGet(ms) },
            log = {},
        )
        val trailJob = injectorTrail.startJob(
            source = "tts",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 1_000L, frameMs = 100),
        ) { ByteArray(3_200) { 0x33 } }

        val trailDone = awaitTerminal(injectorTrail, trailJob)
        assertEquals(DebugAudioState.DONE, trailDone.state)
        assertEquals(2, trailDone.framesSent)
        assertFalse(sinkTrail.suppressing)

        val sinkMidSpeech = FakeSink().apply {
            setLease(true)
            closeAfterFrames = 1
        }
        val nowMid = AtomicLong(0L)
        val injectorMid = DebugAudioInjector(
            sink = sinkMidSpeech,
            clockMs = { nowMid.get() },
            sleepMs = { ms -> nowMid.addAndGet(ms) },
            log = {},
        )
        val midJob = injectorMid.startJob(
            source = "tts",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 0L, frameMs = 100),
        ) { ByteArray(9_600) { 0x33 } } // 3 frames of speech

        val midErr = awaitTerminal(injectorMid, midJob)
        assertEquals(DebugAudioState.ERROR, midErr.state)
        assertEquals("lease_closed_early", midErr.error)
        assertEquals(1, midErr.framesSent)
        assertFalse(sinkMidSpeech.suppressing)
    }

    @Test
    fun `superseding a streaming job immediately releases hardware suppression while new job prepares`() {
        val sink = FakeSink().apply { setLease(true) }
        val job1Streaming = CountDownLatch(1)
        val releaseJob1 = CountDownLatch(1)
        val job2Preparing = CountDownLatch(1)
        val releaseJob2 = CountDownLatch(1)
        val suppressedDuringJob2Prepare = AtomicBoolean(true)

        val injector = DebugAudioInjector(
            sink = sink,
            clockMs = { 0L },
            sleepMs = {
                if (Thread.currentThread().name.endsWith("-1")) {
                    job1Streaming.countDown()
                    releaseJob1.await(2, TimeUnit.SECONDS)
                }
            },
            log = {},
        )

        injector.startJob(
            source = "tts-1",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 0L, frameMs = 100),
        ) { ByteArray(9_600) { 1 } }
        assertTrue(job1Streaming.await(2, TimeUnit.SECONDS))
        assertTrue(sink.suppressing)

        val job2 = injector.startJob(
            source = "tts-2",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 0L, frameMs = 100),
        ) {
            suppressedDuringJob2Prepare.set(sink.suppressing)
            job2Preparing.countDown()
            releaseJob2.await(2, TimeUnit.SECONDS)
            ByteArray(3_200) { 2 }
        }
        releaseJob1.countDown()

        assertTrue(job2Preparing.await(2, TimeUnit.SECONDS))
        assertFalse("hardware mic must not stay muted while job 2 is preparing", suppressedDuringJob2Prepare.get())
        releaseJob2.countDown()

        val done = awaitTerminal(injector, job2)
        assertEquals(DebugAudioState.DONE, done.state)
        assertFalse(sink.suppressing)
    }

    @Test
    fun `virtual mic pumps silence only for virtual leases and never corrupts real cxr leases`() {
        val sink = FakeSink()
        val injector = DebugAudioInjector(
            sink = sink,
            clockMs = { System.nanoTime() / 1_000_000L },
            sleepMs = { Thread.sleep(5L) },
            log = {},
        )
        injector.setVirtualMic(true)

        // Real hardware CXR lease active while virtualMic flag is on -> zero silence frames pumped!
        sink.setLease(active = true, virtual = false, summary = "internal:stt")
        Thread.sleep(60L)
        assertEquals(0, sink.frames.size)

        // Switch to virtual lease -> silence frames pump cleanly.
        sink.setLease(active = true, virtual = true, summary = "virtual:internal:stt")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (sink.frames.size < 2 && System.nanoTime() < deadline) {
            Thread.sleep(5L)
        }
        assertTrue("expected idle silence frames, got ${sink.frames.size}", sink.frames.size >= 2)
        assertTrue(sink.frames.first().all { it == 0.toByte() })

        // Rapid off -> on toggle must restart silence pump cleanly.
        injector.setVirtualMic(false)
        val countBeforeRestart = sink.frames.size
        injector.setVirtualMic(true)
        val restartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (sink.frames.size <= countBeforeRestart && System.nanoTime() < restartDeadline) {
            Thread.sleep(5L)
        }
        assertTrue("expected pump to resume after toggle", sink.frames.size > countBeforeRestart)
        injector.setVirtualMic(false)
        assertFalse(sink.virtualMic)
    }

    private fun awaitState(injector: DebugAudioInjector, target: DebugAudioState) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (injector.status().state == target) return
            Thread.sleep(5L)
        }
        assertEquals(target, injector.status().state)
    }

    private fun awaitTerminal(injector: DebugAudioInjector, jobId: Long): DebugAudioStatus {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val s = injector.status()
            if (s.jobId == jobId && s.state in setOf(DebugAudioState.DONE, DebugAudioState.ERROR, DebugAudioState.CANCELLED)) {
                return s
            }
            Thread.sleep(5L)
        }
        return injector.status()
    }
}
