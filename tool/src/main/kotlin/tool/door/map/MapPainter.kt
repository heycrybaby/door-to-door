package tool.door.map

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import tool.door.api.LatLon

/**
 * The few drawing calls the map needs. The tool draws through Compose; the tests draw the same
 * calls into an image, so what the tests show is what the phone draws. Colors are 0xAARRGGBB,
 * sizes are screen pixels.
 */
interface MapCanvas {
    val width: Float
    val height: Float

    /**
     * Tile geometry in tile units, placed on screen by: move to the anchor, turn by [rotation]
     * degrees, then move by [t] and scale by its factor. [cacheKey] names the shape set, so a
     * canvas can keep built paths between frames.
     */
    fun tileShapes(
        cacheKey: String,
        parts: List<FloatArray>,
        polygon: Boolean,
        anchorX: Float,
        anchorY: Float,
        rotation: Float,
        t: TileTransform,
        color: Long,
        strokeWidth: Float,
        dashed: Boolean,
    )

    /** A line through screen points x0,y0,x1,y1… with round ends. */
    fun polyline(points: FloatArray, color: Long, width: Float, dashed: Boolean)

    /** A filled circle, or a ring when [stroke] is above zero. */
    fun circle(x: Float, y: Float, radius: Float, color: Long, stroke: Float = 0f)

    /** A filled shape through screen points. */
    fun polygon(points: FloatArray, color: Long)

    fun textWidth(text: String, size: Float): Float

    /** Text centered on x,y, turned [angle] degrees, with a halo in [halo]. */
    fun text(text: String, x: Float, y: Float, angle: Float, size: Float, color: Long, halo: Long)
}

data class MapPalette(
    /** Search results in [pink] rather than ink, for when the screen shows color. */
    val accents: Boolean = false,
    val background: Long,
    val water: Long,
    val park: Long,
    val building: Long,
    val roadMajor: Long,
    val roadMedium: Long,
    val roadMinor: Long,
    val path: Long,
    val rail: Long,
    val label: Long,
    val route: Long,
    val routeDone: Long,
    val accent: Long,
    /** Search results on the Map screen: neon pink, the one bright color on the map. */
    val pink: Long = PINK,
) {
    companion object {
        /** Hot neon pink, like a city-at-night hologram. */
        const val PINK = 0xFFFF2E93L

        /** Mixes [content] over [background]: how LightOS greys are made. */
        fun from(background: Long, content: Long): MapPalette {
            fun mix(a: Double) = blend(background, content, a)
            return MapPalette(
                background = background,
                water = mix(0.13),
                park = mix(0.07),
                building = mix(0.10),
                roadMajor = mix(0.50),
                roadMedium = mix(0.40),
                roadMinor = mix(0.30),
                path = mix(0.26),
                rail = mix(0.24),
                label = mix(0.62),
                route = content,
                routeDone = mix(0.6),
                accent = content,
            )
        }

        fun blend(a: Long, b: Long, t: Double): Long {
            fun ch(c: Long, shift: Int) = ((c shr shift) and 0xff).toDouble()
            fun mixCh(shift: Int) = (ch(a, shift) + (ch(b, shift) - ch(a, shift)) * t).toLong().coerceIn(0, 255)
            return (0xffL shl 24) or (mixCh(16) shl 16) or (mixCh(8) shl 8) or mixCh(0)
        }
    }
}

enum class RouteStyle { WALK_AHEAD, RIDE_AHEAD, DONE }

class RouteLine(val points: List<LatLon>, val style: RouteStyle)

enum class MarkerKind { YOU, YOU_ESTIMATED, VEHICLE, STOP, DESTINATION, PLACE, PLACE_SELECTED }

/** A place drawn on the map this frame, with where, so a tap can find it. */
class PlacedPoi(val name: String, val kind: String, val pos: LatLon, val x: Float, val y: Float)

