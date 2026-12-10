package tool.door.trip

import java.time.Duration
import java.time.Instant
import tool.door.api.Departure
import tool.door.api.Leg
import tool.door.api.MtaSubway
import tool.door.api.Stop

/**
 * Which train you actually get on. The plan picks one, but riders take the first train that
 * comes once they're on the platform: often an earlier one than planned, sometimes a later one.
 * So once you reach the stop, the ride follows the first of the line's trains to leave after
 * that, and "not on it" moves you to the one after.
 */
object Boarding {
    /** Same line, same direction. */
    fun sameService(leg: Leg, d: Departure): Boolean {
        if (d.cancelled || d.time == null) return false
        val ours = MtaSubway.key(leg.tripId)
        val theirs = MtaSubway.key(d.tripId)
        if (ours != null && theirs != null) return ours.route == theirs.route && ours.direction == theirs.direction
        return Views.sameService(leg, d)
    }

    /** What identifies a train: its trip, or for sources that don't name trips, its time. */
    fun keyOf(d: Departure): String = d.tripId ?: "at:${d.time?.epochSecond}"

    fun keyOf(leg: Leg): String = leg.tripId ?: "at:${leg.departs.epochSecond}"

    /** The first of the line's trains leaving at or after [readyAt], other than ones in [skipped]. */
    fun pick(leg: Leg, departures: List<Departure>, readyAt: Instant, skipped: Set<String>): Departure? =
        departures
            .filter { sameService(leg, it) && !it.time!!.isBefore(readyAt) && keyOf(it) !in skipped }
            .minByOrNull { it.time!! }

    /** Has the rider reached the stop too late for the train this ride is set to? */
    fun leftWithoutYou(leg: Leg, readyAt: Instant?): Boolean =
        readyAt != null && leg.departs.isBefore(readyAt.minusSeconds(LATE_GRACE_SECONDS))

    /** Doors can still be open a little after the time it was due out. */
    private const val LATE_GRACE_SECONDS = 20L

    /**
     * The same ride moved to [d]'s train by shifting its times: for sources without the train's
     * own stop times (Google), and until they arrive.
     */
    fun retime(leg: Leg, d: Departure): Leg {
        val time = d.time ?: return leg
        val moved = shifted(leg, Duration.between(leg.departs, time))
        return moved.copy(
            tripId = d.tripId ?: leg.tripId,
            realTime = d.live,
            from = moved.from.copy(liveDeparture = d.live),
        )
    }

    /** The ride moved so it leaves at [at]: a guess, when no departures are known. */
    fun retimeTo(leg: Leg, at: Instant): Leg = shifted(leg, Duration.between(leg.departs, at)).copy(realTime = false)

    private fun shifted(leg: Leg, shift: Duration): Leg {
        if (shift.isZero) return leg
        fun move(s: Stop) = s.copy(arrival = s.arrival?.plus(shift), departure = s.departure?.plus(shift))
        return leg.copy(
            from = move(leg.from),
            to = move(leg.to),
            stops = leg.stops.map(::move),
            start = leg.start.plus(shift),
            end = leg.end.plus(shift),
        )
    }
}
