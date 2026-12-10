package tool.door

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import tool.door.TestTrips.t
import tool.door.api.Departure
import tool.door.api.Itinerary
import tool.door.api.LatLon
import tool.door.trip.Boarding
import tool.door.trip.Engine
import tool.door.trip.Fix
import tool.door.trip.LiveMerge
import tool.door.trip.Phase
import tool.door.trip.Progress

/** Following the train you actually get on, not the one the plan had in mind. */
class BoardingTest {
    private val trip = TestTrips.itinerary()
    private val ride = trip.legs[1]

    private fun departure(tripId: String, at: Long, direction: String = "1") = Departure(
        stop = ride.from, mode = ride.mode, time = t(at), scheduledTime = t(at), live = true,
        headsign = "Canarsie", lineName = "L", tripId = tripId, routeId = "L", directionId = direction, cancelled = false,
    )

    @Test
    fun reachingTheStationSetsWhenYouCanBoard() {
        val e = Engine(trip)
        val (p, _) = e.advance(Progress(), t(200), Fix(TestTrips.station, 10.0, t(200)))
        assertEquals(1, p.legIndex)
        // Into the station and down to the platform first.
        assertEquals(t(240), p.readyAt)
        assertEquals(Phase.WAIT, e.phase(p, t(250)))
        assertEquals(Phase.RIDE, e.phase(p, t(310)))
    }

    @Test
    fun goingUndergroundCountsAsReachingTheStation() {
        val e = Engine(trip)
        // Last seen on Myrtle Ave, 80 m short of the station, then nothing.
        val last = Fix(LatLon(40.7018, -73.94976), 10.0, t(170))
        val (walking, _) = e.advance(Progress(), t(170), last)
        assertEquals(0, walking.legIndex)
        val (p, _) = e.advance(walking, t(205), last)
        assertEquals(1, p.legIndex)
        val ready = p.readyAt!!
        assertTrue(ready.isAfter(t(240)) && ready.isBefore(t(300)), "ready at $ready")
    }

    @Test
    fun aTrainThatLeftBeforeYouGotThereIsNotYours() {
        val e = Engine(trip)
        val late = Progress(legIndex = 1, readyAt = t(330))
        assertEquals(Phase.WAIT, e.phase(late, t(340)))
        // Nor does it carry you to the end of the ride when it arrives there.
        val (p, _) = e.advance(late, t(800), null)
        assertEquals(1, p.legIndex)
        // Without a known platform time, the plan's train is assumed, as before.
        assertEquals(Phase.RIDE, e.phase(Progress(legIndex = 1), t(340)))
    }

    @Test
    fun picksTheFirstTrainAfterYouReachThePlatform() {
        val board = listOf(
            departure("trip-x", 245, direction = "0"),
            departure("trip-0", 250),
            departure("trip-1", 300),
            departure("trip-2", 420),
        )
        assertEquals("trip-0", Boarding.pick(ride, board, t(240), emptySet())?.tripId)
        assertEquals("trip-1", Boarding.pick(ride, board, t(240), setOf("trip-0"))?.tripId)
        assertEquals("trip-1", Boarding.pick(ride, board, t(260), emptySet())?.tripId)
        assertEquals("trip-2", Boarding.pick(ride, board, t(301), emptySet())?.tripId)
    }

    @Test
    fun movesTheRideOntoThatTrain() {
        // The earlier train's whole run, from two stops before yours to past your exit.
        val before = TestTrips.stop("Myrtle Av", LatLon(40.7018, -73.96), "S0", t(130), t(150), true)
        val after = TestTrips.stop("Union Sq", LatLon(40.7018, -73.90), "S6", t(800), t(820), true)
        val runLeg = ride.copy(
            from = before,
            to = after,
            stops = listOf(ride.from.copy(departure = t(250), arrival = t(240))) +
                ride.stops.map { it.copy(arrival = it.arrival!!.minusSeconds(50), departure = it.departure!!.minusSeconds(50)) } +
                listOf(ride.to.copy(arrival = t(730), departure = t(740))),
            tripId = "trip-0",
        )
        val run = Itinerary("run", runLeg.start, runLeg.end, 0, listOf(runLeg), "{}")
        val moved = LiveMerge.retarget(ride, run, "trip-0")!!
        assertEquals("trip-0", moved.tripId)
        assertEquals(t(250), moved.departs)
        assertEquals(t(730), moved.arrives)
        assertEquals(ride.stops.map { it.name }, moved.stops.map { it.name })
        // A train that turns back before your stop won't do.
        val short = run.copy(legs = listOf(runLeg.copy(to = runLeg.stops[2], stops = runLeg.stops.take(2))))
        assertEquals(null, LiveMerge.retarget(ride, short, "trip-0"))
        // Without the train's own times, the ride's are shifted to its departure.
        val shifted = Boarding.retime(ride, departure("trip-0", 250))
        assertEquals(t(250), shifted.departs)
        assertEquals(t(730), shifted.arrives)
        assertEquals("trip-0", shifted.tripId)
    }
}
