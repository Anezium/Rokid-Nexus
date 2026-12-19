package com.anezium.rokidbus.glasses

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.anezium.rokidbus.shared.RemoteNavigationAction as WireNavigationAction
import com.anezium.rokidbus.shared.RemoteNavigationResult as WireNavigationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteInputPoliciesTest {
    private val nexus = "com.anezium.rokidbus.glasses/.NexusRemoteInputMethodService"

    @Test
    fun `navigation request is reserved before its asynchronous effect completes`() {
        val cache = RemoteNavigationReplayCache(maximumEntries = 4)
        val requestId = "request-12345678"

        assertEquals(RemoteNavigationReplay.New, cache.reserve(requestId))
        assertEquals(RemoteNavigationReplay.InFlight, cache.reserve(requestId))

        val result = WireNavigationResult(
            requestId = requestId,
            action = WireNavigationAction.SELECT,
        )
        cache.complete(result)
        assertEquals(RemoteNavigationReplay.Completed(result), cache.reserve(requestId))
    }

    @Test
    fun `detects text and number passwords without treating ordinary text as sensitive`() {
        assertTrue(
            RemoteInputHubBridge.isSensitiveInput(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            ),
        )
        assertTrue(
            RemoteInputHubBridge.isSensitiveInput(
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            ),
        )
        assertFalse(
            RemoteInputHubBridge.isSensitiveInput(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            ),
        )
    }

    @Test
    fun `adds Nexus without removing enabled keyboards`() {
        assertEquals(
            "com.example/.Ime:$nexus",
            RemoteInputImeProvisioner.enabledMethodsWithNexus("com.example/.Ime", nexus),
        )
    }

    @Test
    fun `does not duplicate Nexus`() {
        assertEquals(
            "com.example/.Ime:$nexus",
            RemoteInputImeProvisioner.enabledMethodsWithNexus("com.example/.Ime:$nexus", nexus),
        )
    }

    @Test
    fun `selects Nexus only when no keyboard is selected`() {
        assertTrue(RemoteInputImeProvisioner.shouldSelectNexus(null, nexus))
        assertTrue(RemoteInputImeProvisioner.shouldSelectNexus("", nexus))
        assertTrue(RemoteInputImeProvisioner.shouldSelectNexus(nexus, nexus))
        assertFalse(RemoteInputImeProvisioner.shouldSelectNexus("com.example/.Ime", nexus))
    }

    @Test
    fun `recognises Nexus in both setting forms`() {
        val qualified = "com.anezium.rokidbus.glasses/com.anezium.rokidbus.glasses.NexusRemoteInputMethodService"

        assertTrue(RemoteInputImeProvisioner.isNexus(nexus, nexus))
        assertTrue(RemoteInputImeProvisioner.isNexus(qualified, nexus))
        assertFalse(RemoteInputImeProvisioner.isNexus(ROKID, nexus))
        assertFalse(RemoteInputImeProvisioner.isNexus(null, nexus))
        assertFalse(RemoteInputImeProvisioner.isNexus("", nexus))
    }

    @Test
    fun `names the selected keyboard's package`() {
        assertEquals("com.rokid.os.sprite.assistserver", RemoteInputImeProvisioner.methodPackage(ROKID))
        assertNull(RemoteInputImeProvisioner.methodPackage(null))
        assertNull(RemoteInputImeProvisioner.methodPackage("garbage"))
    }

    @Test
    fun acceptsBoundedRealtimeTextAndRejectsEmptyOrOversizedPayloads() {
        assertTrue(RemoteInputPolicy.acceptsText("a", 1))
        assertTrue(
            RemoteInputPolicy.acceptsText(
                "x".repeat(RemoteInputPolicy.MAX_TEXT_CODE_UNITS),
                1,
            ),
        )
        assertFalse(RemoteInputPolicy.acceptsText("", 1))
        assertFalse(
            RemoteInputPolicy.acceptsText(
                "x".repeat(RemoteInputPolicy.MAX_TEXT_CODE_UNITS + 1),
                1,
            ),
        )
        assertFalse(RemoteInputPolicy.acceptsText("a", Int.MAX_VALUE))
        assertTrue(RemoteInputPolicy.acceptsComposingText("", 1))
        assertFalse(
            RemoteInputPolicy.acceptsComposingText(
                "x".repeat(RemoteInputPolicy.MAX_TEXT_CODE_UNITS + 1),
                1,
            ),
        )
    }

    @Test
    fun validatesDeleteAndEditorActions() {
        assertTrue(RemoteInputPolicy.acceptsDelete(beforeLength = 1, afterLength = 0))
        assertTrue(RemoteInputPolicy.acceptsDelete(beforeLength = 0, afterLength = 1))
        assertFalse(RemoteInputPolicy.acceptsDelete(beforeLength = 0, afterLength = 0))
        assertFalse(RemoteInputPolicy.acceptsDelete(beforeLength = -1, afterLength = 0))
        assertFalse(
            RemoteInputPolicy.acceptsDelete(
                beforeLength = RemoteInputPolicy.MAX_DELETE_CODE_UNITS + 1,
                afterLength = 0,
            ),
        )

        assertTrue(RemoteInputPolicy.acceptsEditorAction(EditorInfo.IME_ACTION_DONE))
        assertTrue(RemoteInputPolicy.acceptsEditorAction(EditorInfo.IME_ACTION_PREVIOUS))
        assertFalse(RemoteInputPolicy.acceptsEditorAction(EditorInfo.IME_ACTION_PREVIOUS + 1))
    }

    @Test
    fun sessionMetadataOnlyAllowsPackageShapedValues() {
        assertEquals(
            "com.example.video",
            RemoteInputMetadataPolicy.sanitizePackageName("com.example.video"),
        )
        assertEquals("", RemoteInputMetadataPolicy.sanitizePackageName("user@example.com"))
        assertEquals("", RemoteInputMetadataPolicy.sanitizePackageName("field hint"))
        assertEquals("", RemoteInputMetadataPolicy.sanitizePackageName(null))
    }

    @Test
    fun keyboardRequestIsTrustedOnlyFromTheHubsOwnEditableField() {
        val hub = "com.anezium.rokidbus.glasses"
        val marker = RemoteInputMetadataPolicy.EDITABLE_SURFACE_IME_OPTION

        assertTrue(RemoteInputMetadataPolicy.keyboardRequested(hub, marker, hub))
        assertFalse(RemoteInputMetadataPolicy.keyboardRequested("com.example.other", marker, hub))
        assertFalse(RemoteInputMetadataPolicy.keyboardRequested(hub, null, hub))
        assertFalse(RemoteInputMetadataPolicy.keyboardRequested(null, marker, hub))
    }

    @Test
    fun acceptsOnlyTheExactNextSequenceForTheActiveSession() {
        val gate = RemoteInputSessionGate()
        gate.open("session-a")

        assertEquals(RemoteInputResultCode.APPLIED, gate.evaluate("session-a", 1L))
        gate.advance(1L)
        assertEquals(2L, gate.nextSequence)
        assertEquals(RemoteInputResultCode.DUPLICATE_SEQUENCE, gate.evaluate("session-a", 1L))
        assertEquals(RemoteInputResultCode.OUT_OF_ORDER_SEQUENCE, gate.evaluate("session-a", 3L))
        assertEquals(RemoteInputResultCode.SESSION_MISMATCH, gate.evaluate("session-b", 2L))
    }

    @Test
    fun openingAndClosingSessionsResetTheSequence() {
        val gate = RemoteInputSessionGate()
        assertFalse(gate.active)

        gate.open("first")
        gate.advance(1L)
        gate.close()
        assertFalse(gate.active)
        assertEquals(RemoteInputResultCode.NO_ACTIVE_SESSION, gate.evaluate("first", 2L))

        gate.open("second")
        assertTrue(gate.active)
        assertEquals(1L, gate.nextSequence)
        assertEquals(RemoteInputResultCode.APPLIED, gate.evaluate("second", 1L))
    }

    private companion object {
        const val ROKID = "com.rokid.os.sprite.assistserver/.RemoteInputMethodService"
    }
}
