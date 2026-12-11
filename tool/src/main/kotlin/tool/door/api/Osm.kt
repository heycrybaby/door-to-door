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

    /** A kind of place: the everyday words for it, and how OpenStreetMap tags it. */
    private class Kind(val words: Set<String>, val key: String, val values: Set<String>) {
        val filter: String
            get() = if (values.size == 1) """["$key"="${values.first()}"]""" else """["$key"~"^(${values.joinToString("|")})$"]"""
    }

    /** Everyday words for kinds of places, as OpenStreetMap tags them. */
    private val KINDS: List<Kind> = listOf(
        Kind(setOf("restaurant", "restaurants", "food", "dinner", "lunch", "eat"), "amenity", setOf("restaurant", "fast_food", "food_court")),
        Kind(setOf("coffee", "cafe", "cafes", "café", "cafés", "espresso"), "amenity", setOf("cafe")),
        Kind(setOf("bar", "bars", "pub", "pubs", "drinks", "beer", "cocktails"), "amenity", setOf("bar", "pub", "biergarten")),
        Kind(setOf("pharmacy", "pharmacies", "drugstore", "chemist"), "amenity", setOf("pharmacy")),
        Kind(setOf("grocery", "groceries", "supermarket", "market", "bodega", "deli"), "shop", setOf("supermarket", "convenience", "greengrocer", "deli", "grocery")),
        Kind(setOf("bakery", "bakeries", "bread"), "shop", setOf("bakery")),
        Kind(setOf("atm", "cash"), "amenity", setOf("atm")),
        Kind(setOf("bank", "banks"), "amenity", setOf("bank")),
        Kind(setOf("gym", "gyms", "fitness"), "leisure", setOf("fitness_centre")),
        Kind(setOf("laundry", "laundromat", "dry cleaner", "dry cleaning"), "shop", setOf("laundry", "dry_cleaning")),
        Kind(setOf("hardware"), "shop", setOf("hardware", "doityourself")),
        Kind(setOf("bookstore", "books", "bookshop"), "shop", setOf("books")),
        Kind(setOf("ice cream", "gelato"), "amenity", setOf("ice_cream")),
        Kind(setOf("park", "parks"), "leisure", setOf("park")),
        Kind(setOf("library", "libraries"), "amenity", setOf("library")),
        Kind(setOf("post office", "post"), "amenity", setOf("post_office")),
        Kind(setOf("hospital", "urgent care", "doctor"), "amenity", setOf("hospital", "clinic", "doctors")),
    )

    private fun kindFor(query: String): Kind? {
        val q = query.trim().lowercase(Locale.US)
        return KINDS.firstOrNull { q in it.words }
    }

    /**
     * The OpenStreetMap tag values a search for [query] means, like "restaurant" and "fast_food"
     * for "food", or null when it's a name rather than a kind. The map's own places use the same
     * values, so the phone can search them too.
     */
    fun kindValues(query: String): Set<String>? = kindFor(query)?.values

    private const val SEARCH_OUT = 300

    /** Places matching [query] (a kind like "coffee", or part of a name) within [radius] meters, nearest first. */
    suspend fun search(query: String, center: LatLon, radius: Int = 1500, limit: Int = 30): List<PlaceInfo> {
        val q = query.trim().lowercase(Locale.US)
        val around = "(around:$radius,${center.lat},${center.lon})"
        val filter = kindFor(q)?.filter
        val body = if (filter != null) {
            "nwr$around$filter[name];"
        } else {
            val safe = Regex("""[^\p{L}\p{N} '&\-]""").replace(q, "").trim()
            if (safe.isEmpty()) return emptyList()
            """nwr$around["name"~"$safe",i];nwr$around["cuisine"~"$safe",i][name];"""
        }
        // Overpass can't sort by distance and hands back the first few it finds, not the nearest,
        // so ask for plenty and pick the nearest here.
        val places = run("[out:json][timeout:20];($body);out center tags $SEARCH_OUT;")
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

    /**
     * A place from the map tiles, filled in with what OpenStreetMap's place search knows about it
     * (address, phone, hours, cuisine). Stays where the map put it, so its pin doesn't jump.
     */
    fun fillIn(place: PlaceInfo, found: List<PlaceInfo>): PlaceInfo {
        val m = match(place.name, place.pos, found) ?: return place
        return place.copy(kind = m.kind ?: place.kind, address = m.address ?: place.address, phone = m.phone, hours = m.hours)
    }

    /**
     * Places already shown from the map tiles, filled in from the place search's [found], then
     * anything the search found that the tiles didn't, farther ones last, up to [limit]. What's
     * already listed keeps its number.
     */
    fun merge(shown: List<PlaceInfo>, found: List<PlaceInfo>, center: LatLon, limit: Int): List<PlaceInfo> {
        val filled = shown.map { fillIn(it, found) }
        val used = shown.mapNotNull { match(it.name, it.pos, found) }.toSet()
        val more = found.filter { it !in used && match(it.name, it.pos, shown) == null }.sortedBy { Geo.distance(it.pos, center) }
        return (filled + more).take(maxOf(limit, shown.size))
    }

    /** A Google place with OpenStreetMap's phone number and hours for the same place, if it has them. */
    fun extras(google: PlaceInfo, osm: List<PlaceInfo>): PlaceInfo {
        val match = match(google.name, google.pos, osm) ?: return google
        if (match.phone == null && match.hours == null) return google
        return google.copy(phone = match.phone, hours = match.hours, extraFrom = SourceKind.TRANSITOUS)
    }

    /** "fast_food" → "Fast food", for places from the map tiles. */
    fun kindLabel(tag: String): String = pretty(tag)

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
