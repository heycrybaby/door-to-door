package tool.door.api

import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Turns Google's Routes API transit routes and Places API text search results into the tool's
 * own trip and place models, so everything downstream (guidance, the map, live times) works the
 * same whichever source planned the trip.
 */
object GoogleParse {
    /** "123s" or "3.5s" to seconds. */
    fun seconds(raw: String?): Long = raw?.removeSuffix("s")?.toDoubleOrNull()?.toLong() ?: 0L

    fun latLng(location: JsonObject?): LatLon? {
        val ll = location?.obj("latLng") ?: location ?: return null
        val lat = ll.num("latitude") ?: return null
        val lon = ll.num("longitude") ?: return null
        return LatLon(lat, lon)
    }

    private fun instant(raw: String?): Instant? = raw?.let { runCatching { Instant.parse(it) }.getOrNull() }

    /** Google's maneuvers in the direction words the instructions already understand. */
    fun direction(maneuver: String?): String = when (maneuver) {
        "DEPART" -> "DEPART"
        "TURN_LEFT" -> "LEFT"
        "TURN_RIGHT" -> "RIGHT"
        "TURN_SLIGHT_LEFT", "FORK_LEFT", "RAMP_LEFT" -> "SLIGHTLY_LEFT"
        "TURN_SLIGHT_RIGHT", "FORK_RIGHT", "RAMP_RIGHT" -> "SLIGHTLY_RIGHT"
        "TURN_SHARP_LEFT" -> "HARD_LEFT"
        "TURN_SHARP_RIGHT" -> "HARD_RIGHT"
        "UTURN_LEFT" -> "UTURN_LEFT"
        "UTURN_RIGHT" -> "UTURN_RIGHT"
        "ROUNDABOUT_LEFT" -> "CIRCLE_COUNTERCLOCKWISE"
        "ROUNDABOUT_RIGHT" -> "CIRCLE_CLOCKWISE"
        else -> "CONTINUE"
    }

    fun mode(vehicleType: String?): Mode = when (vehicleType) {
        "SUBWAY", "METRO_RAIL" -> Mode.SUBWAY
        "BUS", "INTERCITY_BUS", "TROLLEYBUS", "SHARE_TAXI" -> Mode.BUS
        "TRAM", "MONORAIL", "CABLE_CAR", "FUNICULAR", "GONDOLA_LIFT" -> Mode.TRAM
        "RAIL", "HEAVY_RAIL", "COMMUTER_TRAIN", "HIGH_SPEED_TRAIN", "LONG_DISTANCE_TRAIN" -> Mode.RAIL
        "FERRY" -> Mode.FERRY
        else -> Mode.TRANSIT
    }

    private fun polyline(step: JsonObject): List<LatLon> =
        step.obj("polyline")?.str("encodedPolyline")?.let { Polyline.decode(it, precision = 5) }.orEmpty()

    private fun stop(name: String, pos: LatLon, arrival: Instant? = null, departure: Instant? = null) = Stop(
        name = name,
        stopId = null,
        parentId = null,
        pos = pos,
        arrival = arrival,
        departure = departure,
        scheduledArrival = arrival,
        scheduledDeparture = departure,
        track = null,
        cancelled = false,
        liveArrival = false,
        liveDeparture = false,
        alerts = emptyList(),
    )

    private class Ride(val step: JsonObject, val leg: Leg)

