package tool.door.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import tool.door.DoorConfig
import tool.door.geo.Geo
import tool.door.map.MapArea
import tool.door.store.DoorStore
import tool.door.store.Quota

/**
 * Google Maps Platform, on the rider's own API key: Routes API for transit plans, Places API
 * (New) for search. Each call is counted and capped per day well under Google's free monthly
 * amounts. The key lives in the tool's settings on the phone, never in the code.
 */
object Google : RouteSource {
    override val kind: SourceKind = SourceKind.GOOGLE

    private const val ROUTES_URL = "https://routes.googleapis.com/directions/v2:computeRoutes"
    private const val SEARCH_URL = "https://places.googleapis.com/v1/places:searchText"

    /** Everything a step carries; the SKU depends on route features, not on fields. */
    private const val ROUTE_FIELDS = "routes.legs.steps,routes.distanceMeters,routes.duration"
    private const val PLACE_FIELDS =
        "places.id,places.displayName,places.shortFormattedAddress,places.formattedAddress,places.location,places.primaryTypeDisplayName"

    const val ROUTES = "google-routes"
    const val SEARCHES = "google-searches"
    const val PHOTOS = "google-photos"
    private const val NEARBY_URL = "https://places.googleapis.com/v1/places:searchNearby"

    /** The basic fields plus photos: still the Pro tier for search, nothing from the pricier tiers. */
    private const val BROWSE_FIELDS = "$PLACE_FIELDS,places.photos"

