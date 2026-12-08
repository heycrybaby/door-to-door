package tool.door.trip

import java.time.Duration
import java.time.Instant
import tool.door.DoorConfig
import tool.door.api.Itinerary
import tool.door.api.LatLon
import tool.door.geo.Geo

/** A position from LightOS. */
data class Fix(val pos: LatLon, val accuracy: Double, val time: Instant)

/** Where the rider is in the trip. Saved with the trip, so a restart resumes the same leg. */
data class Progress(
    val legIndex: Int = 0,
    /** Meters along the current walking leg, from GPS. */
    val walkAlong: Double = 0.0,
    /** Fixes in a row that were well off the walking route. */
    val offRouteCount: Int = 0,
    /** The last fix was on the route. */
    val onRoute: Boolean = false,
    /** A missed connection was already reported for this leg. */
    val missedReported: Boolean = false,
)

enum class Phase { WALK, WAIT, RIDE, ARRIVED }

sealed interface TripEvent {
    data object OffRoute : TripEvent
    data class MissedConnection(val transitLegIndex: Int) : TripEvent
    data class LegStarted(val legIndex: Int) : TripEvent
    data object Arrived : TripEvent
}

/**
 * Moves a trip forward from the clock and GPS. Pure: the same inputs give the same answer, which
 * is what the tests rely on.
 *
 * Walking legs end when GPS puts the rider at the stop or the door, or, without usable GPS, when
 * the planned walk is over. Transit legs end when the vehicle's live arrival time passes, since
 * underground there is nothing else to go by.
 */
class Engine(val itinerary: Itinerary) {
    private val routes = HashMap<Int, WalkRoute>()

    fun route(legIndex: Int): WalkRoute = routes.getOrPut(legIndex) { WalkRoute(itinerary.legs[legIndex]) }

    fun phase(progress: Progress, now: Instant): Phase {
        val leg = itinerary.legs.getOrNull(progress.legIndex) ?: return Phase.ARRIVED
        return when {
            !leg.isTransit -> Phase.WALK
            now.isBefore(leg.departs) -> Phase.WAIT
            else -> Phase.RIDE
        }
    }

    /** A fix accurate and recent enough to steer by. */
    fun usable(fix: Fix?, now: Instant): Fix? = fix?.takeIf {
        it.accuracy <= DoorConfig.GOOD_ACCURACY &&
            Duration.between(it.time, now).seconds <= DoorConfig.FRESH_FIX_SECONDS
    }

    fun advance(start: Progress, now: Instant, fix: Fix?): Pair<Progress, List<TripEvent>> {
        val legs = itinerary.legs
        val gps = usable(fix, now)
        val events = ArrayList<TripEvent>()
        var p = start
        var guard = 0
        while (p.legIndex < legs.size && guard++ <= legs.size) {
            val i = p.legIndex
            val leg = legs[i]
            val done = if (leg.isTransit) {
                !now.isBefore(leg.arrives)
            } else {
                val isLast = i == legs.lastIndex
                val next = legs.getOrNull(i + 1)
                if (leg.seconds <= 0 && (leg.distance ?: 0.0) < 5.0) {
                    true
                } else if (gps != null) {
                    val route = route(i)
                    route.locate(gps.pos, p.walkAlong)?.let { proj ->
                        val off = proj.offset > maxOf(DoorConfig.OFF_ROUTE, gps.accuracy)
                        val count = if (off) p.offRouteCount + 1 else 0
                        p = p.copy(walkAlong = proj.along, offRouteCount = count, onRoute = !off)
                        if (count == DoorConfig.OFF_ROUTE_FIXES) events += TripEvent.OffRoute
                    }
                    val toEnd = Geo.distance(gps.pos, leg.to.pos)
                    val remaining = route.length - p.walkAlong
                    val reached = if (isLast) {
                        toEnd <= DoorConfig.ARRIVE_DESTINATION || (remaining <= 20.0 && p.onRoute)
                    } else {
                        toEnd <= DoorConfig.ARRIVE_STOP || (remaining <= 25.0 && p.onRoute)
                    }
                    if (!reached && next != null && next.isTransit) {
                        val late = Duration.between(next.departs, now).seconds > DoorConfig.MISSED_GRACE_SECONDS
                        if (late && toEnd > DoorConfig.MISSED_DISTANCE) {
                            if (!p.missedReported) {
                                events += TripEvent.MissedConnection(i + 1)
                                p = p.copy(missedReported = true)
                            }
                            false
                        } else {
                            // Past departure but close to the stop: they're on the platform or on board.
                            late
                        }
                    } else {
                        reached
                    }
                } else if (isLast) {
                    !now.isBefore(leg.end.plusSeconds(60))
                } else {
                    !now.isBefore(leg.end) || (next != null && next.isTransit && !now.isBefore(next.departs))
                }
            }
            if (!done) break
            p = Progress(legIndex = i + 1)
            events += if (p.legIndex >= legs.size) TripEvent.Arrived else TripEvent.LegStarted(p.legIndex)
        }
        return p to events
    }
}
