package tool.door.api

import java.time.Instant

/** Where a train is relative to a stop, as GTFS-realtime puts it. */
enum class RtStatus { INCOMING_AT, STOPPED_AT, IN_TRANSIT_TO }

/** A live prediction for one stop still ahead. */
data class RtStopTime(val stopId: String, val arrival: Instant?, val departure: Instant?)

/**
 * Where the train is: standing at [stopId] or on its way there. [timestamp] is when the signal
 * system last saw it move; on the NYC subway it changes whenever the status does.
 */
data class RtVehicle(
    val status: RtStatus,
    val stopId: String?,
    val stopSequence: Int?,
    val timestamp: Instant?,
)

/** One train in a feed: its predictions for the stops ahead and, when sent, where it is. */
data class RtTrain(
    val entityId: String,
    val tripId: String,
    val routeId: String?,
    val startDate: String?,
    /** NYCT's own train ID ("07 1715+ MST/34H"), which tells apart trips that share a trip ID. */
    val trainId: String?,
    val stopTimes: List<RtStopTime>,
    val vehicle: RtVehicle?,
)

data class RtFeed(val timestamp: Instant?, val trains: List<RtTrain>)

/** Reads a GTFS-realtime feed (trip updates and vehicle positions), including NYCT's train IDs. */
object GtfsRt {
    /** NYCT's extension to TripDescriptor, which carries the train ID. */
    private const val NYCT_TRIP_DESCRIPTOR = 1001

    private data class Trip(val tripId: String, val routeId: String?, val startDate: String?, val trainId: String?)

    private class Entity(
        val id: String,
        val update: Pair<Trip, List<RtStopTime>>?,
        val vehicle: Pair<Trip, RtVehicle>?,
    )

    fun parse(bytes: ByteArray): RtFeed {
        val r = ProtoReader(bytes)
        var timestamp: Instant? = null
        val entities = ArrayList<Entity>()
        while (r.next()) {
            when (r.field) {
                1 -> timestamp = header(r.message())
                2 -> entity(r.message())?.let { entities += it }
                else -> r.skip()
            }
        }
        return RtFeed(timestamp, pair(entities))
    }

    /**
     * Puts each train's prediction and position together. The trip ID alone isn't enough on the
     * NYC subway, where two trains can share one, so a position goes with the prediction written
     * just before it when their trips agree, the way NYCT writes them.
     */
    private fun pair(entities: List<Entity>): List<RtTrain> {
        val usedVehicles = HashSet<Int>()
        val vehicleCount = entities.mapNotNull { it.vehicle?.first?.tripId }.groupingBy { it }.eachCount()
        val trains = ArrayList<RtTrain>()
        for ((k, e) in entities.withIndex()) {
            val (trip, stopTimes) = e.update ?: continue
            var vehicleIndex = -1
            val following = entities.getOrNull(k + 1)?.vehicle
            if (following != null && following.first.tripId == trip.tripId && k + 1 !in usedVehicles) {
                vehicleIndex = k + 1
            } else if (vehicleCount[trip.tripId] == 1) {
                vehicleIndex = entities.indexOfFirst { it.vehicle?.first?.tripId == trip.tripId }
                if (vehicleIndex in usedVehicles) vehicleIndex = -1
            }
            if (vehicleIndex >= 0) usedVehicles += vehicleIndex
            val vehicle = entities.getOrNull(vehicleIndex)?.vehicle
            trains += RtTrain(
                entityId = e.id,
                tripId = trip.tripId,
                routeId = trip.routeId ?: vehicle?.first?.routeId,
                startDate = trip.startDate ?: vehicle?.first?.startDate,
                trainId = trip.trainId ?: vehicle?.first?.trainId,
                stopTimes = stopTimes,
                vehicle = vehicle?.second,
            )
        }
        for ((k, e) in entities.withIndex()) {
            if (k in usedVehicles) continue
            val (trip, vehicle) = e.vehicle ?: continue
            trains += RtTrain(e.id, trip.tripId, trip.routeId, trip.startDate, trip.trainId, emptyList(), vehicle)
        }
        return trains
    }