    private val client: HttpClient by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000L
                socketTimeoutMillis = 25_000L
                requestTimeoutMillis = 30_000L
            }
        }
    }

    override val plansLeftToday: Int
        get() = (DoorConfig.GOOGLE_ROUTES_PER_DAY - Quota.used(ROUTES)).coerceAtLeast(0)

    val searchesLeftToday: Int
        get() = (DoorConfig.GOOGLE_SEARCHES_PER_DAY - Quota.used(SEARCHES)).coerceAtLeast(0)

    private fun key(): String = DoorStore.settings.value.googleKey.trim().ifEmpty {
        throw RouteException(RouteException.Kind.Server, "no key", "Add your Google API key in Settings, or switch back to Transitous.")
    }

    override suspend fun geocode(text: String, near: LatLon?, limit: Int): List<PlaceMatch> {
        val key = key()
        if (!Quota.take(SEARCHES, DoorConfig.GOOGLE_SEARCHES_PER_DAY)) {
            throw RouteException(
                RouteException.Kind.DailyLimit,
                custom = "That's today's ${DoorConfig.GOOGLE_SEARCHES_PER_DAY} Google searches, to keep your key free. Switch to Transitous in Settings, or search again tomorrow.",
            )
        }
        val body = buildJsonObject {
            put("textQuery", text)
            put("pageSize", limit.coerceIn(1, 20))
            put("languageCode", "en")
            if (near != null) {
                put("locationBias", buildJsonObject {
                    put("circle", buildJsonObject {
                        put("center", point(near))
                        put("radius", 20_000.0)
                    })
                })
            }
        }
        val response = post(SEARCH_URL, key, PLACE_FIELDS, body)
        return GoogleParse.places(parseJsonObject(response) ?: throw RouteException(RouteException.Kind.Server, "search"))
    }

    private fun takeSearch() {
        if (!Quota.take(SEARCHES, DoorConfig.GOOGLE_SEARCHES_PER_DAY)) {
            throw RouteException(
                RouteException.Kind.DailyLimit,
                custom = "That's today's ${DoorConfig.GOOGLE_SEARCHES_PER_DAY} Google searches, to keep your key free. Switch to Transitous in Settings, or try again tomorrow.",
            )
        }
    }

    /** Places for the Map screen, like "coffee" near [near]. One place search. */
    suspend fun browse(query: String, near: LatLon, limit: Int = 20, area: MapArea? = null): List<PlaceInfo> {
        val key = key()
        takeSearch()
        val body = buildJsonObject {
            put("textQuery", query)
            put("pageSize", limit.coerceIn(1, 20))
            put("languageCode", "en")
            if (area != null) {
                // "Search this area": only places inside the map you're looking at.
                put("locationRestriction", buildJsonObject {
                    put("rectangle", buildJsonObject {
                        put("low", point(LatLon(area.south, area.west)))
                        put("high", point(LatLon(area.north, area.east)))
                    })
                })
            } else {
                put("locationBias", buildJsonObject {
                    put("circle", buildJsonObject {
                        put("center", point(near))
                        put("radius", 2_000.0)
                    })
                })
            }
        }
        val response = post(SEARCH_URL, key, BROWSE_FIELDS, body)
        return GoogleParse.placeInfos(parseJsonObject(response) ?: throw RouteException(RouteException.Kind.Server, "search"))
    }

    /** What's at a spot tapped on Google's map: the nearest place within 40 m. One place search. */
    suspend fun nearby(pos: LatLon): PlaceInfo? {
        val key = key()
        takeSearch()
        val body = buildJsonObject {
            put("maxResultCount", 1)
            put("rankPreference", "DISTANCE")
            put("languageCode", "en")
            put("locationRestriction", buildJsonObject {
                put("circle", buildJsonObject {
                    put("center", point(pos))
                    put("radius", 40.0)
                })
            })
        }
        val response = post(NEARBY_URL, key, BROWSE_FIELDS, body)
        return GoogleParse.placeInfos(parseJsonObject(response) ?: return null).firstOrNull()
    }

    /**
     * A place photo's image, at most 720 px wide, or null past today's
     * [DoorConfig.GOOGLE_PHOTOS_PER_DAY] or on any trouble: a photo is never worth an error.
     */
    suspend fun photo(ref: PhotoRef): ByteArray? {
        val key = DoorStore.settings.value.googleKey.trim().ifEmpty { return null }
        if (!Quota.take(PHOTOS, DoorConfig.GOOGLE_PHOTOS_PER_DAY)) return null
        return try {
            val meta = client.request {
                method = HttpMethod.Get
                url("https://places.googleapis.com/v1/${ref.name}/media?maxWidthPx=720&maxHeightPx=480&skipHttpRedirect=true&key=" +
                    java.net.URLEncoder.encode(key, "UTF-8"))
            }
            if (meta.status.value != 200) return null
            val uri = parseJsonObject(meta.bodyAsText())?.str("photoUri") ?: return null
            val image = client.request {
                method = HttpMethod.Get
                url(uri)
            }
            if (image.status.value != 200) null else image.body<ByteArray>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun plan(request: PlanRequest): PlanResult {
        val from = parsePoint(request.from)
        val to = parsePoint(request.to)
        val cursorTime = request.cursor?.removePrefix("t:")?.toLongOrNull()?.let(Instant::ofEpochSecond)
        val time = cursorTime ?: request.time
        val arriveBy = request.arriveBy && cursorTime == null
        val now = Instant.now()
        val routes = computeRoutes(from, to, time?.takeIf { it.isAfter(now) }, arriveBy)
        // The first walk can't start before this: the chosen start time, or now.
        val requested = if (!arriveBy && time != null && time.isAfter(now)) time else now
        val itineraries = routes.mapNotNull { GoogleParse.itinerary(it, requested) }
        if (itineraries.isEmpty()) {
            throw RouteException(RouteException.Kind.NoRoute, custom = "Google found no route. Try a different time or a nearby address.")
        }
        val (rides, walks) = itineraries.partition { route -> route.legs.any { it.isTransit } }
        val sorted = rides.sortedBy { it.start }
        val first = sorted.firstOrNull()?.start
        val last = sorted.lastOrNull()?.start
        return PlanResult(
            itineraries = sorted,
            walkOnly = walks.minByOrNull { it.seconds },
            // Google has no paging: "earlier" and "later" ask again from another start time.
            earlierCursor = first?.minus(30, ChronoUnit.MINUTES)?.takeIf { it.isAfter(now) }?.let { "t:${it.epochSecond}" },
            laterCursor = last?.plusSeconds(120)?.let { "t:${it.epochSecond}" },
        )
    }

    /** A transit route request, counted against the day's cap. Returns Google's route objects. */
    private suspend fun computeRoutes(from: LatLon, to: LatLon, time: Instant?, arriveBy: Boolean): List<JsonObject> {
        val key = key()
        if (!Quota.take(ROUTES, DoorConfig.GOOGLE_ROUTES_PER_DAY)) {
            throw RouteException(
                RouteException.Kind.DailyLimit,
                custom = "That's today's ${DoorConfig.GOOGLE_ROUTES_PER_DAY} Google route searches, to keep your key free. Switch to Transitous in Settings, or plan again tomorrow.",
            )
        }
        val body = buildJsonObject {
            put("origin", buildJsonObject { put("location", buildJsonObject { put("latLng", point(from)) }) })
            put("destination", buildJsonObject { put("location", buildJsonObject { put("latLng", point(to)) }) })
            put("travelMode", "TRANSIT")
            put("computeAlternativeRoutes", true)
            put("languageCode", "en-US")
            put("units", if (DoorStore.settings.value.metric) "METRIC" else "IMPERIAL")
            if (time != null) put(if (arriveBy) "arrivalTime" else "departureTime", time.truncatedTo(ChronoUnit.SECONDS).toString())
        }
        val response = post(ROUTES_URL, key, ROUTE_FIELDS, body)
        val o = parseJsonObject(response) ?: throw RouteException(RouteException.Kind.Server, "routes")
        return o.arr("routes")?.objects().orEmpty()
    }

    /** Fresh times for a ride the rider is about to take, and the later trains of the same line. */
    class Refresh(val leg: Leg, val following: List<Departure>)

    /**
     * Google has no "this train" call, so this asks for a route from the boarding stop and picks
     * out the same line leaving the same stop: its time is the update, later ones are the next
     * trains. Null when Google's answer has no such ride.
     */
    suspend fun refresh(leg: Leg, destination: LatLon, now: Instant = Instant.now()): Refresh? {
        val routes = computeRoutes(leg.from.pos, destination, null, arriveBy = false)
        val rides = routes.mapNotNull { GoogleParse.itinerary(it, now) }
            .mapNotNull { route -> route.legs.firstOrNull { it.isTransit } }
            .filter { sameRide(leg, it) }
            .sortedBy { it.departs }
            .distinctBy { it.departs.epochSecond / 30 }
        if (rides.isEmpty()) return null
        val match = rides.minByOrNull { kotlin.math.abs(Duration.between(leg.departs, it.departs).seconds) } ?: return null
        if (kotlin.math.abs(Duration.between(leg.departs, match.departs).seconds) > 20 * 60) return null
        val shift = Duration.between(leg.departs, match.departs)
        val sameExit = Geo.distance(match.to.pos, leg.to.pos) < 150.0 || match.to.name == leg.to.name
        val arrives = if (sameExit) match.arrives else leg.arrives.plus(shift)
        val updated = leg.copy(
            from = leg.from.copy(departure = match.departs, liveDeparture = true),
            to = leg.to.copy(arrival = arrives, liveArrival = true),
            start = match.departs,
            end = arrives,
            realTime = true,
        )
        val following = rides.filter { it.departs.isAfter(match.departs.plusSeconds(60)) }.map { later ->
            Departure(
                stop = leg.from,
                mode = leg.mode,
                time = later.departs,
                scheduledTime = later.departs,
                live = false,
                headsign = leg.headsign,
                lineName = leg.lineName,
                // Google gives no trip ids: a made-up one per departure keeps them apart.
                tripId = "google-${later.departs.epochSecond}",
                routeId = null,
                directionId = null,
                cancelled = false,
            )
        }
        return Refresh(updated, following)
    }

    /** Same line from the same stop, by name and place (Google has no ids for either). */
    fun sameRide(a: Leg, b: Leg): Boolean {
        val line = a.lineName != null && (a.lineName == b.lineName || a.routeLongName == b.routeLongName)
        val stop = Geo.distance(a.from.pos, b.from.pos) < 150.0 || a.from.name == b.from.name
        return line && stop
    }

    private fun point(p: LatLon): JsonObject = buildJsonObject {
        put("latitude", p.lat)
        put("longitude", p.lon)
    }

    /** "lat,lon", as the planning screens pass places. */
    private fun parsePoint(text: String): LatLon {
        val parts = text.split(',')
        val lat = parts.getOrNull(0)?.trim()?.toDoubleOrNull()
        val lon = parts.getOrNull(1)?.trim()?.toDoubleOrNull()
        if (parts.size != 2 || lat == null || lon == null) {
            throw RouteException(RouteException.Kind.NoRoute, text, "Google needs a place on the map, not a stop code. Pick the place again.")
        }
        return LatLon(lat, lon)
    }

    private suspend fun post(url: String, key: String, fields: String, body: JsonObject): String {
        val response = try {
            client.request {
                method = HttpMethod.Post
                url(url)
                header("X-Goog-Api-Key", key)
                header("X-Goog-FieldMask", fields)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw RouteException(RouteException.Kind.Offline, e.message)
        } catch (e: Exception) {
            throw RouteException(RouteException.Kind.Offline, e.message)
        }
        val text = try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw RouteException(RouteException.Kind.Offline, e.message)
        }
        val status = response.status.value
        if (status in 200..299) return text
        val message = GoogleParse.errorMessage(text)
        throw when (status) {
            400 -> RouteException(RouteException.Kind.NoRoute, message, "Google couldn't plan that: ${message ?: "bad request"}")
            401, 403 -> RouteException(
                RouteException.Kind.Server,
                message,
                "Google turned the API key down: ${message ?: "check the key and that the API is enabled"}",
            )
            404 -> RouteException(RouteException.Kind.NoRoute, message, "Google found no route.")
            429 -> RouteException(RouteException.Kind.Busy, message, "Google's limit for this key was reached. Try again later.")
            else -> RouteException(RouteException.Kind.Server, message ?: "HTTP $status", "Google had a problem. Try again in a minute.")
        }
    }
}
