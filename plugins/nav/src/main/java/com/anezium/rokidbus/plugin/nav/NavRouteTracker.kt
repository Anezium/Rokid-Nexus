package com.anezium.rokidbus.plugin.nav

import com.anezium.rokidbus.shared.ActivitySurfaceContract
import com.anezium.rokidbus.shared.RoutePositionQuality
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * One location fix. [bearing] is the course over ground, present only when the fix carried a
 * bearing and a walking speed; a phone standing still reports a meaningless one.
 */
internal data class NavFix(
    val point: GeoPoint,
    val accuracyMeters: Double,
    val elapsedMs: Long,
    val bearing: Int? = null,
    val bearingAccuracyDeg: Double? = null,
)

internal enum class RouteQuality(val message: String) {
    WAITING("Waiting for GPS"),
    STALE("GPS signal lost"),
    INACCURATE("GPS accuracy too low"),
    OFF_ROUTE("Off route"),
    TRACKING("On route"),
    ARRIVED("Arrived"),
}

/**
 * What the tracker knows at [atMs] (elapsed realtime). [position] is where the wearer was last
 * seen: the current fix while it is trusted, else the last trusted one, kept with its time
 * [positionAtMs] so its age can be told; it is null only before any trusted fix. [bearing] belongs
 * to the current fix alone and is never carried over to a later one.
 */
