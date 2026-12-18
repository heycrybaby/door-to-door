package tool.door

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import tool.door.TestTrips.t
import tool.door.api.LatLon
import tool.door.geo.Geo
import tool.door.map.MarkerKind
import tool.door.map.RouteStyle
import tool.door.store.Place
import tool.door.text.Words
import tool.door.trip.Engine
import tool.door.trip.Fix
import tool.door.trip.Phase
import tool.door.trip.Progress
import tool.door.trip.TripScene
import tool.door.trip.TripState
import tool.door.trip.Turn
import tool.door.trip.Views

/** The live map's content at each stage of the made-up trip in [TestTrips]. */
class SceneTest {
    private val itinerary = TestTrips.itinerary()
    private val engine = Engine(itinerary)
    private val destination = Place("BAM", "Fort Greene", TestTrips.door)

    private fun near(a: Double, b: Double, tol: Double, what: String = "") =
        assertTrue(abs(a - b) <= tol, "$what expected $b ± $tol, was $a")

    private fun angle(a: Double, b: Double, tol: Double, what: String) =
        near(abs(Geo.turn(a, b)), 0.0, tol, what)

    private fun state(p: Progress, now: Instant, fix: Fix?) =
        TripState(itinerary, destination, null, t(0), p, now, fix)

    @Test
    fun walkingTheMapSitsOnTheRouteAndFacesAlongIt() {
        val f = Fix(LatLon(40.7009, -73.95003), 8.0, t(60))
        val p = engine.advance(Progress(), t(60), f).first
        val scene = TripScene.build(state(p, t(60), f), engine, northUp = false, lastBearing = 200.0)

        angle(scene.target.bearing, 0.0, 3.0, "heading north up Wyckoff")
        val you = scene.markers.single { it.kind == MarkerKind.YOU }
        near(you.pos.lon, -73.9500, 1e-6, "snapped onto the route")
        assertEquals(you.pos, scene.target.center)
        assertTrue(scene.routes.any { it.style == RouteStyle.DONE && it.points.size >= 2 }, "walked part")
        assertTrue(scene.routes.any { it.style == RouteStyle.WALK_AHEAD && it.points.last() == TestTrips.station }, "rest of the walk")
        assertTrue(scene.routes.any { it.style == RouteStyle.RIDE_AHEAD }, "the L ahead")
        assertEquals(TestTrips.door, scene.markers.single { it.kind == MarkerKind.DESTINATION }.pos)
        assertEquals(5, scene.markers.count { it.kind == MarkerKind.STOP }, "every station on the ride")
    }

    @Test
    fun withoutGpsTheWalkerIsDrawnWhereTheyShouldBe() {
        val scene = TripScene.build(state(Progress(leftAt = t(0)), t(60), null), engine, northUp = false, lastBearing = 0.0)
        val you = scene.markers.single { it.kind == MarkerKind.YOU_ESTIMATED }
        // A quarter of the way through a 4 minute, 300 m walk: 75 m up Wyckoff.
        near(Geo.distance(TestTrips.home, you.pos), 75.0, 3.0, "estimated position")
        // Not seen leaving yet: still at the start, however long it's been.
        val waiting = TripScene.build(state(Progress(), t(600), null), engine, northUp = false, lastBearing = 0.0)
        val still = waiting.markers.single { it.kind == MarkerKind.YOU_ESTIMATED }
        near(Geo.distance(TestTrips.home, still.pos), 0.0, 3.0, "waiting position")
    }

    @Test
    fun offTheRouteTheMapPointsBackToIt() {
        // 60 m west of Wyckoff, three fixes in a row.
        var p = Progress()
        for (k in 0..2) {
            val f = Fix(LatLon(40.7005, -73.9507), 8.0, t(30L + k * 2))
            p = engine.advance(p, t(30L + k * 2), f).first
        }
        val f = Fix(LatLon(40.7005, -73.9507), 8.0, t(34))
        val scene = TripScene.build(state(p, t(34), f), engine, northUp = false, lastBearing = 0.0)
        val you = scene.markers.single { it.kind == MarkerKind.YOU }
        assertEquals(f.pos, you.pos, "drawn where GPS says, not on the route")
        assertTrue(Geo.turn(0.0, scene.target.bearing) > 20.0, "turned east, toward the route")
    }

