package tool.door.api

import io.ktor.client.HttpClient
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
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import tool.door.DoorConfig
import tool.door.geo.Geo
import tool.door.store.Quota

/**
 * Shops, cafés and other places from OpenStreetMap, through the public Overpass API: searching
 * by kind ("coffee") near a point, and looking up a place's phone number and hours. Each call
 * sends only a position and the words you typed. Capped at [DoorConfig.OSM_LOOKUPS_PER_DAY] a day
 * out of courtesy to the free service.
 */
object Osm {
    const val LOOKUPS = "osm-lookups"
    private const val URL = "https://overpass-api.de/api/interpreter"

    /** OpenStreetMap keys that make something a place you'd go to. */
    private const val PLACE_KEYS = "^(amenity|shop|leisure|tourism|office|craft|healthcare)$"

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

    /** Everyday words for kinds of places, as OpenStreetMap tags them. */
    private val KINDS: List<Pair<Set<String>, String>> = listOf(
        setOf("restaurant", "restaurants", "food", "dinner", "lunch", "eat") to """["amenity"~"^(restaurant|fast_food|food_court)$"]""",
        setOf("coffee", "cafe", "cafes", "café", "cafés", "espresso") to """["amenity"="cafe"]""",
        setOf("bar", "bars", "pub", "pubs", "drinks", "beer", "cocktails") to """["amenity"~"^(bar|pub|biergarten)$"]""",
        setOf("pharmacy", "pharmacies", "drugstore", "chemist") to """["amenity"="pharmacy"]""",
        setOf("grocery", "groceries", "supermarket", "market", "bodega", "deli") to """["shop"~"^(supermarket|convenience|greengrocer|deli|grocery)$"]""",
        setOf("bakery", "bakeries", "bread") to """["shop"="bakery"]""",
        setOf("atm", "cash") to """["amenity"="atm"]""",
        setOf("bank", "banks") to """["amenity"="bank"]""",
        setOf("gym", "gyms", "fitness") to """["leisure"="fitness_centre"]""",
        setOf("laundry", "laundromat", "dry cleaner", "dry cleaning") to """["shop"~"^(laundry|dry_cleaning)$"]""",
        setOf("hardware") to """["shop"~"^(hardware|doityourself)$"]""",
        setOf("bookstore", "books", "bookshop") to """["shop"="books"]""",
        setOf("ice cream", "gelato") to """["amenity"="ice_cream"]""",
        setOf("park", "parks") to """["leisure"="park"]""",
        setOf("library", "libraries") to """["amenity"="library"]""",
        setOf("post office", "post") to """["amenity"="post_office"]""",
        setOf("hospital", "urgent care", "doctor") to """["amenity"~"^(hospital|clinic|doctors)$"]""",
    )

    /** Places matching [query] (a kind like "coffee", or part of a name) within [radius] meters, nearest first. */
    suspend fun search(query: String, center: LatLon, radius: Int = 1500, limit: Int = 30): List<PlaceInfo> {
        val q = query.trim().lowercase(Locale.US)
        val around = "(around:$radius,${center.lat},${center.lon})"
        val filter = KINDS.firstOrNull { (words, _) -> q in words }?.second
        val body = if (filter != null) {
            "nwr$around$filter[name];"
        } else {
            val safe = Regex("""[^\p{L}\p{N} '&\-]""").replace(q, "").trim()
            if (safe.isEmpty()) return emptyList()
            """nwr$around["name"~"$safe",i];nwr$around["cuisine"~"$safe",i][name];"""
        }
        val places = run("[out:json][timeout:20];($body);out center tags 80;")
        return places.sortedBy { Geo.distance(it.pos, center) }.take(limit)
    }

    /** Named places within [radius] meters of [pos], nearest first: what's at a spot on the map. */
    suspend fun around(pos: LatLon, radius: Int = 50): List<PlaceInfo> {
        val around = "(around:$radius,${pos.lat},${pos.lon})"
        val places = run("""[out:json][timeout:15];nwr$around[name][~"$PLACE_KEYS"~"."];out center tags 30;""")
        return places.sortedBy { Geo.distance(it.pos, pos) }
    }