internal data class NavRouteSnapshot(
    val route: NavRoute,
    val progressMeters: Double = 0.0,
    val position: GeoPoint? = null,
    val positionAtMs: Long? = null,
    val bearing: Int? = null,
    val bearingAccuracyDeg: Double? = null,
    val quality: RouteQuality = RouteQuality.WAITING,
    val atMs: Long = 0L,
    /** The street tiles loaded for this journey's views; none until the map asks for them. */
    val basemap: NavBasemapTiles = NavBasemapTiles.NONE,
    val itinerary: NavItinerary? = null,
    val legIndex: Int = 0,
    val riding: Boolean = false,
) {
    val ride get() = itinerary?.legs?.get(legIndex)?.ride
    val nextRide get() = itinerary?.legs?.getOrNull(legIndex + 1)?.ride
    val stopsLeft get() = ride?.let { leg ->
        leg.intermediate?.let { 1 + leg.stopMeters.count { it > progressMeters + 10 } }
    }

    val remainingMeters: Double get() = (route.lengthMeters - progressMeters).coerceAtLeast(0.0)

    val alightingSoon get() = ride != null && riding && (stopsLeft == 1 || remainingMeters <= 150)
    private val progressPercent get() = (progressMeters * 100.0 / route.lengthMeters).roundToInt().coerceIn(0, 100)

    val stepIndex: Int
        get() = route.steps.indexOfFirst { it.atMeters > progressMeters - 12.0 }.takeIf { it >= 0 } ?: route.steps.lastIndex

    val nextStep: RouteStep get() = route.steps[stepIndex]

    val stepDistanceMeters: Double get() = (nextStep.atMeters - progressMeters).coerceAtLeast(0.0)

    /** Live while the current fix is trusted, stale with only an older one, none before any. */
    val positionQuality: RoutePositionQuality
        get() = when {
            position == null -> RoutePositionQuality.NONE
            quality == RouteQuality.TRACKING || quality == RouteQuality.ARRIVED || quality == RouteQuality.OFF_ROUTE ->
                RoutePositionQuality.LIVE
            else -> RoutePositionQuality.STALE
        }

    /** Whole seconds since the fix [position] comes from; null without a position. */
    val fixAgeS: Int?
        get() = positionAtMs?.takeIf { position != null }?.let { ((atMs - it).coerceAtLeast(0L) / 1000L).toInt() }

    /** The heading to draw: only a fresh fix's own bearing, never with a degraded position. */
    val liveBearing: Int? get() = bearing?.takeIf { positionQuality == RoutePositionQuality.LIVE }

    /** Minutes left at the planner's walking pace, never below one. */
    val remainingMinutes: Int
        get() = ceil(route.durationSeconds * remainingMeters / route.lengthMeters / 60.0).toInt().coerceAtLeast(1)

    fun guidance(): NavGuidance {
        if (ride != null && quality == RouteQuality.TRACKING) return rideGuidance(requireNotNull(ride))
        val moving = quality == RouteQuality.TRACKING
        val arrived = quality == RouteQuality.ARRIVED
        val instruction = if (nextStep.direction == "ARRIVE") "Follow the route to ${route.destination.name}" else nextStep.instruction
        val stepDistance = distanceLabel(stepDistanceMeters)
        val secondary = if (moving) nextStep.street.ifBlank { nextStep.instruction } else route.destination.name.substringBefore(", ")
        val detail = if (moving) listOf(instruction).filter { it != secondary } else listOf(quality.message)
        val walk = NavGuidance(
            source = NavSource.NEXUS,
            glyph = if (arrived) "arrive" else if (moving && nextStep.direction != "ARRIVE") nextStep.glyph else NavText.ROUTE_GLYPH,
            primary = if (arrived) {
                "Arrived"
            } else if (moving) {
                stepDistance
            } else {
                when (quality) {
                    RouteQuality.STALE -> "GPS lost"
                    RouteQuality.INACCURATE -> "Low accuracy"
                    RouteQuality.OFF_ROUTE -> "Off route"
                    else -> "Waiting GPS"
                }
            },
            secondary = NavText.fit(secondary, 28),
            street = secondary,
            eta = if (moving) "~$remainingMinutes min".take(8) else null,
            // Compare before clipping: the two text slots have different limits.
            detail = detail.map { NavText.fit(it, 32) },
            wholeDetail = detail,
            measure = distanceLabel(remainingMeters).takeUnless { moving && it == stepDistance }?.take(8),
            progressPercent = progressPercent,
            stepKey = "nexus|${quality.name}|$stepIndex",
            imminent = moving && nextStep.direction != "ARRIVE" && stepDistanceMeters <= 25.0,
            arrived = arrived,
            instruction = if (moving) instruction else quality.message,
        )
        if (itinerary == null) return walk
        val context = nextRide?.takeIf { moving }?.let { "${it.line} · ${it.departure} · ${it.from.place.name}" }
        val lines = detail + listOfNotNull(context)
        return walk.copy(
            stepKey = "leg$legIndex|${walk.stepKey}",
            badge = (ride ?: nextRide)?.line?.let { NavText.fit(it, 5) },
            detail = lines.map { NavText.fit(it, 32) },
            wholeDetail = lines,
            instruction = listOfNotNull(walk.instruction, context).joinToString(" · "),
            sourceLabel = "Transit journey",
        )
    }

    private fun rideGuidance(leg: NavRide): NavGuidance {
        val left = stopsLeft
        val near = alightingSoon
        val stop = if (riding) leg.to.label else leg.from.label
        val time = if (riding) leg.arrival else leg.departure
        val action = if (riding) "Alight at $stop" else "Board ${leg.line}${leg.direction} at $stop"
        val lines = listOfNotNull(time, leg.headsign?.let { "Toward $it" })
        val track = if (riding && left != null) {
            val count = minOf(leg.stopMeters.size + 2, ActivitySurfaceContract.MAX_TRACK_COUNT)
            if (left < count) NavTrack(count, count - 1 - left, count - 1, NavText.fit(leg.to.place.name, 20)) else null
        } else null
        return NavGuidance(
            source = NavSource.NEXUS,
            sourceLabel = "Transit journey",
            glyph = leg.glyph,
            primary = when {
                !riding -> "Board"
                near -> "Alight soon"
                else -> "Ride"
            },
            secondary = NavText.fit(stop, 28),
            street = stop,
            badge = NavText.fit(leg.line, 5),
            eta = if (riding) (if (leg.realTime) "~" else "S ") + leg.end.localTime() else null,
            detail = lines.map { NavText.fit(it, 32) },
            wholeDetail = lines,
            measure = if (!riding) null else when (left) {
                null -> distanceLabel(remainingMeters)
                1 -> "1 stop"
                else -> "$left stops".takeIf { it.length <= 8 } ?: "$left st"
            },
            track = track,
            progressPercent = progressPercent.takeIf { riding },
            stepKey = "leg$legIndex|${if (riding) "ride" else "board"}",
            imminent = near,
            instruction = "$action · $time",
        )
    }
}

