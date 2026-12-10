package tool.door.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import java.io.IOException
import kotlinx.coroutines.CancellationException
import tool.door.DoorConfig

/**
 * The NYC subway's own live feed: where each train is, from the signal system (CBTC on the L and
 * the 7, track circuits elsewhere), and its predictions for the stops ahead. Free and keyless.
 * Used on board, to follow the train you're on instead of the timetable.
 */
object MtaSubway {
    private const val BASE = "https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/"

    /**
     * NYCT trip IDs: the origin time in hundredths of a minute after midnight, the route and the
     * direction, as in "072250_L..N". Static (and Transitous) trip IDs contain the same piece.
     */
    private val KEY = Regex("""(\d{6})_([A-Z0-9]{1,3})\.*([NS])""")
    private val SERVICE_DATE = Regex("""^(\d{8})_""")

    data class TrainKey(val origin: String, val route: String, val direction: Char)

    fun key(tripId: String?): TrainKey? {
        val m = KEY.findAll(tripId ?: return null).lastOrNull() ?: return null
        return TrainKey(m.groupValues[1], m.groupValues[2], m.groupValues[3][0])
    }

    /** The feeds a route's trains are in, most likely first. */
    fun feedsFor(route: String): List<String> = when (route.uppercase()) {
        "A", "C", "E", "H", "FS", "SF", "SR" -> listOf("nyct%2Fgtfs-ace")
        "B", "D", "F", "FX", "M" -> listOf("nyct%2Fgtfs-bdfm")
        "G" -> listOf("nyct%2Fgtfs-g")
        "J", "Z" -> listOf("nyct%2Fgtfs-jz")
        "N", "Q", "R", "W" -> listOf("nyct%2Fgtfs-nqrw")
        "L" -> listOf("nyct%2Fgtfs-l")
        "SI", "SIR" -> listOf("nyct%2Fgtfs-si")
        "7", "7X" -> listOf("nyct%2Fgtfs", "nyct%2Fgtfs-7")
        "1", "2", "3", "4", "5", "5X", "6", "6X", "GS", "S" -> listOf("nyct%2Fgtfs")
        else -> emptyList()
    }

    /** A ride on the NYC subway whose train this feed can find. */
    fun covers(leg: Leg): Boolean {
        if (!leg.isTransit) return false
        val k = key(leg.tripId) ?: return false
        if (feedsFor(k.route).isEmpty()) return false
        val ids = listOfNotNull(leg.tripId, leg.routeId, leg.from.stopId, leg.agencyName).joinToString(" ")
        return ids.contains("NYCSubway", ignoreCase = true) ||
            ids.contains("MTASBWY", ignoreCase = true) ||
            ids.contains("New York City Transit", ignoreCase = true) ||
            (leg.agencyName?.startsWith("MTA") == true && leg.mode == Mode.SUBWAY)
    }

    /** The subway's own ID for a stop: "L08N" from "us-ny-MTA-NYCSubway_L08N". */
    fun stopCode(stop: Stop): String? = stop.stopId?.substringAfterLast('_')?.uppercase()?.takeIf { it.isNotBlank() }

    /** Same platform, or the same station when one side leaves off the direction. */
    fun sameStop(a: String, b: String): Boolean {
        val x = a.uppercase()
        val y = b.uppercase()
        if (x == y) return true
        val bareX = x.trimEnd('N', 'S')
        val bareY = y.trimEnd('N', 'S')
        return (x.length != y.length) && bareX == bareY && bareX.isNotEmpty()
    }

    /** Index in [Leg.callingAt] of the stop with subway code [code], or -1. */
    fun indexOf(leg: Leg, code: String?): Int {
        if (code == null) return -1
        return leg.callingAt.indexOfFirst { stop -> stopCode(stop)?.let { sameStop(it, code) } == true }
    }

    /** The train for this ride in [feed], or null when it isn't there (not out yet, or gone). */
    fun find(feed: RtFeed, leg: Leg): RtTrain? {
        val tripId = leg.tripId ?: return null
        val k = key(tripId) ?: return null
        val date = SERVICE_DATE.find(tripId)?.groupValues?.get(1)
        val candidates = feed.trains.filter {
            key(it.tripId) == k && (date == null || it.startDate == null || it.startDate == date)
        }
        if (candidates.size <= 1) return candidates.firstOrNull()
        // Two trains share the trip ID (trips from different terminals in the same half minute):
        // take the one whose predictions fit this ride.
        return candidates.minByOrNull { fit(it, leg) }
    }

    /** How far [train]'s predictions are from this ride's times, in seconds: lower fits better. */
    private fun fit(train: RtTrain, leg: Leg): Long {
        var best = Long.MAX_VALUE
        for (stop in leg.callingAt) {
            val code = stopCode(stop) ?: continue
            val rt = train.stopTimes.firstOrNull { sameStop(it.stopId, code) } ?: continue
            val ours = stop.arrival ?: stop.departure ?: continue
            val theirs = rt.arrival ?: rt.departure ?: continue
            best = minOf(best, kotlin.math.abs(java.time.Duration.between(ours, theirs).seconds))
        }
        // A train that's somewhere on this ride beats one that isn't.
        val there = train.vehicle?.stopId?.let { indexOf(leg, it) >= 0 } == true
        return if (best == Long.MAX_VALUE) (if (there) Long.MAX_VALUE / 2 else Long.MAX_VALUE) else best
    }

    private class Cached(val feed: RtFeed, val at: Long)

    private val cache = HashMap<String, Cached>()

    private val client: HttpClient by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 8_000L
                socketTimeoutMillis = 12_000L
                requestTimeoutMillis = 15_000L
            }
        }
    }

    /** The live train for this ride, looking in each feed its route might be in. */
    suspend fun trainFor(leg: Leg): RtTrain? {
        val k = key(leg.tripId) ?: return null
        for (path in feedsFor(k.route)) {
            find(feed(path), leg)?.let { return it }
        }
        return null
    }

    /** One feed, fetched at most every [DoorConfig.TRAIN_FEED_CACHE_SECONDS]. */
    suspend fun feed(path: String): RtFeed {
        val now = System.currentTimeMillis()
        synchronized(cache) {
            cache[path]?.takeIf { now - it.at < DoorConfig.TRAIN_FEED_CACHE_SECONDS * 1000 }?.let { return it.feed }
        }
        val bytes = try {
            val response = client.request {
                method = HttpMethod.Get
                url(BASE + path)
                header(HttpHeaders.UserAgent, DoorConfig.USER_AGENT)
            }
            if (response.status.value != 200) {
                throw RouteException(RouteException.Kind.Server, "subway feed HTTP ${response.status.value}")
            }
            response.body<ByteArray>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RouteException) {
            throw e
        } catch (e: IOException) {
            throw RouteException(RouteException.Kind.Offline, e.message)
        } catch (e: Exception) {
            throw RouteException(RouteException.Kind.Offline, e.message)
        }
        val feed = try {
            GtfsRt.parse(bytes)
        } catch (e: ProtoException) {
            throw RouteException(RouteException.Kind.Server, "subway feed unreadable: ${e.message}")
        }
        synchronized(cache) { cache[path] = Cached(feed, now) }
        return feed
    }
}
