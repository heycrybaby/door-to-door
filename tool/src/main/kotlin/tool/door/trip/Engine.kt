package tool.door.trip

import java.time.Duration
import java.time.Instant
import tool.door.DoorConfig
import tool.door.api.Itinerary
import tool.door.api.Leg
import tool.door.api.LatLon
import tool.door.api.Mode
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
    /**
     * When the rider got to the stop for this ride (on the platform, for a train). The ride is
     * the first train to leave after that, whichever the plan had in mind.
     */
    val readyAt: Instant? = null,
    /**
     * When the rider left where the trip began, once something showed it: two positions in a row
     * well away from the start, a stop reached, or ON MY WAY. Until then the timetable doesn't
     * move the trip past its first walk, so a trip started and never taken doesn't end in "You've
     * arrived". Leaving late moves that first walk later, too.
     */
    val leftAt: Instant? = null,
    /** The first of the positions in a row away from the start, before [leftAt] is known. */
    val awayAt: Instant? = null,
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
 * underground there is nothing else to go by. The walks before the first ride go by the clock
 * only once the rider has been seen leaving: indoors with no GPS, sitting still and setting off
 * look the same.
 */
class Engine(val itinerary: Itinerary) {
    private val routes = HashMap<Int, WalkRoute>()

    /** The first ride, or past the last leg if there's none. The walks before it open the trip. */
    private val firstRide: Int = itinerary.legs.indexOfFirst { it.isTransit }.let { if (it < 0) itinerary.legs.size else it }

    /** Where the trip began. */
    private val origin: LatLon? = itinerary.legs.firstOrNull()?.from?.pos

    fun route(legIndex: Int): WalkRoute = routes.getOrPut(legIndex) { WalkRoute(itinerary.legs[legIndex]) }

    /** A walk before the first ride, from a start the rider may not have left yet. */
    fun opening(legIndex: Int): Boolean = legIndex < firstRide

    /** On one of the opening walks with nothing yet to show the rider has left. */
    fun waitingToLeave(progress: Progress): Boolean {
        val leg = itinerary.legs.getOrNull(progress.legIndex) ?: return false
        return !leg.isTransit && opening(progress.legIndex) && progress.leftAt == null
    }

    /** Seconds later than planned the rider left. The opening walks run that much later. */
    fun lateStart(progress: Progress): Long {
        val left = progress.leftAt ?: return 0L
        val planned = itinerary.legs.firstOrNull()?.start ?: return 0L
        return Duration.between(planned, left).seconds.coerceAtLeast(0L)
    }

    /** Well away from where the trip began: farther than GPS wanders indoors. */
    private fun away(fix: Fix): Boolean {
        val o = origin ?: return false
        return Geo.distance(fix.pos, o) > maxOf(DoorConfig.SET_OFF_DISTANCE, 3 * fix.accuracy)
    }

    /** Nearer the end of walk [i] than the start, by a margin: not just home round the corner from it. */
    private fun nearerTheStop(i: Int, pos: LatLon): Boolean {
        val o = origin ?: return true
        return Geo.distance(pos, o) >= Geo.distance(pos, itinerary.legs[i].to.pos) + DoorConfig.NEARER_THE_STATION
    }

    /**
     * Two positions in a row away from the start mean the rider has left; one alone could be GPS
     * jumping. [Progress.leftAt] is then put back by the walk from the start to there. Positions
     * too rough to tell are passed over.
     */
    private fun watchForLeaving(p: Progress, fix: Fix?, i: Int): Progress {
        if (p.leftAt != null || fix == null || fix.accuracy > DoorConfig.SET_OFF_ACCURACY) return p
        val first = p.awayAt
        if (!away(fix)) return if (first != null && fix.time.isAfter(first)) p.copy(awayAt = null) else p
        if (first == null) return p.copy(awayAt = fix.time)
        if (!fix.time.isAfter(first)) return p
        val o = origin ?: return p
        val walked = Geo.distance(fix.pos, o) / route(i).speed
        return p.copy(leftAt = fix.time.minusSeconds(walked.toLong()), awayAt = null)
    }

    /** [fix] is well off walk [i]: not on it and not at either end. */
    private fun farFromWalk(i: Int, fix: Fix): Boolean {
        val proj = route(i).locate(fix.pos, null) ?: return false
        return proj.offset - fix.accuracy > DoorConfig.CATCH_UP_DISTANCE
    }

    /** What the timetable says about a walk: is it over, and when did the rider get to its end. */
    private class Clock(val done: Boolean, val ready: Instant)

    /** The timetable for walk [i], run [late] seconds later for a late start. */
    private fun walkClock(i: Int, now: Instant, late: Long): Clock {
        val legs = itinerary.legs
        val leg = legs[i]
        val next = legs.getOrNull(i + 1)
        val end = leg.end.plusSeconds(late)
        if (next == null) return Clock(!now.isBefore(end.plusSeconds(60)), minOf(now, end))
        // On time, the plan's train is the one to be on: its leaving ends the walk, even if it's
        // now due out before the walk was meant to end. Running late, the walk takes as long as
        // it takes, and getting to the stop after that train has gone means the next one.
        val train = next.isTransit && late == 0L
        val ready = if (train && next.departs.isBefore(leg.end)) minOf(now, next.departs) else minOf(now, end)
        return Clock(!now.isBefore(end) || (train && !now.isBefore(next.departs)), ready)
    }

