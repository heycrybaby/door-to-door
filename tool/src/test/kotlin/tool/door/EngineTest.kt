package tool.door

import java.time.ZoneId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tool.door.TestTrips.t
import tool.door.api.Departure
import tool.door.api.Itinerary
import tool.door.api.LatLon
import tool.door.api.Mode
import tool.door.geo.Geo
import tool.door.text.Words
import tool.door.trip.Engine
import tool.door.trip.Fix
import tool.door.trip.LiveMerge
import tool.door.trip.Phase
import tool.door.trip.Progress
import tool.door.trip.TripEvent
import tool.door.trip.Turn
import tool.door.trip.Views

class EngineTest {
    private fun near(a: Double, b: Double, tol: Double, what: String = "") =
        assertTrue(abs(a - b) <= tol, "$what expected $b ± $tol, was $a")

    private fun fix(lat: Double, lon: Double, at: Long, accuracy: Double = 8.0) = Fix(LatLon(lat, lon), accuracy, t(at))

    @Test
    fun walksTheFirstLegTurnByTurn() {
        val e = Engine(TestTrips.itinerary())
        var p = Progress()

        val start = fix(40.7000, -73.9500, 0)
        p = e.advance(p, t(0), start).first
        assertEquals(Phase.WALK, e.phase(p, t(0)))
        var w = Views.walk(e, p, t(0), start, "BAM")!!
        assertEquals(Turn.DEPART, w.maneuver.turn)
        assertEquals("Head north on Wyckoff Ave toward Myrtle Ave", w.maneuver.text)
        near(w.distanceToManeuver!!, 200.0, 2.0, "to the corner")
        assertEquals("Turn right onto Myrtle Ave", w.then?.text)
        assertEquals("Bedford Av", w.targetName)

        val halfway = fix(40.7009, -73.9500, 60)
        p = e.advance(p, t(60), halfway).first
        w = Views.walk(e, p, t(60), halfway, "BAM")!!
        assertEquals(Turn.RIGHT, w.maneuver.turn)
        near(w.distanceToManeuver!!, 100.0, 2.0, "to the turn")
        assertEquals("Enter Bedford Av station", w.then?.text)

        val onMyrtle = fix(40.7018, -73.949644, 150)
        p = e.advance(p, t(150), onMyrtle).first
        w = Views.walk(e, p, t(150), onMyrtle, "BAM")!!
        assertEquals(Turn.ENTER_STATION, w.maneuver.turn)
        near(w.distanceToManeuver!!, 70.0, 3.0, "to the station")
        val c = assertNotNull(w.connection)
        assertEquals("L", c.leg.lineName)
        near(c.slackSeconds.toDouble(), 94.0, 4.0, "slack")
        assertEquals(false, w.estimated)
    }

