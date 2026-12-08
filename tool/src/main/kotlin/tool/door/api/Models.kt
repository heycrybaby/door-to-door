package tool.door.api

import java.time.Duration
import java.time.Instant
import java.util.Locale

/** Who planned a route: the free community service, or Google with the rider's own key. */
enum class SourceKind { TRANSITOUS, GOOGLE }

/** A point on the map, in degrees. */
data class LatLon(val lat: Double, val lon: Double) {
    /** The "lat,lon" form Transitous takes. */
    fun query(): String = String.format(Locale.ROOT, "%.6f,%.6f", lat, lon)
}

/** How a leg is travelled. MOTIS has many rail modes; riders only need these. */
enum class Mode(val label: String, val isTransit: Boolean) {
    WALK("Walk", false),
    BIKE("Bike", false),
    CAR("Car", false),
    SUBWAY("Subway", true),
    BUS("Bus", true),
    TRAM("Tram", true),
    RAIL("Train", true),
    FERRY("Ferry", true),
    TRANSIT("Transit", true),
    ;

    companion object {
        fun parse(raw: String?): Mode = when (raw?.uppercase(Locale.ROOT)) {
            null, "", "WALK" -> WALK
            "BIKE", "RENTAL" -> BIKE
            "CAR", "CAR_PARKING", "CAR_DROPOFF", "ODM", "RIDE_SHARING", "FLEX", "HGV" -> CAR
            "SUBWAY", "METRO" -> SUBWAY
            "BUS", "COACH" -> BUS
            "TRAM", "CABLE_CAR", "FUNICULAR", "AERIAL_LIFT", "AREAL_LIFT" -> TRAM
            "RAIL", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL",
            "REGIONAL_RAIL", "SUBURBAN" -> RAIL
            "FERRY" -> FERRY
            else -> TRANSIT
        }
    }
}

/** A service alert from the transit agency, e.g. a detour or a station closure. */
data class ServiceAlert(
    val header: String,
    val description: String,
    val effect: String?,
    val severity: String?,
    val url: String?,
)

/**
 * A stop, station or point on the way. Times are live where Transitous has live data, and the
 * scheduled ones sit beside them so delays can be worked out.
 */
data class Stop(
    val name: String,
    val stopId: String?,
    val parentId: String?,
    val pos: LatLon,
    val arrival: Instant?,
    val departure: Instant?,
    val scheduledArrival: Instant?,
    val scheduledDeparture: Instant?,
    val track: String?,
    val cancelled: Boolean,
    val liveArrival: Boolean,
    val liveDeparture: Boolean,
    val alerts: List<ServiceAlert>,
) {
    /** Same stop, including the same platform's parent station. */
    fun sameStop(other: Stop): Boolean {
        if (stopId != null && stopId == other.stopId) return true
        if (parentId != null && parentId == other.parentId && name == other.name) return true
        return stopId == null && other.stopId == null && name == other.name &&
            kotlin.math.abs(pos.lat - other.pos.lat) < 0.0005 &&
            kotlin.math.abs(pos.lon - other.pos.lon) < 0.0005
    }
}

/** One walking instruction: "turn left onto Bedford Av", with the stretch it covers. */
data class Step(
    /** MOTIS Direction: DEPART, LEFT, RIGHT, CONTINUE, STAIRS, ELEVATOR and so on. */
    val direction: String,
    val distance: Double,
    val street: String,
    val path: List<LatLon>,
    val fromLevel: Double?,
    val toLevel: Double?,
    /** The source's own sentence for this step ("Turn left onto Carl St"), when it gives one. */
    val text: String? = null,
)

