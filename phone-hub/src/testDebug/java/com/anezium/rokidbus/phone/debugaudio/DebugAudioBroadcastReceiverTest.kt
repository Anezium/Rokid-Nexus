package com.anezium.rokidbus.phone.debugaudio

import android.app.Activity
import android.content.Intent
import com.anezium.rokidbus.phone.DebugAudioBridge
import com.anezium.rokidbus.phone.DebugAudioHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class DebugAudioBroadcastReceiverTest {
    private val context = RuntimeEnvironment.getApplication()
    private val receivedFrames = CopyOnWriteArrayList<ByteArray>()
    private var leaseActive = false
    private var virtualLeaseActive = false

    private val fakeHost = object : DebugAudioHost {
        override fun hasActiveAudioLease(): Boolean = leaseActive
        override fun hasActiveVirtualMicLease(): Boolean = leaseActive && virtualLeaseActive
        override fun activeLeaseSummary(): String? = when {
            !leaseActive -> null
            virtualLeaseActive -> "virtual:internal:stt"
            else -> "internal:stt"
        }
        override fun injectPcmFrame(data: ByteArray, offset: Int, length: Int): Boolean {
            if (!leaseActive) return false
            receivedFrames += data.copyOfRange(offset, offset + length)
            return true
        }
    }

    @Before
    fun setUp() {
        receivedFrames.clear()
        leaseActive = false
        virtualLeaseActive = false
        DebugAudioBridge.attach(fakeHost)
        DebugAudioRuntime.injector.setVirtualMic(false)
        DebugAudioRuntime.injector.stop()
    }

    @After
    fun tearDown() {
        DebugAudioRuntime.injector.stop()
        DebugAudioRuntime.injector.setVirtualMic(false)
        DebugAudioBridge.detach(fakeHost)
    }

    @Test
    fun `status and virtual mic modes return ok json synchronously and survive unordered broadcasts`() {
        val receiver = DebugAudioBroadcastReceiver()
        val statusIntent = Intent(DebugAudioBroadcastReceiver.ACTION)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_MODE, DebugAudioBroadcastReceiver.MODE_STATUS)
        receiver.onReceive(context, statusIntent)

        val (statusCode, json) = receiver.handle(context, statusIntent)
        assertEquals(Activity.RESULT_OK, statusCode)
        assertTrue(json.getBoolean("ok"))
        assertTrue(json.getJSONObject("status").getBoolean("hubAttached"))

        val vmOn = Intent(DebugAudioBroadcastReceiver.ACTION)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_MODE, DebugAudioBroadcastReceiver.MODE_VIRTUAL_MIC_ON)
        val (vmOnCode, _) = receiver.handle(context, vmOn)
        assertEquals(Activity.RESULT_OK, vmOnCode)
        assertTrue(DebugAudioBridge.isVirtualMicEnabled())

        val vmOff = Intent(DebugAudioBroadcastReceiver.ACTION)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_MODE, DebugAudioBroadcastReceiver.MODE_VIRTUAL_MIC_OFF)
        val (vmOffCode, _) = receiver.handle(context, vmOff)
        assertEquals(Activity.RESULT_OK, vmOffCode)
        assertFalse(DebugAudioBridge.isVirtualMicEnabled())
    }

    @Test
    fun `rejects path traversal outside drop dir invalid sample rate mistyped extras and blank tts text`() {
        val receiver = DebugAudioBroadcastReceiver()

        val traversal = Intent(DebugAudioBroadcastReceiver.ACTION)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_MODE, DebugAudioBroadcastReceiver.MODE_FILE)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_FILE, "../secret.wav")
        val (traversalCode, traversalJson) = receiver.handle(context, traversal)
        assertEquals(Activity.RESULT_CANCELED, traversalCode)
        assertFalse(traversalJson.getBoolean("ok"))

        val outsideFile = File(context.filesDir, "private.wav").apply { writeBytes(minimal16kMonoWav(160)) }
        try {
            val outsideIntent = Intent(DebugAudioBroadcastReceiver.ACTION)
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_MODE, DebugAudioBroadcastReceiver.MODE_FILE)
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_PATH, outsideFile.absolutePath)
            val (outsideCode, outsideJson) = receiver.handle(context, outsideIntent)
            assertEquals(Activity.RESULT_CANCELED, outsideCode)
            assertFalse(outsideJson.getBoolean("ok"))
        } finally {
            outsideFile.delete()
        }

        val blankTts = Intent(DebugAudioBroadcastReceiver.ACTION)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_MODE, DebugAudioBroadcastReceiver.MODE_TTS)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_TEXT, "   ")
        val (blankCode, blankJson) = receiver.handle(context, blankTts)
        assertEquals(Activity.RESULT_CANCELED, blankCode)
        assertFalse(blankJson.getBoolean("ok"))

        val mistypedExtra = Intent(DebugAudioBroadcastReceiver.ACTION)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_MODE, DebugAudioBroadcastReceiver.MODE_TTS)
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_TEXT, "hello")
            .putExtra(DebugAudioBroadcastReceiver.EXTRA_FRAME_MS, true)
        val (mistypedCode, mistypedJson) = receiver.handle(context, mistypedExtra)
        assertEquals(Activity.RESULT_CANCELED, mistypedCode)
        assertFalse(mistypedJson.getBoolean("ok"))
    }

    @Test
    fun `injects wav file including double-dot filename from drop directory and validates sample rate`() {
        leaseActive = true
        val dropDir = DebugAudioBroadcastReceiver.defaultDropDir(context).apply { mkdirs() }
        val wavFile = File(dropDir, "clip..1.wav")
        try {
            wavFile.writeBytes(minimal16kMonoWav(samples = 1_600)) // 100 ms = 3,200 bytes

            val receiver = DebugAudioBroadcastReceiver()
            val badRate = Intent(DebugAudioBroadcastReceiver.ACTION)
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_FILE, "clip..1.wav")
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_SAMPLE_RATE, 999_999)
            val (badCode, badJson) = receiver.handle(context, badRate)
            assertEquals(Activity.RESULT_CANCELED, badCode)
            assertFalse(badJson.getBoolean("ok"))

            val intent = Intent(DebugAudioBroadcastReceiver.ACTION)
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_FILE, "clip..1.wav")
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_LEAD_SILENCE_MS, 0L)
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_TRAIL_SILENCE_MS, 0L)
                .putExtra(DebugAudioBroadcastReceiver.EXTRA_WAIT_FOR_LEASE, false)
            val (code, response) = receiver.handle(context, intent)

            assertEquals(Activity.RESULT_OK, code)
            assertTrue(response.getBoolean("ok"))
            val jobId = response.getLong("jobId")

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline) {
                val status = DebugAudioRuntime.injector.status()
                if (status.jobId == jobId && status.state == DebugAudioState.DONE) break
                Thread.sleep(10L)
            }
            val finalStatus = DebugAudioRuntime.injector.status()
            assertEquals(DebugAudioState.DONE, finalStatus.state)
            assertEquals(1, finalStatus.framesSent)
            assertEquals(3_200, receivedFrames.sumOf { it.size })
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `debug receiver is dump-protected in debug manifest and absent from main manifest`() {
        val debugManifest = File("src/debug/AndroidManifest.xml").readText()
        val mainManifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(debugManifest.contains("DebugAudioBroadcastReceiver"))
        assertTrue(debugManifest.contains("android.permission.DUMP"))
        assertFalse(mainManifest.contains("DebugAudioBroadcastReceiver"))
    }

    private fun minimal16kMonoWav(samples: Int): ByteArray {
        val pcm = ByteArray(samples * 2) { 0x10 }
        val body = ByteArrayOutputStream().apply {
            write("WAVE".toByteArray(Charsets.US_ASCII))
            write("fmt ".toByteArray(Charsets.US_ASCII))
            write(intLe(16))
            write(
                ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putShort(1)
                    putShort(1)
                    putInt(16_000)
                    putInt(32_000)
                    putShort(2)
                    putShort(16)
                }.array(),
            )
            write("data".toByteArray(Charsets.US_ASCII))
            write(intLe(pcm.size))
            write(pcm)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            write(intLe(body.size))
            write(body)
        }.toByteArray()
    }

    private fun intLe(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
