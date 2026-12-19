package com.anezium.rokidbus.glasses

import android.view.KeyEvent
import com.anezium.rokidbus.shared.CameraLinkSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraPoliciesTest {
    @Test
    fun `paired right down swipe moves once`() {
        val router = CameraInputRouter(directionalDebounceMs = 250L)
        assertEquals(CameraInputAction.ZOOM_IN, router.routeKey(KeyEvent.KEYCODE_DPAD_RIGHT, 0, 1_000L).action)
        assertNull(router.routeKey(KeyEvent.KEYCODE_DPAD_DOWN, 0, 1_020L).action)
    }

    @Test
    fun `reverse join timeout covers asynchronous OS network handoff`() {
        assertEquals(15_000L, GlassesHub.LOHS_REVERSE_JOIN_TIMEOUT_MS)
    }

    @Test
    fun `maps offer security to wifi connect keyword`() {
        assertEquals(WifiConnectSecurity.OPEN, CameraLinkSecurity.OPEN.toWifiConnectSecurity())
        assertEquals(WifiConnectSecurity.WPA2, CameraLinkSecurity.WPA2_PSK.toWifiConnectSecurity())
        assertEquals(WifiConnectSecurity.WPA3, CameraLinkSecurity.WPA3_SAE.toWifiConnectSecurity())
    }

    @Test
    fun `freeze chooses old Lens 2048 edge full sensor aspect`() {
        val selected = selectFullFovJpegSize(
            candidates = listOf(
                CameraOutputSize(2_560, 1_440),
                CameraOutputSize(2_400, 1_800),
                CameraOutputSize(2_048, 1_536),
                CameraOutputSize(1_512, 2_016),
            ),
            sensorWidth = 4_032,
            sensorHeight = 3_024,
        )

        assertEquals(CameraOutputSize(2_048, 1_536), selected)
    }

    @Test
    fun `aspect ratio wins over a closer cropped long edge`() {
        val selected = selectFullFovJpegSize(
            candidates = listOf(CameraOutputSize(1_920, 1_080), CameraOutputSize(1_600, 1_200)),
            sensorWidth = 4_032,
            sensorHeight = 3_024,
        )

        assertEquals(CameraOutputSize(1_600, 1_200), selected)
    }

    @Test
    fun `first recreation reuses stable credentials`() {
        val policy = CameraP2pProfileRecoveryPolicy()
        assertEquals(
            CameraP2pProfileRecoveryAction.REUSE,
            policy.actionFor(completedRecreates = 0),
        )
    }

    @Test
    fun `second recreation rotates after the reused profile window fails`() {
        val policy = CameraP2pProfileRecoveryPolicy()
        assertEquals(
            CameraP2pProfileRecoveryAction.ROTATE,
            policy.actionFor(completedRecreates = 1),
        )
    }
}
