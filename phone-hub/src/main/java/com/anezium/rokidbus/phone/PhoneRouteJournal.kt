package com.anezium.rokidbus.phone

import android.os.Process
import com.anezium.rokidbus.shared.BusEnvelope
import com.anezium.rokidbus.shared.BusPaths

internal const val LOCAL_BINARY_MAX_BYTES = 512 * 1024

private inline fun PluginBusJournal.ifEnabled(block: () -> Unit) {
    if (!enabled.get()) return
    try {
        block()
    } catch (_: Throwable) {
        // Diagnostics must never affect bus routing.
    }
}

internal fun PluginBusJournal.recordLocalRoute(
    envelope: BusEnvelope,
    senderUid: Int,
    pluginId: String?,
    verdict: PluginBusJournal.Verdict,
    reason: String? = null,
) = ifEnabled {
    if (senderUid == Process.myUid()) return@ifEnabled
    record(
        pluginId = pluginId,
        category = journalCategory(envelope.path, envelope.binary != null),
        direction = PluginBusJournal.Direction.PLUGIN_TO_HUB,
        path = envelope.path,
        sizeBytes = envelope.binary?.size,
        verdict = verdict,
        reason = journalRouteReason(reason),
    )
}

internal fun PluginBusJournal.recordRemoteRoute(
    envelope: BusEnvelope,
    verdict: PluginBusJournal.Verdict,
    reason: String? = null,
) = ifEnabled {
    record(
        pluginId = journalPluginId(envelope),
        category = journalCategory(envelope.path, envelope.binary != null),
        direction = PluginBusJournal.Direction.GLASSES_TO_HUB,
        path = envelope.path,
        sizeBytes = envelope.binary?.size,
        verdict = verdict,
        reason = reason,
    )
}

internal fun PluginBusJournal.recordLocalDelivery(
    principal: PhonePluginPrincipal?,
    envelope: BusEnvelope,
    verdict: PluginBusJournal.Verdict,
    reason: String? = null,
) = ifEnabled {
    record(
        pluginId = principal?.descriptor?.id,
        category = journalCategory(envelope.path, envelope.binary != null),
        direction = PluginBusJournal.Direction.HUB_TO_PLUGIN,
        path = envelope.path,
        sizeBytes = envelope.binary?.size,
        verdict = verdict,
        reason = reason,
    )
}

internal fun PluginBusJournal.recordExternalDelivery(
    principal: PhonePluginPrincipal,
    path: String,
    sizeBytes: Int?,
    verdict: PluginBusJournal.Verdict,
    reason: String? = null,
) = ifEnabled {
    record(
        pluginId = principal.descriptor.id,
        category = journalCategory(path, sizeBytes != null),
        direction = PluginBusJournal.Direction.HUB_TO_PLUGIN,
        path = path,
        sizeBytes = sizeBytes,
        verdict = verdict,
        reason = reason,
    )
}

internal fun PluginBusJournal.recordOversizedBinary(
    pluginId: String?,
    direction: PluginBusJournal.Direction,
    path: String,
    sizeBytes: Int,
) = ifEnabled {
    val sizeKiB = (sizeBytes.toLong() + 1023L) / 1024L
    val limitKiB = LOCAL_BINARY_MAX_BYTES / 1024
    record(
        pluginId = pluginId,
        category = PluginBusJournal.Category.BINARY,
        direction = direction,
        path = path,
        sizeBytes = sizeBytes,
        verdict = PluginBusJournal.Verdict.REJECTED,
        reason = "binary too large: ${sizeKiB}KiB > ${limitKiB}KiB",
    )
}

internal fun PluginBusJournal.recordRemoteTransport(
    envelope: BusEnvelope,
    verdict: PluginBusJournal.Verdict,
    reason: String,
) = ifEnabled {
    record(
        pluginId = journalPluginId(envelope),
        category = journalCategory(envelope.path, envelope.binary != null),
        direction = PluginBusJournal.Direction.HUB_TO_GLASSES,
        path = envelope.path,
        sizeBytes = envelope.binary?.size,
        verdict = verdict,
        reason = reason,
    )
}

private fun journalRouteReason(reason: String?): String? = when {
    reason == "PENDING_APPROVAL" -> "PENDING_USER_APPROVAL"
    reason?.startsWith("CAPABILITY_REQUIRED_") == true ->
        "capability denied: ${reason.removePrefix("CAPABILITY_REQUIRED_").lowercase()}"
    else -> reason
}

private fun journalPluginId(envelope: BusEnvelope): String? {
    val explicit = envelope.payload.optString("ownerPluginId")
        .ifBlank { envelope.payload.optString("pluginId") }
    if (explicit.isNotBlank()) return explicit
    val surfaceId = envelope.payload.optString("surfaceId")
        .ifBlank { envelope.payload.optString("activityId") }
    return surfaceId.substringBefore(':').takeIf { ':' in surfaceId && it.isNotBlank() }
}

private fun journalCategory(path: String, hasBinary: Boolean): PluginBusJournal.Category = when (path) {
    BusPaths.SURFACE_SHOW, BusPaths.SURFACE_UPDATE, BusPaths.SURFACE_HIDE,
    BusPaths.PIN_SHOW, BusPaths.PIN_HIDE,
    BusPaths.NOTICE_SHOW, BusPaths.NOTICE_UPDATE, BusPaths.NOTICE_HIDE,
    BusPaths.ACTIVITY_START, BusPaths.ACTIVITY_UPDATE, BusPaths.ACTIVITY_END,
    -> PluginBusJournal.Category.SURFACE
    BusPaths.SURFACE_INPUT, BusPaths.PLUGIN_INPUT,
    BusPaths.NOTICE_INPUT, BusPaths.NOTICE_ACTION, BusPaths.NOTICE_CLOSED,
    BusPaths.ACTIVITY_ACTION, BusPaths.ACTIVITY_CLOSED,
    -> PluginBusJournal.Category.INPUT
    BusPaths.PLUGIN_OPEN, BusPaths.PLUGIN_CLOSE -> PluginBusJournal.Category.LIFECYCLE
    BusPaths.PLUGIN_REGISTRATION -> PluginBusJournal.Category.REGISTRATION
    BusPaths.LAUNCHER_LIST, BusPaths.LAUNCHER_OPEN -> PluginBusJournal.Category.LAUNCHER
    else -> if (hasBinary) PluginBusJournal.Category.BINARY else PluginBusJournal.Category.TRANSPORT
}
