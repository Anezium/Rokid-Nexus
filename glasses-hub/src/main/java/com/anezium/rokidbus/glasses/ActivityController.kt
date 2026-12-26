package com.anezium.rokidbus.glasses

import com.anezium.rokidbus.glasses.input.LauncherBackend
import com.anezium.rokidbus.glasses.input.LauncherBackendSelection
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.anezium.rokidbus.shared.ActivityDisplayMode
import com.anezium.rokidbus.shared.ActivityDisplayPreference
import com.anezium.rokidbus.shared.ActivityCloseReason
import com.anezium.rokidbus.shared.ActivitySurfaceContent
import com.anezium.rokidbus.shared.ActivitySurfaceContract
import com.anezium.rokidbus.shared.ActivitySurfacePatch
import com.anezium.rokidbus.shared.ActivitySurfacePatchResult
import com.anezium.rokidbus.shared.ActivitySurfaceValidationResult
import com.anezium.rokidbus.shared.BusEnvelope
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.LauncherInteractiveContract
import com.anezium.rokidbus.shared.AmbientSize
import com.anezium.rokidbus.shared.ForegroundAmbientMode
import com.anezium.rokidbus.shared.PinSurfacePosition
import java.util.concurrent.CopyOnWriteArrayList

internal data class NexusActivitySurface(
    val surfaceId: String,
    val ownerPluginId: String,
    val seq: Long,
    val content: ActivitySurfaceContent,
    val corner: PinSurfacePosition,
    val startedOrder: Long,
    val lastUpdatedOrder: Long,
    val lastSignificantOrder: Long?,
    val collapseAtMs: Long,
    val maxDurationDeadlineMs: Long?,
    val selectedActionIndex: Int,
    val motionToken: Long,
)

internal data class ActivityRenderItem(
    val activity: NexusActivitySurface,
    val primary: Boolean,
    val presentation: ActivityPresentation,
    val animateExit: Boolean = false,
    /** True only on the event item whose flare was admitted as urgent. */
    val urgent: Boolean = false,
    /** The owner's explicit ambient size as drawn here (capped over an app); null while automatic. */
    val size: AmbientSize? = null,
    /** A live entry held while the phone link is down: last known, see [LinkStaleness]. */
    val stale: Boolean = false,
    /** When a [stale] entry was last confirmed, wall clock; null when it never was here. */
    val knownAtWallMs: Long? = null,
)

/**
 * One collection entry, with or without an island: the session lists them all. [primary] marks
 * the entry whose island is the expanded one.
 */
internal data class ActivityEntry(
    val surfaceId: String,
    val ownerPluginId: String,
    val seq: Long,
    val content: ActivitySurfaceContent,
    val primary: Boolean,
    val startedOrder: Long,
    val lastSignificantOrder: Long?,
    /** A live entry held while the phone link is down: last known, see [LinkStaleness]. */
    val stale: Boolean = false,
    /** When a [stale] entry was last confirmed, wall clock; null when it never was here. */
    val knownAtWallMs: Long? = null,
)

/**
 * Which live entries the glasses hold only as last known (plan 028a §6, §8). While the phone link
 * is down nothing confirms an entry, so every live one is marked with the time it was last
 * confirmed; each stays marked until its own next start or update, which comes after the link is
 * back. Entries are kept, never dropped, and an offline entry keeps its own phone-stamped state.
 * Pure: the clock is passed in.
 */
internal class LinkStaleness {
    private val confirmedAt = mutableMapOf<String, Long>()
    private val stale = mutableMapOf<String, Long?>()

    /** [surfaceId]'s content was just confirmed by a start or an update from the phone. */
    fun confirmed(surfaceId: String, wallMs: Long) {
        confirmedAt[surfaceId] = wallMs
        stale.remove(surfaceId)
    }

    /** The phone link went down: every [live] entry is last known from now on. */
    fun linkLost(live: Collection<String>) {
        live.forEach { id -> if (id !in stale) stale[id] = confirmedAt[id] }
    }

    fun isStale(surfaceId: String): Boolean = surfaceId in stale

    /** [state] with its stale entries marked; entries no longer held are forgotten. */
    fun apply(state: ActivityRenderState): ActivityRenderState {
        val present = state.collection.mapTo(mutableSetOf()) { it.surfaceId }
        confirmedAt.keys.retainAll(present)
        stale.keys.retainAll(present)
        if (stale.isEmpty()) return state
        return state.copy(
            items = state.items.map { item ->
                val id = item.activity.surfaceId
                if (id in stale) item.copy(stale = true, knownAtWallMs = stale[id]) else item
            },
            collection = state.collection.map { entry ->
                if (entry.surfaceId in stale) entry.copy(stale = true, knownAtWallMs = stale[entry.surfaceId]) else entry
            },
        )
    }
}

/**
 * [items] are the corner islands: the primary and at most one other live entry. [collection] is
 * every entry the glasses hold, offline ones included, in start order. [awaitingResend] are the
 * entries a phone resync cleared and has not sent again yet: they are not known to have ended.
 */
internal data class ActivityRenderState(
    val items: List<ActivityRenderItem> = emptyList(),
    val collection: List<ActivityEntry> = emptyList(),
    val awaitingResend: Set<String> = emptySet(),
) {
    val primary: ActivityRenderItem?
        get() = items.firstOrNull(ActivityRenderItem::primary)
}

internal sealed interface ActivityMutation {
    data class Applied(
        val surfaceId: String,
        val significant: Boolean,
        val replacedSurfaceId: String? = null,
        val urgent: Boolean = false,
    ) : ActivityMutation

    data class Removed(val surfaceId: String) : ActivityMutation
    data class Cleared(val surfaceIds: List<String>) : ActivityMutation
    data object DroppedStale : ActivityMutation
    data object Ignored : ActivityMutation
}

/**
 * Pure multi-slot activity state.
 *
 * Presentation context is deliberately supplied by the caller. This class
 * owns activity facts and clocks; it never asks Android what is in front of
 * the wearer and it never accepts a plugin-selected presentation.
 */
