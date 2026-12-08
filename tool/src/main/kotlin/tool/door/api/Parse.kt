package tool.door.api

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Turns MOTIS 2 JSON (as served by Transitous) into the tool's models. Never throws. */
internal object Parse {
    private val LIVE_REASONS = setOf("OBSERVED", "PROPAGATED", "PREDICTED")

    fun instant(s: String?): Instant? {
        if (s.isNullOrBlank()) return null
        return try {
            Instant.parse(s)
        } catch (e: DateTimeParseException) {
            try {
                OffsetDateTime.parse(s).toInstant()
            } catch (e2: DateTimeParseException) {
                null
            }
        }
    }

    fun alert(o: JsonObject): ServiceAlert? {
        val header = o.str("headerText")?.trim().orEmpty()
        val description = o.str("descriptionText")?.trim().orEmpty()
        if (header.isEmpty() && description.isEmpty()) return null
        return ServiceAlert(
            header = header.ifEmpty { description.lineSequence().first().take(80) },
            description = description,
            effect = o.str("effect"),
            severity = o.str("severityLevel"),
            url = o.str("url"),
        )
    }

    private fun alerts(a: JsonArray?): List<ServiceAlert> = a?.objects()?.mapNotNull(::alert).orEmpty()

    fun stop(o: JsonObject?): Stop? {
        if (o == null) return null
        val lat = o.num("lat") ?: return null
        val lon = o.num("lon") ?: return null
        return Stop(
            name = o.str("name")?.trim().orEmpty(),
            stopId = o.str("stopId")?.takeIf { it.isNotBlank() },
            parentId = o.str("parentId")?.takeIf { it.isNotBlank() },
            pos = LatLon(lat, lon),
            arrival = instant(o.str("arrival")),
            departure = instant(o.str("departure")),
            scheduledArrival = instant(o.str("scheduledArrival")),
            scheduledDeparture = instant(o.str("scheduledDeparture")),
            track = (o.str("track") ?: o.str("scheduledTrack"))?.takeIf { it.isNotBlank() },
            cancelled = o.bool("cancelled") == true,
            liveArrival = o.str("arrivalTimestampReason") in LIVE_REASONS,
            liveDeparture = o.str("departureTimestampReason") in LIVE_REASONS,
            alerts = alerts(o.arr("alerts")),
        )
    }

    fun polyline(o: JsonObject?): List<LatLon> {
        val points = o?.str("points") ?: return emptyList()
        return Polyline.decode(points, o.int("precision") ?: 6)
    }

    fun step(o: JsonObject): Step = Step(
        direction = o.str("relativeDirection") ?: "CONTINUE",
        distance = o.num("distance") ?: 0.0,
        street = o.str("streetName")?.trim().orEmpty(),
        path = polyline(o.obj("polyline")),
        fromLevel = o.num("fromLevel"),
        toLevel = o.num("toLevel"),
    )

    private fun nonBlank(vararg values: String?): String? = values.firstOrNull { !it.isNullOrBlank() }?.trim()

    fun leg(o: JsonObject): Leg? {
        val from = stop(o.obj("from")) ?: return null
        val to = stop(o.obj("to")) ?: return null
        val start = instant(o.str("startTime")) ?: from.departure ?: return null
        val end = instant(o.str("endTime")) ?: to.arrival ?: return null
        val mode = Mode.parse(o.str("mode"))
        return Leg(
            mode = mode,
            from = from,
            to = to,
            start = start,
            end = end,
            scheduledStart = instant(o.str("scheduledStartTime")) ?: start,
            scheduledEnd = instant(o.str("scheduledEndTime")) ?: end,
            realTime = o.bool("realTime") == true,
            cancelled = o.bool("cancelled") == true,
            distance = o.num("distance"),
            headsign = nonBlank(o.str("headsign")),
            lineName = if (mode.isTransit) nonBlank(o.str("routeShortName"), o.str("displayName"), o.str("tripShortName")) else null,
            routeLongName = nonBlank(o.str("routeLongName")),
            tripId = nonBlank(o.str("tripId")),
            routeId = nonBlank(o.str("routeId")),
            directionId = nonBlank(o.str("directionId")),
            agencyName = nonBlank(o.str("agencyName")),
            tripEnd = stop(o.obj("tripTo"))?.name?.takeIf { it.isNotBlank() },
            interline = o.bool("interlineWithPreviousLeg") == true,
            stops = o.arr("intermediateStops")?.objects()?.mapNotNull(::stop).orEmpty(),
            path = polyline(o.obj("legGeometry")),
            steps = o.arr("steps")?.objects()?.map(::step).orEmpty(),
            alerts = alerts(o.arr("alerts")),
        )
    }