    /**
     * The place among [candidates] that's the same as one called [name] at [pos]: a loose name
     * match, close by. Done on the phone, so nothing about the place itself is sent anywhere.
     */
    fun match(name: String, pos: LatLon, candidates: List<PlaceInfo>, within: Double = 80.0): PlaceInfo? {
        val want = simplify(name)
        if (want.isEmpty()) return null
        return candidates
            .filter { Geo.distance(it.pos, pos) <= within }
            .filter { c ->
                val have = simplify(c.name)
                have.isNotEmpty() && (have == want || have.startsWith(want) || want.startsWith(have) || overlap(have, want) >= 0.6)
            }
            .minByOrNull { Geo.distance(it.pos, pos) }
    }

    private fun simplify(name: String): String =
        name.lowercase(Locale.US).replace("&", " and ").replace(Regex("""['’`.]"""), "")
            .replace(Regex("""\b(the|nyc|brooklyn|bk)\b"""), " ").replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    /** Share of the shorter name's words found in the other. */
    private fun overlap(a: String, b: String): Double {
        val wa = a.split(' ').filter { it.length > 1 }.toSet()
        val wb = b.split(' ').filter { it.length > 1 }.toSet()
        val shorter = if (wa.size <= wb.size) wa else wb
        if (shorter.isEmpty()) return 0.0
        return shorter.count { it in wa && it in wb }.toDouble() / shorter.size
    }

    private suspend fun run(ql: String): List<PlaceInfo> {
        if (!Quota.take(LOOKUPS, DoorConfig.OSM_LOOKUPS_PER_DAY)) {
            throw RouteException(RouteException.Kind.DailyLimit, custom = "That's today's OpenStreetMap place lookups. Try again tomorrow.")
        }
        val response = try {
            client.request {
                method = HttpMethod.Post
                url(URL)
                header("User-Agent", DoorConfig.USER_AGENT)
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("data=" + URLEncoder.encode(ql, "UTF-8"))
            }
        } catch (e: CancellationException) {
            throw e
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
        when (response.status.value) {
            in 200..299 -> Unit
            429, 504 -> throw RouteException(RouteException.Kind.Busy, "overpass", "OpenStreetMap's place search is busy. Try again in a minute.")
            else -> throw RouteException(RouteException.Kind.Server, "overpass ${response.status.value}", "OpenStreetMap's place search had a problem. Try again in a minute.")
        }
        return parse(parseJsonObject(text) ?: return emptyList())
    }

    /** Overpass JSON into places. Public for the tests. */
    fun parse(o: JsonObject): List<PlaceInfo> =
        o.arr("elements")?.mapNotNull { e ->
            val el = e as? JsonObject ?: return@mapNotNull null
            val tags = el.obj("tags") ?: return@mapNotNull null
            val name = tags.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val lat = el.num("lat") ?: el.obj("center")?.num("lat") ?: return@mapNotNull null
            val lon = el.num("lon") ?: el.obj("center")?.num("lon") ?: return@mapNotNull null
            PlaceInfo(
                name = name,
                kind = kindOf(tags),
                address = addressOf(tags),
                pos = LatLon(lat, lon),
                source = SourceKind.TRANSITOUS,
                phone = (tags.str("phone") ?: tags.str("contact:phone"))?.split(';')?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                hours = tags.str("opening_hours")?.trim()?.takeIf { it.isNotEmpty() },
            )
        }.orEmpty().distinctBy { "${it.name}|${"%.4f".format(Locale.US, it.pos.lat)}|${"%.4f".format(Locale.US, it.pos.lon)}" }

    private fun addressOf(tags: JsonObject): String? {
        val number = tags.str("addr:housenumber")
        val street = tags.str("addr:street") ?: return null
        return if (number != null) "$number $street" else street
    }

    /** "fast_food" → "Fast food"; a cuisine makes it "Pizza restaurant". */
    fun kindOf(tags: JsonObject): String? {
        val raw = listOf("amenity", "shop", "leisure", "tourism", "office", "craft", "healthcare")
            .firstNotNullOfOrNull { k -> tags.str(k)?.takeIf { it != "yes" } } ?: return null
        val kind = pretty(raw)
        val cuisine = tags.str("cuisine")?.split(';')?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        return if (cuisine != null && raw in setOf("restaurant", "fast_food", "cafe")) {
            "${pretty(cuisine)} ${kind.lowercase(Locale.US)}"
        } else {
            kind
        }
    }

    private fun pretty(tag: String): String =
        tag.replace('_', ' ').replaceFirstChar { it.titlecase(Locale.US) }
}
