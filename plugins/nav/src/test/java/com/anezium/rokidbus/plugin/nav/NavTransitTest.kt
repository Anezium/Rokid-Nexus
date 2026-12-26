package com.anezium.rokidbus.plugin.nav

import com.anezium.rokidbus.client.plugin.NexusGuidancePlan
import com.anezium.rokidbus.client.plugin.NexusGuidancePlanner
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.PageSurfaceValidationResult
import com.anezium.rokidbus.shared.PageTemplateContract
import com.anezium.rokidbus.shared.RoutePathRole
import com.anezium.rokidbus.shared.RoutePositionQuality
import com.anezium.rokidbus.shared.RouteStopState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun metroFixture() = NavTransitTest::class.java.getResourceAsStream("/transitous-metro-bus.json")!!
    .bufferedReader().use { it.readText() }

internal fun metroPlan(json: String = metroFixture()) =
    NavTransitParser.parse(JSONObject(json), GeoPoint(48.0, 2.0), NavDestination("Park", GeoPoint(48.021, 2.0))).single()

class NavTransitTest {
    private val plan = metroPlan()
    private val tracker = NavRouteTracker(plan)
    private var now = 0L

    private fun move(lat: Double, lon: Double = 2.0, accuracy: Double = 5.0): NavRouteSnapshot {
        now += 60_000
        return tracker.update(NavFix(GeoPoint(lat, lon), accuracy, now), now)
    }

    @Test
    fun `one request returns timed alternatives with walks and named stops`() {
        val body = JSONObject(metroFixture())
        val array = body.getJSONArray("itineraries")
        repeat(4) { array.put(array.getJSONObject(0)) }
        array.put(0, JSONObject().put("cancelled", true))
        val calls = mutableListOf<Map<String, String>>()
        val planner = TransitousPlanner { path, params ->
            assertEquals("/api/v2/plan", path)
            calls += params
            body.toString()
        }
        val plans = planner.itineraries(GeoPoint(48.0, 2.0), plan.destination, NavMode.TRANSIT)
        assertEquals(3, plans.size)
        assertEquals("TRANSIT", calls.single()["transitModes"])
        assertEquals("WALK", calls.single()["directModes"])
        assertEquals("true", calls.single()["detailedLegs"])
        assertEquals("true", calls.single()["detailedTransfers"])
        assertEquals("3", calls.single()["numItineraries"])
        assertEquals(5, plan.legs.size)
        assertTrue(plan.summary.contains("M2 → 24"))
        assertTrue(plan.summary.endsWith("24 min · 1 transfer"))
        val metro = plan.rides.first()
        assertEquals("metro", metro.glyph)
        assertEquals("2", metro.from.track)
        assertTrue(metro.scheduledStart!! < metro.start)
        assertTrue(metro.realTime)
        assertNotNull(metro.intermediate!!.single().arrival)
        assertEquals("bus", plan.rides.last().glyph)
        assertNull(plan.rides.last().headsign)
        assertTrue(plan.rides.last().departure.startsWith("Scheduled"))
    }

    @Test
    fun `direct walking fallback retains real instructions and cancellation wins`() {
        val walk = javaClass.getResourceAsStream("/transitous-public-paris-walk.json")!!.bufferedReader().use { it.readText() }
        val start = GeoPoint(48.853, 2.349)
        val end = NavDestination("City Hall", GeoPoint(48.8566, 2.3522))
        val fallback = TransitousPlanner { _, _ -> walk }.itineraries(start, end, NavMode.TRANSIT).single()
        assertTrue(fallback.rides.isEmpty())
        val walking = TransitousPlanner { _, _ -> walk }.plan(start, end)
        assertEquals(walking.steps, fallback.legs.single().route.steps)
        assertEquals(walking.streets, fallback.legs.single().route.streets)
        assertEquals("ARRIVE", fallback.legs.single().route.steps.single().direction)
        lateinit var planner: TransitousPlanner
        planner = TransitousPlanner { _, _ -> planner.cancel(); walk }
        assertThrows(IllegalStateException::class.java) { planner.itineraries(start, end, NavMode.TRANSIT) }
        assertThrows(IllegalArgumentException::class.java) {
            TransitousPlanner { _, _ -> " ".repeat(4 * 1024 * 1024 + 1) }.itineraries(start, end, NavMode.TRANSIT)
        }
    }

