package tool.door.map

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import tool.door.api.LatLon
import tool.door.geo.Geo

/** Web Mercator in "world" units: the whole map is 0 until 1 on both axes, y pointing down. */
object WebMercator {
    fun x(lon: Double): Double = (lon + 180.0) / 360.0

    fun y(lat: Double): Double {
        val s = sin(lat * PI / 180.0).coerceIn(-0.9999, 0.9999)
        return 0.5 - ln((1 + s) / (1 - s)) / (4 * PI)
    }

    fun lon(x: Double): Double = x * 360.0 - 180.0

    fun lat(y: Double): Double = atan(sinh(PI * (1 - 2 * y))) * 180.0 / PI

    fun world(p: LatLon): Pair<Double, Double> = x(p.lon) to y(p.lat)
}

/**
 * Where the map looks: a world point, a zoom and a bearing, the compass direction that points up
 * the screen. Screen units are pixels; [tileSize] says how many make one tile at a whole zoom.
 */
data class Camera(
    val x: Double,
    val y: Double,
    val zoom: Double,
    val bearing: Double,
    /** Screen pixels per tile at a whole zoom: 256 dp in pixels. */
    val tileSize: Double = 256.0,
) {
    val worldSize: Double get() = tileSize * 2.0.pow(zoom)

    companion object {
        fun at(p: LatLon, zoom: Double, bearing: Double = 0.0, tileSize: Double = 256.0) =
            Camera(WebMercator.x(p.lon), WebMercator.y(p.lat), zoom, bearing, tileSize)
    }
}

/** The map's box on screen, and where in it the camera's point sits. */
data class Viewport(val width: Float, val height: Float, val anchorX: Float, val anchorY: Float)

/** How one tile's own coordinates map to the screen: anchor, rotate, then [tx],[ty] and [scale]. */
data class TileTransform(val tx: Float, val ty: Float, val scale: Float)

/**
 * What the map shows: its middle, how far it reaches from there to the farthest corner (meters),
 * and the box around it.
 */
data class MapArea(
    val center: LatLon,
    val radius: Double,
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
) {
    /** Whether [p] is on this map, or within [pad] (a share of the map's size) of its edges. */
    fun contains(p: LatLon, pad: Double = 0.0): Boolean {
        val dLat = (north - south) * pad
        val dLon = (east - west) * pad
        return p.lat in (south - dLat)..(north + dLat) && p.lon in (west - dLon)..(east + dLon)
    }

    /**
     * Whether this map shows a noticeably different area from [other]: moved by a quarter of its
     * reach, or zoomed in or out by about half a step.
     */
    fun differsFrom(other: MapArea): Boolean =
        Geo.distance(center, other.center) > 0.25 * radius || radius / other.radius !in 0.7..1.45
}

data class TileKey(val z: Int, val x: Int, val y: Int) {
    override fun toString() = "$z/$x/$y"
}

object MapMath {
    fun toScreen(cam: Camera, vp: Viewport, wx: Double, wy: Double): FloatArray {
        val dx = (wx - cam.x) * cam.worldSize
        val dy = (wy - cam.y) * cam.worldSize
        val t = -cam.bearing * PI / 180.0
        val c = cos(t)
        val s = sin(t)
        return floatArrayOf((vp.anchorX + dx * c - dy * s).toFloat(), (vp.anchorY + dx * s + dy * c).toFloat())
    }

    fun toScreen(cam: Camera, vp: Viewport, p: LatLon): FloatArray = toScreen(cam, vp, WebMercator.x(p.lon), WebMercator.y(p.lat))

    /**
     * The pickable pin nearest the screen point [sx],[sy], if one is within [reach] pixels. Pins
     * are small and fingers aren't, so the reach is generous and the nearest pin wins.
     */
    fun pinAt(cam: Camera, vp: Viewport, markers: List<Marker>, sx: Float, sy: Float, reach: Float): Marker? {
        var best: Marker? = null
        var bestD = reach * reach
        for (m in markers) {
            if (m.tag == null) continue
            val s = toScreen(cam, vp, m.pos)
            val d = (s[0] - sx) * (s[0] - sx) + (s[1] - sy) * (s[1] - sy)
            if (d <= bestD) {
                best = m
                bestD = d
            }
        }
        return best
    }

