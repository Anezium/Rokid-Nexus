package com.anezium.rokidbus.phone

import com.anezium.rokidbus.shared.VisionStreamContract as V
import org.junit.Assert.*
import org.junit.Test

class VisionStreamArbitratorTest {
    private val gate = VisionStreamArbitrator<Any>()
    private val owner = Any()
    private val lease = VisionStreamArbitrator.Lease(owner, V.Start("id"), false, 60000)

    @Test fun gatesOnCameraLinksNegotiationAndSnapshot() {
        assertEquals(V.Reason.PERMISSION_DENIED, gate.acquire(lease, false, true, true, false))
        assertEquals(V.Reason.LINK_DOWN, gate.acquire(lease, true, false, true, false))
        assertEquals(V.Reason.UNSUPPORTED, gate.acquire(lease, true, true, false, false))
        assertEquals(V.Reason.BUSY, gate.acquire(lease, true, true, true, true))
        assertNull(gate.acquire(lease, true, true, true, false))
        assertEquals(V.Reason.BUSY, gate.acquire(lease, true, true, true, false))
        assertNull(gate.route("id", 1))
        assertSame(owner, gate.route(lease.wireId, 10, 1)?.owner)
        assertNull(gate.route(lease.wireId, 11, 1))
        assertNull(gate.route(lease.wireId, 60000))
        assertTrue(runCatching { V.Start("id", maxDurationMs = 120001) }.isFailure)
    }

    @Test fun sessionCloseRespectsOngoingWorkButBinderDeathAlwaysRevokes() {
        val ongoing = VisionStreamArbitrator.Lease(owner, V.Start("second"), true, 60000)
        assertTrue(lease.closesWithSession(owner))
        assertFalse(lease.closesWithSession(Any()))
        gate.acquire(ongoing, true, true, true, false)
        assertNull(gate.release { it.closesWithSession(owner) })
        assertNull(gate.release { it.ownedBy(Any()) })
        assertSame(ongoing, gate.release { it.ownedBy(owner) })
    }

    @Test fun bindingRemovalAndLinkLossInvalidateRouting() {
        repeat(2) { index ->
            gate.acquire(lease, true, true, true, false)
            assertNull(gate.release { it.owner !== owner })
            assertSame(lease, gate.release { index == 1 || it.owner === owner })
            assertNull(gate.route(lease.wireId, 1))
        }
    }
}