class Marker(
    val pos: LatLon,
    val kind: MarkerKind,
    /** Compass heading for YOU, drawn as a pointer. */
    val heading: Double? = null,
    /** GPS accuracy in meters, drawn as a faint ring when it is wide. */
    val accuracy: Double? = null,
    /** A short label inside the pin, like a search result's number. */
    val label: String? = null,
    /** Set on pins a tap can pick, like a search result's place in the list. */
    val tag: Int? = null,
)

/** Draws one frame of the map: tiles, street names, the route and the markers. */
object MapPainter {
    /** dp at zoom 17 for each kind of line; they thin out as the map zooms out. */
    private fun width(bucket: Bucket): Float = when (bucket) {
        Bucket.ROAD_MAJOR -> 8f
        Bucket.ROAD_MEDIUM -> 6.5f
        Bucket.ROAD_MINOR -> 5f
        Bucket.PATH -> 1.6f
        Bucket.RAIL -> 1.6f
        else -> 0f
    }

    private fun color(bucket: Bucket, p: MapPalette): Long = when (bucket) {
        Bucket.PARK -> p.park
        Bucket.WATER -> p.water
        Bucket.BUILDING -> p.building
        Bucket.PATH -> p.path
        Bucket.RAIL -> p.rail
        Bucket.ROAD_MINOR -> p.roadMinor
        Bucket.ROAD_MEDIUM -> p.roadMedium
        Bucket.ROAD_MAJOR -> p.roadMajor
    }

    fun paint(
        c: MapCanvas,
        cam: Camera,
        vp: Viewport,
        tiles: List<Pair<TileKey, TileGeometry>>,
        routes: List<RouteLine>,
        markers: List<Marker>,
        palette: MapPalette,
        density: Float,
        places: Boolean = false,
        /** False draws only places, routes and markers from [tiles], over someone else's map. */
        basemap: Boolean = true,
        /** Street names from [tiles]; over someone else's map, to keep them upright as it turns. */
        names: Boolean = basemap,
    ): List<PlacedPoi> {
        val rotation = (-cam.bearing).toFloat()
        val zoomScale = 2.0.pow(cam.zoom - 17.0).toFloat()
        for (bucket in if (basemap) Bucket.entries else emptyList()) {
            if (bucket == Bucket.BUILDING && cam.zoom < 15.5) continue
            if (bucket == Bucket.PATH && cam.zoom < 15.0) continue
            val lineWidth = if (bucket.polygon) 0f else (width(bucket) * zoomScale).coerceIn(0.6f, 14f) * density
            for ((key, geometry) in tiles) {
                val parts = geometry.buckets[bucket] ?: continue
                if (parts.isEmpty()) continue
                val t = MapMath.tileTransform(cam, key, geometry.extent)
                c.tileShapes(
                    cacheKey = "$key/${bucket.name}",
                    parts = parts,
                    polygon = bucket.polygon,
                    anchorX = vp.anchorX,
                    anchorY = vp.anchorY,
                    rotation = rotation,
                    t = t,
                    color = color(bucket, palette),
                    strokeWidth = lineWidth,
                    dashed = bucket == Bucket.PATH || bucket == Bucket.RAIL,
                )
            }
        }
        // Behind first, so what's ahead stays on top where they touch.
        val projected = routes.filter { it.points.size >= 2 }
            .sortedBy { if (it.style == RouteStyle.DONE) 0 else 1 }
            .map { r ->
                val pts = FloatArray(r.points.size * 2)
                r.points.forEachIndexed { i, ll ->
                    val s = MapMath.toScreen(cam, vp, ll)
                    pts[i * 2] = s[0]
                    pts[i * 2 + 1] = s[1]
                }
                r.style to pts
            }
        if (cam.zoom >= 14.5) {
            // Street names stay clear of the route and the markers, like a sat-nav's.
            val keepClear = Obstacles(
                segments = onScreen(projected.map { it.second }, c.width, c.height, 20f * density),
                points = markers.map { MapMath.toScreen(cam, vp, it.pos) },
                pad = 7f * density,
                radius = 14f * density,
            )
            val placed = if (names) labels(c, cam, vp, tiles, palette, density, keepClear) else ArrayList()
            if (places && cam.zoom >= 15.5) {
                val pois = places(c, cam, vp, tiles, palette, density, keepClear, placed)
                drawRoutes(c, projected, palette, density)
                drawMarkers(c, cam, vp, markers, palette, density)
                return pois
            }
        }
        drawRoutes(c, projected, palette, density)
        drawMarkers(c, cam, vp, markers, palette, density)
        return emptyList()
    }