    @Test
    fun `bad legs are rejected whole and absent stop lists cannot imply one stop left`() {
        fun change(edit: (JSONObject) -> Unit): NavItinerary {
            val body = JSONObject(metroFixture())
            edit(body.getJSONArray("itineraries").getJSONObject(0).getJSONArray("legs").getJSONObject(1))
            return metroPlan(body.toString())
        }
        assertThrows(IllegalStateException::class.java) { change { it.put("cancelled", true) } }
        assertThrows(IllegalStateException::class.java) { change { it.getJSONObject("legGeometry").put("points", "?") } }
        assertThrows(IllegalStateException::class.java) { change { it.getJSONObject("to").put("lat", 99) } }
        assertThrows(IllegalStateException::class.java) { change { it.getJSONArray("intermediateStops").put(128, JSONObject()) } }
        val missing = change { it.remove("intermediateStops"); it.remove("routeShortName") }
        val active = NavRouteSnapshot(missing.legs[1].route, itinerary = missing, legIndex = 1, riding = true, quality = RouteQuality.TRACKING)
        assertNull(active.stopsLeft)
        assertNull(active.guidance().track)
        assertFalse(active.guidance().imminent)
        val frames = NavRenderedFrames { 1000L }
        frames.remember(1, active, "route")
        assertNotNull(frames.acknowledgmentDelayMs(emptySet(), null, "route", active))
        val near = active.copy(progressMeters = active.route.lengthMeters - 100)
        assertNull(frames.acknowledgmentDelayMs(emptySet(), null, "route", near))
        assertTrue(active.copy(progressMeters = active.route.lengthMeters - 100).guidance().imminent)
    }

    @Test
    fun `invalid alternative is isolated and ferry uses a neutral glyph`() {
        val body = JSONObject(metroFixture())
        val choices = body.getJSONArray("itineraries")
        val alternative = JSONObject(choices.getJSONObject(0).toString())
        choices.getJSONObject(0).getJSONArray("legs").getJSONObject(1).put("mode", "CAR")
        val ferry = alternative.getJSONArray("legs").getJSONObject(3)
        ferry.put("mode", "FERRY").put("displayName", "River boat").remove("routeShortName")
        choices.put(alternative)
        val ride = metroPlan(body.toString()).rides.last()
        assertEquals("River boat", ride.line)
        assertEquals(NavText.ROUTE_GLYPH, ride.glyph)
    }

    @Test
    fun `walk board ride transfer and final arrival use GPS and emit one urgent update`() {
        val walk = move(48.0)
        assertEquals("turn-left", walk.guidance().glyph)
        assertEquals("Museum Way", walk.guidance().secondary)
        assertTrue(walk.guidance().instruction!!.contains("M2"))
        move(48.001)
        val board = move(48.001)
        assertEquals("Board", board.guidance().primary)
        assertEquals(board.legIndex, tracker.update(NavFix(GeoPoint(48.001, 2.0), 5.0, now), now + 5_000).legIndex)
        assertTrue(board.guidance().instruction!!.contains("North End"))
        assertTrue(board.guidance().instruction!!.contains("platform 2"))
        assertFalse(move(48.001).riding)
        val ride = move(48.003)
        assertTrue(ride.riding)
        assertEquals("M2", ride.guidance().badge)
        assertEquals("2 stops", ride.guidance().measure)
        assertEquals(0, ride.guidance().track!!.at)
        val planner = NexusGuidancePlanner()
        planner.plan(ride.guidance().toGuidanceStep())
        val near = move(48.005)
        assertEquals("1 stop", near.guidance().measure)
        assertEquals(1, near.guidance().track!!.at)
        assertTrue((planner.plan(near.guidance().toGuidanceStep()) as NexusGuidancePlan.Update).urgent)
        assertFalse((planner.plan(move(48.006).guidance().toGuidanceStep()) as NexusGuidancePlan.Update).urgent)
        assertEquals(2, move(48.010).legIndex)
        assertEquals("24", tracker.snapshot.guidance().badge)
        move(48.011)
        assertEquals("Board", move(48.011).guidance().primary)
        assertTrue(move(48.014).guidance().imminent)
        assertEquals(4, move(48.020).legIndex)
        assertFalse(move(48.021).guidance().arrived)
        assertTrue(move(48.021).guidance().arrived)
    }