    @Test
    fun boardsRidesAndArrives() {
        val e = Engine(TestTrips.itinerary())
        val atStation = fix(40.70182, -73.94884, 200)
        val (p1, ev1) = e.advance(Progress(), t(200), atStation)
        assertEquals(1, p1.legIndex)
        assertTrue(ev1.contains(TripEvent.LegStarted(1)))
        assertEquals(Phase.WAIT, e.phase(p1, t(200)))
        val departures = listOf(
            dep("trip-1", 300), dep("trip-2", 720), dep("trip-3", 1260), dep("other", 400, route = "M"),
        )
        val wait = Views.wait(e, p1, departures)!!
        assertEquals(4, wait.rideStops)
        assertEquals(listOf(t(720), t(1260)), wait.following)
        assertEquals(0L, wait.delaySeconds)

        val p2 = e.advance(p1, t(310), null).first
        assertEquals(Phase.RIDE, e.phase(p2, t(310)))
        var ride = Views.ride(e, p2, t(310))!!
        assertEquals(4, ride.stopsLeft)
        assertEquals("Graham Av", ride.nextStop.name)
        assertEquals("Bedford Av", ride.lastLeft?.name)

        ride = Views.ride(e, p2, t(430))!!
        assertEquals("Graham Av", ride.atStop?.name)
        assertEquals(3, ride.stopsLeft)
        assertEquals(TestTrips.stopB, Views.vehiclePosition(ride.leg, t(430)))

        val between = Views.vehiclePosition(ride.leg, t(500))!!
        near(between.lon, -73.9400 + 0.6 * 0.0100, 0.0002, "vehicle lon")

        ride = Views.ride(e, p2, t(700))!!
        assertEquals(1, ride.stopsLeft)
        assertEquals("Lorimer St", ride.nextStop.name)
        assertEquals(listOf("Lorimer St"), ride.upcoming.map { it.name })

        val (p3, ev3) = e.advance(p2, t(785), null)
        assertEquals(2, p3.legIndex)
        assertTrue(ev3.contains(TripEvent.LegStarted(2)))
        val last = Views.walk(e, p3, t(785), null, "BAM")!!
        assertTrue(last.isFinal)
        assertTrue(last.estimated)
        assertEquals(Turn.DEPART, last.maneuver.turn)
        assertEquals("Arrive at BAM", last.then?.text)

        val atDoor = fix(40.70047, -73.91002, 880)
        val (p4, ev4) = e.advance(p3, t(880), atDoor)
        assertEquals(3, p4.legIndex)
        assertTrue(ev4.contains(TripEvent.Arrived))
        assertEquals(Phase.ARRIVED, e.phase(p4, t(880)))
    }

    @Test
    fun noticesLeavingTheRouteOnlyAfterThreeFixes() {
        val e = Engine(TestTrips.itinerary())
        var p = Progress()
        val events = ArrayList<TripEvent>()
        for ((k, at) in listOf(30L, 32L, 34L, 36L).withIndex()) {
            val (next, ev) = e.advance(p, t(at), fix(40.7009, -73.9490, at))
            p = next
            events += ev
            if (k < 2) assertTrue(ev.isEmpty(), "fix $k")
        }
        assertEquals(1, events.count { it == TripEvent.OffRoute })
        // A wild fix doesn't count.
        val (q, ev) = e.advance(Progress(), t(40), fix(40.7009, -73.9490, 40, accuracy = 200.0))
        assertEquals(0, q.offRouteCount)
        assertTrue(ev.isEmpty())
    }

    @Test
    fun reportsAMissedTrainOnceAndGoesByTheClockWithoutGps() {
        val e = Engine(TestTrips.itinerary())
        val far = fix(40.7001, -73.9500, 340)
        val (p, ev) = e.advance(Progress(), t(340), far)
        assertEquals(listOf<TripEvent>(TripEvent.MissedConnection(1)), ev)
        assertEquals(0, p.legIndex)
        val (_, again) = e.advance(p, t(345), far.copy(time = t(345)))
        assertTrue(again.isEmpty())

        // At the station after departure: assume they made it.
        val near = fix(40.70181, -73.9489, 340)
        assertEquals(1, e.advance(Progress(), t(340), near).first.legIndex)

        // Once seen leaving, no GPS at all: the clock moves the trip along.
        val left = Progress(leftAt = t(0))
        assertEquals(0, e.advance(left, t(200), null).first.legIndex)
        assertEquals(1, e.advance(left, t(250), null).first.legIndex)
        assertEquals(2, e.advance(left, t(800), null).first.legIndex)
        val (end, endEvents) = e.advance(left, t(961), null)
        assertEquals(3, end.legIndex)
        assertTrue(endEvents.last() == TripEvent.Arrived)
        // A stale fix is ignored rather than trusted.
        assertNull(e.usable(fix(40.7, -73.95, 0), t(100)))
    }