data class Leg(
    val mode: Mode,
    val from: Stop,
    val to: Stop,
    val start: Instant,
    val end: Instant,
    val scheduledStart: Instant,
    val scheduledEnd: Instant,
    val realTime: Boolean,
    val cancelled: Boolean,
    /** Walking legs only. */
    val distance: Double?,
    val headsign: String?,
    /** What riders call the line: "L", "B62", "Q". */
    val lineName: String?,
    val routeLongName: String?,
    val tripId: String?,
    val routeId: String?,
    val directionId: String?,
    val agencyName: String?,
    /** Where the trip ends, which can differ from the headsign. */
    val tripEnd: String?,
    /** Stay on board: the vehicle continues as this leg's route. */
    val interline: Boolean,
    /** Stops between [from] and [to], in order. */
    val stops: List<Stop>,
    val path: List<LatLon>,
    val steps: List<Step>,
    val alerts: List<ServiceAlert>,
    /** How many stops the ride makes, when the source counts them but doesn't name them. */
    val stopCount: Int? = null,
) {
    val isTransit: Boolean get() = mode.isTransit

    /** Stops from boarding to getting off, counting the last one. */
    val rideStops: Int get() = stopCount ?: (stops.size + 1)
    val seconds: Long get() = Duration.between(start, end).seconds.coerceAtLeast(0)

    /** "toward Canarsie", or null when Transitous didn't say. */
    val toward: String? get() = (headsign ?: tripEnd)?.takeIf { it.isNotBlank() }

    /** Live departure from [from], else scheduled. */
    val departs: Instant get() = from.departure ?: start

    /** Live arrival at [to], else scheduled. */
    val arrives: Instant get() = to.arrival ?: end

    /** Every stop the vehicle calls at while you're on it: boarding, in between, getting off. */
    val callingAt: List<Stop> get() = listOf(from) + stops + listOf(to)

    /** Every alert touching this leg or its stops, once each. */
    val allAlerts: List<ServiceAlert>
        get() = (alerts + from.alerts + to.alerts).distinctBy { it.header + "\n" + it.description }
}

data class Itinerary(
    val id: String?,
    val start: Instant,
    val end: Instant,
    val transfers: Int,
    val legs: List<Leg>,
    /** The itinerary as the source sent it, so a trip can be saved and read back unchanged. */
    val raw: String,
    val source: SourceKind = SourceKind.TRANSITOUS,
) {
    val seconds: Long get() = Duration.between(start, end).seconds.coerceAtLeast(0)
    val transitLegs: List<Leg> get() = legs.filter { it.isTransit }
    val hasLiveData: Boolean get() = legs.any { it.isTransit && it.realTime }
    val alertCount: Int get() = legs.flatMap { it.allAlerts }.distinctBy { it.header }.size
}

data class PlanResult(
    val itineraries: List<Itinerary>,
    /** Walking the whole way, when that's reasonable. */
    val walkOnly: Itinerary?,
    val earlierCursor: String?,
    val laterCursor: String?,
)

/** A departure at a stop, from the stop times board. */
data class Departure(
    val stop: Stop,
    val mode: Mode,
    val time: Instant?,
    val scheduledTime: Instant?,
    val live: Boolean,
    val headsign: String?,
    val lineName: String?,
    val tripId: String?,
    val routeId: String?,
    val directionId: String?,
    val cancelled: Boolean,
)

/** A geocoding result. */
data class PlaceMatch(
    /** ADDRESS, PLACE or STOP. */
    val type: String,
    val name: String,
    val id: String?,
    val pos: LatLon,
    /** The line under the name: street and neighborhood, or "Station · Subway". */
    val detail: String,
)

/** A business or place to show on the Map screen and go to. */
data class PlaceInfo(
    val name: String,
    /** "Café", "Pizza restaurant", "Pharmacy"… */
    val kind: String?,
    val address: String?,
    val pos: LatLon,
    val source: SourceKind,
    val phone: String? = null,
    /** Opening hours as OpenStreetMap writes them, like "Mo-Fr 08:00-18:00". */
    val hours: String? = null,
    /** Google's photo, fetched only when the place is opened. */
    val photo: PhotoRef? = null,
    /** Where the phone number and hours came from, when not the same as the place itself. */
    val extraFrom: SourceKind? = null,
)

/** A Google photo's name, used to fetch it, and who took it, which Google asks to show. */
data class PhotoRef(val name: String, val author: String?)