internal class ActivityStateMachine {
    private data class Resident(
        val surfaceId: String,
        val ownerPluginId: String,
        val seq: Long,
        val content: ActivitySurfaceContent,
        val startedOrder: Long,
        val lastUpdatedOrder: Long,
        val lastSignificantOrder: Long?,
        val lastFlareAtMs: Long?,
        val lastUrgentAtMs: Long?,
        val collapseAtMs: Long,
        val maxDurationDeadlineMs: Long?,
        val selectedActionIndex: Int,
        val motionToken: Long,
        val lastEventAtMs: Long?,
    )

    private val residents = linkedMapOf<String, Resident>()
    private val eventKeys = linkedMapOf<String, String>()
    private val latestSeqBySurface = mutableMapOf<String, Long>()
    private var globalClearSeq = Long.MIN_VALUE
    private val awaitingResend = mutableSetOf<String>()
    private var resendDeadlineMs = 0L
    private var order = 0L
    private var motionToken = 0L
    private var corners = emptyMap<String, PinSurfacePosition>()

    /**
     * How many entries the collection holds: [ActivitySurfaceContract.MAX_COLLECTION_ACTIVITIES]
     * over a pair that negotiated the launcher bundle, else the v1 two.
     */
    var capacity: Int = ActivitySurfaceContract.MAX_ACTIVE_ACTIVITIES
        private set

    fun surfaceIds(): Set<String> = residents.keys.toSet()

    /**
     * The collection's primary: its island is the expanded one unless the user keeps its owner off
     * the glasses. Offline entries never hold one.
     */
    fun primarySurfaceId(): String? = islandPrimary { false }

    /**
     * The expanded island's entry. An owner kept off the glasses has no island, so it never keeps
     * another owner's from expanding; its entry stays the collection's primary.
     */
    private fun islandPrimary(keptOff: (String) -> Boolean): String? = selectPrimaryActivity(
        residents.values.filterNot { it.content.isOffline || keptOff(it.ownerPluginId) }.map {
            ActivityPrimaryCandidate(
                activityId = it.surfaceId,
                startedOrder = it.startedOrder,
                lastSignificantOrder = it.lastSignificantOrder,
            )
        },
    )

    /**
     * A capacity drop trims the collection in eviction order. The phone, which is authoritative,
     * trims and tells the evicted owners first; this only keeps the glasses within bounds.
     */
    fun setCapacity(next: Int): List<String> {
        capacity = next.coerceAtLeast(1)
        val evicted = mutableListOf<String>()
        while (residents.size > capacity) {
            val id = evictionCandidate()
            residents.remove(id)
            corners = corners - id
            evicted += id
        }
        return evicted
    }

    fun start(
        surfaceId: String,
        ownerPluginId: String,
        seq: Long,
        content: ActivitySurfaceContent,
        nowMs: Long,
    ): ActivityMutation {
        // Defence in depth: a destination is only ever one of the owner's own pages.
        if (!ActivitySurfaceContract.destinationAllowed(content, ownerPluginId)) return ActivityMutation.Ignored
        if (isStale(surfaceId, seq)) return ActivityMutation.DroppedStale
        latestSeqBySurface[surfaceId] = seq

        var replacedSurfaceId: String? = null
        if (surfaceId !in residents && residents.size >= capacity) {
            replacedSurfaceId = evictionCandidate()
            residents.remove(replacedSurfaceId)
            corners = corners - replacedSurfaceId
        }

        val previous = residents[surfaceId]
        val nextOrder = ++order
        val next = Resident(
            surfaceId = surfaceId,
            ownerPluginId = ownerPluginId,
            seq = seq,
            content = content,
            startedOrder = nextOrder,
            lastUpdatedOrder = nextOrder,
            // A new session is the latest thing to happen, so it goes above what was already running.
            // Restarting a resident (a re-registration, a lost send) is not news and keeps its place.
            lastSignificantOrder = if (previous == null) nextOrder else previous.lastSignificantOrder,
            lastEventAtMs = if (content.isOffline) null else observeEvent(ownerPluginId, content.eventKey, nowMs, previous?.lastEventAtMs),
            lastFlareAtMs = null,
            lastUrgentAtMs = previous?.lastUrgentAtMs,
            collapseAtMs = nowMs + COLLAPSE_AFTER_MS,
            maxDurationDeadlineMs = content.maxDurationMs?.let { nowMs + it },
            selectedActionIndex = previous
                ?.selectedActionIndex
                ?.coerceIn(0, (content.actions.lastIndex).coerceAtLeast(0))
                ?: 0,
            motionToken = ++motionToken,
        )
        residents[surfaceId] = next
        awaitingResend -= surfaceId
        return ActivityMutation.Applied(
            surfaceId = surfaceId,
            significant = false,
            replacedSurfaceId = replacedSurfaceId,
        )
    }

    fun update(
        surfaceId: String,
        seq: Long,
        patch: ActivitySurfacePatch,
        nowMs: Long,
    ): ActivityMutation {
        if (isStale(surfaceId, seq)) return ActivityMutation.DroppedStale
        latestSeqBySurface[surfaceId] = seq
        val current = residents[surfaceId] ?: return ActivityMutation.Ignored
        val content = patch.applyTo(current.content)
        // An offline entry comes back only through a fresh start, never an update.
        if (current.content.isOffline && !content.isOffline) return ActivityMutation.Ignored
        if (ActivitySurfaceContract.interactiveProblem(content) != null ||
            !ActivitySurfaceContract.destinationAllowed(content, current.ownerPluginId)
        ) {
            return ActivityMutation.Ignored
        }
        val selectedId = current.content.actions
            .getOrNull(current.selectedActionIndex)
            ?.id
        val selectedIndex = selectedId
            ?.let { id -> content.actions.indexOfFirst { it.id == id } }
            ?.takeIf { it >= 0 }
            ?: 0
        val nextOrder = ++order
        val observedEventAt = if (content.isOffline) null else observeEvent(current.ownerPluginId, content.eventKey, nowMs, current.lastEventAtMs)
        residents[surfaceId] = current.copy(
            seq = seq,
            content = content,
            lastUpdatedOrder = nextOrder,
            lastSignificantOrder = if (patch.significant) {
                nextOrder
            } else {
                current.lastSignificantOrder
            },
            lastEventAtMs = if (content.isOffline) null else if (patch.significant) nowMs else observedEventAt,
            collapseAtMs = if (patch.significant) nowMs + COLLAPSE_AFTER_MS else current.collapseAtMs,
            selectedActionIndex = selectedIndex,
            motionToken = ++motionToken,
        )
        return ActivityMutation.Applied(
            surfaceId = surfaceId,
            significant = patch.significant,
            urgent = patch.urgent,
        )
    }