    @Test
    fun aTripStartedButNeverTakenWaitsAtTheStart() {
        val e = Engine(TestTrips.itinerary())
        // No GPS indoors, long after the plan's arrival: still at the start, no "arrived".
        val (p, ev) = e.advance(Progress(), t(961), null)
        assertEquals(0, p.legIndex)
        assertTrue(ev.isEmpty())
        val w = Views.walk(e, p, t(961), null, "BAM")!!
        assertTrue(w.waiting && w.overdue)
        assertEquals(0.0, w.along)
        assertEquals(300L, w.connection!!.departs.epochSecond - TestTrips.T0.epochSecond)

        // Rough fixes wandering around home, or one wild jump down the block: still not gone.
        var q = Progress()
        for ((k, at) in listOf(900L, 902L, 904L).withIndex()) {
            q = e.advance(q, t(at), fix(40.7004 + k * 0.0002, -73.9502, at, accuracy = 80.0)).first
        }
        q = e.advance(q, t(906), fix(40.7022, -73.9500, 906, accuracy = 20.0)).first
        q = e.advance(q, t(908), fix(40.7001, -73.9500, 908, accuracy = 20.0)).first
        assertEquals(0, q.legIndex)
        assertNull(q.leftAt)

        // Within a block of the station, the train gone: that isn't making it to the stop until
        // the rider's been seen leaving, since home may be that close to it.
        val homeSide = fix(40.70108, -73.9500, 340)
        val (stay, missed) = e.advance(Progress(), t(340), homeSide)
        assertEquals(0, stay.legIndex)
        assertEquals(listOf<TripEvent>(TripEvent.MissedConnection(1)), missed)
        assertEquals(1, e.advance(Progress(leftAt = t(0)), t(340), homeSide).first.legIndex)
        // A fix too rough to judge doesn't undo the first sighting away from home.
        var r = e.advance(Progress(), t(150), fix(40.70225, -73.9500, 150, accuracy = 60.0)).first
        r = e.advance(r, t(152), fix(40.7001, -73.9500, 152, accuracy = 400.0)).first
        r = e.advance(r, t(154), fix(40.70226, -73.9500, 154, accuracy = 60.0)).first
        assertNotNull(r.leftAt)
    }

    @Test
    fun leavingIsSeenAndALateStartMeansTheNextTrain() {
        val e = Engine(TestTrips.itinerary())
        // Two rough fixes in a row up Wyckoff Ave: gone, and on time, so the clock takes over.
        var p = e.advance(Progress(), t(150), fix(40.70225, -73.9500, 150, accuracy = 60.0)).first
        assertNull(p.leftAt)
        p = e.advance(p, t(155), fix(40.70226, -73.9500, 155, accuracy = 60.0)).first
        assertNotNull(p.leftAt)
        assertEquals(0L, e.lateStart(p))
        assertEquals(1, e.advance(p, t(250), null).first.legIndex)

        // ON MY WAY three minutes late: the walk runs three minutes late, misses the 6:05, and
        // the ride becomes the next train instead of the one that left.
        val late = Progress(leftAt = t(180))
        assertEquals(0, e.advance(late, t(310), null).first.legIndex)
        val (atStop, _) = e.advance(late, t(425), null)
        assertEquals(1, atStop.legIndex)
        assertEquals(t(420), atStop.readyAt)
        assertEquals(Phase.WAIT, e.phase(atStop, t(425)))
        val w = Views.walk(e, late, t(300), null, "BAM")!!
        assertTrue(!w.waiting && !w.overdue)
        near(w.along, 300.0 * 120 / 240, 1.0, "estimated along")
    }

    @Test
    fun aRideTakenWithTheScreenOffCatchesUp() {
        val e = Engine(TestTrips.itinerary())
        // Never seen leaving, then the first fix in ages is at the far end of the ride.
        val out = fix(TestTrips.exit.lat, TestTrips.exit.lon, 800)
        val (p, ev) = e.advance(Progress(), t(800), out)
        assertEquals(2, p.legIndex)
        assertNotNull(p.leftAt)
        assertEquals(listOf<TripEvent>(TripEvent.LegStarted(1), TripEvent.LegStarted(2)), ev)
        // Off the walk but not far, before the plan has you past it: still guided on it.
        val wrongWay = fix(40.6995, -73.9520, 100)
        assertEquals(0, e.advance(Progress(), t(100), wrongWay).first.legIndex)
    }

