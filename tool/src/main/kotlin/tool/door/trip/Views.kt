package tool.door.trip

import java.time.Duration
import java.time.Instant
import tool.door.api.Departure
import tool.door.api.Leg
import tool.door.api.LatLon
import tool.door.api.Stop

/** The transit leg a walk is heading for, and how the timing looks. */
data class ConnectionView(
    val leg: Leg,
    val departs: Instant,
    val live: Boolean,
    /** Seconds to spare at the current pace; negative means the rider will miss it. */
    val slackSeconds: Long,
)

data class WalkView(
    val legIndex: Int,
    /** The next thing to do. */
    val maneuver: Maneuver,
    /** Meters until [maneuver]; null when there's no GPS and the step list is all there is. */
    val distanceToManeuver: Double?,
    /** What comes after [maneuver]. */
    val then: Maneuver?,
    val remainingMeters: Double,
    val remainingSeconds: Long,
    /** Station, stop or destination this walk ends at. */
    val targetName: String,
    val isFinal: Boolean,
    val connection: ConnectionView?,
    /** No usable GPS: position is estimated from the clock. */
    val estimated: Boolean,
    val offRoute: Boolean,
    /** Meters walked along this leg, for drawing the route behind and ahead. */
    val along: Double,
    /**
     * No GPS, and nothing yet to show the rider has left the start: the timetable is on hold
     * until something does, or they say so with ON MY WAY.
     */
    val waiting: Boolean = false,
    /** The plan had the rider at the end of this walk by now. */
    val overdue: Boolean = false,
)

data class WaitView(
    val leg: Leg,
    val departs: Instant,
    val live: Boolean,
    /** Seconds late (positive) or early (negative) against the timetable. */
    val delaySeconds: Long,
    /** Stops to ride, counting the one you get off at. */
    val rideStops: Int,
    /** The next few departures of the same line and direction after yours. */
    val following: List<Instant>,
)

data class RideView(
    val leg: Leg,
    /** Stops still to come, counting the one you get off at. */
    val stopsLeft: Int,
    val nextStop: Stop,
    /** The stop the vehicle is standing at, if it's in a station. */
    val atStop: Stop?,
    /** The stop it last left, when it's between stops. */
    val lastLeft: Stop?,
    /** From the next stop to yours. */
    val upcoming: List<Stop>,
    val arrives: Instant,
    val live: Boolean,
    val delaySeconds: Long,
    /** Stops left are a guess from the clock: the source counted the stops but didn't name them. */
    val estimated: Boolean = false,
)

/** Builds what each trip screen shows. Pure functions of the trip, the clock and GPS. */
object Views {
    /**
     * Where along the current walk the rider is: by GPS when there is a fix, else by the clock,
     * counted from when they left. Not seen leaving yet, they're where GPS last had them.
     */
    private fun alongNow(engine: Engine, progress: Progress, now: Instant, fix: Fix?): Double {
        val i = progress.legIndex
        val leg = engine.itinerary.legs[i]
        val route = engine.route(i)
        return when {
            engine.usable(fix, now) != null -> progress.walkAlong
            engine.waitingToLeave(progress) -> progress.walkAlong
            else -> {
                val total = leg.seconds.toDouble().coerceAtLeast(1.0)
                val f = (Duration.between(leg.start.plusSeconds(lateBy(engine, progress)), now).seconds / total).coerceIn(0.0, 1.0)
                f * route.length
            }
        }
    }

    /** How much later than planned the current walk runs: only the walks before the first ride move. */
    private fun lateBy(engine: Engine, progress: Progress): Long =
        if (engine.opening(progress.legIndex)) engine.lateStart(progress) else 0L

    /** The maneuvers still ahead on the current walk, each with where along the route it happens. */
    private fun ahead(engine: Engine, progress: Progress, along: Double, destinationName: String): List<Pair<Maneuver, Double>> {
        val legs = engine.itinerary.legs
        val i = progress.legIndex
        val leg = legs[i]
        val route = engine.route(i)
        val steps = route.steps
        val stepIndex = route.stepAt(along)
        val out = ArrayList<Pair<Maneuver, Double>>()
        if (steps.isNotEmpty() && stepIndex == 0 && along < 10.0 && steps[0].direction == "DEPART") {
            out += Instructions.forStep(steps[0], steps.getOrNull(1)) to along
        }
        for (k in stepIndex + 1 until steps.size) out += Instructions.forStep(steps[k], steps.getOrNull(k + 1)) to route.stepStarts[k]
        out += Instructions.arrival(leg, legs.getOrNull(i - 1), legs.getOrNull(i + 1), destinationName) to route.length
        return out
    }