/**
 * Progress only comes from recent, accurate fixes near the expected walking segment, and only
 * moves forward. A fix that is too old or too vague changes the quality, never the progress or
 * the last trusted position.
 */
internal class NavRouteTracker(private val plan: NavItinerary) {
    constructor(route: NavRoute) : this(NavItinerary.walk(route))

    private val itinerary = plan.takeIf { it.rides.isNotEmpty() || it.legs.size > 1 }
    var snapshot = NavRouteSnapshot(plan.legs.first().route, itinerary = itinerary)
        private set
    private var acceptedAtMs: Long? = null
    private var arrivalFixes = 0
    private var stationExit: NavFix? = null
    private var pendingRideJump: PendingRideJump? = null
    private var inaccurate = false
    private var offRoute = false

    fun update(fix: NavFix?, nowMs: Long): NavRouteSnapshot {
        if (snapshot.quality == RouteQuality.ARRIVED) {
            // Arrival is final; only a later fix's bearing could still change, and it is not needed.
            snapshot = snapshot.copy(bearing = null, bearingAccuracyDeg = null, atMs = nowMs)
            return snapshot
        }
        val degraded = when {
            fix == null -> RouteQuality.WAITING
            nowMs - fix.elapsedMs !in 0..STALE_AFTER_MS -> RouteQuality.STALE
            !acceptAccuracy(fix.accuracyMeters) -> RouteQuality.INACCURATE
            else -> null
        }
        if (degraded != null) {
            stationExit = null
            pendingRideJump = null
            arrivalFixes = 0
            // The last trusted position stays, with its own time; its bearing does not.
            snapshot = snapshot.copy(
                quality = if (degraded == RouteQuality.WAITING && snapshot.position != null) RouteQuality.STALE else degraded,
                bearing = null,
                bearingAccuracyDeg = null,
                atMs = nowMs,
            )
            return snapshot
        }
        fix!!
        // Tile arrivals and timer ticks can republish a fix, but cannot move it onto a new leg.
        if (itinerary != null && fix.elapsedMs <= (snapshot.positionAtMs ?: Long.MIN_VALUE)) {
            snapshot = snapshot.copy(atMs = nowMs)
            return snapshot
        }
        val route = snapshot.route
        val ride = snapshot.ride
        // A tunnel can hide several stops. Bound recovery by the elapsed time since
        // the last accepted fix, including when a later leg matches more closely.
        val elapsedSeconds = acceptedAtMs?.let { (fix.elapsedMs - it).coerceAtLeast(0) / 1000.0 }
        val maximum = if (ride != null) {
            snapshot.progressMeters + (elapsedSeconds?.let { 60 + it * RIDE_RECOVERY_MPS } ?: 300.0)
        } else acceptedAtMs?.let { last ->
            snapshot.progressMeters + 50.0 + ((fix.elapsedMs - last).coerceAtLeast(0L) / 1000.0 * 3.0).coerceAtMost(250.0)
        } ?: 300.0
        val projected = route.line.project(fix.point, (snapshot.progressMeters - 25.0).coerceAtLeast(0.0), maximum)
        val progress = projected.alongMeters.coerceAtLeast(snapshot.progressMeters)
        val final = snapshot.legIndex == plan.legs.lastIndex
        val remaining = route.lengthMeters - progress
        val target = if (final && ride == null) plan.destination else route.destination
        val gap = route.line.distance(fix.point, target.point)
        val recovering = snapshot.positionAtMs?.let { fix.elapsedMs - it > STALE_AFTER_MS } == true
        val nearStation = ride != null && remaining <= STATION_RADIUS && gap <= STATION_RADIUS &&
            progress >= route.lengthMeters * 0.5
        // A wide exit fix after a tunnel must stay put before it can end a journey.
        stationExit = when {
            !final || !nearStation -> null
            recovering -> fix
            else -> stationExit?.takeIf { route.line.distance(it.point, fix.point) <= 8.0 }
        }
        val confirmedExit = stationExit?.let { fix.elapsedMs - it.elapsedMs >= 5_000 } == true
        val atDestination = when {
            ride != null -> nearStation && (remaining <= 35 && gap <= 35 || !final && recovering)
            final -> remaining <= 35 && gap <= ARRIVAL_RADIUS_METERS && fix.accuracyMeters <= ARRIVAL_RADIUS_METERS
            route.lengthMeters <= 35 -> gap <= (route.lengthMeters * 0.45).coerceIn(8.0, 15.0) &&
                gap < route.line.distance(fix.point, route.points.first()) && fix.accuracyMeters <= 30
            else -> remaining <= minOf(35.0, route.lengthMeters * 0.4) &&
                gap <= 15 && fix.accuracyMeters <= 30
        }
        val tolerance = if (ride != null) {
            if (offRoute) RIDE_ON_ROUTE_METERS else RIDE_OFF_ROUTE_METERS
        } else if (offRoute) ON_ROUTE_METERS else OFF_ROUTE_METERS
        offRoute = !atDestination && projected.distanceMeters > tolerance
        if (!final && elapsedSeconds != null && (offRoute || recovering)) {
            val next = forwardMatch(fix, projected.distanceMeters, elapsedSeconds, recovering)
            if (next != null) return advance(next, fix, nowMs)
        } else {
            pendingRideJump = null
        }
        if (offRoute) {
            arrivalFixes = 0
            // Where the wearer actually is, not a point snapped onto a route they left.
            snapshot = snapshot.copy(
                quality = RouteQuality.OFF_ROUTE,
                position = fix.point,
                positionAtMs = fix.elapsedMs,
                bearing = fix.bearing,
                bearingAccuracyDeg = fix.bearingAccuracyDeg,
                atMs = nowMs,
            )
            return snapshot
        }
        if (fix.elapsedMs != acceptedAtMs) arrivalFixes = if (atDestination) arrivalFixes + 1 else 0
        if (!final && arrivalFixes >= (if (ride == null) 2 else 1)) {
            return advance(snapshot.legIndex + 1, fix, nowMs)
        }
        acceptedAtMs = fix.elapsedMs
        snapshot = snapshot.copy(
            riding = snapshot.riding || boarded(plan.legs[snapshot.legIndex], progress, fix),
            progressMeters = progress,
            position = if (atDestination || itinerary != null) fix.point else projected.point,
            positionAtMs = fix.elapsedMs,
            bearing = fix.bearing,
            bearingAccuracyDeg = fix.bearingAccuracyDeg,
            quality = if (arrivalFixes >= 2 || confirmedExit) RouteQuality.ARRIVED else RouteQuality.TRACKING,
            atMs = nowMs,
        )
        return snapshot
    }