    private fun header(r: ProtoReader): Instant? {
        var timestamp: Instant? = null
        while (r.next()) {
            if (r.field == 3 && r.wireType == 0) timestamp = seconds(r.varint()) else r.skip()
        }
        return timestamp
    }

    private fun entity(r: ProtoReader): Entity? {
        var id = ""
        var deleted = false
        var update: Pair<Trip, List<RtStopTime>>? = null
        var vehicle: Pair<Trip, RtVehicle>? = null
        while (r.next()) {
            when (r.field) {
                1 -> id = r.string()
                2 -> deleted = r.varint() != 0L
                3 -> update = tripUpdate(r.message())
                4 -> vehicle = vehiclePosition(r.message())
                else -> r.skip()
            }
        }
        if (deleted || (update == null && vehicle == null)) return null
        return Entity(id, update, vehicle)
    }

    private fun tripUpdate(r: ProtoReader): Pair<Trip, List<RtStopTime>>? {
        var trip: Trip? = null
        val stops = ArrayList<RtStopTime>()
        while (r.next()) {
            when (r.field) {
                1 -> trip = tripDescriptor(r.message())
                2 -> stopTimeUpdate(r.message())?.let { stops += it }
                else -> r.skip()
            }
        }
        return trip?.let { it to stops }
    }

    private fun stopTimeUpdate(r: ProtoReader): RtStopTime? {
        var stopId: String? = null
        var arrival: Instant? = null
        var departure: Instant? = null
        var skipped = false
        while (r.next()) {
            when (r.field) {
                4 -> stopId = r.string()
                2 -> arrival = stopTimeEvent(r.message())
                3 -> departure = stopTimeEvent(r.message())
                // SKIPPED (1) or NO_DATA (2): no prediction for this stop.
                5 -> skipped = r.varint() == 1L
                else -> r.skip()
            }
        }
        if (skipped) return null
        return stopId?.let { RtStopTime(it, arrival, departure) }
    }

    private fun stopTimeEvent(r: ProtoReader): Instant? {
        var time: Instant? = null
        while (r.next()) {
            if (r.field == 2 && r.wireType == 0) time = seconds(r.varint()) else r.skip()
        }
        return time
    }

    private fun tripDescriptor(r: ProtoReader): Trip? {
        var tripId: String? = null
        var routeId: String? = null
        var startDate: String? = null
        var trainId: String? = null
        while (r.next()) {
            when (r.field) {
                1 -> tripId = r.string()
                3 -> startDate = r.string()
                5 -> routeId = r.string()
                NYCT_TRIP_DESCRIPTOR -> trainId = nyctTrainId(r.message())
                else -> r.skip()
            }
        }
        return tripId?.let { Trip(it, routeId, startDate, trainId) }
    }

    private fun nyctTrainId(r: ProtoReader): String? {
        var trainId: String? = null
        while (r.next()) {
            if (r.field == 1 && r.wireType == 2) trainId = r.string() else r.skip()
        }
        return trainId
    }

    private fun vehiclePosition(r: ProtoReader): Pair<Trip, RtVehicle>? {
        var trip: Trip? = null
        var status = RtStatus.IN_TRANSIT_TO
        var stopId: String? = null
        var sequence: Int? = null
        var timestamp: Instant? = null
        while (r.next()) {
            when (r.field) {
                1 -> trip = tripDescriptor(r.message())
                3 -> sequence = r.varint().toInt()
                4 -> status = when (r.varint()) {
                    0L -> RtStatus.INCOMING_AT
                    1L -> RtStatus.STOPPED_AT
                    else -> RtStatus.IN_TRANSIT_TO
                }
                5 -> timestamp = seconds(r.varint())
                7 -> stopId = r.string()
                else -> r.skip()
            }
        }
        return trip?.let { it to RtVehicle(status, stopId, sequence, timestamp) }
    }

    private fun seconds(value: Long): Instant? = if (value > 0) Instant.ofEpochSecond(value) else null
}
