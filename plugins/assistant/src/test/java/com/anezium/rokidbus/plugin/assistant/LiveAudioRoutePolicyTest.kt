package com.anezium.rokidbus.plugin.assistant

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveAudioRoutePolicyTest {
    @Test fun neverAssumeBluetoothIsPrivate() {
        val policy = LiveAudioRoutePolicy
        assertEquals(LiveRoute.NO_PRIVATE_OUTPUT, policy.classify(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Headset"))
        assertEquals(LiveRoute.NO_PRIVATE_OUTPUT, policy.classify(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Kitchen"))
        assertEquals(LiveRoute.NO_PRIVATE_OUTPUT, policy.classify(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, ""))
        assertEquals(LiveRoute.GLASSES_HALF_DUPLEX, policy.classify(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Rokid Glasses"))
        assertEquals(LiveRoute.EARBUDS_FULL_DUPLEX, policy.classify(AudioDeviceInfo.TYPE_BLE_HEADSET, "Buds"))
        assertEquals(LiveRoute.EARBUDS_FULL_DUPLEX, policy.classify(AudioDeviceInfo.TYPE_WIRED_HEADSET, ""))
    }

    @Test fun rejectSharedRoutesEvenWhenTheyAdvertiseAHeadsetProfile() {
        for (type in listOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)) {
            for (name in listOf("Car Kit", "Beats Pill", "Soundcore Motion+", "Bose Ultra Speaker", "Hands-free", "Smart TV", "Soundbar",
                "JBL Flip 6", "JBL Charge", "JBL Xtreme", "JBL Boombox", "JBL Go", "JBL Clip", "JBL Pulse", "JBL PartyBox",
                "Sonos", "Nest", "Echo Buds speaker", "Home", "Built-in earpiece")) {
                assertEquals(name, LiveRoute.NO_PRIVATE_OUTPUT, LiveAudioRoutePolicy.classify(type, name))
            }
            assertEquals(LiveRoute.GLASSES_HALF_DUPLEX, LiveAudioRoutePolicy.classify(type, "Rokid Max"))
        }
        for (name in listOf("WH-1000XM5", "WH-CH720N", "JBL Tune 510BT", "JBL Live", "JBL Tour", "Sony WF-1000XM4", "LinkBuds", "Bose QC45", "Bose Ultra", "AirPods",
            "Galaxy Buds", "Beats", "Momentum", "Jabra Elite", "Nothing Ear", "Shokz", "Soundcore", "Audio-Technica")) {
            assertEquals(name, LiveRoute.EARBUDS_FULL_DUPLEX,
                LiveAudioRoutePolicy.classify(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, name))
        }
        for (type in listOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES)) {
            assertEquals(LiveRoute.EARBUDS_FULL_DUPLEX, LiveAudioRoutePolicy.classify(type, ""))
        }
    }
}