    fun end(surfaceId: String, seq: Long): ActivityMutation {
        if (isStale(surfaceId, seq)) return ActivityMutation.DroppedStale
        latestSeqBySurface[surfaceId] = seq
        val awaited = awaitingResend.remove(surfaceId)
        if (residents.remove(surfaceId) == null && !awaited) return ActivityMutation.Ignored
        corners = corners - surfaceId
        return ActivityMutation.Removed(surfaceId)
    }

    /**
     * A reserved hub-owned `/activity/end` is the multi-slot empty assertion.
     * Its sequence is also a watermark, so delayed starts from before reconnect
     * cannot recreate a ghost after the clear. A delayed assertion may arrive
     * after one of the fresh resend starts, so it removes only residents at or
     * below its watermark and preserves newer canonical state.
     *
     * The phone also opens every resync with it, on each announcement of the glasses, and sends
     * the live entries again right after. What it clears therefore awaits that resend for
     * [RESEND_GRACE_MS] before it counts as ended.
     */
    fun clearAll(seq: Long, nowMs: Long = 0L): ActivityMutation {
        if (seq <= globalClearSeq) return ActivityMutation.DroppedStale
        globalClearSeq = seq
        val cleared = residents.values
            .filter { resident -> resident.seq <= seq }
            .map(Resident::surfaceId)
        cleared.forEach(residents::remove)
        if (cleared.isNotEmpty()) {
            corners = corners - cleared.toSet()
            awaitingResend += cleared
            resendDeadlineMs = nowMs + RESEND_GRACE_MS
        }
        return ActivityMutation.Cleared(cleared)
    }

    fun expire(nowMs: Long, displayOf: (String) -> ActivityDisplayPreference = { ActivityDisplayPreference.DEFAULT }): List<String> {
        residents.replaceAll { _, resident ->
            val display = displayOf(resident.ownerPluginId)
            if (display.mode == ActivityDisplayMode.EVENTS && resident.lastEventAtMs?.let { nowMs >= it + display.durationMs } == true)
                resident.copy(lastEventAtMs = null) else resident
        }
        val expired = residents.values
            .filter { it.maxDurationDeadlineMs?.let { deadline -> nowMs >= deadline } == true }
            .map(Resident::surfaceId)
        expired.forEach(residents::remove)
        if (expired.isNotEmpty()) corners = corners - expired.toSet()
        if (nowMs >= resendDeadlineMs) awaitingResend.clear()
        return expired
    }

    fun nextDeadlineMs(nowMs: Long, alwaysExpanded: Boolean,
        displayOf: (String) -> ActivityDisplayPreference = { ActivityDisplayPreference.DEFAULT },
    ): Long? = buildList {
        residents.values.forEach { resident ->
            val display = displayOf(resident.ownerPluginId)
            if (display.mode == ActivityDisplayMode.EVENTS) {
                resident.lastEventAtMs?.plus(display.durationMs)?.takeIf { it > nowMs }?.let(::add)
            }
            resident.maxDurationDeadlineMs?.let(::add)
            if (!alwaysExpanded && resident.collapseAtMs > nowMs) add(resident.collapseAtMs)
        }
        if (awaitingResend.isNotEmpty()) add(resendDeadlineMs)
    }.minOrNull()

    fun presentationForEvent(
        surfaceId: String,
        context: ActivityPresentationContext,
        significant: Boolean,
        nowMs: Long,
        alwaysExpanded: Boolean,
    ): ActivityPresentation = presentEvent(
        surfaceId = surfaceId,
        context = context,
        significant = significant,
        urgent = false,
        nowMs = nowMs,
        alwaysExpanded = alwaysExpanded,
    ).presentation

    fun presentEvent(
        surfaceId: String,
        context: ActivityPresentationContext,
        significant: Boolean,
        urgent: Boolean,
        nowMs: Long,
        alwaysExpanded: Boolean,
        sizeOf: (String) -> AmbientSize? = { null },
        mode: ForegroundAmbientMode = ForegroundAmbientMode.RESIDENTS,
        keptOff: (String) -> Boolean = { false },
        displayOf: (String) -> ActivityDisplayPreference = { ActivityDisplayPreference.DEFAULT },
    ): ActivityEventPresentation {
        val resident = residents[surfaceId]
            ?: return ActivityEventPresentation(ActivityPresentation.HIDDEN)
        if (context == ActivityPresentationContext.CAMERA_OVERLAY || mode == ForegroundAmbientMode.NOTHING ||
            keptOff(resident.ownerPluginId)
        ) {
            residents[surfaceId] = resident.copy(lastEventAtMs = null)
            return ActivityEventPresentation(ActivityPresentation.HIDDEN)
        }
        val display = displayOf(resident.ownerPluginId)
        val ownerMode = if (display.mode == ActivityDisplayMode.PERSISTENT || display.mode == ActivityDisplayMode.HOME)
            ForegroundAmbientMode.RESIDENTS else mode
        val special = displayPresentation(resident, display, context, mode, nowMs)
        if (special != null) return ActivityEventPresentation(
            if (display.mode == ActivityDisplayMode.EVENTS && special != ActivityPresentation.HIDDEN &&
                resident.lastEventAtMs == nowMs) ActivityPresentation.PULSE else special,
        )
        if (surfaceId != islandPrimary(keptOff)) {
            return ActivityEventPresentation(applyForegroundMode(ActivityPresentation.PULSE, ownerMode))
        }
        val flareAvailable = resident.lastFlareAtMs
            ?.let { nowMs - it >= FLARE_INTERVAL_MS }
            ?: true
        val urgentAdmitted = significant &&
            urgentFlareAdmitted(urgent, resident.lastUrgentAtMs, nowMs)
        val selected = applyForegroundMode(
            selectActivityPresentation(
                context = context,
                significant = significant,
                flareBudgetAvailable = flareAvailable || urgentAdmitted,
                collapseState = collapseState(resident, nowMs, alwaysExpanded || sizeOf(resident.ownerPluginId) != null),
            ),
            ownerMode,
        )
        val urgentFlare = urgentAdmitted && selected == ActivityPresentation.FLARE
        if (selected == ActivityPresentation.FLARE) {
            residents[surfaceId] = resident.copy(
                lastFlareAtMs = nowMs,
                lastUrgentAtMs = if (urgentFlare) nowMs else resident.lastUrgentAtMs,
            )
        }
        return ActivityEventPresentation(selected, urgentFlare)
    }