    @Test
    fun `degraded fixes cannot advance a ride or invent a stop or heading`() {
        move(48.001)
        val ride = move(48.003)
        val stale = tracker.update(null, now + 31_000)
        assertEquals(RoutePositionQuality.STALE, stale.positionQuality)
        assertEquals(ride.position, stale.position)
        assertNull(stale.guidance().track)
        assertNull(stale.liveBearing)
        assertEquals(RouteQuality.INACCURATE, move(48.010, accuracy = 80.0).quality)
        val off = move(48.010, 2.005)
        assertEquals(RouteQuality.OFF_ROUTE, off.quality)
        assertEquals(ride.progressMeters, off.progressMeters, 0.0)
        assertEquals(1, off.legIndex)
        assertTrue(move(48.008).guidance().imminent)
    }

    @Test
    fun `native pages retain the whole journey and only follow the active leg`() {
        fun page(snapshot: NavRouteSnapshot): PageBody.Route {
            val state = NavPageState(snapshot.guidance(), false, false, null, journeyActive = true, journey = snapshot, extended = true)
            val page = NavRoutePage.content(1, state, NavPageText("", "", ""))
            assertTrue(page.actions.single { it.id == NavRoutePage.END_JOURNEY }.confirm)
            val body = page.body as PageBody.Route
            val json = PageTemplateContract.encode(body).toString()
            val decoded = PageTemplateContract.decode(PageSurfaceContract.TEMPLATE_ROUTE, json, page.actions.map { it.id }.toSet(), "nav", extended = true)
            assertTrue(decoded.toString(), decoded is PageSurfaceValidationResult.Valid)
            assertEquals(body, (decoded as PageSurfaceValidationResult.Valid).value)
            assertTrue(body.overview!!.paths.size >= 5)
            assertTrue(body.overview!!.spanMeters > body.follow!!.spanMeters)
            assertNull(body.follow!!.attribution)
            assertTrue(body.facts.any { it.value == NavRoutePage.ROUTE_DATA })
            return body
        }
        val walk = page(move(48.0))
        assertEquals("turn-left", walk.maneuver!!.glyph)
        assertNull(walk.ribbon)
        move(48.001)
        assertEquals("Board · M2", page(move(48.001)).maneuver!!.distance)
        val riding = page(move(48.005))
        assertEquals("metro", riding.maneuver!!.glyph)
        assertTrue(riding.overview!!.paths.any { it.role == RoutePathRole.COMPLETED })
        assertEquals("Plaza", riding.ribbon!!.stops[1].name)
        assertEquals(RouteStopState.ALIGHT, riding.ribbon!!.stops.last().state)
        val stale = page(tracker.update(null, now + 31_000))
        assertNull(stale.ribbon)
        assertFalse(stale.maneuver!!.distance.contains("GPS"))
        assertTrue(stale.facts.any { it.value == RouteQuality.STALE.message })
        assertTrue(stale.facts.none { it.value.contains(" m · Alight") })
    }

    private fun modifiedPlan(edit: (JSONArray) -> Unit): NavItinerary {
        val body = JSONObject(metroFixture())
        edit(body.getJSONArray("itineraries").getJSONObject(0).getJSONArray("legs"))
        return metroPlan(body.toString())
    }

    @Test
    fun instantaneousTransfers() {
        val trip = modifiedPlan { legs ->
            legs.getJSONObject(0).put("duration", 0).put("mode", " walk ")
            val transfer = legs.getJSONObject(2).put("duration", 0)
            transfer.put("to", transfer.getJSONObject("from"))
            transfer.getJSONObject("legGeometry").put("points", "_phqzA_gayB??")
        }
        assertEquals(1, trip.legs.first().route.durationSeconds)
        assertEquals(4, trip.legs.size)
        assertThrows(IllegalStateException::class.java) {
            modifiedPlan { it.getJSONObject(2).getJSONObject("legGeometry").put("points", "_phqzA_gayB??") }
        }
    }

