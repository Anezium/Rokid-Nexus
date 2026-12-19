package com.anezium.rokidbus.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfArmPoliciesTest {
    @Test
    fun `accepted launch remains a probe until its verification window expires`() {
        assertFalse(
            SelfArmDirectSettingsRoutePolicy.shouldFallback(
                pending = true,
                startedAt = 1_000L,
                now = 2_799L,
                verificationWindowMs = 1_800L,
            ),
        )
        assertTrue(
            SelfArmDirectSettingsRoutePolicy.shouldFallback(
                pending = true,
                startedAt = 1_000L,
                now = 2_800L,
                verificationWindowMs = 1_800L,
            ),
        )
    }

    @Test
    fun `verified cancelled and unstarted routes never trigger a fallback`() {
        assertFalse(
            SelfArmDirectSettingsRoutePolicy.shouldFallback(
                pending = false,
                startedAt = 1_000L,
                now = 10_000L,
                verificationWindowMs = 1_800L,
            ),
        )
        assertFalse(
            SelfArmDirectSettingsRoutePolicy.shouldFallback(
                pending = true,
                startedAt = 0L,
                now = 10_000L,
                verificationWindowMs = 1_800L,
            ),
        )
    }

    @Test
    fun `network consent cannot authorize debugging or unrelated settings dialogs`() {
        assertTrue(
            SelfArmHotspotConsentPolicy.mayHandle(
                false,
                "com.android.settings.wifi.NetworkRequestDialogActivity",
                "com.android.settings",
            ),
        )
        assertFalse(
            SelfArmHotspotConsentPolicy.mayHandle(
                false,
                "com.android.systemui.wifi.WifiDebuggingActivity",
                "com.android.systemui",
            ),
        )
        assertFalse(
            SelfArmHotspotConsentPolicy.mayHandle(
                false,
                "android.app.AlertDialog",
                "com.android.settings",
            ),
        )
    }

    @Test
    fun `debugging consent cannot confirm USB RSA or a third party activity`() {
        assertTrue(
            SelfArmHotspotConsentPolicy.mayHandle(
                true,
                "com.android.systemui.wifi.WifiDebuggingActivity",
                "com.android.systemui",
            ),
        )
        assertFalse(
            SelfArmHotspotConsentPolicy.mayHandle(
                true,
                "com.android.systemui.usb.UsbDebuggingActivity",
                "com.android.systemui",
            ),
        )
        assertFalse(
            SelfArmHotspotConsentPolicy.mayHandle(
                true,
                "com.android.systemui.wifi.WifiDebuggingActivity",
                "example.other",
            ),
        )
    }

    @Test
    fun standalonePairingCodeIsRedacted() {
        val diagnostic = pairingFailureDiagnostic("KADB rejected pairing code 123456")

        assertEquals("PAIR-FAIL: KADB rejected pairing code ······", diagnostic)
        assertFalse(diagnostic.contains("123456"))
    }

    @Test
    fun ipv4LiteralIsRemovedAndWhitespaceIsCollapsed() {
        val diagnostic = pairingFailureDiagnostic(
            "connection to 192.168.4.2 failed\n  on port 37123",
        )

        assertEquals("PAIR-FAIL: connection to failed on port 37123", diagnostic)
    }

    @Test
    fun fullDiagnosticIsCappedAtNinetySixCharacters() {
        val diagnostic = pairingFailureDiagnostic("x".repeat(200))

        assertEquals(MAX_SUPPORT_DIAGNOSTIC_LENGTH, diagnostic.length)
        assertTrue(diagnostic.startsWith("PAIR-FAIL: "))
    }

    @Test
    fun `first request schedules a tick`() {
        assertEquals(
            1_200L,
            SelfArmTickSchedulePolicy.nextScheduledAt(
                existingAt = SelfArmTickSchedulePolicy.NONE,
                requestedAt = 1_200L,
            ),
        )
    }

    @Test
    fun `event can wake earlier`() {
        assertEquals(
            800L,
            SelfArmTickSchedulePolicy.nextScheduledAt(
                existingAt = 1_200L,
                requestedAt = 800L,
            ),
        )
    }

    @Test
    fun `continuous later events cannot starve existing tick`() {
        var scheduledAt = 1_000L
        repeat(100) { index ->
            scheduledAt = SelfArmTickSchedulePolicy.nextScheduledAt(
                existingAt = scheduledAt,
                requestedAt = 1_001L + index,
            )
        }

        assertEquals(1_000L, scheduledAt)
    }

    @Test
    fun `setup automates wifi only while accessibility is armed and wifi is off`() {
        assertTrue(SelfArmWifiAutomationPolicy.shouldAutomate(true, false))
        assertFalse(SelfArmWifiAutomationPolicy.shouldAutomate(false, false))
        assertFalse(SelfArmWifiAutomationPolicy.shouldAutomate(true, true))
    }

    @Test
    fun `wifi automation and network settling are strictly bounded`() {
        assertTrue(SelfArmWifiAutomationPolicy.AUTOMATION_TIMEOUT_MS in 10_000L..60_000L)
        assertTrue(SelfArmWifiAutomationPolicy.NETWORK_SETTLE_TIMEOUT_MS in 5_000L..60_000L)
        assertTrue(SelfArmWifiAutomationPolicy.MAX_TOGGLE_ATTEMPTS in 1..3)
    }

    @Test
    fun releaseFirstRunIsAllowedWithoutDebugBuildGate() {
        assertTrue(
            SelfArmWirelessBootstrapPolicy.mayStart(
                SelfArmWirelessBootstrapReceiver.ACTION_SELFARM_WIRELESS_START,
                SelfArmWirelessBootstrapPolicy.CallerTrust.SAME_APP_OR_SIGNATURE,
                sdkInt = 31,
            ),
        )
    }

    @Test
    fun untrustedWrongActionAndOldFirmwareAreRejected() {
        val action = SelfArmWirelessBootstrapReceiver.ACTION_SELFARM_WIRELESS_START

        assertFalse(
            SelfArmWirelessBootstrapPolicy.mayStart(
                action,
                SelfArmWirelessBootstrapPolicy.CallerTrust.UNTRUSTED,
                sdkInt = 31,
            ),
        )
        assertFalse(
            SelfArmWirelessBootstrapPolicy.mayStart(
                "wrong.action",
                SelfArmWirelessBootstrapPolicy.CallerTrust.SAME_APP_OR_SIGNATURE,
                sdkInt = 31,
            ),
        )
        assertFalse(
            SelfArmWirelessBootstrapPolicy.mayStart(
                action,
                SelfArmWirelessBootstrapPolicy.CallerTrust.SAME_APP_OR_SIGNATURE,
                sdkInt = 29,
            ),
        )
    }
}