    fun snapshot(
        nowMs: Long,
        context: ActivityPresentationContext,
        pinCorner: PinSurfacePosition?,
        alwaysExpanded: Boolean,
        eventSurfaceId: String? = null,
        eventPresentation: ActivityPresentation? = null,
        eventUrgent: Boolean = false,
        sizeOf: (String) -> AmbientSize? = { null },
        mode: ForegroundAmbientMode = ForegroundAmbientMode.RESIDENTS,
        keptOff: (String) -> Boolean = { false },
        displayOf: (String) -> ActivityDisplayPreference = { ActivityDisplayPreference.DEFAULT },
    ): ActivityRenderState {
        val ordered = residents.values.sortedBy(Resident::startedOrder)
        val primary = primarySurfaceId()
        // An owner kept off the glasses keeps its entry, so its card, but no island nor corner.
        val scopedOff: (String) -> Boolean = { owner ->
            keptOff(owner) || residents.values.firstOrNull { it.ownerPluginId == owner }?.let {
                displayPresentation(it, displayOf(owner), context, mode, nowMs) == ActivityPresentation.HIDDEN
            } == true
        }
        val islandPrimary = islandPrimary(scopedOff)
        val eventCandidate = ordered.filter { !scopedOff(it.ownerPluginId) && displayOf(it.ownerPluginId).mode == ActivityDisplayMode.EVENTS }
            .maxByOrNull { it.lastEventAtMs ?: Long.MIN_VALUE }?.surfaceId
        val islands = islandIds(islandPrimary, scopedOff, eventCandidate)
        val rendered = islands + ordered.filter { displayOf(it.ownerPluginId).mode == ActivityDisplayMode.EVENTS }.map { it.surfaceId }
        corners = allocateActivityCorners(
            activityIdsInOrder = ordered.map(Resident::surfaceId).filter { it in islands },
            existing = corners.filterKeys { it in islands },
            pinCorner = pinCorner,
        )
        return ActivityRenderState(
            items = ordered.filter { it.surfaceId in rendered }.map { resident ->
                val corner = corners[resident.surfaceId] ?: PinSurfacePosition.TOP_RIGHT
                val preferred = sizeOf(resident.ownerPluginId)
                val display = displayOf(resident.ownerPluginId)
                val ownerMode = if (display.mode == ActivityDisplayMode.PERSISTENT || display.mode == ActivityDisplayMode.HOME)
                    ForegroundAmbientMode.RESIDENTS else mode
                val special = displayPresentation(resident, display, context, mode, nowMs)
                val presentation = when {
                    resident.surfaceId !in islands -> ActivityPresentation.HIDDEN
                    context == ActivityPresentationContext.CAMERA_OVERLAY || keptOff(resident.ownerPluginId) ->
                        ActivityPresentation.HIDDEN
                    mode == ForegroundAmbientMode.NOTHING -> ActivityPresentation.HIDDEN
                    special != null -> if (special != ActivityPresentation.HIDDEN && resident.surfaceId == eventSurfaceId &&
                        eventPresentation == ActivityPresentation.PULSE) ActivityPresentation.PULSE else special
                    resident.surfaceId == eventSurfaceId && eventPresentation != null ->
                        eventPresentation
                    resident.surfaceId != islandPrimary ->
                        applyForegroundMode(ActivityPresentation.CHIP, ownerMode)
                    else ->
                        applyForegroundMode(
                            selectActivityPresentation(
                                context = context,
                                significant = false,
                                flareBudgetAvailable = false,
                                // An explicit size replaces the ten-second collapse.
                                collapseState = collapseState(resident, nowMs, alwaysExpanded || preferred != null),
                            ),
                            ownerMode,
                        )
                }
                ActivityRenderItem(
                    activity = NexusActivitySurface(
                        surfaceId = resident.surfaceId,
                        ownerPluginId = resident.ownerPluginId,
                        seq = resident.seq,
                        content = resident.content,
                        corner = corner,
                        startedOrder = resident.startedOrder,
                        lastUpdatedOrder = resident.lastUpdatedOrder,
                        lastSignificantOrder = resident.lastSignificantOrder,
                        collapseAtMs = resident.collapseAtMs,
                        maxDurationDeadlineMs = resident.maxDurationDeadlineMs,
                        // Islands take no input, so no action chip is ever shown as selected.
                        selectedActionIndex = NO_SELECTED_ACTION,
                        motionToken = resident.motionToken,
                    ),
                    animateExit = display.mode == ActivityDisplayMode.EVENTS &&
                        context != ActivityPresentationContext.CAMERA_OVERLAY && !keptOff(resident.ownerPluginId),
                    primary = resident.surfaceId == islandPrimary,
                    presentation = presentation,
                    urgent = eventUrgent &&
                        resident.surfaceId == eventSurfaceId &&
                        presentation == ActivityPresentation.FLARE,
                    size = ambientIslandSize(preferred, context),
                )
            },
            collection = ordered.map {
                ActivityEntry(
                    surfaceId = it.surfaceId,
                    ownerPluginId = it.ownerPluginId,
                    seq = it.seq,
                    content = it.content,
                    primary = it.surfaceId == primary,
                    startedOrder = it.startedOrder,
                    lastSignificantOrder = it.lastSignificantOrder,
                )
            },
            awaitingResend = awaitingResend.toSet(),
        )
    }

