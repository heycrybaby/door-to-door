package tool.door.trip

import java.time.Duration
import java.time.Instant
import tool.door.DoorConfig
import tool.door.api.LatLon
import tool.door.api.Leg
import tool.door.api.MtaSubway
import tool.door.api.RtStatus
import tool.door.api.RtTrain
import tool.door.geo.Geo

/** A ride's line on the map, and where each of its stops falls along it. */
class RideLine private constructor(
    val path: List<LatLon>,
    val cumulative: DoubleArray,
    /** Meters along [path] of each stop in [Leg.callingAt]. */
    val stopAlong: List<Double>,
) {
    val length: Double get() = cumulative.last()

    fun pointAt(along: Double): LatLon = Geo.pointAt(path, cumulative, along)

    companion object {
        fun of(leg: Leg): RideLine? {
            if (!leg.isTransit) return null
            val calling = leg.callingAt
            val path = leg.path.takeIf { it.size >= 2 } ?: calling.map { it.pos }
            if (path.size < 2) return null
            val cumulative = Geo.cumulative(path)
            var hint = 0.0
            val alongs = calling.map { stop ->
                val proj = Geo.project(path, cumulative, stop.pos, hint - 50.0) ?: Geo.project(path, cumulative, stop.pos)
                val along = proj?.along ?: hint
                hint = maxOf(hint, along)
                along
            }
            return RideLine(path, cumulative, alongs)
        }
    }
}

/** The train you're on, as the subway's live feed last showed it. */
data class TrainLive(
    /** The ride's trip, so a reading never carries over to another train. */
    val tripId: String,
    val train: RtTrain,
    val fetchedAt: Instant,
    /** When the train was seen leaving stops of the ride, by index into [Leg.callingAt]. */
    val departed: Map<Int, Instant> = emptyMap(),
)

/** Where the train is along the ride. */
data class TrainSpot(
    val along: Double,
    val pos: LatLon,
    /** Index into [Leg.callingAt] of the stop it's standing at, or null between stops. */
    val atStop: Int?,
    /** Index into [Leg.callingAt] of the next stop it'll reach. */
    val next: Int,
)

/**
 * Places the train you're on from the subway's own data instead of the timetable. The feed says
 * which stop the train is standing at, or which it's heading for; between stops it moves from the
 * moment it was seen leaving toward its predicted arrival, and waits short of the platform if
 * it's held in the tunnel. Pure, for the tests.
 */
object TrainTracker {
    /** Never more than this far between two stops until the feed says it's arrived. */
    private const val HOLD_SHORT = 0.92

    /** [live] if it's about this ride and recent enough to go by. */
    fun usable(live: TrainLive?, leg: Leg, now: Instant): TrainLive? = live?.takeIf {
        it.tripId == leg.tripId &&
            Duration.between(it.fetchedAt, now).seconds <= DoorConfig.TRAIN_FEED_FRESH_SECONDS
    }

    /**
     * Folds a new reading into what's known. When the train was standing at a stop last time and
     * is now on its way to the next, the status change's timestamp is when it pulled out.
     */
    fun observe(previous: TrainLive?, train: RtTrain, leg: Leg, now: Instant): TrainLive {
        val departed = HashMap(previous?.departed.orEmpty())
        val v = train.vehicle
        val k = MtaSubway.indexOf(leg, v?.stopId)
        val pv = previous?.train?.vehicle
        val pk = MtaSubway.indexOf(leg, pv?.stopId)
        if (v != null && pv != null && k > 0 && v.status != RtStatus.STOPPED_AT &&
            pv.status == RtStatus.STOPPED_AT && pk == k - 1 && (k - 1) !in departed
        ) {
            val lower = previous.fetchedAt.minusSeconds(DoorConfig.TRAIN_FEED_CACHE_SECONDS)
            val stamp = v.timestamp?.takeIf { !it.isAfter(now) && it.isAfter(lower) }
            departed[k - 1] = stamp ?: previous.fetchedAt.plusMillis(Duration.between(previous.fetchedAt, now).toMillis() / 2)
        }
        return TrainLive(leg.tripId ?: train.tripId, train, now, departed)
    }

    fun locate(leg: Leg, live: TrainLive, now: Instant): TrainSpot? {
        val line = RideLine.of(leg) ?: return null
        val calling = leg.callingAt
        val last = calling.lastIndex
        val v = live.train.vehicle
        val vk = MtaSubway.indexOf(leg, v?.stopId)
        if (v != null && vk >= 0) {
            // Standing at a stop, or not yet at the one you got on at (it's late).
            if (v.status == RtStatus.STOPPED_AT || vk == 0) return at(line, leg, vk)
            return between(line, leg, live, vk - 1, vk, now)
        }
        if (v != null && v.stopId != null) {
            // Somewhere this ride doesn't go: past your stop, or not yet on the stretch you ride.
            return null
        }
        // No position sent: the first of the ride's stops it still predicts is the next one.
        val next = (0..last).firstOrNull { k ->
            val code = MtaSubway.stopCode(calling[k]) ?: return@firstOrNull false
            live.train.stopTimes.any { MtaSubway.sameStop(it.stopId, code) }
        } ?: return null
        if (next == 0) return at(line, leg, 0)
        return between(line, leg, live, next - 1, next, now)
    }

    private fun at(line: RideLine, leg: Leg, k: Int): TrainSpot {
        val calling = leg.callingAt
        return TrainSpot(line.stopAlong[k], calling[k].pos, k, (k + 1).coerceAtMost(calling.lastIndex))
    }

    private fun between(line: RideLine, leg: Leg, live: TrainLive, from: Int, to: Int, now: Instant): TrainSpot {
        val dep = live.departed[from] ?: Views.departureAt(leg, from)
        val code = MtaSubway.stopCode(leg.callingAt[to])
        val predicted = code?.let { c -> live.train.stopTimes.firstOrNull { MtaSubway.sameStop(it.stopId, c) } }
        val arr = predicted?.arrival ?: predicted?.departure ?: Views.arrivalAt(leg, to)
        val span = Duration.between(dep, arr).toMillis().coerceAtLeast(DoorConfig.MIN_HOP_SECONDS * 1000)
        val f = (Duration.between(dep, now).toMillis().toDouble() / span).coerceIn(0.0, HOLD_SHORT)
        val along = line.stopAlong[from] + f * (line.stopAlong[to] - line.stopAlong[from])
        return TrainSpot(along, line.pointAt(along), null, to)
    }
}
