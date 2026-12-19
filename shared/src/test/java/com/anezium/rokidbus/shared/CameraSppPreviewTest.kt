package com.anezium.rokidbus.shared

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class CameraSppPreviewTest {
    private val config = CameraLinkPacket(
        type = CameraLinkPacketType.VIDEO_CONFIG, meta = "{}", payload = byteArrayOf(1, 2),
    )
    private val frame = CameraLinkPacket(
        type = CameraLinkPacketType.VIDEO_FRAME, requestId = 12L, captureNanos = 123L,
        flags = CameraLinkPacketFlags.KEY_FRAME, payload = byteArrayOf(3, 4),
    )

    @Test
    fun onlyExplicitPullsForTheCurrentSessionMatch() {
        val pull = CameraSppPreview.request("active", "pull")
        assertEquals("pull", CameraSppPreview.pullId(pull, "active"))
        assertNull(CameraSppPreview.pullId(pull, "other"))
        assertNull(CameraSppPreview.pullId(pull.put("mode", "p2p"), "active"))
        assertNull(CameraSppPreview.pullId(CameraSppPreview.request("active", ""), "active"))
    }

    @Test
    fun previewContainsExactlyOneConfigAndOneIndependentFrame() {
        val data = checkNotNull(CameraSppPreview.encode(config, frame))
        val (decodedConfig, decodedFrame) = checkNotNull(CameraSppPreview.decode(data))
        assertEquals(config.meta, decodedConfig.meta)
        assertArrayEquals(config.payload, decodedConfig.payload)
        assertEquals(frame.requestId, decodedFrame.requestId)
        assertEquals(frame.captureNanos, decodedFrame.captureNanos)
        assertArrayEquals(frame.payload, decodedFrame.payload)
        assertNull(CameraSppPreview.decode(data.copyOf(data.size - 1)))
        assertNull(CameraSppPreview.decode(data + byteArrayOf(0)))
        val predicted = frame.copy(flags = 0)
        assertNull(CameraSppPreview.encode(config, predicted))
        val invalid = ByteArrayOutputStream()
        CameraLinkProtocol.write(invalid, config)
        CameraLinkProtocol.write(invalid, predicted)
        assertNull(CameraSppPreview.decode(invalid.toByteArray()))
    }

    @Test
    fun oneSppChunkIncludesBothHeadersAndMetadata() {
        val limit = FrozenImageChunkContract.CHUNK_BYTES
        val overhead = 2 * CameraLinkProtocol.HEADER_BYTES + config.meta.length + config.payload.size
        val exact = frame.copy(payload = ByteArray(limit - overhead))
        assertEquals(limit, CameraSppPreview.encode(config, exact)?.size)
        assertNull(CameraSppPreview.encode(config, frame.copy(payload = ByteArray(limit - overhead + 1))))
        assertNull(CameraSppPreview.decode(ByteArray(limit + 1)))
    }
}
