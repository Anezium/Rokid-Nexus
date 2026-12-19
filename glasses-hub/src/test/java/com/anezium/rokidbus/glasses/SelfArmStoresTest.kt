package com.anezium.rokidbus.glasses

import android.content.Context
import android.os.Looper
import com.anezium.rokidbus.shared.GlassesRepairContract
import com.anezium.rokidbus.shared.SetupCompletionMode
import com.anezium.rokidbus.shared.SetupStage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SelfArmStoresTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun reset() {
        context.getSharedPreferences("selfarm_wireless", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `the switch defaults on and persists what the phone pushes`() {
        assertTrue(SelfArmBootRepairStore.isAutoRepairEnabled(context))
        SelfArmBootRepairStore.setAutoRepairEnabled(context, false)
        assertFalse(SelfArmBootRepairStore.isAutoRepairEnabled(context))
        SelfArmBootRepairStore.setAutoRepairEnabled(context, true)
        assertTrue(SelfArmBootRepairStore.isAutoRepairEnabled(context))
    }

    @Test
    fun `the latch holds for the boot it was claimed on`() {
        assertFalse(SelfArmBootRepairStore.hasAttemptedThisBoot(context))
        SelfArmBootRepairStore.recordBootAttempt(context)
        // A hub restart within the same boot reads the same instant back: no second popup.
        assertTrue(SelfArmBootRepairStore.hasAttemptedThisBoot(context))
    }

    @Test
    fun `a recording from another boot frees the latch`() {
        val staleInstant = SelfArmBridgeLivenessStore.currentBootInstantMillis() -
            SelfArmBridgeLivenessPolicy.BOOT_INSTANT_TOLERANCE_MS - 1_000L
        context.getSharedPreferences("selfarm_wireless", Context.MODE_PRIVATE)
            .edit()
            .putLong("boot_repair_attempt_boot_instant", staleInstant)
            .commit()
        assertFalse(SelfArmBootRepairStore.hasAttemptedThisBoot(context))
    }

    @Test
    fun armRecordsTheCurrentBootAndOnlyARunningBridgeSettlesTheDemand() {
        SelfArmBridgeLivenessStore.noteBridgeDemandUnanswered()

        SelfArmBridgeLivenessStore.recordArmed(context, tlsPort = 42799, bridgeRunning = false)
        assertTrue(SelfArmBridgeLivenessStore.isBridgeDemandPending())

        SelfArmBridgeLivenessStore.recordArmed(context, tlsPort = 42799, bridgeRunning = true)
        assertFalse(SelfArmBridgeLivenessStore.isBridgeDemandPending())

        val armed = SelfArmBridgeLivenessStore.armedBootInstantMillis(context)
        assertNotNull(armed)
        assertEquals(0L, armed!! % 1_000L)
        // Same boot as the recording: nothing to presume dead.
        assertFalse(SelfArmBridgeLivenessStore.presumedDead(context))
    }

    @Test
    fun eachArmReplacesWhatItFoundBeforeActing() {
        SelfArmBridgeLivenessStore.recordArmed(
            context,
            tlsPort = 42799,
            bridgeRunning = true,
            helperRunningBefore = false,
        )
        assertEquals(false, SelfArmBridgeLivenessStore.armedHelperWasRunning(context))

        SelfArmBridgeLivenessStore.recordArmed(
            context,
            tlsPort = 42799,
            bridgeRunning = true,
            helperRunningBefore = true,
        )
        assertEquals(true, SelfArmBridgeLivenessStore.armedHelperWasRunning(context))

        // An arm that could not tell must not leave the previous arm's answer behind.
        SelfArmBridgeLivenessStore.recordArmed(context, tlsPort = 42799, bridgeRunning = true)
        assertEquals(null, SelfArmBridgeLivenessStore.armedHelperWasRunning(context))
    }

    @Test
    fun lateCallbackFromOldGenerationCannotFinishNewSession() {
        SelfArmOnboardingStore.invalidateSession(context)
        val oldSession = SelfArmOnboardingStore.beginSession(context)
        val oldGeneration = SelfArmOnboardingStore.currentGeneration(context)
        val newSession = SelfArmOnboardingStore.beginSession(context)

        SelfArmOnboardingStore.finish(
            context = context,
            sessionId = oldSession,
            setupState = "wireless_bootstrap_complete",
            success = true,
            completionMode = SetupCompletionMode.AUTOMATIC,
        )

        val snapshot = SelfArmOnboardingStore.snapshot(context)
        assertNotEquals(oldSession, newSession)
        assertTrue(SelfArmOnboardingStore.currentGeneration(context) > oldGeneration)
        assertEquals(newSession, snapshot.sessionId)
        assertEquals(SetupStage.WAITING_FOR_ACCESSIBILITY, snapshot.stage)
        assertTrue(SelfArmOnboardingStore.isCurrentSession(context, newSession))
        assertFalse(SelfArmOnboardingStore.isCurrentSession(context, oldSession))
    }

    @Test
    fun runningSnapshotExpiresToRetryableFailure() {
        SelfArmOnboardingStore.invalidateSession(context)
        val sessionId = SelfArmOnboardingStore.beginSession(context)
        SelfArmOnboardingStore.markRunning(context, sessionId)
        val fresh = SelfArmOnboardingStore.snapshot(context)
        val expired = SelfArmOnboardingStore.snapshot(
            context,
            nowMillis = System.currentTimeMillis() + SelfArmOnboardingStore.LEASE_TIMEOUT_MS,
        )

        assertTrue(fresh.setupRunning)
        assertFalse(expired.setupRunning)
        assertFalse(expired.leaseValid)
        assertEquals(SetupStage.FAILED, expired.stage)
        assertEquals(SelfArmOnboardingStore.LEASE_EXPIRED_FAILURE, expired.failureState)
        assertEquals(
            SelfArmOnboardingState.Action.RETRY_WIRELESS,
            SelfArmOnboardingStateMachine.evaluate(expired).action,
        )
        assertTrue(
            SelfArmOnboardingStore.isWifiStillNeededBySetup(
                context,
                nowMillis = System.currentTimeMillis(),
            ),
        )
        assertFalse(
            SelfArmOnboardingStore.isWifiStillNeededBySetup(
                context,
                nowMillis = System.currentTimeMillis() + SelfArmOnboardingStore.LEASE_TIMEOUT_MS,
            ),
        )
    }

    @Test
    fun pausedSetupKeepsWifiForUserActionButEventuallyExpiresAsAbandoned() {
        SelfArmOnboardingStore.invalidateSession(context)
        val sessionId = SelfArmOnboardingStore.beginSession(context)
        SelfArmOnboardingStore.markRunning(context, sessionId)
        SelfArmOnboardingStore.pause(context, sessionId, "waiting_for_wifi_network")

        assertTrue(
            SelfArmOnboardingStore.isWifiStillNeededBySetup(
                context,
                nowMillis = System.currentTimeMillis() + SelfArmOnboardingStore.LEASE_TIMEOUT_MS * 2,
            ),
        )
        assertFalse(
            SelfArmOnboardingStore.isWifiStillNeededBySetup(
                context,
                nowMillis = System.currentTimeMillis() + SelfArmOnboardingStore.PAUSED_WIFI_NEED_TIMEOUT_MS,
            ),
        )

        SelfArmOnboardingStore.invalidateSession(context)
        assertFalse(SelfArmOnboardingStore.isWifiStillNeededBySetup(context))
    }

    @Test
    fun setupOwnedWifiAutomationReportsAWorkingStageBeforeManualFallback() {
        SelfArmOnboardingStore.invalidateSession(context)
        val sessionId = SelfArmOnboardingStore.beginSession(context)
        SelfArmOnboardingStore.markRunning(context, sessionId)

        SelfArmOnboardingStore.reportProgress(context, sessionId, "starting_wifi_enable")

        val snapshot = SelfArmOnboardingStore.snapshot(context)
        assertTrue(snapshot.setupRunning)
        assertEquals(SetupStage.ENABLING_WIFI, snapshot.stage)
        assertEquals("starting_wifi_enable", snapshot.progressState)
    }

    @Test
    fun `a radio-off repair never answers healthy from the record alone`() {
        SelfArmLocalAdbBootstrapper.recordBootstrapComplete(context)
        SelfArmBridgeLivenessStore.recordArmed(context, tlsPort = 37_000, bridgeRunning = true)
        assertEquals(GlassesRepairContract.RESULT_WIFI_UNAVAILABLE, ownerRepairWithWifiOff())

        SelfArmBridgeLivenessStore.recordArmFailed(context)
        assertEquals(GlassesRepairContract.RESULT_WIFI_UNAVAILABLE, ownerRepairWithWifiOff())

        SelfArmBridgeLivenessStore.recordArmed(context, tlsPort = 37_000, bridgeRunning = true)
        assertEquals(GlassesRepairContract.RESULT_WIFI_UNAVAILABLE, ownerRepairWithWifiOff())
    }

    @Test
    fun `wifi already on never creates setup ownership`() {
        assertFalse(
            SelfArmSetupWifiOwnershipStore.recordBeforeEnable(
                context,
                sessionId = "setup-1",
                wifiCurrentlyEnabled = true,
                nowMillis = 100L,
            ),
        )
        assertNull(SelfArmSetupWifiOwnershipStore.read(context))
    }

    @Test
    fun `pre-enable state and issued enable survive process-local state loss`() {
        assertTrue(
            SelfArmSetupWifiOwnershipStore.recordBeforeEnable(
                context,
                sessionId = "setup-1",
                wifiCurrentlyEnabled = false,
                nowMillis = 100L,
            ),
        )
        assertFalse(SelfArmSetupWifiOwnershipStore.isNexusOwned(context))

        assertTrue(
            SelfArmSetupWifiOwnershipStore.markEnableIssued(
                context,
                sessionId = "setup-1",
                nowMillis = 200L,
            ),
        )

        assertTrue(SelfArmSetupWifiOwnershipStore.isNexusOwned(context))
        assertEquals(
            SelfArmSetupWifiOwnershipRecord(
                "setup-1",
                wifiWasEnabledBeforeSetup = false,
                enableIssued = true,
                enableRequestInFlight = false,
                recordedAtMillis = 200L,
            ),
            SelfArmSetupWifiOwnershipStore.read(context),
        )
    }

    @Test
    fun `user enabled wifi before Nexus issued a toggle is never owned`() {
        SelfArmSetupWifiOwnershipStore.recordBeforeEnable(
            context,
            sessionId = "setup-1",
            wifiCurrentlyEnabled = false,
            nowMillis = 100L,
        )

        assertTrue(SelfArmSetupWifiOwnershipStore.discardUnissued(context, "setup-1"))
        assertFalse(SelfArmSetupWifiOwnershipStore.isNexusOwned(context))
    }

    @Test
    fun `an observed off radio clears issued ownership`() {
        SelfArmSetupWifiOwnershipStore.recordBeforeEnable(
            context,
            sessionId = "setup-1",
            wifiCurrentlyEnabled = false,
            nowMillis = 100L,
        )
        SelfArmSetupWifiOwnershipStore.markEnableIssued(context, "setup-1", nowMillis = 200L)

        assertTrue(SelfArmSetupWifiOwnershipStore.clearIfRadioObservedOff(context, wifiEnabled = false))
        assertNull(SelfArmSetupWifiOwnershipStore.read(context))
    }

    @Test
    fun `a stale session cannot claim or discard another sessions record`() {
        SelfArmSetupWifiOwnershipStore.recordBeforeEnable(
            context,
            sessionId = "setup-2",
            wifiCurrentlyEnabled = false,
            nowMillis = 100L,
        )

        assertFalse(SelfArmSetupWifiOwnershipStore.markEnableIssued(context, "setup-1"))
        assertFalse(SelfArmSetupWifiOwnershipStore.discardUnissued(context, "setup-1"))
        assertEquals("setup-2", SelfArmSetupWifiOwnershipStore.read(context)?.sessionId)
    }

    @Test
    fun `an in-flight bridge enable blocks restore only for its bounded request window`() {
        SelfArmSetupWifiOwnershipStore.recordBeforeEnable(
            context,
            sessionId = "setup-1",
            wifiCurrentlyEnabled = false,
            nowMillis = 100L,
        )
        SelfArmSetupWifiOwnershipStore.markEnableIssued(
            context,
            sessionId = "setup-1",
            requestInFlight = true,
            nowMillis = 200L,
        )

        assertTrue(SelfArmSetupWifiOwnershipStore.isEnableRequestInFlight(context, nowMillis = 201L))
        assertFalse(SelfArmSetupWifiOwnershipStore.isEnableRequestInFlight(context, nowMillis = 30_200L))
        assertTrue(SelfArmSetupWifiOwnershipStore.markEnableRequestFinished(context, "setup-1"))
        assertFalse(SelfArmSetupWifiOwnershipStore.isEnableRequestInFlight(context, nowMillis = 202L))
    }

    private fun ownerRepairWithWifiOff(): String? {
        assertFalse(SelfArmWirelessAdbController.isWifiEnabled(context))
        var answer: String? = null
        SelfArmBootRepairCoordinator.runOwnerRepair(context) { answer = it }
        val deadline = System.currentTimeMillis() + 10_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (answer != null) break
            Thread.sleep(20L)
        } while (System.currentTimeMillis() < deadline)
        return answer
    }
}
