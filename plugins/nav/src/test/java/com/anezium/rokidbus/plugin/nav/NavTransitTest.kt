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
        assertEquals(NexusGuidancePlan.Unchanged, planner.plan(move(48.006).guidance().toGuidanceStep()))
        assertEquals(2, move(48.010).legIndex)
        assertEquals("24", tracker.snapshot.guidance().badge)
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
        assertEquals("Board · M2", page(move(48.001)).maneuver!!.distance)
        val riding = page(move(48.005))
        assertEquals("metro", riding.maneuver!!.glyph)
        assertTrue(riding.overview!!.paths.any { it.role == RoutePathRole.COMPLETED })
        assertEquals("Plaza", riding.ribbon!!.stops[1].name)
        assertEquals(RouteStopState.ALIGHT, riding.ribbon!!.stops.last().state)
        assertNull(page(tracker.update(null, now + 31_000)).ribbon)
    }
}