    /** Every turn left on the current walk, with how far away it is (null without GPS). */
    fun walkSteps(engine: Engine, progress: Progress, now: Instant, fix: Fix?, destinationName: String): List<Pair<Maneuver, Double?>> {
        val leg = engine.itinerary.legs.getOrNull(progress.legIndex)?.takeIf { !it.isTransit } ?: return emptyList()
        val along = alongNow(engine, progress, now, fix)
        val gps = engine.usable(fix, now) != null
        return ahead(engine, progress, along, destinationName).map { (m, at) ->
            m to (if (gps || leg.steps.isEmpty()) (at - along).coerceAtLeast(0.0) else null)
        }
    }

    fun walk(engine: Engine, progress: Progress, now: Instant, fix: Fix?, destinationName: String): WalkView? {
        val legs = engine.itinerary.legs
        val i = progress.legIndex
        val leg = legs.getOrNull(i)?.takeIf { !it.isTransit } ?: return null
        val route = engine.route(i)
        val gps = engine.usable(fix, now)
        val along = alongNow(engine, progress, now, fix)
        val next = legs.getOrNull(i + 1)
        val steps = route.steps
        val ahead = ahead(engine, progress, along, destinationName)

        val (maneuver, at) = ahead.first()
        val distance = if (maneuver.turn == Turn.DEPART) {
            ahead.getOrNull(1)?.second?.minus(along) ?: (route.length - along)
        } else {
            at - along
        }
        val then = ahead.getOrNull(1)?.first
        val remaining = (route.length - along).coerceAtLeast(0.0)
        val remainingSeconds = (remaining / route.speed).toLong()
        val connection = next?.takeIf { it.isTransit }?.let {
            val departs = it.departs
            val slack = Duration.between(now.plusSeconds(remainingSeconds), departs).seconds
            ConnectionView(it, departs, it.from.liveDeparture || it.realTime, slack)
        }
        return WalkView(
            legIndex = i,
            maneuver = maneuver,
            distanceToManeuver = distance.coerceAtLeast(0.0).takeIf { gps != null || steps.isEmpty() },
            then = then,
            remainingMeters = remaining,
            remainingSeconds = remainingSeconds,
            targetName = if (next == null) destinationName else Instructions.placeName(leg.to.name, destinationName),
            isFinal = next == null,
            connection = connection,
            estimated = gps == null,
            offRoute = gps != null && progress.offRouteCount > 0 && !progress.onRoute,
            along = along,
            waiting = gps == null && engine.waitingToLeave(progress),
            overdue = !now.isBefore(leg.end.plusSeconds(lateBy(engine, progress))),
        )
    }

    fun wait(engine: Engine, progress: Progress, departures: List<Departure>): WaitView? {
        val leg = engine.itinerary.legs.getOrNull(progress.legIndex)?.takeIf { it.isTransit } ?: return null
        val departs = leg.departs
        val following = departures
            .filter { sameService(leg, it) && it.tripId != leg.tripId && !it.cancelled }
            .mapNotNull { it.time }
            .filter { it.isAfter(departs) }
            .sorted()
            .distinct()
            .take(2)
        val scheduled = leg.from.scheduledDeparture ?: leg.scheduledStart
        return WaitView(
            leg = leg,
            departs = departs,
            live = leg.from.liveDeparture || leg.realTime,
            delaySeconds = Duration.between(scheduled, departs).seconds,
            rideStops = leg.rideStops,
            following = following,
        )
    }

    /** Same line, same direction: what a rider would also get on. */
    fun sameService(leg: Leg, departure: Departure): Boolean {
        if (leg.routeId != null && departure.routeId != null) {
            if (leg.routeId != departure.routeId) return false
            if (leg.directionId != null && departure.directionId != null) return leg.directionId == departure.directionId
        } else if (leg.lineName == null || leg.lineName != departure.lineName) {
            return false
        }
        return leg.headsign == null || departure.headsign == null || leg.headsign == departure.headsign ||
            leg.directionId != null
    }