    /**
     * Shops, cafés and the like: a dot and the name beside it, most notable first, skipping any
     * that would cover a street name, the route, a marker or each other.
     */
    private fun places(
        c: MapCanvas, cam: Camera, vp: Viewport, tiles: List<Pair<TileKey, TileGeometry>>, p: MapPalette,
        density: Float, keepClear: Obstacles, placed: MutableList<Box>,
    ): List<PlacedPoi> {
        val size = 10.5f * density
        val out = ArrayList<PlacedPoi>()
        val limit = if (cam.zoom >= 17.5) 28 else if (cam.zoom >= 16.5) 18 else 10
        val all = tiles.flatMap { (key, g) -> g.pois.map { key to it to g.extent } }.sortedBy { it.first.second.rank }
        val seen = HashSet<String>()
        for ((pair, extent) in all) {
            if (out.size >= limit) break
            val (key, poi) = pair
            val n = (1 shl key.z).toDouble()
            val wx = key.x / n + poi.x / extent / n
            val wy = key.y / n + poi.y / extent / n
            val s = MapMath.toScreen(cam, vp, wx, wy)
            val x = s[0]
            val y = s[1]
            if (x < 4 || y < 4 || x > c.width - 4 || y > c.height - 4) continue
            if (!seen.add("${poi.name}|${(x / 40).toInt()}|${(y / 40).toInt()}")) continue
            val w = c.textWidth(poi.name, size)
            val dot = 4.2f * density
            val gap = 4f * density
            val box = Box(x - dot - 2 * density, y - size / 2 - 2 * density, x + dot + gap + w + 2 * density, y + size / 2 + 2 * density)
            if (box.r > c.width - 2) continue
            if (placed.any { it.hits(box) } || keepClear.hit(box)) continue
            placed.add(box)
            // Solid in the ink color with a clear ring, so it reads on any map underneath.
            c.circle(x, y, dot + 1.6f * density, p.background)
            c.circle(x, y, dot, p.route)
            c.text(poi.name, x + dot + gap + w / 2, y, 0f, size, p.label, p.background)
            out += PlacedPoi(poi.name, poi.kind, LatLon(WebMercator.lat(wy), WebMercator.lon(wx)), x, y)
        }
        return out
    }

    /** The route's segments that touch the screen, as x0,y0,x1,y1 runs: all a label must dodge. */
    private fun onScreen(lines: List<FloatArray>, width: Float, height: Float, margin: Float): FloatArray {
        val out = ArrayList<Float>()
        for (pts in lines) {
            var i = 0
            while (i + 3 < pts.size) {
                val x0 = pts[i]
                val y0 = pts[i + 1]
                val x1 = pts[i + 2]
                val y1 = pts[i + 3]
                if (maxOf(x0, x1) >= -margin && minOf(x0, x1) <= width + margin &&
                    maxOf(y0, y1) >= -margin && minOf(y0, y1) <= height + margin
                ) {
                    out += x0; out += y0; out += x1; out += y1
                }
                i += 2
            }
        }
        return out.toFloatArray()
    }

