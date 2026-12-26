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
        @Volatile var leaseSummary: String? = null
        @Volatile var suppressing = false
        @Volatile var virtualMic = false
        @Volatile var observer: ((Boolean) -> Unit)? = null
        @Volatile var closeAfterFrames: Int? = null

        val frames = CopyOnWriteArrayList<ByteArray>()
        val suppressingDuringFrames = CopyOnWriteArrayList<Boolean>()

        fun setLease(active: Boolean, summary: String? = if (active) "internal:stt" else null) {
            activeLease = active
            leaseSummary = summary
            observer?.invoke(active)
        }

        override fun isAttached(): Boolean = attached
        override fun hasActiveAudioLease(): Boolean = activeLease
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
        sink.setLease(true, "local:assistant")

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
    fun `stops early without error when lease closes during trailing silence`() {
        val sink = FakeSink().apply {
            setLease(true)
            closeAfterFrames = 2
        }
        val now = AtomicLong(0L)
        val injector = DebugAudioInjector(
            sink = sink,
            clockMs = { now.get() },
            sleepMs = { ms -> now.addAndGet(ms) },
            log = {},
        )
        val jobId = injector.startJob(
            source = "tts",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 1_000L, frameMs = 100),
        ) { ByteArray(3_200) { 0x33 } }

        val done = awaitTerminal(injector, jobId)
        assertEquals(DebugAudioState.DONE, done.state)
        assertEquals(2, done.framesSent)
        assertFalse(sink.suppressing)
    }

    @Test
    fun `superseding job cancels previous without clearing new job hardware suppression`() {
        val sink = FakeSink().apply { setLease(true) }
        val job1Entered = CountDownLatch(1)
        val releaseJob1 = CountDownLatch(1)
        val job2Entered = CountDownLatch(1)
        val releaseJob2 = CountDownLatch(1)
        val sawSuppressionDuringJob2 = AtomicBoolean(false)

        val injector = DebugAudioInjector(
            sink = sink,
            clockMs = { 0L },
            sleepMs = {
                if (Thread.currentThread().name.endsWith("-2")) {
                    sawSuppressionDuringJob2.set(sink.suppressing)
                    job2Entered.countDown()
                    releaseJob2.await(2, TimeUnit.SECONDS)
                }
            },
            log = {},
        )

        injector.startJob(
            source = "tts-1",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 0L),
        ) { isCancelled ->
            job1Entered.countDown()
            while (!isCancelled() && !releaseJob1.await(10, TimeUnit.MILLISECONDS)) {
                // wait for cancellation
            }
            ByteArray(3_200) { 1 }
        }
        assertTrue(job1Entered.await(2, TimeUnit.SECONDS))

        val job2 = injector.startJob(
            source = "tts-2",
            options = DebugAudioOptions(leadSilenceMs = 0L, trailSilenceMs = 0L, frameMs = 100),
        ) { ByteArray(6_400) { 2 } }
        releaseJob1.countDown()

        assertTrue(job2Entered.await(2, TimeUnit.SECONDS))
        releaseJob2.countDown()
        val done = awaitTerminal(injector, job2)
        assertEquals(DebugAudioState.DONE, done.state)
        assertTrue(sawSuppressionDuringJob2.get())
        assertFalse(sink.suppressing)
    }

    @Test
    fun `virtual mic pumps idle silence frames when lease active and stops when disabled`() {
        val sink = FakeSink()
        val injector = DebugAudioInjector(
            sink = sink,
            clockMs = { System.nanoTime() / 1_000_000L },
            sleepMs = { Thread.sleep(5L) },
            log = {},
        )
        injector.setVirtualMic(true)
        sink.setLease(true, "internal:stt")

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (sink.frames.size < 2 && System.nanoTime() < deadline) {
            Thread.sleep(5L)
        }
        assertTrue("expected idle silence frames, got ${sink.frames.size}", sink.frames.size >= 2)
        assertTrue(sink.frames.first().all { it == 0.toByte() })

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