    @Test
    fun lateTrainsShowAndLiveTimesMergeIn() {
        val late = Engine(TestTrips.itinerary(rideDelaySeconds = 120))
        val wait = Views.wait(late, Progress(legIndex = 1), emptyList())!!
        assertEquals(120L, wait.delaySeconds)
        assertEquals("2 min late", Words.delay(wait.delaySeconds))

        val plan = TestTrips.itinerary()
        val ride = plan.legs[1]
        // The vehicle's whole run, 60 s late everywhere, as /trip would return it.
        val shifted = ride.copy(
            from = ride.from.copy(departure = ride.from.departure!!.plusSeconds(60)),
            to = ride.to.copy(arrival = ride.to.arrival!!.plusSeconds(60)),
            stops = ride.stops.map { it.copy(arrival = it.arrival!!.plusSeconds(60), departure = it.departure!!.plusSeconds(60)) },
        )
        val run = Itinerary("run", shifted.start, shifted.end, 0, listOf(shifted), "{}")
        val merged = LiveMerge.apply(ride, run)
        assertEquals(t(360), merged.departs)
        assertEquals(t(840), merged.arrives)
        assertEquals(t(500), merged.stops[0].departure)
        val updated = LiveMerge.replaceLeg(plan, 1, merged)
        assertEquals(t(960), updated.end)
        assertEquals(t(840), updated.legs[2].start)
    }

    @Test
    fun wordsReadNaturally() {
        val zone = ZoneId.of("America/New_York")
        assertEquals("6:05", Words.clock(t(300), zone))
        assertEquals("6:05 pm", Words.clockAmPm(t(300), zone))
        assertEquals("now", Words.countdown(t(0), t(29)))
        assertEquals("1 min", Words.countdown(t(0), t(31)))
        assertEquals("2 min", Words.countdown(t(0), t(90)))
        assertEquals("32 min", Words.duration(1920))
        assertEquals("1 hr", Words.duration(3600))
        assertEquals("1 hr 5 min", Words.duration(3900))
        assertEquals("250 ft", Words.distance(76.2, false))
        assertEquals("30 ft", Words.distance(9.0, false))
        assertEquals("0.6 mi", Words.distance(1000.0, false))
        assertEquals("80 m", Words.distance(78.0, true))
        assertEquals("1.4 km", Words.distance(1400.0, true))
        assertEquals("On time", Words.delay(20))
        assertEquals("1 min early", Words.delay(-50))
        val it = TestTrips.itinerary()
        assertEquals("L to Canarsie", Words.lineToward(it.legs[1]))
        assertEquals("Then the L to Canarsie at 6:05", Words.after(it, 0, "BAM", zone))
        assertEquals("Then walk 2 min to BAM", Words.after(it, 1, "BAM", zone))
        assertNull(Words.after(it, 2, "BAM", zone))
        assertEquals(listOf(Mode.WALK to "4", Mode.SUBWAY to "L", Mode.WALK to "2"), Words.routeChips(it))
        assertEquals("Walk to Bedford Av", Words.legTitle(it.legs[0], "BAM", null, it.legs[1]))
        assertEquals("Walk to BAM", Words.legTitle(it.legs[2], "BAM", it.legs[1], null))
    }

    @Test
    fun walkRouteFindsTurnsAndEndsAtTheDoor() {
        val e = Engine(TestTrips.itinerary())
        val r = e.route(0)
        assertEquals(2, r.stepStarts.size)
        near(r.stepStarts[1], 200.2, 1.0, "second step start")
        near(r.length, 299.7, 2.0, "length")
        near(r.speed, 1.25, 0.02, "speed")
        assertEquals(1, r.stepAt(250.0))
        // The last leg's line stops 0 m from the door, so nothing is added.
        assertEquals(2, e.route(2).path.size)
        near(Geo.distance(e.route(2).path.last(), TestTrips.door), 0.0, 0.5)
    }

    private fun dep(trip: String, at: Long, route: String = "L") = Departure(
        stop = TestTrips.stop("Bedford Av", TestTrips.station, "S1", dep = t(at)),
        mode = Mode.SUBWAY, time = t(at), scheduledTime = t(at), live = true, headsign = "Canarsie",
        lineName = route, tripId = trip, routeId = route, directionId = "1", cancelled = false,
    )
}