    private fun displayPresentation(
        resident: Resident,
        display: ActivityDisplayPreference,
        context: ActivityPresentationContext,
        mode: ForegroundAmbientMode,
        nowMs: Long,
    ): ActivityPresentation? = when {
        mode == ForegroundAmbientMode.NOTHING -> ActivityPresentation.HIDDEN
        display.mode == ActivityDisplayMode.HIDDEN -> ActivityPresentation.HIDDEN
        display.mode == ActivityDisplayMode.HOME && context != ActivityPresentationContext.IDLE_HOME -> ActivityPresentation.HIDDEN
        display.mode == ActivityDisplayMode.EVENTS ->
            if (!resident.content.isOffline && resident.lastEventAtMs?.let { nowMs < it + display.durationMs } == true)
                ActivityPresentation.CHIP else ActivityPresentation.HIDDEN
        else -> null
    }

    /**
     * The entries that get a corner island: the primary and one other live entry, the wearer's
     * pin first, then the latest significant update, then the earliest start. Never an offline one,
     * nor one whose owner the user keeps off the glasses.
     */
    private fun islandIds(primary: String?, keptOff: (String) -> Boolean, eventCandidate: String? = null): Set<String> {
        val other = residents.values
            .filter { !it.content.isOffline && it.surfaceId != primary && !keptOff(it.ownerPluginId) }
            .sortedWith(
                compareByDescending<Resident> { it.surfaceId == eventCandidate }
                    .thenByDescending { it.content.userPinned }
                    .thenByDescending { it.lastSignificantOrder ?: Long.MIN_VALUE }
                    .thenBy { it.startedOrder }
                    .thenBy { it.ownerPluginId },
            )
            .firstOrNull()
        return setOfNotNull(primary, other?.surfaceId)
    }

    /** Reconnect snapshots with the same event identity are not new events. */
    private fun observeEvent(owner: String, key: String?, nowMs: Long, previousAtMs: Long?): Long? {
        if (key == null || eventKeys[owner] == key) return previousAtMs
        eventKeys[owner] = key
        while (eventKeys.size > ActivitySurfaceContract.MAX_COLLECTION_ACTIVITIES) eventKeys.remove(eventKeys.keys.first())
        return nowMs
    }

    fun moveSelection(surfaceId: String, delta: Int, nowMs: Long): Boolean {
        val current = residents[surfaceId] ?: return false
        val count = current.content.actions.size
        if (count == 0) return false
        val next = (current.selectedActionIndex + delta + count) % count
        residents[surfaceId] = current.copy(
            selectedActionIndex = next,
            collapseAtMs = nowMs + COLLAPSE_AFTER_MS,
            motionToken = ++motionToken,
        )
        return true
    }

    fun selectedAction(surfaceId: String) =
        residents[surfaceId]?.let { it.content.actions.getOrNull(it.selectedActionIndex) }

    fun ownerPluginId(surfaceId: String): String? = residents[surfaceId]?.ownerPluginId

    fun wakeDisplayRequested(surfaceId: String): Boolean =
        residents[surfaceId]?.content?.wakeDisplay == true

    private fun isStale(surfaceId: String, seq: Long): Boolean =
        seq <= globalClearSeq || seq <= (latestSeqBySurface[surfaceId] ?: Long.MIN_VALUE)

    /**
     * Who leaves when a newcomer finds the collection full (plan 028a §1.3), first match wins:
     * the oldest offline entry, then the least recently updated unpinned live entry that is not
     * the primary, then the unpinned primary, then the least recently updated pinned entry.
     */
    private fun evictionCandidate(): String {
        val primary = primarySurfaceId()
        val recency = compareBy<Resident> { it.lastUpdatedOrder }.thenBy { it.startedOrder }.thenBy { it.surfaceId }
        val all = residents.values.toList()
        all.filter { it.content.isOffline }
            .minWithOrNull(compareBy<Resident> { it.content.knownAtWallMs ?: Long.MIN_VALUE }.then(recency))
            ?.let { return it.surfaceId }
        val unpinned = all.filter { !it.content.userPinned }
        unpinned.filter { it.surfaceId != primary }.minWithOrNull(recency)?.let { return it.surfaceId }
        unpinned.firstOrNull { it.surfaceId == primary }?.let { return it.surfaceId }
        return all.minWith(recency).surfaceId
    }

    private fun collapseState(
        resident: Resident,
        nowMs: Long,
        alwaysExpanded: Boolean,
    ): ActivityCollapseState = when {
        alwaysExpanded -> ActivityCollapseState.ALWAYS_EXPANDED
        nowMs >= resident.collapseAtMs -> ActivityCollapseState.ELAPSED
        else -> ActivityCollapseState.RUNNING
    }

    companion object {
        const val COLLAPSE_AFTER_MS = 10_000L
        const val FLARE_INTERVAL_MS = 10_000L

        /** A resync's starts follow its clear within tens of milliseconds; the rest is link margin. */
        const val RESEND_GRACE_MS = 2_000L
        const val NO_SELECTED_ACTION = -1
    }
}

internal object ActivityPresentationSettings {
    private const val PREFS = "activity_presentation"
    private const val ALWAYS_EXPANDED = "always_expanded"
    private const val LAUNCHER_BACKEND = "launcher.backend"
    private const val PHONE_LAUNCHER_BACKEND = "launcher.backend.phone"
    private const val ANNOUNCED_LAUNCHER_BUNDLE = "launcher.bundle.announced"

    fun alwaysExpanded(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(ALWAYS_EXPANDED, false)

    fun setAlwaysExpanded(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ALWAYS_EXPANDED, enabled)
            .apply()
    }

    /**
     * The launcher backend lives in this store, the one the phone's settings already write,
     * rather than a preferences file of its own. Absent means the legacy launcher.
     */
    fun launcherBackend(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(LAUNCHER_BACKEND, null)

    fun setLauncherBackend(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LAUNCHER_BACKEND, value)
            .apply()
    }