    fun itinerary(o: JsonObject): Itinerary? {
        val legs = o.arr("legs")?.objects()?.mapNotNull(::leg).orEmpty()
        if (legs.isEmpty()) return null
        return Itinerary(
            id = o.str("id"),
            start = instant(o.str("startTime")) ?: legs.first().start,
            end = instant(o.str("endTime")) ?: legs.last().end,
            transfers = o.int("transfers") ?: (legs.count { it.isTransit } - 1).coerceAtLeast(0),
            legs = legs,
            raw = o.toString(),
        )
    }

    fun plan(o: JsonObject): PlanResult = PlanResult(
        itineraries = o.arr("itineraries")?.objects()?.mapNotNull(::itinerary).orEmpty(),
        walkOnly = o.arr("direct")?.objects()?.mapNotNull(::itinerary)
            ?.firstOrNull { itinerary -> itinerary.legs.all { it.mode == Mode.WALK } },
        earlierCursor = o.str("previousPageCursor")?.takeIf { it.isNotBlank() },
        laterCursor = o.str("nextPageCursor")?.takeIf { it.isNotBlank() },
    )

    fun departures(o: JsonObject): List<Departure> =
        o.arr("stopTimes")?.objects()?.mapNotNull { st ->
            val place = stop(st.obj("place")) ?: return@mapNotNull null
            Departure(
                stop = place,
                mode = Mode.parse(st.str("mode")),
                time = place.departure ?: place.arrival,
                scheduledTime = place.scheduledDeparture ?: place.scheduledArrival,
                live = st.bool("realTime") == true,
                headsign = nonBlank(st.str("headsign")),
                lineName = nonBlank(st.str("routeShortName"), st.str("displayName"), st.str("tripShortName")),
                tripId = nonBlank(st.str("tripId")),
                routeId = nonBlank(st.str("routeId")),
                directionId = nonBlank(st.str("directionId")),
                cancelled = st.bool("cancelled") == true || st.bool("tripCancelled") == true,
            )
        }.orEmpty()

    fun matches(a: JsonArray): List<PlaceMatch> = a.objects().mapNotNull { m ->
        val lat = m.num("lat") ?: return@mapNotNull null
        val lon = m.num("lon") ?: return@mapNotNull null
        val type = m.str("type") ?: "PLACE"
        val rawName = m.str("name")?.trim().orEmpty()
        val street = m.str("street")?.trim()
        val house = m.str("houseNumber")?.trim()
        val name = when {
            type == "ADDRESS" && !house.isNullOrBlank() ->
                "$house ${street?.takeIf { it.isNotBlank() } ?: rawName}"
            else -> rawName
        }
        if (name.isBlank()) return@mapNotNull null
        val areas = m.arr("areas")?.objects().orEmpty()
        val unique = areas.firstOrNull { it.bool("unique") == true }?.str("name")
        val default = areas.firstOrNull { it.bool("default") == true }?.str("name")
        val area = listOfNotNull(unique, default).distinct().joinToString(", ")
            .ifBlank { areas.firstOrNull()?.str("name").orEmpty() }
        val detail = when (type) {
            "STOP" -> listOf(stopKind(m.arr("modes")?.strings().orEmpty()), area)
            "ADDRESS" -> listOf(area)
            else -> listOf(listOfNotNull(house, street).joinToString(" "), area)
        }.filter { it.isNotBlank() }.joinToString(", ")
        PlaceMatch(type = type, name = name, id = m.str("id"), pos = LatLon(lat, lon), detail = detail)
    }

    private fun stopKind(modes: List<String>): String {
        val parsed = modes.map(Mode::parse).toSet()
        return when {
            Mode.SUBWAY in parsed -> "Subway station"
            Mode.RAIL in parsed -> "Train station"
            Mode.TRAM in parsed -> "Tram stop"
            Mode.FERRY in parsed -> "Ferry"
            Mode.BUS in parsed -> "Bus stop"
            else -> "Stop"
        }
    }
}
