package com.anezium.rokidbus.shared

import com.anezium.rokidbus.shared.VisionStreamContract as V
import org.junit.Assert.*
import org.junit.Test

class VisionStreamContractTest {
    @Test fun startBoundsRejectInsteadOfClamping() {
        for (i in listOf(1000L, 2000L, 5000L)) for (d in listOf(15000L, 60000L, 120000L)) {
            val request = V.Start("abc-123", i, d)
            assertEquals(request, V.start(request.json()))
        }
        val p = V.Start("id").json()
        for (bad in listOf(999, 5001, 2000.1, "2000")) assertNull(V.start(p.put("intervalMs", bad)))
        for (bad in listOf(14999, 120001)) assertNull(V.start(V.Start("id").json().put("maxDurationMs", bad)))
        for (bad in listOf("", "/", "a".repeat(65), 1)) assertNull(V.id(p.put("sessionId", bad)))
    }

    @Test fun negotiatedBitIsAbsentOnLegacyHubs() {
        val contract = PhoneHubCapabilitiesContract
        val current = contract.create(BusCapabilityBits.GLASSES_VISION_STREAM, null)
        assertTrue(contract.supportsVisionStream(contract.parse(contract.toJson(current)).features))
        assertFalse(contract.supportsVisionStream(contract.parse(org.json.JSONObject()).features))
    }

    @Test fun statesAndFrames() {
        for (reason in V.Reason.entries + listOf(null)) {
            val state = V.State("id", reason)
            assertEquals(state, V.state(state.json()))
        }
        assertNull(V.state(V.State("id").json().put("state", "stopped")))
        val f = V.Frame("id", 1, 640, 480, 0)
        assertEquals(f, V.frame(f.json(), 98304))
        for (size in listOf(0, 98305)) assertNull(V.frame(f.json(), size))
        for ((key, value) in mapOf("width" to 641, "height" to 0, "seq" to -1,
            "elapsedRealtimeMs" to -1, "mimeType" to "image/png")) {
            assertNull(V.frame(f.json().put(key, value), 1))
        }
    }
}
