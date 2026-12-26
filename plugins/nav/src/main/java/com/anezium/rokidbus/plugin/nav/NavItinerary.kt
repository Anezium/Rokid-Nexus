package com.anezium.rokidbus.plugin.nav

import com.anezium.rokidbus.client.plugin.NexusGuidanceGlyphs
import com.anezium.rokidbus.shared.RouteGeometryContract
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class NavMode { WALK, TRANSIT }

internal fun Instant.localTime(): String = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(this)

internal data class NavStop(
    val place: NavDestination,
    val track: String?,
    val arrival: Instant?,
    val departure: Instant?,
) {
    val label get() = place.name + (track?.let { " · platform $it" } ?: "")
}

internal class NavRide(
    val mode: String,
    val line: String,
    val headsign: String?,
    val from: NavStop,
    val to: NavStop,
    val start: Instant,
    val end: Instant,
    val scheduledStart: Instant?,
    val scheduledEnd: Instant?,
    val realTime: Boolean,
    val intermediate: List<NavStop>?,
    val stopMeters: List<Double>,
) {
    val glyph = NexusGuidanceGlyphs.forTransitMode(mode) ?: NavText.ROUTE_GLYPH
    val timing get() = if (realTime) "Estimate" else "Scheduled"
    val departure get() = "$timing ${start.localTime()}"
    val arrival get() = "$timing ${end.localTime()}"
    val direction get() = headsign?.let { " toward $it" }.orEmpty()
}

internal data class NavLeg(val route: NavRoute, val ride: NavRide? = null)

internal class NavItinerary(
    val destination: NavDestination,
    val legs: List<NavLeg>,
    val durationSeconds: Int,
    val start: Instant? = null,
    val end: Instant? = null,
) {
    val rides = legs.mapNotNull { it.ride }
    val transfers = (rides.size - 1).coerceAtLeast(0)
    val summary: String get() {
        val lines = rides.joinToString(" → ") { it.line }.ifEmpty { "Walk only" }
        val times = if (start != null && end != null) " · ${start.localTime()} → ${end.localTime()}" else ""
        return "$lines$times · ${(durationSeconds + 59) / 60} min · $transfers transfer" + if (transfers == 1) "" else "s"
    }

    companion object {
        fun walk(route: NavRoute) = NavItinerary(route.destination, listOf(NavLeg(route)), route.durationSeconds)
    }
}

internal object NavTransitParser {
    fun parse(body: JSONObject, origin: GeoPoint, destination: NavDestination): List<NavItinerary> {
        val plans = body.optJSONArray("itineraries")?.let { options ->
            (0 until minOf(options.length(), 32)).asSequence().mapNotNull { index ->
                check(!Thread.currentThread().isInterrupted) { "Request cancelled" }
                try {
                    itinerary(options.getJSONObject(index), origin, destination)
                } catch (_: Exception) {
                    // A broken alternative cannot remove a valid sibling or silently drop a leg.
                    null
                }
            }.take(3).toList()
        }.orEmpty()
        if (plans.isNotEmpty()) return plans
        return listOf(NavItinerary.walk(TransitousRouteParser.parse(body, destination)))
    }

    private fun itinerary(item: JSONObject, origin: GeoPoint, destination: NavDestination): NavItinerary {
        require(!item.cancelled())
        val raw = item.getJSONArray("legs")
        require(raw.length() in 1..16)
        val inputs = List(raw.length()) { index ->
            raw.getJSONObject(index).also { leg ->
                require(!leg.cancelled() && leg.optJSONObject("from")?.cancelled() != true && leg.optJSONObject("to")?.cancelled() != true)
            }
        }
        var previous: GeoPoint? = null
        var points = 0
        val legs = inputs.mapIndexedNotNull { index, leg ->
            val part = if (leg.mode() == "WALK") {
                val target = if (index == inputs.lastIndex) destination else stop(inputs[index + 1].getJSONObject("from")).place
                NavLeg(TransitousRouteParser.walkLeg(leg, target, origin) ?: return@mapIndexedNotNull null)
            } else ride(leg, origin)
            val route = part.route
            points += route.points.size
            require(points <= RoutePolyline.MAX_POINTS)
            previous?.let { require(route.line.distance(it, route.points.first()) <= 150) }
            previous = route.points.last()
            part
        }
        require(legs.isNotEmpty())
        val rides = legs.mapNotNull { it.ride }
        require(rides.zipWithNext().all { (first, second) -> first.end <= second.start })
        val line = legs.first().route.line
        require(line.distance(legs.last().route.points.last(), destination.point) <= 150)
        // The entire overview, including its margin, must fit the native map.
        val extent = legs.flatMap { it.route.line.meters } + line.toMeters(destination.point)
        val limit = RouteGeometryContract.MAX_SPAN_METERS / 1.25
        require(extent.maxOf { it.x } - extent.minOf { it.x } <= limit && extent.maxOf { it.y } - extent.minOf { it.y } <= limit)
        val start = item.time("startTime") ?: inputs.first().time("startTime") ?: legs.first().ride?.start
        val end = item.time("endTime") ?: inputs.last().time("endTime") ?: legs.last().ride?.end
        val seconds = if (start != null && end != null) Duration.between(start, end).seconds else
            item.optLong("duration", legs.singleOrNull()?.route?.durationSeconds?.toLong() ?: 0)
        require(seconds in 1..43_200L)
        return NavItinerary(destination, legs, seconds.toInt(), start, end)
    }