    /**
     * The phone's explicit backend as last announced, kept apart from the glasses' own choice so
     * neither ever overwrites the other, and across a link loss so the launcher does not flip when
     * the phone goes away. A phone announcing no opinion clears it.
     */
    fun phoneLauncherBackend(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PHONE_LAUNCHER_BACKEND, null)

    fun setPhoneLauncherBackend(context: Context, value: String?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(PHONE_LAUNCHER_BACKEND, null) == value) return
        prefs.edit()
            .apply { if (value == null) remove(PHONE_LAUNCHER_BACKEND) else putString(PHONE_LAUNCHER_BACKEND, value) }
            .apply()
    }

    /**
     * The launcher-bundle version the last phone announcement negotiated, null before any. It
     * outlives link losses and reboots so the default launcher does not follow the live link.
     */
    fun announcedLauncherBundle(context: Context): Int? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(ANNOUNCED_LAUNCHER_BUNDLE)) prefs.getInt(ANNOUNCED_LAUNCHER_BUNDLE, 0) else null
    }

    fun setAnnouncedLauncherBundle(context: Context, version: Int) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(ANNOUNCED_LAUNCHER_BUNDLE) && prefs.getInt(ANNOUNCED_LAUNCHER_BUNDLE, 0) == version) return
        prefs.edit().putInt(ANNOUNCED_LAUNCHER_BUNDLE, version).apply()
    }

    /** The backend selection's store over these preferences. */
    fun backendStore(context: Context): LauncherBackendSelection.Store {
        val app = context.applicationContext ?: context
        return object : LauncherBackendSelection.Store {
            override fun phoneBackend(): String? = phoneLauncherBackend(app)
            override fun setPhoneBackend(value: String?) = setPhoneLauncherBackend(app, value)
            override fun glassesBackend(): String? = launcherBackend(app)
            override fun setGlassesBackend(value: String) = setLauncherBackend(app, value)
            override fun announcedBundleVersion(): Int? = announcedLauncherBundle(app)
            override fun setAnnouncedBundleVersion(version: Int) = setAnnouncedLauncherBundle(app, version)
        }
    }
}

internal object ActivityController {
    private val main = Handler(Looper.getMainLooper())
    private val state = ActivityStateMachine()
    private val listeners = CopyOnWriteArrayList<(ActivityRenderState) -> Unit>()
    private var deadlineTask: Runnable? = null
    private var context: Context? = null
    private var surfaceUnsubscribe: (() -> Unit)? = null
    private var pinUnsubscribe: (() -> Unit)? = null
    private var ambientUnsubscribe: (() -> Unit)? = null
    private var foregroundUnsubscribe: (() -> Unit)? = null
    private var cameraOverlayActive = false
    private var sessionOpen = false
    private var latestRender = ActivityRenderState()
    private var launcherVersion = 0

    /** The bundle version the collection capacity was last sized for, from a phone announcement. */
    private var capacityVersion = 0

    /** Live entries held as last known while the phone link is down. */
    private val staleness = LinkStaleness()

    /**
     * The phone link changed. Down, every live entry is drawn as last known, on its card and its
     * island, until its own next update; up, nothing changes until those updates arrive.
     */
    fun onPhoneLink(connected: Boolean) {
        runOnMain {
            if (connected) return@runOnMain
            staleness.linkLost(latestRender.collection.filterNot { it.content.isOffline }.map { it.surfaceId })
            publish()
        }
    }

    fun onServiceConnected(context: Context) {
        runOnMain {
            this.context = context.applicationContext
            surfaceUnsubscribe?.invoke()
            pinUnsubscribe?.invoke()
            surfaceUnsubscribe = SurfaceController.observe { contextChanged() }
            pinUnsubscribe = PinController.observe { contextChanged() }
            ambientUnsubscribe?.invoke()
            ambientUnsubscribe = AmbientPreferences.observe { runOnMain(::contextChanged) }
            foregroundUnsubscribe?.invoke()
            foregroundUnsubscribe = AmbientForeground.observe { runOnMain(::contextChanged) }
            publish()
        }
    }

    fun onServiceDestroyed() {
        runOnMain {
            sessionOpen = false
            HudTopBand.launcherShown = false
            surfaceUnsubscribe?.invoke()
            surfaceUnsubscribe = null
            pinUnsubscribe?.invoke()
            pinUnsubscribe = null
            ambientUnsubscribe?.invoke()
            ambientUnsubscribe = null
            foregroundUnsubscribe?.invoke()
            foregroundUnsubscribe = null
            cancelDeadline()
            context = null
        }
    }

    fun observe(listener: (ActivityRenderState) -> Unit): () -> Unit {
        listeners += listener
        listener(latestRender)
        return { listeners.remove(listener) }
    }

    fun handleActivityEnvelope(context: Context, envelope: BusEnvelope): Boolean = when (envelope.path) {
        BusPaths.ACTIVITY_START -> {
            runOnMain { start(envelope) }
            true
        }
        BusPaths.ACTIVITY_UPDATE -> {
            runOnMain { update(context.applicationContext, envelope) }
            true
        }
        BusPaths.ACTIVITY_END -> {
            runOnMain { end(envelope) }
            true
        }
        else -> false
    }

    fun setCameraOverlayActive(active: Boolean) {
        runOnMain {
            if (cameraOverlayActive == active) return@runOnMain
            cameraOverlayActive = active
            contextChanged()
        }
    }

    fun onLauncherVisibilityChanged() {
        runOnMain {
            HudTopBand.launcherShown = sessionOpen || LauncherOverlayRenderer.isShown()
            contextChanged()
        }
    }

    fun setAlwaysExpanded(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        ActivityPresentationSettings.setAlwaysExpanded(appContext, enabled)
        runOnMain {
            if (this.context != null) contextChanged()
        }
    }

    fun isPresenting(): Boolean = latestRender.primary != null