    @Test
    fun offsetTimesLiftAliasesAndSafeActivityLabels() {
        for (mode in listOf("AREAL_LIFT", "AERIAL_LIFT")) {
            val trip = modifiedPlan { legs ->
                val leg = legs.getJSONObject(1).put("mode", mode).put("startTime", "2026-12-26T09:05:00+01:00")
                    .put("routeShortName", "M\u00072").put("headsign", "North\u009fEnd")
                leg.getJSONObject("from").put("name", "Art\u0000Museum")
                leg.getJSONObject("to").put("name", "Main\u007fStation")
                leg.getJSONArray("intermediateStops").getJSONObject(0).put("cancelled", true)
            }
            val ride = trip.rides.first()
            assertEquals(plan.rides.first().start, ride.start)
            assertEquals("M 2", ride.line)
            assertEquals("North End", ride.headsign)
            assertEquals("Art Museum", ride.from.place.name)
            assertEquals("Main Station", ride.to.place.name)
            assertTrue(ride.intermediate!!.isEmpty())
            val board = NavRouteSnapshot(trip.legs[1].route, itinerary = trip, legIndex = 1, quality = RouteQuality.TRACKING)
            board.guidance().toGuidanceStep().toRouteActivity()
        }
        assertThrows(IllegalStateException::class.java) {
            modifiedPlan { it.getJSONObject(1).getJSONObject("from").put("cancelled", true) }
        }
    }

    @Test
    fun unprojectableStopsDisableCountsOnly() {
        val trip = modifiedPlan {
            it.getJSONObject(1).getJSONArray("intermediateStops").getJSONObject(0).put("lon", 2.01)
        }
        assertNull(trip.rides.first().intermediate)
        assertTrue(trip.rides.first().stopMeters.isEmpty())
    }

    @Test
    fun distantOriginAndSingleWalkRetainTimes() {
        val trip = modifiedPlan { legs ->
            repeat(4) { legs.remove(0) }
            legs.getJSONObject(0).put("mode", " walk ")
        }
        assertEquals(plan.start, trip.start)
        assertEquals(plan.end, trip.end)
        assertTrue(trip.rides.isEmpty())
        assertThrows(IllegalStateException::class.java) {
            modifiedPlan { legs ->
                repeat(4) { legs.remove(0) }
                // A 44 km walk reaches the destination but cannot fit the overview margin.
                legs.getJSONObject(0).getJSONObject("legGeometry").put("points", "owpyyA_gayB_glW?")
            }
        }
    }

    @Test
    fun directBoardingAndFinalRide() {
        val trip = modifiedPlan { legs -> legs.remove(4); legs.remove(0) }
        val direct = NavRouteTracker(trip)
        fun fix(lat: Double, ms: Long) = direct.update(NavFix(GeoPoint(lat, 2.0), 5.0, ms), ms)
        assertEquals("Board", fix(48.001, 0).guidance().primary)
        assertTrue(fix(48.003, 30_000).riding)
        assertEquals(1, fix(48.010, 90_000).legIndex)
        fix(48.011, 150_000)
        assertEquals(2, fix(48.011, 151_000).legIndex)
        assertTrue(fix(48.020, 210_000).riding)
        assertTrue(fix(48.020, 211_000).guidance().arrived)
    }

    @Test
    fun shortWalkRequiresTwoConsecutiveDistinctFixesNearTarget() {
        val end = plan.legs.first().route.destination
        val start = GeoPoint(48.0008, 2.0)
        val route = NavRoute(end, listOf(start, end.point), 20, listOf(RouteStep(20.0, "ARRIVE", end.name)))
        val short = NavRouteTracker(NavItinerary(plan.destination, listOf(NavLeg(route)) + plan.legs.drop(1), 1200))
        fun fix(point: GeoPoint, ms: Long) = short.update(NavFix(point, 5.0, ms), ms).legIndex
        assertEquals(0, fix(start, 0))
        assertEquals(0, fix(start, 1000))
        assertEquals(0, fix(end.point, 2000))
        assertEquals(0, fix(end.point, 2000))
        assertEquals(0, fix(start, 3000))
        assertEquals(0, fix(end.point, 4000))
        assertEquals(1, fix(end.point, 5000))
    }

    @Test
    fun stationExitAwayFromPinPreservesBasemapAndRejectsImpossibleJump() {
        move(48.001)
        move(48.001)
        val riding = move(48.003)
        val jump = tracker.update(NavFix(GeoPoint(48.014, 2.0), 5.0, now + 1000), now + 1000)
        assertEquals(1, jump.legIndex)
        assertEquals(riding.progressMeters, jump.progressMeters, 0.0)
        val tiles = NavBasemapTiles("Test", 14, emptyMap())
        val stale = tracker.update(null, now + 31_000)
        NavRouteTracker::class.java.getDeclaredField("snapshot").apply {
            isAccessible = true
            set(tracker, stale.copy(basemap = tiles))
        }
        val exit = move(48.010, 2.001)
        assertEquals(2, exit.legIndex)
        assertSame(tiles, exit.basemap)
    }

