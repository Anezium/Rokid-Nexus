package com.anezium.rokidbus.plugin.meta

import com.anezium.rokidbus.shared.CameraLinkPacket
import com.anezium.rokidbus.shared.CameraLinkPacketFlags
import com.anezium.rokidbus.shared.CameraLinkPacketType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RokidCallVideoFramesTest {
    private val parameters = byteArrayOf(0, 0, 0, 1, 0x67)
    private val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x7f)

    @Test fun startsAndRecoversOnlyOnKeyFramesWithConfig() {
        val frames = RokidCallVideoFrames()
        assertNull(frames.accept(video(1L, key = true)))
        assertNull(frames.accept(config()))
        assertNull(frames.accept(video(2L)))
        val first = requireNotNull(frames.accept(video(3L, key = true)))
        assertArrayEquals(parameters + frame, first.annexB)
        assertEquals(1, first.rotation)
        assertEquals(50_000L, first.intervalMicros)
        assertArrayEquals(frame, requireNotNull(frames.accept(video(4L))).annexB)
        assertNull(frames.accept(video(6L)))
        assertArrayEquals(parameters + frame, requireNotNull(frames.accept(video(7L, key = true))).annexB)
    }

    @Test fun convertsLengthPrefixedFramesAndRejectsTruncation() {
        val frames = RokidCallVideoFrames()
        frames.accept(config())
        val avcc = byteArrayOf(0, 0, 0, 2, 0x65, 0x7f)
        val valid = video(1L, key = true).copy(payload = avcc)
        assertArrayEquals(parameters + frame, requireNotNull(frames.accept(valid)).annexB)
        assertNull(frames.accept(video(2L).copy(payload = avcc.copyOf(5))))
        assertNull(frames.accept(video(3L)))
    }

    @Test fun lengthPrefixIsNotMistakenForAShortStartCode() {
        val frames = RokidCallVideoFrames()
        frames.accept(config())
        val nal = ByteArray(258).apply { this[0] = 0x65 }
        val lengthPrefixed = byteArrayOf(0, 0, 1, 2) + nal
        val first = requireNotNull(frames.accept(video(1L, key = true).copy(payload = lengthPrefixed)))
        assertArrayEquals(parameters + byteArrayOf(0, 0, 0, 1) + nal, first.annexB)
    }

    private fun config() = CameraLinkPacket(
        CameraLinkPacketType.VIDEO_CONFIG,
        meta = """{"mimeType":"video/avc","width":640,"height":480,"rotationDegrees":90,"fps":20}""",
        payload = parameters,
    )

    private fun video(id: Long, key: Boolean = false) = CameraLinkPacket(
        CameraLinkPacketType.VIDEO_FRAME,
        requestId = id,
        flags = if (key) CameraLinkPacketFlags.KEY_FRAME else 0,
        payload = frame,
    )
}