    /** The area [cam] shows on a screen of [vp]. */
    fun area(cam: Camera, vp: Viewport): MapArea {
        fun at(sx: Float, sy: Float): LatLon {
            val (wx, wy) = toWorld(cam, vp, sx, sy)
            return LatLon(WebMercator.lat(wy), WebMercator.lon(wx))
        }
        val center = at(vp.width / 2, vp.height / 2)
        val corners = listOf(at(0f, 0f), at(vp.width, 0f), at(0f, vp.height), at(vp.width, vp.height))
        return MapArea(
            center = center,
            radius = corners.maxOf { Geo.distance(center, it) },
            south = corners.minOf { it.lat },
            west = corners.minOf { it.lon },
            north = corners.maxOf { it.lat },
            east = corners.maxOf { it.lon },
        )
    }

    /** The world point under a screen point. */
    fun toWorld(cam: Camera, vp: Viewport, sx: Float, sy: Float): Pair<Double, Double> {
        val (dx, dy) = unrotate(cam.bearing, (sx - vp.anchorX).toDouble(), (sy - vp.anchorY).toDouble())
        return (cam.x + dx / cam.worldSize) to (cam.y + dy / cam.worldSize)
    }

    /** A screen-space move, turned back into map directions. */
    fun unrotate(bearing: Double, dx: Double, dy: Double): Pair<Double, Double> {
        val t = bearing * PI / 180.0
        val c = cos(t)
        val s = sin(t)
        return (dx * c - dy * s) to (dx * s + dy * c)
    }

    /** Moves the camera so the content follows a finger that moved by [dx],[dy] on screen. */
    fun pan(cam: Camera, dx: Float, dy: Float): Camera {
        val (wx, wy) = unrotate(cam.bearing, dx.toDouble(), dy.toDouble())
        return cam.copy(x = cam.x - wx / cam.worldSize, y = (cam.y - wy / cam.worldSize).coerceIn(0.0, 1.0))
    }

    /** The tile zoom to fetch: whole zooms, and nothing past what the tile server has. */
    fun tileZoom(zoom: Double, maxZoom: Int): Int = floor(zoom + 0.25).toInt().coerceIn(0, maxZoom)

    /** The tiles that cover the viewport at [z], nearest the anchor first. */
    fun visibleTiles(cam: Camera, vp: Viewport, z: Int, limit: Int = 16): List<TileKey> {
        val corners = listOf(0f to 0f, vp.width to 0f, 0f to vp.height, vp.width to vp.height)
            .map { (sx, sy) -> toWorld(cam, vp, sx, sy) }
        val n = 1 shl z
        val minX = floor(corners.minOf { it.first } * n).toInt()
        val maxX = floor(corners.maxOf { it.first } * n).toInt()
        val minY = floor(corners.minOf { it.second } * n).toInt().coerceAtLeast(0)
        val maxY = floor(corners.maxOf { it.second } * n).toInt().coerceAtMost(n - 1)
        val cx = cam.x * n
        val cy = cam.y * n
        val out = ArrayList<TileKey>()
        for (tx in minX..maxX) for (ty in minY..maxY) {
            out.add(TileKey(z, ((tx % n) + n) % n, ty))
        }
        return out.distinct()
            .sortedBy { (it.x + 0.5 - cx).let { d -> d * d } + (it.y + 0.5 - cy).let { d -> d * d } }
            .take(limit)
    }

    fun tileTransform(cam: Camera, key: TileKey, extent: Int): TileTransform {
        val n = (1 shl key.z).toDouble()
        val tileWorld = cam.worldSize / n
        return TileTransform(
            tx = ((key.x / n - cam.x) * cam.worldSize).toFloat(),
            ty = ((key.y / n - cam.y) * cam.worldSize).toFloat(),
            scale = (tileWorld / extent).toFloat(),
        )
    }

    /** The zoom that fits [points] into [vp] with [padding] dp to spare on each side. */
    fun fitZoom(points: List<LatLon>, vp: Viewport, padding: Float, maxZoom: Double = 17.5, tileSize: Double = 256.0): Camera? {
        if (points.isEmpty()) return null
        val xs = points.map { WebMercator.x(it.lon) }
        val ys = points.map { WebMercator.y(it.lat) }
        val spanX = (xs.max() - xs.min()).coerceAtLeast(1e-9)
        val spanY = (ys.max() - ys.min()).coerceAtLeast(1e-9)
        val w = (vp.width - 2 * padding).coerceAtLeast(40f)
        val h = (vp.height - 2 * padding).coerceAtLeast(40f)
        val zoom = min(log2(w / (spanX * tileSize)), log2(h / (spanY * tileSize)))
        return Camera(
            x = (xs.max() + xs.min()) / 2,
            y = (ys.max() + ys.min()) / 2,
            zoom = max(3.0, min(zoom, maxZoom)),
            bearing = 0.0,
            tileSize = tileSize,
        )
    }
}
