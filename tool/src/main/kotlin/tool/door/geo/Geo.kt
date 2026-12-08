package tool.door.geo

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import tool.door.api.LatLon

/** Small-area geometry on the sphere. Good to well under a meter at city scale. */
object Geo {
    const val EARTH_RADIUS = 6_371_008.8
    private const val DEG = PI / 180.0

    fun distance(a: LatLon, b: LatLon): Double {
        val dLat = (b.lat - a.lat) * DEG
        val dLon = (b.lon - a.lon) * DEG
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(a.lat * DEG) * cos(b.lat * DEG) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    /** Initial bearing from [a] to [b], degrees clockwise from north, 0 until 360. */
    fun bearing(a: LatLon, b: LatLon): Double {
        val phi1 = a.lat * DEG
        val phi2 = b.lat * DEG
        val dLon = (b.lon - a.lon) * DEG
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return normalize(atan2(y, x) / DEG)
    }

    fun normalize(degrees: Double): Double {
        val d = degrees % 360.0
        return if (d < 0) d + 360.0 else d
    }

    /** Signed smallest turn from [from] to [to], -180 until 180. */
    fun turn(from: Double, to: Double): Double {
        val d = normalize(to - from)
        return if (d > 180.0) d - 360.0 else d
    }

    /** "north", "northeast" and so on. */
    fun compass(bearing: Double): String {
        val names = arrayOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")
        return names[((normalize(bearing) + 22.5) / 45.0).toInt() % 8]
    }

    fun interpolate(a: LatLon, b: LatLon, f: Double): LatLon =
        LatLon(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)

    /** Distance from the start of [path] to each of its points. */
    fun cumulative(path: List<LatLon>): DoubleArray {
        val out = DoubleArray(path.size)
        for (i in 1 until path.size) out[i] = out[i - 1] + distance(path[i - 1], path[i])
        return out
    }

    /** Where a point falls on a path: how far along it, and how far off it. */
    data class Projection(val along: Double, val offset: Double, val point: LatLon, val segment: Int)

    /**
     * The closest point on [path] to [p], searching only the stretch between [from] and [to]
     * meters along it when a window is given. Uses a flat projection around [p], which is exact
     * enough for the few hundred meters a walking route spans near it.
     */
    fun project(
        path: List<LatLon>,
        cumulative: DoubleArray,
        p: LatLon,
        from: Double = Double.NEGATIVE_INFINITY,
        to: Double = Double.POSITIVE_INFINITY,
    ): Projection? {
        if (path.isEmpty()) return null
        if (path.size == 1) return Projection(0.0, distance(path[0], p), path[0], 0)
        val kx = cos(p.lat * DEG) * DEG * EARTH_RADIUS
        val ky = DEG * EARTH_RADIUS
        var best: Projection? = null
        for (i in 0 until path.size - 1) {
            if (cumulative[i + 1] < from || cumulative[i] > to) continue
            val a = path[i]
            val b = path[i + 1]
            val ax = (a.lon - p.lon) * kx
            val ay = (a.lat - p.lat) * ky
            val bx = (b.lon - p.lon) * kx
            val by = (b.lat - p.lat) * ky
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 1e-9) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val cx = ax + t * dx
            val cy = ay + t * dy
            val offset = hypot(cx, cy)
            if (best == null || offset < best.offset) {
                val along = cumulative[i] + t * (cumulative[i + 1] - cumulative[i])
                best = Projection(along, offset, interpolate(a, b, t), i)
            }
        }
        return best
    }

    /** The point [along] meters from the start of [path], clamped to its ends. */
    fun pointAt(path: List<LatLon>, cumulative: DoubleArray, along: Double): LatLon {
        if (path.isEmpty()) return LatLon(0.0, 0.0)
        if (along <= 0.0 || path.size == 1) return path.first()
        if (along >= cumulative.last()) return path.last()
        var i = cumulative.indexOfLast { it <= along }.coerceIn(0, path.size - 2)
        while (i < path.size - 2 && cumulative[i + 1] < along) i++
        val seg = cumulative[i + 1] - cumulative[i]
        val f = if (seg <= 1e-9) 0.0 else (along - cumulative[i]) / seg
        return interpolate(path[i], path[i + 1], f)
    }

    /** Direction of travel [along] meters into [path], looking a little ahead to steady it. */
    fun bearingAt(path: List<LatLon>, cumulative: DoubleArray, along: Double, lookAhead: Double = 15.0): Double? {
        if (path.size < 2) return null
        val total = cumulative.last()
        if (total <= 0.5) return null
        val a = (along - 2.0).coerceIn(0.0, total)
        val b = (along + lookAhead).coerceIn(0.0, total)
        if (abs(b - a) < 0.5) return bearing(path[path.size - 2], path.last())
        return bearing(pointAt(path, cumulative, a), pointAt(path, cumulative, b))
    }

    /** The part of [path] between [from] and [to] meters along it. */
    fun slice(path: List<LatLon>, cumulative: DoubleArray, from: Double, to: Double): List<LatLon> {
        if (path.size < 2 || to <= from) return emptyList()
        val out = ArrayList<LatLon>()
        out.add(pointAt(path, cumulative, from))
        for (i in path.indices) if (cumulative[i] > from && cumulative[i] < to) out.add(path[i])
        out.add(pointAt(path, cumulative, to))
        return out
    }
}