    /** Screen shapes the street names must not cover. */
    private class Obstacles(val segments: FloatArray, val points: List<FloatArray>, val pad: Float, val radius: Float) {
        fun hit(b: Box): Boolean {
            for (pt in points) {
                if (pt[0] + radius > b.l && pt[0] - radius < b.r && pt[1] + radius > b.t && pt[1] - radius < b.b) return true
            }
            val l = b.l - pad
            val t = b.t - pad
            val r = b.r + pad
            val bottom = b.b + pad
            var i = 0
            while (i + 3 < segments.size) {
                val x0 = segments[i]
                val y0 = segments[i + 1]
                val x1 = segments[i + 2]
                val y1 = segments[i + 3]
                i += 4
                // Cheap box test first; most segments are nowhere near.
                if (maxOf(x0, x1) < l || minOf(x0, x1) > r || maxOf(y0, y1) < t || minOf(y0, y1) > bottom) continue
                if (clip(x0, y0, x1, y1, l, t, r, bottom) != null) return true
            }
            return false
        }
    }

    private fun drawRoutes(c: MapCanvas, projected: List<Pair<RouteStyle, FloatArray>>, p: MapPalette, density: Float) {
        for ((style, pts) in projected) {
            when (style) {
                RouteStyle.DONE -> {
                    c.polyline(pts, p.background, 6f * density, dashed = false)
                    c.polyline(pts, p.routeDone, 3f * density, dashed = true)
                }
                RouteStyle.RIDE_AHEAD -> {
                    c.polyline(pts, p.background, 9f * density, dashed = false)
                    c.polyline(pts, p.route, 5f * density, dashed = false)
                }
                RouteStyle.WALK_AHEAD -> {
                    c.polyline(pts, p.background, 10f * density, dashed = false)
                    c.polyline(pts, p.route, 6f * density, dashed = false)
                }
            }
        }
    }