    // Only jump past a short interchange, never an intervening ride. A shared station
    // or crossing is ambiguous unless the new line is distinctly closer and we are on it.
    private fun forwardMatch(fix: NavFix, currentGap: Double, elapsedSeconds: Double, recovering: Boolean): Int? {
        if (currentGap < 20) {
            pendingRideJump = null
            return null
        }
        // Charge each segment at its own speed; walk legs get no free distance slack.
        val speed = if (snapshot.ride == null) WALK_RECOVERY_MPS else RIDE_RECOVERY_MPS
        val slack = if (snapshot.ride == null) 0.0 else 40.0
        var seconds = elapsedSeconds - (snapshot.remainingMeters - slack).coerceAtLeast(0.0) / speed
        val next = snapshot.legIndex + 1
        for (index in next..minOf(next + 1, plan.legs.lastIndex)) {
            if (seconds <= 0) break
            val leg = plan.legs[index]
            val match = leg.route.line.project(fix.point)
            val legSpeed = if (leg.ride == null) WALK_RECOVERY_MPS else RIDE_RECOVERY_MPS
            if (match.alongMeters <= seconds * legSpeed && match.distanceMeters <= 25 && match.distanceMeters + 20 <= currentGap &&
                match.alongMeters >= maxOf(30.0, fix.accuracyMeters * 2)) {
                if (snapshot.ride == null && !recovering && leg.ride != null) {
                    val pending = pendingRideJump
                    if (pending == null || pending.legIndex != index || match.alongMeters < pending.alongMeters) {
                        pendingRideJump = PendingRideJump(index, match.alongMeters, fix.elapsedMs)
                        return null
                    }
                    val deltaAlong = match.alongMeters - pending.alongMeters
                    val deltaMs = fix.elapsedMs - pending.atMs
                    if (deltaAlong >= 35.0 && deltaMs >= 2_000L &&
                        deltaAlong / (deltaMs / 1000.0) in MIN_RIDE_BOARD_MPS..RIDE_RECOVERY_MPS) {
                        pendingRideJump = null
                        return index
                    }
                    if ((deltaMs >= 4_000L && deltaAlong < 8.0) || deltaMs >= 15_000L) {
                        pendingRideJump = PendingRideJump(index, match.alongMeters, fix.elapsedMs)
                    }
                    return null
                }
                pendingRideJump = null
                return index
            }
            if (leg.ride != null || leg.route.lengthMeters > 250) break
            seconds -= leg.route.lengthMeters / WALK_RECOVERY_MPS
        }
        pendingRideJump = null
        return null
    }

