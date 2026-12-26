package com.anezium.rokidbus.plugin.assistant

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveAudioRoutePolicyTest {
    @Test fun neverAssumeBluetoothIsPrivate() {
        val policy = LiveAudioRoutePolicy
        assertEquals(LiveRoute.NO_PRIVATE_OUTPUT, policy.classify(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Headset"))
        assertEquals(LiveRoute.NO_PRIVATE_OUTPUT, policy.classify(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Kitchen"))
        assertEquals(LiveRoute.GLASSES_HALF_DUPLEX, policy.classify(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, ""))
        assertEquals(LiveRoute.GLASSES_HALF_DUPLEX, policy.classify(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Rokid Glasses"))
        assertEquals(LiveRoute.EARBUDS_FULL_DUPLEX, policy.classify(AudioDeviceInfo.TYPE_BLE_HEADSET, "Buds"))
        assertEquals(LiveRoute.EARBUDS_FULL_DUPLEX, policy.classify(AudioDeviceInfo.TYPE_WIRED_HEADSET, ""))
    }
}