    private fun drawMarkers(c: MapCanvas, cam: Camera, vp: Viewport, markers: List<Marker>, p: MapPalette, density: Float) {
        val order = markers.sortedBy {
            when (it.kind) {
                MarkerKind.STOP -> 0
                MarkerKind.PLACE -> 1
                MarkerKind.PLACE_SELECTED -> 2
                MarkerKind.DESTINATION -> 1
                MarkerKind.VEHICLE -> 2
                MarkerKind.YOU_ESTIMATED -> 3
                MarkerKind.YOU -> 4
            }
        }
        for (m in order) {
            val s = MapMath.toScreen(cam, vp, m.pos)
            val x = s[0]
            val y = s[1]
            if (x < -40 || y < -40 || x > c.width + 40 || y > c.height + 40) continue
            when (m.kind) {
                MarkerKind.STOP -> {
                    c.circle(x, y, 4.5f * density, p.background)
                    c.circle(x, y, 4.5f * density, p.route, stroke = 2f * density)
                }
                // LightOS shows tools in black and white, so results stand out by being solid and
                // numbered to match the list, not by color.
                MarkerKind.PLACE -> {
                    val fill = if (p.accents) p.pink else p.route
                    val ink = if (p.accents) 0xFFFFFFFFL else p.background
                    c.circle(x, y, 11f * density, p.background)
                    c.circle(x, y, 9.5f * density, fill)
                    m.label?.let { c.text(it, x, y, 0f, 11f * density, ink, fill) }
                }
                MarkerKind.PLACE_SELECTED -> {
                    val fill = if (p.accents) p.pink else p.route
                    val ink = if (p.accents) 0xFFFFFFFFL else p.background
                    if (p.accents) c.circle(x, y, 22f * density, (p.pink and 0x00FFFFFFL) or 0x47000000L)
                    c.circle(x, y, 17f * density, p.background)
                    c.circle(x, y, 15.5f * density, fill, stroke = 2.5f * density)
                    c.circle(x, y, 11.5f * density, fill)
                    m.label?.let { c.text(it, x, y, 0f, 12.5f * density, ink, fill) }
                }
                MarkerKind.DESTINATION -> {
                    c.circle(x, y, 9f * density, p.background)
                    c.circle(x, y, 9f * density, p.route, stroke = 2.5f * density)
                    c.circle(x, y, 4f * density, p.route)
                }
                MarkerKind.VEHICLE -> {
                    val h = 7f * density
                    c.polygon(floatArrayOf(x - h - 2 * density, y - h - 2 * density, x + h + 2 * density, y - h - 2 * density,
                        x + h + 2 * density, y + h + 2 * density, x - h - 2 * density, y + h + 2 * density), p.background)
                    c.polygon(floatArrayOf(x - h, y - h, x + h, y - h, x + h, y + h, x - h, y + h), p.route)
                }
                MarkerKind.YOU, MarkerKind.YOU_ESTIMATED -> {
                    val metersPerPx = 40_075_016.686 * cos(Math.toRadians(m.pos.lat)) / cam.worldSize
                    val acc = m.accuracy
                    if (acc != null && m.kind == MarkerKind.YOU) {
                        val r = (acc / metersPerPx).toFloat()
                        if (r > 16f * density) c.circle(x, y, min(r, max(c.width, c.height)), p.routeDone, stroke = 1.2f * density)
                    }
                    // A clear patch so the marker reads on top of the white route.
                    c.circle(x, y, 13f * density, p.background)
                    val heading = m.heading
                    if (heading != null) {
                        // A navigation arrow, like a car's, pointing the way the rider is going.
                        val a = Math.toRadians(heading - cam.bearing)
                        fun pt(dist: Float, ang: Double) =
                            floatArrayOf(x + (dist * sin(ang)).toFloat(), y - (dist * cos(ang)).toFloat())
                        val tip = pt(11f * density, a)
                        val left = pt(10f * density, a - 2.45)
                        val notch = pt(4f * density, a + Math.PI)
                        val right = pt(10f * density, a + 2.45)
                        val arrow = floatArrayOf(tip[0], tip[1], left[0], left[1], notch[0], notch[1], right[0], right[1])
                        if (m.kind == MarkerKind.YOU) {
                            c.polygon(arrow, p.route)
                        } else {
                            c.polygon(arrow, p.routeDone)
                        }
                    } else if (m.kind == MarkerKind.YOU) {
                        c.circle(x, y, 7f * density, p.route)
                    } else {
                        c.circle(x, y, 7f * density, p.route, stroke = 2f * density)
                    }
                }
            }
        }
    }