    /**
     * The pair's launcher-bundle version changed: the collection takes its capacity, and the
     * phone's stamps are read only while it is negotiated.
     */
    fun onLauncherNegotiated(version: Int, linkLost: Boolean = false) {
        runOnMain {
            launcherVersion = version
            // A link loss is not a downgrade: the phone keeps its collection until it announces
            // again, and trimming here would drop offline entries the phone still holds.
            if (linkLost) return@runOnMain
            if (version != capacityVersion) {
                capacityVersion = version
                val evicted = state.setCapacity(ActivitySurfaceContract.effectiveCollectionCapacity(version))
                if (evicted.isNotEmpty()) log("activity collection trimmed count=${evicted.size}")
            }
            // Every announcement may change whether the bundle's ambient presentation applies.
            publish()
            PinController.refreshKeptOff()
        }
    }

    private fun start(envelope: BusEnvelope) {
        val payload = envelope.payload
        val validation = ActivitySurfaceContract.validateStart(payload, hubStamps = LauncherInteractiveContract.isActive(launcherVersion))
        if (validation !is ActivitySurfaceValidationResult.Valid) {
            log("activity rejected code=${ActivitySurfaceContract.ERROR_INVALID_ACTIVITY}")
            return
        }
        val identity = identity(payload) ?: run {
            log("activity rejected code=${ActivitySurfaceContract.ERROR_INVALID_ACTIVITY}")
            return
        }
        val now = SystemClock.elapsedRealtime()
        when (
            val result = state.start(
                surfaceId = identity.first,
                ownerPluginId = identity.second,
                seq = payload.optLong("seq", Long.MIN_VALUE),
                content = validation.content,
                nowMs = now,
            )
        ) {
            is ActivityMutation.Applied -> {
                staleness.confirmed(result.surfaceId, System.currentTimeMillis())
                result.replacedSurfaceId?.let {
                    reportClosed(it, ActivityCloseReason.REPLACED)
                }
                publishEvent(result, now)
            }
            ActivityMutation.DroppedStale ->
                log("activity dropped stale id=${identity.first}")
            // Only a destination outside the owner's own pages gets here; the device log must say so.
            else -> log("activity start ignored id=${identity.first} reason=destination")
        }
    }

    private fun update(context: Context, envelope: BusEnvelope) {
        val payload = envelope.payload
        val validation = ActivitySurfaceContract.validateUpdate(payload, hubStamps = LauncherInteractiveContract.isActive(launcherVersion))
        if (validation !is ActivitySurfacePatchResult.Valid) {
            log("activity update rejected code=${ActivitySurfaceContract.ERROR_INVALID_ACTIVITY}")
            return
        }
        val identity = identity(payload) ?: run {
            log("activity update rejected code=${ActivitySurfaceContract.ERROR_INVALID_ACTIVITY}")
            return
        }
        val now = SystemClock.elapsedRealtime()
        when (
            val result = state.update(
                surfaceId = identity.first,
                seq = payload.optLong("seq", Long.MIN_VALUE),
                patch = validation.patch,
                nowMs = now,
            )
        ) {
            is ActivityMutation.Applied -> {
                staleness.confirmed(result.surfaceId, System.currentTimeMillis())
                DisplayWakePolicy.requestWake(
                    context,
                    DisplayWakeKind.ACTIVITY,
                    // Nothing of an owner kept off the glasses would light up.
                    requested = result.significant && state.wakeDisplayRequested(result.surfaceId) &&
                        mayWakeForActivity(identity.second),
                )
                publishEvent(result, now)
            }
            ActivityMutation.DroppedStale ->
                log("activity update dropped stale id=${identity.first}")
            // No such resident, an offline entry asked to revive, or a destination outside the owner.
            else -> log("activity update ignored id=${identity.first}")
        }
    }

    private fun end(envelope: BusEnvelope) {
        val payload = envelope.payload
        val seq = payload.optLong("seq", Long.MIN_VALUE)
        if (ActivitySurfaceContract.isEmptySlotAssert(payload)) {
            when (state.clearAll(seq, SystemClock.elapsedRealtime())) {
                is ActivityMutation.Cleared -> publish()
                ActivityMutation.DroppedStale -> log("activity empty assert dropped stale")
                else -> Unit
            }
            return
        }
        val identity = identity(payload) ?: return
        when (state.end(identity.first, seq)) {
            is ActivityMutation.Removed -> publish()
            ActivityMutation.DroppedStale ->
                log("activity end dropped stale id=${identity.first}")
            else -> log("activity end ignored id=${identity.first} reason=unknown")
        }
    }

    private fun publishEvent(result: ActivityMutation.Applied, nowMs: Long) {
        val ambient = launcherAmbient()
        val event = state.presentEvent(
            surfaceId = result.surfaceId,
            context = presentationContext(ambient),
            significant = result.significant,
            urgent = result.urgent,
            nowMs = nowMs,
            alwaysExpanded = alwaysExpanded(),
            sizeOf = ambientSizes(ambient),
            mode = ambientMode(ambient),
            keptOff = hiddenIslands(ambient),
            displayOf = ambientDisplays(ambient),
        )
        if (result.significant && event.presentation == ActivityPresentation.PULSE) {
            log("activity flare throttled id=${result.surfaceId}")
        }
        if (result.urgent && !event.urgent) {
            log("activity urgent tone throttled id=${result.surfaceId}")
        }
        publish(
            eventSurfaceId = result.surfaceId,
            eventPresentation = event.presentation,
            eventUrgent = event.urgent,
            nowMs = nowMs,
        )
    }

    private fun publish(
        eventSurfaceId: String? = null,
        eventPresentation: ActivityPresentation? = null,
        eventUrgent: Boolean = false,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ) {
        val ambient = launcherAmbient()
        latestRender = staleness.apply(state.snapshot(
            nowMs = nowMs,
            context = presentationContext(ambient),
            pinCorner = PinController.presentablePin()?.content?.position,
            alwaysExpanded = alwaysExpanded(),
            eventSurfaceId = eventSurfaceId,
            eventPresentation = eventPresentation,
            eventUrgent = eventUrgent,
            sizeOf = ambientSizes(ambient),
            mode = ambientMode(ambient),
            keptOff = hiddenIslands(ambient),
            displayOf = ambientDisplays(ambient),
        ))
        // A route lives as long as its activity: ended or offline, its geometry and heading go.
        RouteLive.retain(
            live = latestRender.collection.filterNot { it.content.isOffline }.mapTo(mutableSetOf()) { it.ownerPluginId },
            offline = latestRender.collection.filter { it.content.isOffline }.mapTo(mutableSetOf()) { it.ownerPluginId },
        )
        listeners.forEach { listener -> runCatching { listener(latestRender) } }
        scheduleDeadline(nowMs)
    }