    private fun ride(step: JsonObject): Ride? {
        val details = step.obj("transitDetails") ?: return null
        val stops = details.obj("stopDetails") ?: return null
        val dep = instant(stops.str("departureTime")) ?: return null
        val arr = instant(stops.str("arrivalTime")) ?: return null
        val board = stops.obj("departureStop")
        val alight = stops.obj("arrivalStop")
        val path = polyline(step)
        val boardPos = latLng(board?.obj("location")) ?: latLng(step.obj("startLocation")) ?: path.firstOrNull() ?: return null
        val alightPos = latLng(alight?.obj("location")) ?: latLng(step.obj("endLocation")) ?: path.lastOrNull() ?: return null
        val line = details.obj("transitLine")
        val short = line?.str("nameShort")?.takeIf { it.isNotBlank() }
        val long = line?.str("name")?.takeIf { it.isNotBlank() }
        val leg = Leg(
            mode = mode(line?.obj("vehicle")?.str("type")),
            from = stop(board?.str("name") ?: "Stop", boardPos, departure = dep),
            to = stop(alight?.str("name") ?: "Stop", alightPos, arrival = arr),
            start = dep,
            end = arr,
            scheduledStart = dep,
            scheduledEnd = arr,
            realTime = false,
            cancelled = false,
            distance = step.num("distanceMeters"),
            headsign = details.str("headsign")?.takeIf { it.isNotBlank() },
            lineName = short ?: long,
            routeLongName = long,
            tripId = null,
            routeId = null,
            directionId = null,
            agencyName = line?.arr("agencies")?.objects()?.firstOrNull()?.str("name"),
            tripEnd = null,
            interline = false,
            stops = emptyList(),
            path = path.ifEmpty { listOf(boardPos, alightPos) },
            steps = emptyList(),
            alerts = emptyList(),
            stopCount = details.int("stopCount")?.takeIf { it > 0 },
        )
        return Ride(step, leg)
    }

    private fun walkStep(step: JsonObject): Step {
        val instruction = step.obj("navigationInstruction")
        return Step(
            direction = direction(instruction?.str("maneuver")),
            distance = step.num("distanceMeters") ?: 0.0,
            street = "",
            path = polyline(step),
            fromLevel = null,
            toLevel = null,
            text = instruction?.str("instructions")?.takeIf { it.isNotBlank() },
        )
    }

    /** A walking leg made of Google's walking steps between [from] and [to]. */
    private fun walk(steps: List<JsonObject>, from: Stop, to: Stop, start: Instant): Leg {
        val walking = steps.map(::walkStep)
        val seconds = steps.sumOf { seconds(it.str("staticDuration")) }
        val end = start.plusSeconds(seconds)
        val path = walking.flatMap { it.path }.ifEmpty { listOf(from.pos, to.pos) }
        return Leg(
            mode = Mode.WALK,
            from = from.copy(departure = start, scheduledDeparture = start),
            to = to.copy(arrival = end, scheduledArrival = end),
            start = start,
            end = end,
            scheduledStart = start,
            scheduledEnd = end,
            realTime = false,
            cancelled = false,
            distance = walking.sumOf { it.distance },
            headsign = null,
            lineName = null,
            routeLongName = null,
            tripId = null,
            routeId = null,
            directionId = null,
            agencyName = null,
            tripEnd = null,
            interline = false,
            stops = emptyList(),
            path = path,
            steps = walking,
            alerts = emptyList(),
        )
    }

