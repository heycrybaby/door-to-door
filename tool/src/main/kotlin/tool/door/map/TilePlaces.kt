package tool.door.map

import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import tool.door.api.LatLon
import tool.door.api.Osm
import tool.door.api.PlaceInfo
import tool.door.api.SourceKind
import tool.door.geo.Geo

/**
 * Searching the places in the map tiles: the same cafés and restaurants the map draws as dots,
 * found on the phone in a moment, so results show before OpenStreetMap's place search answers.
 * The tiles know a place's name, kind and spot; the place search adds the address, phone and hours.
 */
object TilePlaces {
    /** The tiles with every place in them. */
    const val ZOOM = 14

    /** The tiles at [z] that cover the circle of [radius] meters around [center], nearest first. */
    fun keysAround(center: LatLon, radius: Double, z: Int = ZOOM): List<TileKey> {
        val n = 1 shl z
        val cx = WebMercator.x(center.lon)
        val cy = WebMercator.y(center.lat)
        // One world unit is the equator's length, shrunk by the latitude.
        val r = radius / (EQUATOR * cos(center.lat * PI / 180.0))
        fun cell(v: Double) = floor(v * n).toInt().coerceIn(0, n - 1)
        val keys = ArrayList<TileKey>()
        for (x in cell(cx - r)..cell(cx + r)) for (y in cell(cy - r)..cell(cy + r)) keys.add(TileKey(z, x, y))
        return keys.sortedBy { k ->
            val dx = (k.x + 0.5) / n - cx
            val dy = (k.y + 0.5) / n - cy
            dx * dx + dy * dy
        }
    }

    /**
     * Places in [tiles] matching [query] within [radius] meters of [center], nearest first. A kind
     * ("food", "coffee") matches the same OpenStreetMap kinds the place search uses; anything else
     * matches names and kinds containing the words.
     */
    fun find(query: String, center: LatLon, radius: Double, tiles: List<Pair<TileKey, TileGeometry>>, limit: Int): List<PlaceInfo> {
        val kinds = Osm.kindValues(query)
        val words = simplify(query)
        if (kinds == null && words.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Double, PlaceInfo>>()
        for ((key, g) in tiles) {
            val n = (1 shl key.z).toDouble()
            for (poi in g.places) {
                // Tiles repeat places just past their edges; each place counts in its own tile only.
                if (poi.x < 0 || poi.y < 0 || poi.x >= g.extent || poi.y >= g.extent) continue
                val hit = if (kinds != null) {
                    poi.kind in kinds
                } else {
                    simplify(poi.name).contains(words) || simplify(poi.kind).contains(words)
                }
                if (!hit) continue
                val pos = LatLon(
                    WebMercator.lat(key.y / n + poi.y / g.extent / n),
                    WebMercator.lon(key.x / n + poi.x / g.extent / n),
                )
                val d = Geo.distance(center, pos)
                if (d > radius) continue
                out += d to PlaceInfo(name = poi.name, kind = Osm.kindLabel(poi.kind), address = null, pos = pos, source = SourceKind.TRANSITOUS)
            }
        }
        // A place mapped twice (a point and its building) shows once; two of a chain both show.
        val kept = ArrayList<PlaceInfo>()
        for ((_, place) in out.sortedBy { it.first }) {
            if (kept.size >= limit) break
            if (kept.none { it.name == place.name && Geo.distance(it.pos, place.pos) < SAME_PLACE }) kept += place
        }
        return kept
    }

    private fun simplify(s: String): String =
        s.lowercase(Locale.US).replace('_', ' ').replace(Regex("""['’`.]"""), "").replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    private const val EQUATOR = 40_075_016.686
    private const val SAME_PLACE = 60.0
}
