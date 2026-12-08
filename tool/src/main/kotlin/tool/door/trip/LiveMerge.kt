package tool.door.trip

import java.time.Duration
import tool.door.api.Itinerary
import tool.door.api.Leg
import tool.door.api.Stop

/** Folds fresh live times for a vehicle's run into the trip. */
object LiveMerge {
    /** Copies the live times in [run] (the vehicle's whole trip) onto the stops of [leg]. */
    fun apply(leg: Leg, run: Itinerary): Leg {
        val runLeg = run.legs.firstOrNull { it.isTransit } ?: return leg
        val runStops = runLeg.callingAt
        fun update(stop: Stop): Stop {
            val live = runStops.firstOrNull { it.sameStop(stop) } ?: return stop
            return stop.copy(
                arrival = live.arrival ?: stop.arrival,
                departure = live.departure ?: stop.departure,
                scheduledArrival = live.scheduledArrival ?: stop.scheduledArrival,
                scheduledDeparture = live.scheduledDeparture ?: stop.scheduledDeparture,
                track = live.track ?: stop.track,
                cancelled = live.cancelled,
                liveArrival = live.liveArrival,
                liveDeparture = live.liveDeparture,
                alerts = (stop.alerts + live.alerts).distinctBy { it.header + it.description },
            )
        }
        val from = update(leg.from)
        val to = update(leg.to)
        return leg.copy(
            from = from,
            to = to,
            stops = leg.stops.map(::update),
            start = from.departure ?: leg.start,
            end = to.arrival ?: leg.end,
            realTime = runLeg.realTime || leg.realTime,
            cancelled = runLeg.cancelled,
            alerts = (leg.alerts + runLeg.alerts).distinctBy { it.header + it.description },
        )
    }

    /**
     * Puts [updated] in place of leg [index] and moves the walking legs right after it by the same
     * change, so the arrival estimate follows a late train.
     */
    fun replaceLeg(itinerary: Itinerary, index: Int, updated: Leg): Itinerary {
        val legs = itinerary.legs.toMutableList()
        val shift = Duration.between(legs[index].end, updated.end)
        legs[index] = updated
        var k = index + 1
        while (k < legs.size && !legs[k].isTransit) {
            legs[k] = shiftWalk(legs[k], shift)
            k++
        }
        return itinerary.copy(legs = legs, end = legs.last().end, start = legs.first().start)
    }

    private fun shiftWalk(leg: Leg, shift: Duration): Leg {
        if (shift.isZero) return leg
        return leg.copy(
            start = leg.start.plus(shift),
            end = leg.end.plus(shift),
            from = leg.from.copy(departure = leg.from.departure?.plus(shift), arrival = leg.from.arrival?.plus(shift)),
            to = leg.to.copy(arrival = leg.to.arrival?.plus(shift), departure = leg.to.departure?.plus(shift)),
        )
    }
}