    /**
     * One Google route as an itinerary. [requested] is the time the search was for: Google gives
     * times only for the rides, so walks are timed around them, starting no earlier than that.
     */
    fun itinerary(route: JsonObject, requested: Instant): Itinerary? {
        val steps = route.arr("legs")?.objects()?.flatMap { it.arr("steps")?.objects().orEmpty() }.orEmpty()
        if (steps.isEmpty()) return null
        // Runs of walking steps, with the ride after each (null after the last walk).
        val groups = ArrayList<Pair<List<JsonObject>, Ride?>>()
        var buffer = ArrayList<JsonObject>()
        for (step in steps) {
            if (step.str("travelMode") == "TRANSIT") {
                val r = ride(step) ?: return null
                groups += buffer to r
                buffer = ArrayList()
            } else {
                buffer += step
            }
        }
        groups += buffer to null
        val origin = latLng(steps.first().obj("startLocation")) ?: return null
        val destination = latLng(steps.last().obj("endLocation")) ?: return null

        val legs = ArrayList<Leg>()
        var previous: Leg? = null
        for ((walks, r) in groups) {
            val from = previous?.to?.let { stop(it.name, it.pos) } ?: stop("START", origin)
            val to = r?.leg?.from?.let { stop(it.name, it.pos) } ?: stop("END", destination)
            if (walks.isNotEmpty()) {
                val seconds = walks.sumOf { seconds(it.str("staticDuration")) }
                val start = when {
                    previous != null -> previous.arrives
                    r != null -> {
                        // Leave so as to reach the stop a couple of minutes early, but not before
                        // the time asked for.
                        val justInTime = r.leg.departs.minusSeconds(seconds + 120)
                        if (justInTime.isAfter(requested)) justInTime else requested
                    }
                    else -> requested
                }
                legs += walk(walks, from, to, start)
            }
            if (r != null) {
                legs += r.leg
                previous = r.leg
            }
        }
        if (legs.isEmpty()) return null
        val raw = buildJsonObject {
            put("google", true)
            put("requested", requested.toString())
            put("route", route)
        }
        return Itinerary(
            id = null,
            start = legs.first().start,
            end = legs.last().end,
            transfers = (legs.count { it.isTransit } - 1).coerceAtLeast(0),
            legs = legs,
            raw = raw.toString(),
            source = SourceKind.GOOGLE,
        )
    }

    /** A saved Google trip, as [itinerary] wrapped it. */
    fun saved(o: JsonObject): Itinerary? {
        if (o.bool("google") != true) return null
        val route = o.obj("route") ?: return null
        val requested = instant(o.str("requested")) ?: return null
        return itinerary(route, requested)
    }

    fun routes(o: JsonObject, requested: Instant): List<Itinerary> =
        o.arr("routes")?.objects()?.mapNotNull { itinerary(it, requested) }.orEmpty()

    /** Places API (New) text search results. */
    fun places(o: JsonObject): List<PlaceMatch> =
        o.arr("places")?.objects()?.mapNotNull { p ->
            val pos = latLng(p.obj("location")) ?: return@mapNotNull null
            val name = p.obj("displayName")?.str("text")?.takeIf { it.isNotBlank() }
                ?: p.str("shortFormattedAddress") ?: return@mapNotNull null
            val address = p.str("shortFormattedAddress") ?: p.str("formattedAddress").orEmpty()
            val kind = p.obj("primaryTypeDisplayName")?.str("text")
            val detail = listOfNotNull(kind, address.takeIf { it.isNotBlank() && it != name })
                .joinToString(" · ")
            PlaceMatch(type = "PLACE", name = name, id = p.str("id"), pos = pos, detail = detail)
        }.orEmpty()

    /** Places with the details the Map screen shows. */
    fun placeInfos(o: JsonObject): List<PlaceInfo> =
        o.arr("places")?.objects()?.mapNotNull { p ->
            val pos = latLng(p.obj("location")) ?: return@mapNotNull null
            val name = p.obj("displayName")?.str("text")?.takeIf { it.isNotBlank() }
                ?: p.str("shortFormattedAddress") ?: return@mapNotNull null
            val photo = p.arr("photos")?.objects()?.firstOrNull()?.let { ph ->
                val ref = ph.str("name") ?: return@let null
                val author = ph.arr("authorAttributions")?.objects()?.firstOrNull()?.str("displayName")
                PhotoRef(ref, author)
            }
            PlaceInfo(
                name = name,
                kind = p.obj("primaryTypeDisplayName")?.str("text"),
                address = (p.str("shortFormattedAddress") ?: p.str("formattedAddress"))?.takeIf { it.isNotBlank() && it != name },
                pos = pos,
                source = SourceKind.GOOGLE,
                photo = photo,
            )
        }.orEmpty()

    /** Google's error message, if the body is one of its error objects. */
    fun errorMessage(body: String): String? =
        parseJsonObject(body)?.obj("error")?.str("message")?.takeIf { it.isNotBlank() }
}