    @Test
    fun chordDriftAndResurfacingBeyondTransfer() {
        move(48.001)
        move(48.001)
        val drift = move(48.003, 2.002)
        assertEquals(RouteQuality.TRACKING, drift.quality)
        assertNotNull(drift.guidance().track)
        assertNotNull(drift.guidance().progressPercent)
        assertEquals(RouteQuality.STALE, tracker.update(null, now + 31_000).quality)
        val bus = move(48.014)
        assertEquals(3, bus.legIndex)
        assertTrue(bus.riding)
        assertEquals(3, move(48.010).legIndex)
        tracker.update(null, now + 31_000)
        val walk = move(48.0207)
        assertEquals(4, walk.legIndex)
        assertTrue(walk.progressMeters > 60)
        assertEquals(RouteQuality.TRACKING, walk.quality)
    }

    private fun NavRouteTracker.at(point: GeoPoint, ms: Long) = update(NavFix(point, 8.0, ms), ms)

    @Test
    fun chordDriftKeepsAlightingCueUntilTheStop() {
        for (final in listOf(false, true)) {
            val legs = plan.legs.drop(1).take(if (final) 1 else 2)
            val trip = NavRouteTracker(NavItinerary(legs.last().route.destination, legs, 600))
            trip.at(GeoPoint(48.003, 2.0), 0)
            for ((ms, point) in listOf(
                15_000L to GeoPoint(48.00883, 2.0009),
                16_000L to GeoPoint(48.00892, 2.0009),
                20_000L to GeoPoint(48.0093, 2.0016),
            )) {
                val fix = trip.at(point, ms)
                assertEquals(0, fix.legIndex)
                assertEquals(RouteQuality.TRACKING, fix.quality)
                assertEquals("Alight soon", fix.guidance().primary)
                assertTrue(fix.guidance().imminent)
            }
            val stop = legs.first().route.destination.point
            val arrival = trip.at(stop, 29_000)
            if (final) {
                assertFalse(arrival.guidance().arrived)
                assertTrue(trip.at(stop, 30_000).guidance().arrived)
            } else assertEquals(1, arrival.legIndex)
        }
    }

    @Test
    fun finalTunnelExitNeedsStationaryConfirmationOrTwoCloseFixes() {
        val leg = plan.legs[1]
        fun resurface(): NavRouteTracker {
            val trip = NavRouteTracker(NavItinerary(leg.route.destination, listOf(leg), 600))
            trip.at(GeoPoint(48.003, 2.0), 0)
            assertEquals("Alight soon", trip.at(GeoPoint(48.00874, 2.0), 60_000).guidance().primary)
            return trip
        }
        val trip = resurface()
        val approach = trip.at(GeoPoint(48.00883, 2.0), 61_000)
        assertEquals(RouteQuality.TRACKING, approach.quality)
        assertEquals("Alight soon", approach.guidance().primary)
        assertFalse(trip.at(leg.route.destination.point, 73_000).guidance().arrived)
        assertTrue(trip.at(leg.route.destination.point, 74_000).guidance().arrived)
        assertTrue(resurface().at(GeoPoint(48.00874, 2.0), 65_000).guidance().arrived)
    }

    private fun walkToBoarding(start: GeoPoint, returnVia: GeoPoint? = null): NavRouteTracker {
        val end = plan.legs.first().route.destination
        val walk = NavRoute(end, listOf(start, end.point), 120, listOf(RouteStep(0.0, "ARRIVE", end.name)))
        val ride = plan.legs[1]
        val next = if (returnVia == null) ride else ride.copy(route = NavRoute(
            ride.route.destination, listOf(end.point, GeoPoint(start.lat, 2.00034), returnVia, ride.route.destination.point),
            600, ride.route.steps,
        ))
        return NavRouteTracker(NavItinerary(next.route.destination, listOf(NavLeg(walk), next), 720))
    }

