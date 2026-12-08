package tool.door.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import java.io.IOException
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import tool.door.DoorConfig

/**
 * Why a route source call failed, worded for the person holding the phone. The kinds carry
 * Transitous's wording; Google calls pass their own in [custom].
 */
class RouteException(
    val kind: Kind,
    val detail: String? = null,
    private val custom: String? = null,
) : Exception(detail ?: kind.name) {
    enum class Kind(val message: String) {
        Offline("No connection. Check your signal and try again."),
        NoRoute("No route found. Try a different time or a nearby address."),
        NotFound("Transitous doesn't know that trip any more."),
        Busy("Transitous is busy. Try again in a minute."),
        Server("Transitous had a problem. Try again in a minute."),
        DailyLimit("That's a lot of route searches today. Transitous is free, so the tool pauses them until tomorrow."),
    }

    val userMessage: String get() = custom ?: kind.message
}

/** What to plan. Places are "lat,lon" or a Transitous stop id. */
data class PlanRequest(
    val from: String,
    val to: String,
    val time: Instant? = null,
    val arriveBy: Boolean = false,
    val cursor: String? = null,
    /** Meters per second. */
    val walkingSpeed: Double = DoorConfig.DEFAULT_WALK_SPEED,
    val stepFree: Boolean = false,
)

/**
 * The Transitous (MOTIS 2) endpoints the tool uses. Every request says who is asking, as
 * Transitous's usage policy requires. Route searches are the expensive call, so they are counted
 * and capped per day; live updates use the cheaper trip and stop-times endpoints.
 */
object Transitous : RouteSource {
    override val kind: SourceKind = SourceKind.TRANSITOUS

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

    /** MOTIS 2.9+ serves v6; older servers stop at v5, which has the same shapes for what we read. */
    @Volatile
    private var routing = "v6"

    private var planDay = ""
    private var plansToday = 0

    override suspend fun geocode(text: String, near: LatLon?, limit: Int): List<PlaceMatch> {
        val params = buildList {
            add("text" to text)
            add("numResults" to limit.toString())
            add("language" to "en")
            if (near != null) add("place" to near.query())
        }
        val body = get("/api/v1/geocode", params)
        return parseJsonArray(body)?.let(Parse::matches) ?: throw RouteException(RouteException.Kind.Server, "geocode")
    }

    override suspend fun plan(request: PlanRequest): PlanResult {
        countPlan()
        val params = buildList {
            add("fromPlace" to request.from)
            add("toPlace" to request.to)
            request.time?.let { add("time" to it.toString()) }
            if (request.arriveBy) add("arriveBy" to "true")
            request.cursor?.let { add("pageCursor" to it) }
            add("detailedTransfers" to "true")
            add("pedestrianSpeed" to String.format(Locale.ROOT, "%.2f", request.walkingSpeed))
            if (request.stepFree) add("pedestrianProfile" to "WHEELCHAIR")
            add("maxPreTransitTime" to "1200")
            add("maxPostTransitTime" to "1200")
            add("maxDirectTime" to "2700")
            add("language" to "en")
        }
        val body = routed("plan", params)
        val result = parseJsonObject(body)?.let(Parse::plan)
            ?: throw RouteException(RouteException.Kind.Server, "plan")
        if (result.itineraries.isEmpty() && result.walkOnly == null) {
            throw RouteException(RouteException.Kind.NoRoute)
        }
        return result
    }

    /** The whole trip a vehicle is running, with live times at every stop. */
    suspend fun trip(tripId: String): Itinerary? {
        val body = routed("trip", listOf("tripId" to tripId, "detailedLegs" to "false", "language" to "en"))
        return parseJsonObject(body)?.let(Parse::itinerary)
    }

    /** The next departures from a stop (and its sister platforms). */
    suspend fun departures(stopId: String, time: Instant? = null, count: Int = 12): List<Departure> {
        val params = buildList {
            add("stopId" to stopId)
            add("n" to count.toString())
            time?.let { add("time" to it.toString()) }
            add("withAlerts" to "false")
            add("language" to "en")
        }
        val body = routed("stoptimes", params)
        return parseJsonObject(body)?.let(Parse::departures).orEmpty()
    }

    /** Remaining route searches allowed today. */
    override val plansLeftToday: Int
        @Synchronized get() {
            rollDay()
            return (DoorConfig.MAX_PLANS_PER_DAY - plansToday).coerceAtLeast(0)
        }

    @Synchronized
    private fun countPlan() {
        rollDay()
        if (plansToday >= DoorConfig.MAX_PLANS_PER_DAY) throw RouteException(RouteException.Kind.DailyLimit)
        plansToday++
    }

    private fun rollDay() {
        val today = java.time.LocalDate.now().toString()
        if (today != planDay) {
            planDay = today
            plansToday = 0
        }
    }

    /** Calls a versioned endpoint, dropping to v5 once if this server has no v6. */
    private suspend fun routed(endpoint: String, params: List<Pair<String, String>>): String {
        val version = routing
        return try {
            get("/api/$version/$endpoint", params)
        } catch (e: RouteException) {
            if (e.kind == RouteException.Kind.NotFound && e.detail == NO_ROUTE_HANDLER && version == "v6") {
                routing = "v5"
                get("/api/v5/$endpoint", params)
            } else {
                throw e
            }
        }
    }

    /** After a "too many requests", nothing is sent until then (epoch millis). */
    @Volatile
    private var quietUntil = 0L

    private suspend fun get(path: String, params: List<Pair<String, String>>): String {
        if (System.currentTimeMillis() < quietUntil) throw RouteException(RouteException.Kind.Busy, "waiting")
        val response = try {
            client.request {
                method = HttpMethod.Get
                url(DoorConfig.TRANSITOUS_BASE + path)
                params.forEach { (key, value) -> parameter(key, value) }
                header(HttpHeaders.UserAgent, DoorConfig.USER_AGENT)
                header(HttpHeaders.Accept, "application/json")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw RouteException(RouteException.Kind.Offline, e.message)
        } catch (e: Exception) {
            // OkHttp and Ktor wrap some network failures in their own exception types.
            throw RouteException(RouteException.Kind.Offline, e.message)
        }
        val body = try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw RouteException(RouteException.Kind.Offline, e.message)
        }
        val status = response.status.value
        if (status in 200..299) return body
        // MOTIS answers its own errors as {"error": "..."}; anything else is the server or a proxy.
        val motisError = parseJsonObject(body)?.str("error")
        throw when (status) {
            404 -> RouteException(RouteException.Kind.NotFound, motisError ?: NO_ROUTE_HANDLER)
            400, 422 -> RouteException(RouteException.Kind.NoRoute, motisError)
            429 -> {
                quietUntil = System.currentTimeMillis() + DoorConfig.BUSY_PAUSE_SECONDS * 1000
                RouteException(RouteException.Kind.Busy, motisError)
            }
            else -> RouteException(RouteException.Kind.Server, motisError ?: "HTTP $status")
        }
    }

    /** Marks a 404 that came without a MOTIS error body: the endpoint itself is missing. */
    private const val NO_ROUTE_HANDLER = "no such endpoint"
}