    fun ride(engine: Engine, progress: Progress, now: Instant, train: TrainLive? = null): RideView? {
        val leg = engine.itinerary.legs.getOrNull(progress.legIndex)?.takeIf { it.isTransit } ?: return null
        val counted = leg.stopCount
        if (leg.stops.isEmpty() && counted != null && counted > 1) return estimatedRide(leg, counted, now)
        val calling = leg.callingAt
        val last = calling.lastIndex
        var lastLeft = -1
        var atStop = -1
        val spot = TrainTracker.usable(train, leg, now)?.let { TrainTracker.locate(leg, it, now) }
        if (spot != null) {
            // Where the subway's own feed says the train is.
            if (spot.atStop != null) {
                if (spot.atStop in 1 until last) atStop = spot.atStop
                lastLeft = (spot.atStop - 1).coerceAtMost(last - 1)
            } else {
                lastLeft = spot.next - 1
            }
        } else {
            for (k in calling.indices) {
                val arr = arrivalAt(leg, k)
                val dep = departureAt(leg, k)
                if (k < last && !now.isBefore(dep)) lastLeft = k
                if (k in 1 until last && !now.isBefore(arr) && now.isBefore(dep)) atStop = k
            }
        }
        val nextIndex = when {
            atStop >= 0 -> atStop + 1
            lastLeft >= 0 -> lastLeft + 1
            else -> 1
        }.coerceIn(1, last)
        val scheduled = leg.to.scheduledArrival ?: leg.scheduledEnd
        return RideView(
            leg = leg,
            stopsLeft = last - nextIndex + 1,
            nextStop = calling[nextIndex],
            atStop = calling.getOrNull(atStop).takeIf { atStop >= 0 },
            lastLeft = calling.getOrNull(lastLeft).takeIf { atStop < 0 && lastLeft >= 0 },
            upcoming = calling.subList(nextIndex, last + 1),
            arrives = leg.arrives,
            live = leg.to.liveArrival || leg.realTime,
            delaySeconds = Duration.between(scheduled, leg.arrives).seconds,
        )
    }

    /**
     * A ride whose stops are counted but not named (Google): stops left are worked out from the
     * time, spread evenly between getting on and getting off.
     */
    private fun estimatedRide(leg: Leg, count: Int, now: Instant): RideView {
        val total = Duration.between(leg.departs, leg.arrives).seconds.coerceAtLeast(1).toDouble()
        val done = (Duration.between(leg.departs, now).seconds / total).coerceIn(0.0, 1.0)
        val left = kotlin.math.ceil(count * (1.0 - done) - 1e-9).toInt().coerceIn(1, count)
        val scheduled = leg.to.scheduledArrival ?: leg.scheduledEnd
        return RideView(
            leg = leg,
            stopsLeft = left,
            nextStop = leg.to,
            atStop = null,
            lastLeft = null,
            upcoming = listOf(leg.to),
            arrives = leg.arrives,
            live = leg.to.liveArrival || leg.realTime,
            delaySeconds = Duration.between(scheduled, leg.arrives).seconds,
            estimated = true,
        )
    }

    fun arrivalAt(leg: Leg, k: Int): Instant {
        val stop = leg.callingAt[k]
        return stop.arrival ?: stop.scheduledArrival ?: stop.departure ?: if (k == 0) leg.departs else leg.arrives
    }

    fun departureAt(leg: Leg, k: Int): Instant {
        val stop = leg.callingAt[k]
        return stop.departure ?: stop.scheduledDeparture ?: if (k == 0) leg.departs else arrivalAt(leg, k)
    }

    /** A vehicle placed on its line: where it is, and how far along the line that is. */
    class Vehicle(val pos: LatLon, val along: Double, val line: List<LatLon>, val cumulative: DoubleArray)

    /**
     * Where the vehicle should be right now, from its stop times, placed on the leg's line.
     * Underground, without the train's own live position, this is the only position there is.
     */
    fun vehicle(leg: Leg, now: Instant): Vehicle? {
        val line = RideLine.of(leg) ?: return null
        val calling = leg.callingAt
        fun at(along: Double) = Vehicle(line.pointAt(along), along, line.path, line.cumulative)
        // Standing at a stop: put it on the stop itself.
        fun atStop(k: Int) = Vehicle(calling[k].pos, line.stopAlong[k], line.path, line.cumulative)
        val last = calling.lastIndex
        if (now.isBefore(departureAt(leg, 0))) return atStop(0)
        for (k in 0 until last) {
            val dep = departureAt(leg, k)
            val arrNext = arrivalAt(leg, k + 1)
            val depNext = departureAt(leg, k + 1)
            if (!now.isBefore(dep) && now.isBefore(arrNext)) {
                val span = Duration.between(dep, arrNext).toMillis().coerceAtLeast(1)
                val f = (Duration.between(dep, now).toMillis().toDouble() / span).coerceIn(0.0, 1.0)
                return at(line.stopAlong[k] + f * (line.stopAlong[k + 1] - line.stopAlong[k]))
            }
            if (k + 1 < last && !now.isBefore(arrNext) && now.isBefore(depNext)) return atStop(k + 1)
        }
        return atStop(last)
    }

    fun vehiclePosition(leg: Leg, now: Instant): LatLon? = vehicle(leg, now)?.pos
}