    private class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
        fun hits(o: Box) = l < o.r && o.l < r && t < o.b && o.t < b
    }

    /**
     * Street names along their streets, upright, skipping any that would collide or not fit. Each
     * name tries the longest stretches of its street that are on screen first, so close in, the
     * street you're on still gets its name, beside the route rather than under it.
     */
    private fun labels(
        c: MapCanvas, cam: Camera, vp: Viewport, tiles: List<Pair<TileKey, TileGeometry>>, p: MapPalette,
        density: Float, keepClear: Obstacles,
    ): MutableList<Box> {
        val size = 12f * density
        val margin = 4f * density
        val placed = ArrayList<Box>()
        val names = HashMap<String, MutableList<FloatArray>>()
        var count = 0
        val candidates = tiles.flatMap { (key, g) -> g.labels.map { Triple(key, g, it) } }.sortedBy { it.third.rank }
        for ((key, g, label) in candidates) {
            if (count >= 14) break
            val w = c.textWidth(label.text, size)
            val same = names.getOrPut(label.text) { ArrayList() }
            for ((x, y, screenAngle) in spots(cam, vp, key, g.extent, label, w + 12 * density, c.width, c.height, margin)) {
                var angle = screenAngle
                while (angle > 90f) angle -= 180f
                while (angle <= -90f) angle += 180f
                val rad = Math.toRadians(angle.toDouble())
                val hw = (abs(cos(rad)) * w / 2 + abs(sin(rad)) * size / 2).toFloat() + 3 * density
                val hh = (abs(sin(rad)) * w / 2 + abs(cos(rad)) * size / 2).toFloat() + 3 * density
                val box = Box(x - hw, y - hh, x + hw, y + hh)
                if (box.l < 2 || box.t < 2 || box.r > c.width - 2 || box.b > c.height - 2) continue
                if (placed.any { it.hits(box) } || keepClear.hit(box)) continue
                if (same.any { (it[0] - x).let { d -> d * d } + (it[1] - y).let { d -> d * d } < (160f * density).let { it * it } }) break
                same.add(floatArrayOf(x, y))
                placed.add(box)
                c.text(label.text, x, y, angle, size, p.label, p.background)
                count++
                break
            }
        }
        return placed
    }

    /**
     * Where on screen a street name could sit, best first: along the on-screen stretches of the
     * street at least [need] long, longest first, at the middle and, on long stretches, a quarter
     * of the way from each end. Each is x, y and the stretch's on-screen angle.
     */
    private fun spots(
        cam: Camera, vp: Viewport, key: TileKey, extent: Int, label: LabelCandidate,
        need: Float, width: Float, height: Float, margin: Float,
    ): List<Triple<Float, Float, Float>> {
        val n = (1 shl key.z).toDouble()
        fun screen(tx: Float, ty: Float) = MapMath.toScreen(cam, vp, key.x / n + tx / extent / n, key.y / n + ty / extent / n)
        val parts = label.parts.ifEmpty {
            // Candidates without their street: just the anchor, stretched along its angle.
            val r = Math.toRadians(label.angle.toDouble())
            val hx = (cos(r) * label.room / 2).toFloat()
            val hy = (sin(r) * label.room / 2).toFloat()
            listOf(floatArrayOf(label.x - hx, label.y - hy, label.x + hx, label.y + hy))
        }
        val stretches = ArrayList<FloatArray>()
        for (part in parts) {
            if (part.size < 4) continue
            var a = screen(part[0], part[1])
            var i = 0
            while (i + 3 < part.size) {
                val b = screen(part[i + 2], part[i + 3])
                clip(a[0], a[1], b[0], b[1], margin, margin, width - margin, height - margin)?.let { seg ->
                    if (hypot(seg[2] - seg[0], seg[3] - seg[1]) >= need) stretches += seg
                }
                a = b
                i += 2
            }
        }
        stretches.sortByDescending { hypot(it[2] - it[0], it[3] - it[1]) }
        val out = ArrayList<Triple<Float, Float, Float>>()
        for (seg in stretches.take(4)) {
            val dx = seg[2] - seg[0]
            val dy = seg[3] - seg[1]
            val angle = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
            val fractions = if (hypot(dx, dy) >= need * 2) listOf(0.5f, 0.25f, 0.75f) else listOf(0.5f)
            for (f in fractions) out += Triple(seg[0] + dx * f, seg[1] + dy * f, angle)
        }
        return out
    }

    /** The part of segment x0,y0 to x1,y1 inside the box (Liang-Barsky), or null. */
    private fun clip(x0: Float, y0: Float, x1: Float, y1: Float, l: Float, t: Float, r: Float, b: Float): FloatArray? {
        val dx = x1 - x0
        val dy = y1 - y0
        var u0 = 0f
        var u1 = 1f
        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(x0 - l, r - x0, y0 - t, b - y0)
        for (k in 0 until 4) {
            if (p[k] == 0f) {
                if (q[k] < 0f) return null
            } else {
                val u = q[k] / p[k]
                if (p[k] < 0f) {
                    if (u > u1) return null
                    if (u > u0) u0 = u
                } else {
                    if (u < u0) return null
                    if (u < u1) u1 = u
                }
            }
        }
        return floatArrayOf(x0 + u0 * dx, y0 + u0 * dy, x0 + u1 * dx, y0 + u1 * dy)
    }
}
