package tool.door.map

import kotlin.math.atan2
import kotlin.math.hypot

/** What gets drawn, back to front. Everything else in a tile is skipped. */
enum class Bucket(val polygon: Boolean) {
    PARK(true),
    WATER(true),
    BUILDING(true),
    PATH(false),
    RAIL(false),
    ROAD_MINOR(false),
    ROAD_MEDIUM(false),
    ROAD_MAJOR(false),
}

/** A street name and where it could go: the middle of the longest straight stretch. */
class LabelCandidate(
    val text: String,
    /** Anchor and direction in tile units, y pointing down. */
    val x: Float,
    val y: Float,
    val angle: Float,
    /** Length of the stretch it sits on, in tile units. */
    val room: Float,
    /** Lower draws first when labels collide. */
    val rank: Int,
    /** The whole street in tile units, so the name can sit wherever the street is on screen. */
    val parts: List<FloatArray> = emptyList(),
)

/** A shop, café, school and so on, from the map's own data. Position in tile units. */
class Poi(
    val name: String,
    /** OpenMapTiles class, like "restaurant", "cafe" or "grocery". */
    val kind: String,
    val x: Float,
    val y: Float,
    /** Lower is more notable; notable places show first when space is short. */
    val rank: Int,
)

/** One tile reduced to what the map draws. Coordinates are tile units, 0 until [extent]. */
class TileGeometry(
    val extent: Int,
    val buckets: Map<Bucket, List<FloatArray>>,
    val labels: List<LabelCandidate>,
    /** The most notable places, which are all the map ever has room to draw. */
    val pois: List<Poi> = emptyList(),
    /** Every named place in the tile, most notable first, for searching nearby without the network. */
    val places: List<Poi> = pois,
) {
    val isEmpty: Boolean get() = buckets.values.all { it.isEmpty() } && labels.isEmpty() && pois.isEmpty()

    companion object {
        val EMPTY = TileGeometry(4096, emptyMap(), emptyList())
    }
}

/**
 * Sorts vector tile features into the few things a black-and-white street map needs. Reads the
 * OpenMapTiles schema (OSM US tiles) and also the Mapbox Streets schema, which the tests use.
 */
object MapStyle {
    /** Layers worth decoding; skipping the rest saves time on dense city tiles. */
    val LAYERS = setOf(
        "water", "park", "landcover", "landuse", "building", "transportation", "transportation_name", "poi",
        // Mapbox Streets names, for the test fixtures.
        "road", "road_label", "poi_label",
    )

    private val PARKLIKE = setOf(
        "park", "grass", "wood", "forest", "scrub", "cemetery", "pitch", "playground",
        "recreation_ground", "garden", "golf_course", "meadow", "village_green", "nature_reserve",
    )

    fun build(layers: List<Mvt.Layer>): TileGeometry {
        val buckets = HashMap<Bucket, MutableList<FloatArray>>()
        val labels = ArrayList<LabelCandidate>()
        val pois = ArrayList<Poi>()
        var extent = 4096
        fun add(b: Bucket, parts: List<FloatArray>) {
            buckets.getOrPut(b) { ArrayList() }.addAll(parts)
        }
        for (layer in layers) {
            extent = layer.extent
            for (f in layer.features) {
                val cls = f.string("class")
                when (layer.name) {
                    "water" -> if (f.type == Mvt.POLYGON && f.string("brunnel") != "tunnel") add(Bucket.WATER, f.parts)
                    "park" -> if (f.type == Mvt.POLYGON) add(Bucket.PARK, f.parts)
                    "landcover", "landuse" ->
                        if (f.type == Mvt.POLYGON && (cls in PARKLIKE || f.string("subclass") in PARKLIKE)) add(Bucket.PARK, f.parts)
                    "building" -> if (f.type == Mvt.POLYGON && f.properties["hide_3d"] != true) add(Bucket.BUILDING, f.parts)
                    "transportation", "road" -> if (f.type == Mvt.LINE && !underground(f)) road(cls, f)?.let { add(it, f.parts) }
                    "transportation_name", "road_label" -> if (f.type == Mvt.LINE) label(f, cls)?.let(labels::add)
                    "poi", "poi_label" -> if (f.type == Mvt.POINT) poi(f, cls ?: f.string("type") ?: f.string("maki"))?.let(pois::add)
                }
            }
        }
        labels.sortWith(compareBy<LabelCandidate> { it.rank }.thenByDescending { it.room })
        pois.sortBy { it.rank }
        return TileGeometry(extent, buckets, labels.take(60), pois.take(120), places = pois)
    }

    /** Transit stations are already on the map; bus stops and entrances would only clutter it. */
    private val SKIPPED_POIS = setOf("bus", "railway", "entrance", "ferry_terminal", "aerialway", "parking", "bicycle_parking")

    private fun poi(f: Mvt.Feature, cls: String?): Poi? {
        val name = (f.string("name:latin") ?: f.string("name_en") ?: f.string("name"))?.trim()
        if (name.isNullOrEmpty() || cls == null || cls in SKIPPED_POIS) return null
        val part = f.parts.firstOrNull() ?: return null
        if (part.size < 2) return null
        val rank = ((f.properties["rank"] ?: f.properties["localrank"] ?: f.properties["scalerank"]) as? Long)?.toInt() ?: 50
        return Poi(name, f.string("subclass")?.takeIf { it != cls && it.isNotBlank() } ?: cls, part[0], part[1], rank)
    }

    private fun underground(f: Mvt.Feature): Boolean =
        f.string("brunnel") == "tunnel" || f.string("structure") == "tunnel" ||
            (f.properties["layer"] as? Long ?: 0L) < 0L

    private fun road(cls: String?, f: Mvt.Feature): Bucket? = when (cls) {
        "motorway", "trunk", "primary", "motorway_link", "trunk_link", "primary_link" -> Bucket.ROAD_MAJOR
        "secondary", "tertiary", "secondary_link", "tertiary_link" -> Bucket.ROAD_MEDIUM
        "minor", "street", "street_limited", "residential", "unclassified", "living_street", "service",
        "link", "busway", "raceway" -> Bucket.ROAD_MINOR
        "path", "pedestrian", "track", "footway", "cycleway", "steps" -> Bucket.PATH
        "rail", "transit", "major_rail", "minor_rail" ->
            if (f.string("subclass") == "subway" && f.string("brunnel") != "bridge") null else Bucket.RAIL
        else -> null
    }

    private fun label(f: Mvt.Feature, cls: String?): LabelCandidate? {
        val name = (f.string("name:latin") ?: f.string("name_en") ?: f.string("name"))?.trim()
        if (name.isNullOrEmpty()) return null
        val rank = when (cls) {
            "motorway", "trunk", "primary" -> 0
            "secondary", "tertiary" -> 1
            "minor", "street", "residential", "street_limited" -> 2
            "path", "pedestrian", "footway" -> 4
            else -> 3
        }
        var best: LabelCandidate? = null
        for (part in f.parts) {
            var i = 0
            while (i + 3 < part.size) {
                val dx = part[i + 2] - part[i]
                val dy = part[i + 3] - part[i + 1]
                val len = hypot(dx, dy)
                if (best == null || len > best.room) {
                    best = LabelCandidate(
                        text = name,
                        x = part[i] + dx / 2f,
                        y = part[i + 1] + dy / 2f,
                        angle = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat(),
                        room = len,
                        rank = rank,
                        parts = f.parts,
                    )
                }
                i += 2
            }
        }
        return best
    }
}