    @Test
    fun recoveryChargesWalkingTimeForAnInterveningTransfer() {
        val trip = NavRouteTracker(NavItinerary(plan.destination, plan.legs.drop(1), 1200))
        trip.at(GeoPoint(48.003, 2.0), 0)
        val bus = GeoPoint(48.014, 2.0)
        assertEquals(0, trip.at(bus, 31_000).legIndex)
        assertEquals(2, trip.at(bus, 60_000).legIndex)
    }

    @Test
    fun nearbyReturningLineCannotBoardDuringWalk() {
        for (lat in listOf(48.0001, 47.9965, 48.00065)) {
            val start = GeoPoint(lat, 2.0)
            val line = GeoPoint(lat, 2.00074)
            val trip = walkToBoarding(start, line)
            for (ms in listOf(0L, 2_000L)) {
                val walk = trip.at(GeoPoint(lat, 2.00034), ms)
                assertEquals(0, walk.legIndex)
                assertEquals(RouteQuality.TRACKING, walk.quality)
                assertFalse(walk.riding)
            }
            for (ms in listOf(3_000L, 10_000L, 19_000L, 25_000L, 40_000L)) {
                val off = trip.at(line, ms)
                assertEquals(0, off.legIndex)
                assertEquals(RouteQuality.OFF_ROUTE, off.quality)
                assertFalse(off.riding)
            }
        }
    }

    @Test
    fun confirmedMovingRideStillRecoversFromOffRouteWalk() {
        val start = GeoPoint(48.00065, 2.0)
        val trip = walkToBoarding(start)
        assertEquals(0, trip.at(start, 0).legIndex)
        val first = trip.at(GeoPoint(48.0020, 2.0), 20_000)
        assertEquals(0, first.legIndex)
        assertEquals(RouteQuality.OFF_ROUTE, first.quality)
        val moved = trip.at(GeoPoint(48.0025, 2.0), 25_000)
        assertEquals(1, moved.legIndex)
        assertTrue(moved.riding)
    }

    @Test
    fun shortTransferAllowsGpsErrorOnlyOnTargetSide() {
        for (lat in listOf(48.000946, 48.0009)) {
            val start = GeoPoint(lat, 2.0)
            val trip = walkToBoarding(start)
            assertEquals(0, trip.at(start, 0).legIndex)
            assertEquals(0, trip.at(start, 1000).legIndex)
            val near = GeoPoint(48.001, 2.00009)
            assertEquals(0, trip.at(near, 6000).legIndex)
            assertEquals(1, trip.at(near, 7000).legIndex)
        }
    }

    @Test
    fun sameStationWaitWithoutWalkingGeometryKeepsBothRides() {
        for (points in listOf("", JSONObject.NULL, null, "_phqzA_gayBw@?")) {
            val trip = modifiedPlan { legs ->
                val transfer = legs.getJSONObject(2).put("duration", 120)
                transfer.put("to", transfer.getJSONObject("from"))
                if (points == null) transfer.remove("legGeometry")
                else transfer.getJSONObject("legGeometry").put("points", points)
            }
            assertEquals(4, trip.legs.size)
            assertEquals(2, trip.rides.size)
        }
    }

    @Test
    fun longRideWindowsRibbonAndTrack() {
        val trip = modifiedPlan { legs ->
            val stops = JSONArray()
            repeat(20) { stops.put(JSONObject().put("name", "Stop $it").put("lat", 48.0014 + it * 0.0004).put("lon", 2.0)) }
            legs.getJSONObject(1).put("intermediateStops", stops)
        }
        val route = trip.legs[1].route
        val early = NavRouteSnapshot(route, itinerary = trip, legIndex = 1, riding = true, quality = RouteQuality.TRACKING,
            progressMeters = 100.0, position = route.line.pointAt(100.0), positionAtMs = 0)
        assertNull(early.guidance().track)
        val state = NavPageState(early.guidance(), false, false, null, journeyActive = true, journey = early, extended = true)
        val body = NavRoutePage.content(1, state, NavPageText("", "", "")).body as PageBody.Route
        assertEquals(16, body.ribbon!!.stops.size)
        assertEquals("Central", body.ribbon!!.stops.last().name)
        val track = early.copy(progressMeters = 700.0).guidance().track!!
        assertEquals(12, track.count)
        assertEquals(11, track.target)
        assertTrue(track.at in 1..10)
    }
}
