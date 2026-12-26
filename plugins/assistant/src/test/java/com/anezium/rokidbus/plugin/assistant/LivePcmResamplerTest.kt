package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.*
import org.junit.Test

class LivePcmResamplerTest {
    @Test fun signedLittleEndianAndPacketBoundary() {
        val input = byteArrayOf(-3, -1, 0, 0, 3, 0)
        val whole = LivePcmResampler().convert(input)
        assertArrayEquals(byteArrayOf(-3, -1, -1, -1, 1, 0), whole)
        val stream = LivePcmResampler()
        assertArrayEquals(whole, stream.convert(input.copyOf(2)) + stream.convert(input.copyOfRange(2, 6)))
        assertEquals(48000, stream.convert(ByteArray(32000)).size)
    }
}
