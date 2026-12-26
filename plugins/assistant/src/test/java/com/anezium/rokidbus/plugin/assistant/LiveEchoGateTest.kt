package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.*
import org.junit.Test

class LiveEchoGateTest {
    @Test fun hangoverOnlyOnGlasses() {
        val gate = LiveEchoGate()
        val glasses = LiveRoute.GLASSES_HALF_DUPLEX
        assertFalse(gate.allow(glasses, true, 10))
        assertTrue(gate.allow(LiveRoute.EARBUDS_FULL_DUPLEX, true, 11))
        assertTrue(gate.allow(glasses, false, 12))
        assertFalse(gate.allow(glasses, true, 79))
        assertFalse(gate.allow(glasses, false, 80))
        assertFalse(gate.allow(glasses, false, 579))
        assertTrue(gate.allow(glasses, false, 580))
    }
}