    private fun advance(index: Int, fix: NavFix, nowMs: Long): NavRouteSnapshot {
        val leg = plan.legs[index]
        val match = leg.route.line.project(fix.point)
        val progress = if (match.distanceMeters <= ON_ROUTE_METERS) match.alongMeters else 0.0
        arrivalFixes = 0
        pendingRideJump = null
        offRoute = false
        acceptedAtMs = fix.elapsedMs
        snapshot = NavRouteSnapshot(
            leg.route, itinerary = itinerary, legIndex = index, basemap = snapshot.basemap,
            position = fix.point, positionAtMs = fix.elapsedMs, quality = RouteQuality.TRACKING, atMs = nowMs,
            progressMeters = progress, bearing = fix.bearing, bearingAccuracyDeg = fix.bearingAccuracyDeg,
            riding = boarded(leg, progress, fix),
        )
        return snapshot
    }

    private fun boarded(leg: NavLeg, progress: Double, fix: NavFix): Boolean =
        leg.ride != null && progress >= minOf(55.0, leg.route.lengthMeters * 0.5) &&
            leg.route.line.distance(fix.point, leg.ride.from.place.point) > 40

    private fun acceptAccuracy(meters: Double): Boolean {
        val limit = if (inaccurate) RECOVER_ACCURACY_METERS else MAX_ACCURACY_METERS
        inaccurate = !meters.isFinite() || meters !in 0.0..limit
        return !inaccurate
    }

    companion object {
        const val STALE_AFTER_MS = 30_000L
        const val MAX_ACCURACY_METERS = 35.0
        private const val RECOVER_ACCURACY_METERS = 30.0
        // GTFS may only supply straight chords between stops up to 150 m from the line.
        private const val RIDE_OFF_ROUTE_METERS = 225.0
        private const val RIDE_ON_ROUTE_METERS = 175.0
        private const val WALK_RECOVERY_MPS = 4.0
        private const val MIN_RIDE_BOARD_MPS = 3.0
        private const val RIDE_RECOVERY_MPS = 90.0
        private const val STATION_RADIUS = 150.0
        const val OFF_ROUTE_METERS = 50.0
        private const val ON_ROUTE_METERS = 40.0
        const val ARRIVAL_RADIUS_METERS = 20.0
    }

    private data class PendingRideJump(val legIndex: Int, val alongMeters: Double, val atMs: Long)
}

internal fun distanceLabel(meters: Double): String = if (meters >= 1000.0) {
    "%.1f km".format(Locale.ROOT, meters / 1000.0)
} else {
    "${(meters / 5.0).roundToInt() * 5} m"
}