    fun phase(progress: Progress, now: Instant): Phase {
        val leg = itinerary.legs.getOrNull(progress.legIndex) ?: return Phase.ARRIVED
        return when {
            !leg.isTransit -> Phase.WALK
            now.isBefore(leg.departs) -> Phase.WAIT
            // That train left before you got there: you're waiting for the next one.
            Boarding.leftWithoutYou(leg, progress.readyAt) -> Phase.WAIT
            else -> Phase.RIDE
        }
    }

    /** Time from the street to the platform, for rides that start underground or up on a viaduct. */
    private fun entrySeconds(leg: Leg): Long =
        if (leg.mode == Mode.SUBWAY || leg.mode == Mode.RAIL) DoorConfig.STATION_ENTRY_SECONDS else 0L

    /**
     * Going down into a station: GPS was last seen near the stop, near the end of the walk, and has
     * gone quiet since. Returns when the rider will have reached the platform.
     */
    private fun stationEntry(i: Int, p: Progress, fix: Fix?, now: Instant): Instant? {
        val legs = itinerary.legs
        val leg = legs[i]
        val next = legs.getOrNull(i + 1) ?: return null
        if (fix == null || !next.isTransit || entrySeconds(next) == 0L) return null
        if (fix.accuracy > DoorConfig.GOOD_ACCURACY || fix.time.isBefore(leg.start.minusSeconds(120))) return null
        val quiet = Duration.between(fix.time, now).seconds
        if (quiet < DoorConfig.STATION_ENTRY_QUIET_SECONDS || quiet > 15 * 60) return null
        val d = Geo.distance(fix.pos, leg.to.pos)
        if (d > DoorConfig.STATION_ENTRY_RADIUS) return null
        // Not yet seen leaving: the last fix has to be nearer the station than the start, since
        // with home round the corner from it, going quiet indoors looks the same.
        if (opening(i) && p.leftAt == null && !nearerTheStop(i, fix.pos)) return null
        val route = route(i)
        if (route.length - p.walkAlong > DoorConfig.STATION_ENTRY_RADIUS + 30.0) return null
        return fix.time.plusSeconds((d / route.speed).toLong() + entrySeconds(next))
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
            // When the rider got to the end of this leg. Going by the clock, that's when the plan
            // had them there, even if this step only catches up with it later.
            var ready: Instant? = minOf(now, if (leg.isTransit) leg.arrives else leg.end)
            // Finishing this walk is itself a sign the rider left the start.
            var sign = false
            val done = if (leg.isTransit) {
                !now.isBefore(leg.arrives) && !Boarding.leftWithoutYou(leg, p.readyAt)
            } else {
                val isLast = i == legs.lastIndex
                val next = legs.getOrNull(i + 1)
                val opening = opening(i)
                if (opening) p = watchForLeaving(p, fix, i)
                val unseen = opening && p.leftAt == null
                val clock = walkClock(i, now, if (opening) lateStart(p) else 0L)
                val entered = if (gps == null) stationEntry(i, p, fix, now) else null
                if (leg.seconds <= 0 && (leg.distance ?: 0.0) < 5.0) {
                    true
                } else if (gps != null && unseen && clock.done && farFromWalk(i, gps)) {
                    // The first sight of the rider since the trip began, well off this walk, and
                    // the timetable has them past it: they went with the screen off. Catch up with
                    // the plan rather than call them lost on a walk they finished long ago.
                    ready = clock.ready
                    sign = true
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
                    if (reached && next != null) ready = now.plusSeconds(entrySeconds(next))
                    if (!reached) ready = now
                    val finished = if (!reached && next != null && next.isTransit) {
                        val late = Duration.between(next.departs, now).seconds > DoorConfig.MISSED_GRACE_SECONDS
                        // Close to the stop once it's gone counts as there, but not before the rider's
                        // been seen leaving: close may be home nearby, or one fix jumping toward it.
                        val close = toEnd <= DoorConfig.MISSED_DISTANCE && !unseen
                        if (late && !close) {
                            if (!p.missedReported) {
                                events += TripEvent.MissedConnection(i + 1)
                                p = p.copy(missedReported = true)
                            }
                            false
                        } else {
                            // Past departure but close to the stop: that train has gone, so the
                            // ride becomes the next one (or this one, if it's running late).
                            late
                        }
                    } else {
                        reached
                    }
                    sign = finished
                    finished
                } else if (entered != null) {
                    ready = entered
                    sign = true
                    true
                } else if (unseen) {
                    // Nothing shows the rider has left, so the timetable waits for them.
                    false
                } else {
                    ready = clock.ready
                    clock.done
                }
            }
            if (!done) break
            val upcoming = legs.getOrNull(i + 1)
            p = Progress(
                legIndex = i + 1,
                readyAt = ready.takeIf { upcoming != null && upcoming.isTransit },
                leftAt = p.leftAt ?: legs.first().start.takeIf { sign },
                awayAt = p.awayAt,
            )
            events += if (p.legIndex >= legs.size) TripEvent.Arrived else TripEvent.LegStarted(p.legIndex)
        }
        return p to events
    }
}