    @Test
    fun onThePlatformItLooksDownTheLine() {
        val p = Progress(legIndex = 1)
        assertEquals(Phase.WAIT, engine.phase(p, t(270)))
        val scene = TripScene.build(state(p, t(270), null), engine, northUp = false, lastBearing = 0.0)
        angle(scene.target.bearing, 90.0, 2.0, "the L runs east")
        assertEquals(TestTrips.station, scene.target.center)
    }

    @Test
    fun undergroundItFollowsTheTrainByTheTimetable() {
        val p = Progress(legIndex = 1)
        assertEquals(Phase.RIDE, engine.phase(p, t(500)))
        val scene = TripScene.build(state(p, t(500), null), engine, northUp = false, lastBearing = 0.0)
        val train = scene.markers.single { it.kind == MarkerKind.VEHICLE }
        near(train.pos.lon, -73.9400 + 0.6 * 0.0100, 0.0002, "between Graham Av and Grand St")
        assertEquals(train.pos, scene.target.center)
        angle(scene.target.bearing, 90.0, 2.0, "facing the way the train goes")
        val ridden = scene.routes.single { it.style == RouteStyle.DONE && it.points.first() == TestTrips.station }
        near(ridden.points.last().lon, train.pos.lon, 1e-6, "ridden part ends at the train")
        assertTrue(scene.markers.none { it.kind == MarkerKind.YOU }, "no GPS, no blue dot")
    }

    @Test
    fun aboveGroundGpsBeatsTheTimetable() {
        val p = Progress(legIndex = 1)
        val gps = Fix(LatLon(40.7019, -73.9355), 10.0, t(500))
        val scene = TripScene.build(state(p, t(500), gps), engine, northUp = false, lastBearing = 0.0)
        // Where GPS puts you, snapped onto the line: you're on the train, not beside the tracks.
        assertTrue(kotlin.math.abs(scene.target.center.lon - gps.pos.lon) < 0.0001)
        assertTrue(kotlin.math.abs(scene.target.center.lat - TestTrips.station.lat) < 0.00002)
        assertTrue(scene.markers.any { it.kind == MarkerKind.YOU })
    }

    @Test
    fun northUpNeverTurns() {
        val p = Progress(legIndex = 1)
        val scene = TripScene.build(state(p, t(500), null), engine, northUp = true, lastBearing = 77.0)
        assertEquals(0.0, scene.target.bearing)
    }

    @Test
    fun arrivedShowsTheDoorAndKeepsTheLastDirection() {
        val p = Progress(legIndex = 3)
        assertEquals(Phase.ARRIVED, engine.phase(p, t(950)))
        val scene = TripScene.build(state(p, t(950), null), engine, northUp = false, lastBearing = 123.0)
        assertEquals(TestTrips.door, scene.target.center)
        assertEquals(123.0, scene.target.bearing)
        assertTrue(scene.routes.all { it.style == RouteStyle.DONE })
    }

    @Test
    fun overviewFramesTheWholeTrip() {
        val scene = TripScene.overview(engine)
        val fit = scene.target.fit!!
        assertTrue(TestTrips.home in fit && TestTrips.door in fit)
        assertEquals(3, scene.routes.size)
    }

    @Test
    fun theWalkListsEveryTurnLeft() {
        val f = Fix(TestTrips.home, 8.0, t(0))
        val p = engine.advance(Progress(), t(0), f).first
        val steps = Views.walkSteps(engine, p, t(0), f, "BAM")
        assertEquals(listOf(Turn.DEPART, Turn.RIGHT, Turn.ENTER_STATION), steps.map { it.first.turn })
        near(steps[1].second!!, 200.0, 2.0, "the corner")
        near(steps[2].second!!, 300.0, 3.0, "the station")
        val blind = Views.walkSteps(engine, p, t(0), null, "BAM")
        assertTrue(blind.all { it.second == null }, "no distances without GPS")
    }

    @Test
    fun daysReadNaturally() {
        val zone = ZoneId.of("America/New_York")
        val today = LocalDate.of(2026, 12, 7)
        assertEquals("6:30 pm", Words.dayAndTime(Instant.parse("2026-12-07T23:30:00Z"), zone, today))
        assertEquals("tomorrow 8:05 am", Words.dayAndTime(Instant.parse("2026-12-08T13:05:00Z"), zone, today))
        assertEquals("Thu Dec 10 9:00 am", Words.dayAndTime(Instant.parse("2026-12-10T14:00:00Z"), zone, today))
    }
}
