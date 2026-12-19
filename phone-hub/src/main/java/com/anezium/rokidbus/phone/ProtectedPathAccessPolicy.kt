package com.anezium.rokidbus.phone

import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.plugin.PluginCapability

object ProtectedPathAccessPolicy {
    fun isAllowed(
        path: String,
        isHubUid: Boolean,
        principal: PhonePluginPrincipal?,
        grantState: PluginGrantState?,
    ): Boolean {
        // Old APKs can still hold a persisted grant. It no longer authorizes any traffic.
        if (BusPaths.isProtectedMediaSyncPath(path)) return false
        if (!BusPaths.isProtectedCameraPath(path) || isHubUid) return true
        val required = PluginCapability.CAMERA
        val approved = grantState as? PluginGrantState.Approved ?: return false
        return principal != null &&
            required in principal.descriptor.requestedCapabilities &&
            required in approved.capabilities
    }
}