    private fun contextChanged() {
        publish()
    }

    /**
     * The launcher bundle's ambient presentation (plan 028a §8.1-§8.2) is the new launcher's, over
     * a pair whose last announcement negotiated the bundle; a link loss keeps it, as it keeps the
     * backend. The classic launcher and an older phone keep the islands of the hub before the
     * bundle: no foreground policy, no saved size, an app in front treated as the home.
     */
    internal fun launcherAmbient(): Boolean =
        (GlassesHub.launcherInteractiveActive() || GlassesHub.launcherBundleHeldThroughLoss()) &&
            NexusInput.backend == LauncherBackend.SESSION

    private fun ambientDisplays(ambient: Boolean): (String) -> ActivityDisplayPreference =
        if (ambient) AmbientPreferences::display else { _ -> ActivityDisplayPreference.DEFAULT }

    private fun ambientSizes(ambient: Boolean): (String) -> AmbientSize? =
        if (ambient) { owner ->
            AmbientPreferences.effectiveSize(owner).takeIf {
                com.anezium.rokidbus.shared.AmbientPreferencesContract.hasSizeChoice(owner)
            }
        } else { _ -> null }

    private fun ambientMode(ambient: Boolean): ForegroundAmbientMode =
        if (ambient) AmbientForeground.mode() else ForegroundAmbientMode.RESIDENTS

    /**
     * Whether the user keeps [owner]'s island and pin off the glasses. Chosen on the phone, it
     * applies like the other ambient preferences: only with the bundle's ambient presentation.
     */
    internal fun keptOffGlasses(owner: String): Boolean = keptOff(launcherAmbient())(owner)

    private fun mayWakeForActivity(owner: String): Boolean {
        val ambient = launcherAmbient()
        if (keptOff(ambient)(owner)) return false
        if (!ambient) return true
        if (sessionOpen || cameraOverlayActive || ambientMode(true) == ForegroundAmbientMode.NOTHING) return false
        return when (AmbientPreferences.display(owner).mode) {
            ActivityDisplayMode.HIDDEN -> false
            ActivityDisplayMode.HOME -> presentationContext(true) == ActivityPresentationContext.IDLE_HOME
            else -> true
        }
    }

    private fun keptOff(ambient: Boolean): (String) -> Boolean =
        if (ambient) AmbientPreferences::keptOffGlasses else { _ -> false }

    private fun hiddenIslands(ambient: Boolean): (String) -> Boolean {
        val preference = keptOff(ambient)
        // The session already renders the collection and its pages; ambient islands cover its chrome.
        return { owner -> sessionOpen || preference(owner) }
    }

    /**
     * With the bundle's ambient presentation, the open Nexus session counts as the launcher and the
     * foreground resolver tells the home from a native app; without it, as before the bundle, only
     * the classic launcher's overlay does, and anything else is the home.
     */
    private fun presentationContext(ambient: Boolean): ActivityPresentationContext = when {
        cameraOverlayActive -> ActivityPresentationContext.CAMERA_OVERLAY
        SurfaceController.activeSurface() != null -> ActivityPresentationContext.ACTIVE_SURFACE
        LauncherOverlayRenderer.isShown() || (ambient && sessionOpen) -> ActivityPresentationContext.NEXUS_LAUNCHER
        !ambient || AmbientForeground.homeInFront -> ActivityPresentationContext.IDLE_HOME
        else -> ActivityPresentationContext.NATIVE_APP
    }

    /** The launcher backend changed: the islands follow whether the bundle's ambient presentation applies. */
    fun onLauncherBackendChanged() {
        runOnMain {
            contextChanged()
            PinController.refreshKeptOff()
        }
    }

    /** The Nexus session opened or closed; told by the session host, on the main thread. */
    fun setSessionOpen(open: Boolean) {
        runOnMain {
            if (sessionOpen == open) return@runOnMain
            sessionOpen = open
            onLauncherVisibilityChanged()
        }
    }

    private fun alwaysExpanded(): Boolean =
        context?.let(ActivityPresentationSettings::alwaysExpanded) ?: false

    private fun scheduleDeadline(nowMs: Long) {
        cancelDeadline()
        val deadline = state.nextDeadlineMs(nowMs, alwaysExpanded(), ambientDisplays(launcherAmbient())) ?: return
        val task = Runnable {
            deadlineTask = null
            val expired = state.expire(SystemClock.elapsedRealtime(), ambientDisplays(launcherAmbient()))
            expired.forEach { reportClosed(it, ActivityCloseReason.MAX_DURATION) }
            publish()
        }
        deadlineTask = task
        main.postDelayed(task, (deadline - nowMs).coerceAtLeast(0L))
    }

    private fun cancelDeadline() {
        deadlineTask?.let(main::removeCallbacks)
        deadlineTask = null
    }

    private fun reportClosed(surfaceId: String, reason: ActivityCloseReason) {
        GlassesHub.sendToPhone(
            BusPaths.ACTIVITY_CLOSED,
            ActivitySurfaceContract.closedPayload(surfaceId, reason),
        )
    }

    private fun identity(payload: org.json.JSONObject): Pair<String, String>? {
        val surfaceId = payload.optString("surfaceId")
        val ownerPluginId = payload.optString("ownerPluginId")
        if (surfaceId.isBlank() || ownerPluginId.isBlank()) return null
        if (surfaceId != "$ownerPluginId:${ActivitySurfaceContract.LOCAL_SURFACE_ID}") return null
        return surfaceId to ownerPluginId
    }

}