    private fun ride(leg: JSONObject, origin: GeoPoint): NavLeg {
        val mode = leg.mode()
        val glyph = NexusGuidanceGlyphs.forTransitMode(mode)
        require(glyph != NexusGuidanceGlyphs.WALK && (glyph != null || mode in OTHER_MODES))
        val from = stop(leg.getJSONObject("from"))
        val to = stop(leg.getJSONObject("to"))
        val scheduledStart = leg.time("scheduledStartTime") ?: leg.getJSONObject("from").time("scheduledDeparture")
        val scheduledEnd = leg.time("scheduledEndTime") ?: leg.getJSONObject("to").time("scheduledArrival")
        val reportedStart = leg.time("startTime") ?: from.departure
        val reportedEnd = leg.time("endTime") ?: to.arrival
        val start = reportedStart ?: requireNotNull(scheduledStart)
        val end = reportedEnd ?: requireNotNull(scheduledEnd)
        val duration = Duration.between(start, end).seconds
        require(duration in 1..43_200L)
        val intermediate = leg.optJSONArray("intermediateStops")?.let { array ->
            require(array.length() <= 128)
            (0 until array.length()).mapNotNull { array.getJSONObject(it).takeUnless { json -> json.cancelled() }?.let(::stop) }
        }
        val shape = leg.getJSONObject("legGeometry")
        val points = RoutePolyline.decode(shape.getString("points"), shape.getInt("precision"))
        val line = RouteLine(points, origin)
        require(line.lengthMeters in 1.0..100_000.0)
        require(line.distance(points.first(), from.place.point) <= 150 && line.distance(points.last(), to.place.point) <= 150)
        val stops = intermediate?.let { projectStops(line, it) }
        val ride = NavRide(
            mode, leg.label("routeShortName") ?: leg.label("displayName") ?: leg.label("routeLongName") ?: mode,
            leg.label("headsign") ?: leg.optJSONObject("tripTo")?.label("name"), from, to, start, end,
            scheduledStart, scheduledEnd, leg.optBoolean("realTime") && reportedStart != null && reportedEnd != null,
            intermediate.takeIf { stops != null }, stops.orEmpty(),
        )
        return NavLeg(NavRoute(to.place, points, duration.toInt(), listOf(RouteStep(line.lengthMeters, "ARRIVE", to.place.name)), origin = origin), ride)
    }

    private fun projectStops(line: RouteLine, stops: List<NavStop>): List<Double>? {
        var along = 0.0
        return stops.map {
            val projected = line.project(it.place.point, minimum = along)
            if (projected.distanceMeters > 150 || projected.alongMeters <= along || projected.alongMeters >= line.lengthMeters) return null
            along = projected.alongMeters
            along
        }
    }

    private fun stop(json: JSONObject): NavStop {
        require(!json.cancelled())
        return NavStop(
            NavDestination(requireNotNull(json.label("name")), GeoPoint(json.getDouble("lat"), json.getDouble("lon"))),
            json.label("track") ?: json.label("platform") ?: json.label("scheduledTrack"),
            json.time("arrival"), json.time("departure"),
        )
    }

    private val OTHER_MODES = setOf("FERRY", "FUNICULAR", "AERIAL_LIFT", "AREAL_LIFT", "OTHER", "AIRPLANE")

    private fun JSONObject.mode() = getString("mode").trim().uppercase(Locale.ROOT)
    private fun JSONObject.label(key: String) = (opt(key) as? String)?.let { NavText.fit(it, 120) }?.takeIf(String::isNotBlank)
    private fun JSONObject.time(key: String) = label(key)?.let {
        OffsetDateTime.parse(it).toInstant().also { time -> require(time.epochSecond in 0..253402300799L) }
    }
    private fun JSONObject.cancelled() = optBoolean("cancelled") || optBoolean("canceled")
}
