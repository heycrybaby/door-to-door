package tool.door

import java.time.Instant
import tool.door.api.Itinerary
import tool.door.api.LatLon
import tool.door.api.Leg
import tool.door.api.Mode
import tool.door.api.Step
import tool.door.api.Stop
import tool.door.geo.Geo

/**
 * A made-up trip on a small grid: walk 200 m north then 100 m east to a station, ride four stops
 * east, then walk 150 m south to the door. Times are fixed so tests can step the clock.
 */
object TestTrips {
    val T0: Instant = Instant.parse("2026-12-07T23:00:00Z")
    fun t(seconds: Long): Instant = T0.plusSeconds(seconds)

    val home = LatLon(40.7000, -73.9500)
    val corner = LatLon(40.7018, -73.9500)
    val station = LatLon(40.7018, -73.94882)
    val stopB = LatLon(40.7018, -73.9400)
    val stopC = LatLon(40.7018, -73.9300)
    val stopD = LatLon(40.7018, -73.9200)
    val exit = LatLon(40.7018, -73.9100)
    val door = LatLon(40.70045, -73.9100)

    fun stop(
        name: String,
        pos: LatLon,
        id: String? = null,
        arr: Instant? = null,
        dep: Instant? = null,
        live: Boolean = false,
        schedArr: Instant? = arr,
        schedDep: Instant? = dep,
    ) = Stop(
        name = name, stopId = id, parentId = null, pos = pos,
        arrival = arr, departure = dep, scheduledArrival = schedArr, scheduledDeparture = schedDep,
        track = null, cancelled = false, liveArrival = live, liveDeparture = live, alerts = emptyList(),
    )

    private fun walkLeg(from: Stop, to: Stop, start: Instant, end: Instant, steps: List<Step>, path: List<LatLon>) = Leg(
        mode = Mode.WALK, from = from, to = to, start = start, end = end, scheduledStart = start, scheduledEnd = end,
        realTime = false, cancelled = false, distance = Geo.cumulative(path).last(), headsign = null, lineName = null,
        routeLongName = null, tripId = null, routeId = null, directionId = null, agencyName = null, tripEnd = null,
        interline = false, stops = emptyList(), path = path, steps = steps, alerts = emptyList(),
    )

    fun itinerary(rideDelaySeconds: Long = 0): Itinerary {
        val firstWalk = walkLeg(
            stop("START", home), stop("Bedford Av", station, "S1"), t(0), t(240),
            listOf(
                Step("DEPART", 200.0, "Wyckoff Ave", listOf(home, corner), 0.0, 0.0),
                Step("RIGHT", 100.0, "Myrtle Ave", listOf(corner, station), 0.0, 0.0),
            ),
            listOf(home, corner, station),
        )
        val d = rideDelaySeconds
        val ride = Leg(
            mode = Mode.SUBWAY,
            from = stop("Bedford Av", station, "S1", dep = t(300 + d), live = true, schedDep = t(300)),
            to = stop("Lorimer St", exit, "S5", arr = t(780 + d), live = true, schedArr = t(780)),
            start = t(300 + d), end = t(780 + d), scheduledStart = t(300), scheduledEnd = t(780),
            realTime = true, cancelled = false, distance = null, headsign = "Canarsie", lineName = "L",
            routeLongName = null, tripId = "trip-1", routeId = "L", directionId = "1", agencyName = "MTA",
            tripEnd = "Canarsie", interline = false,
            stops = listOf(
                stop("Graham Av", stopB, "S2", t(420 + d), t(440 + d), true),
                stop("Grand St", stopC, "S3", t(540 + d), t(560 + d), true),
                stop("Montrose Av", stopD, "S4", t(660 + d), t(680 + d), true),
            ),
            path = listOf(station, stopB, stopC, stopD, exit), steps = emptyList(), alerts = emptyList(),
        )
        val lastWalk = walkLeg(
            stop("Lorimer St", exit, "S5"), stop("END", door), t(780 + d), t(900 + d),
            listOf(Step("DEPART", 150.0, "Union Ave", listOf(exit, door), 0.0, 0.0)),
            listOf(exit, door),
        )
        val legs = listOf(firstWalk, ride, lastWalk)
        return Itinerary("test", legs.first().start, legs.last().end, 0, legs, "{}")
    }
}
