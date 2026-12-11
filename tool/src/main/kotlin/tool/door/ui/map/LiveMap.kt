package tool.door.ui.map

import tool.door.map.PlacedPoi
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlin.math.ln
import kotlinx.coroutines.flow.SharedFlow
import tool.door.DoorConfig
import tool.door.api.LatLon
import tool.door.geo.Geo
import tool.door.map.Camera
import tool.door.map.MapCanvas
import tool.door.map.MapArea
import tool.door.map.MapMath
import tool.door.map.MapPainter
import tool.door.map.MapPalette
import tool.door.map.MapTarget
import tool.door.map.Marker
import tool.door.map.MarkerKind
import tool.door.map.RouteLine
import tool.door.map.TileGeometry
import tool.door.map.TileKey
import tool.door.map.TileStore
import tool.door.map.TileTransform
import tool.door.map.Viewport
import tool.door.map.WebMercator

/** What the person did to the map: zoom level they chose, and whether it still follows. */
class MapState(initialZoom: Double = 17.0) {
    var following by mutableStateOf(true)
    var zoom by mutableStateOf(initialZoom)
    internal var camera by mutableStateOf<Camera?>(null)

    /** The map's size on screen, once it's laid out. */
    internal var viewport by mutableStateOf<Viewport?>(null)

    /** The area the map shows right now. */
    fun area(): MapArea? {
        val cam = camera ?: return null
        val vp = viewport ?: return null
        return MapMath.area(cam, vp)
    }

    /** Where your marker is drawn while following: it slides between GPS readings with the map. */
    internal var you by mutableStateOf<Marker?>(null)

    /** When the last new position came in, to pace the slide to how often they arrive. */
    internal var lastGoalNanos = 0L
}

/**
 * A live street map: OpenStreetMap tiles drawn in LightOS greys, the route, and markers. While
 * [MapState.following] it glides to each new [target]; a drag looks around, the wheel zooms, and
 * the crosshair comes back to following. With [google], the streets are Google's map instead,
 * as Google's terms ask for routes that came from Google.
 */
@Composable
fun LiveMap(
    target: MapTarget,
    routes: List<RouteLine>,
    markers: List<Marker>,
    state: MapState,
    modifier: Modifier = Modifier,
    google: Boolean = false,
    wheel: SharedFlow<Int>? = null,
    /** Show shops, cafés and other places, for browsing. */
    showPlaces: Boolean = false,
    /** Search results in neon pink, for when the screen shows color. */
    accents: Boolean = false,
    /** A tap on the map: where, and the place drawn there if one was. */
    onTap: ((LatLon, PlacedPoi?) -> Unit)? = null,
    /** A tap on or near a pickable pin (one with a [Marker.tag]): that pin's tag. Comes before [onTap]. */
    onPinTap: ((Int) -> Unit)? = null,
    /**
     * On Google's map, draw the street names ourselves (from OpenStreetMap) so they stay upright
     * when the map turns. While OpenStreetMap's tiles aren't loading, Google's own names come back.
     */
    ownNames: Boolean = false,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val colors = LightThemeTokens.colors
    val palette = remember(colors, accents) { MapPalette.from(argb(colors.background), argb(colors.content)).copy(accents = accents) }
    val measurer = rememberTextMeasurer()
    val paths = remember { HashMap<String, Path>() }
    val texts = remember { HashMap<String, TextLayoutResult>() }
    val tileVersion by TileStore.version.collectAsState()
    val googleVersion by GoogleTiles.version.collectAsState()
    val copyright by GoogleTiles.copyright.collectAsState()
    val googleProblem by GoogleTiles.problem.collectAsState()
    val look = remember(palette) { GoogleTiles.look(palette) }
    val bareLook = remember(palette) { GoogleTiles.look(palette, names = false) }
    val tileTrouble by TileStore.trouble.collectAsState()
    val drawNames = google && ownNames && !tileTrouble
    val drawnPlaces = remember { arrayOf<List<PlacedPoi>>(emptyList()) }
    val pins by rememberUpdatedState(markers)
    val pinTap by rememberUpdatedState(onPinTap)
    val tileSize = 256.0 * LocalDensity.current.density
    var size by remember { mutableStateOf(IntSize.Zero) }

    // The lean eases in and out, and goes flat while you look around by hand.
    val tilt by animateFloatAsState(
        targetValue = if (state.following) target.tilt else 0f,
        animationSpec = tween(durationMillis = 600),
    )

    LaunchedEffect(size, target.anchorY) {
        state.viewport = if (size == IntSize.Zero) null else Viewport(size.width.toFloat(), size.height.toFloat(), size.width / 2f, size.height * target.anchorY)
    }

    val goalYou = markers.firstOrNull { it.kind == MarkerKind.YOU || it.kind == MarkerKind.YOU_ESTIMATED }

    // Glide toward the target while following. Your marker glides with it, so it stays put on
    // screen while the streets move under it, as in Google or Apple Maps.
    LaunchedEffect(target, goalYou?.pos, goalYou?.heading, state.following, size, tileSize) {
        if (!state.following || size == IntSize.Zero) return@LaunchedEffect
        val goal = goalCamera(target, state, size, tileSize)
        val start = state.camera?.copy(tileSize = tileSize) ?: goal
        val fromYou = state.you?.takeIf { goalYou != null && it.kind == goalYou.kind } ?: goalYou
        val startNanos = withFrameNanos { it }
        val gapMs = if (state.lastGoalNanos == 0L) Long.MAX_VALUE else (startNanos - state.lastGoalNanos) / 1_000_000
        state.lastGoalNanos = startNanos
        // A small step (walking, riding) slides evenly over about the time between readings, so the
        // movement is continuous rather than a hop every reading. A big jump eases in quickly.
        val step = if (fromYou != null && goalYou != null) Geo.distance(fromYou.pos, goalYou.pos) else 0.0
        // LightOS can take several seconds between positions, so the slide may be just as long.
        val steady = step < 80.0 && start.zoom == goal.zoom && gapMs in 300L..8_000L
        val durationNanos = if (steady) gapMs.coerceIn(600L, 7_000L) * 1_000_000.0 else 700_000_000.0
        var done = false
        while (!done) {
            done = withFrameNanos { now ->
                val f = ((now - startNanos) / durationNanos).coerceIn(0.0, 1.0)
                val e = if (steady) f else 1 - (1 - f) * (1 - f) * (1 - f)
                state.camera = Camera(
                    x = start.x + (goal.x - start.x) * e,
                    y = start.y + (goal.y - start.y) * e,
                    zoom = start.zoom + (goal.zoom - start.zoom) * e,
                    bearing = Geo.normalize(start.bearing + Geo.turn(start.bearing, goal.bearing) * e),
                    tileSize = tileSize,
                )
                state.you = if (fromYou != null && goalYou != null) {
                    val h0 = fromYou.heading
                    val h1 = goalYou.heading
                    Marker(
                        pos = LatLon(
                            fromYou.pos.lat + (goalYou.pos.lat - fromYou.pos.lat) * e,
                            fromYou.pos.lon + (goalYou.pos.lon - fromYou.pos.lon) * e,
                        ),
                        kind = goalYou.kind,
                        heading = if (h0 != null && h1 != null) Geo.normalize(h0 + Geo.turn(h0, h1) * e) else h1,
                        accuracy = goalYou.accuracy,
                    )
                } else {
                    goalYou
                }
                f >= 1.0
            }
        }
    }

    // While following, your marker is drawn where the glide has it; otherwise where GPS put it.
    val shownYou = state.you
    val drawn = if (state.following && goalYou != null && shownYou != null && shownYou.kind == goalYou.kind) {
        markers.map { if (it === goalYou) shownYou else it }
    } else {
        markers
    }

    // The scroll wheel zooms.
    if (wheel != null) {
        LaunchedEffect(wheel) {
            wheel.collect { steps ->
                val z = ((state.camera?.zoom ?: state.zoom) - steps * 0.5).coerceIn(12.0, 19.0)
                state.zoom = z
                state.camera = state.camera?.copy(zoom = z)
            }
        }
    }

    Box(modifier = modifier.onSizeChanged { size = it }.clipToBounds()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    // Lean the flat map back from its bottom edge, and enlarge it so the far
                    // corners stay covered once it narrows into the distance.
                    rotationX = tilt
                    transformOrigin = TransformOrigin(0.5f, 1f)
                    val grow = 1f + tilt / 30f * 0.5f
                    scaleX = grow
                    scaleY = grow
                }
                .pointerInput(onTap) {
                    val handler = onTap ?: return@pointerInput
                    detectTapGestures { at ->
                        val cam = state.camera ?: return@detectTapGestures
                        val vp = Viewport(size.width.toFloat(), size.height.toFloat(), size.width / 2f, size.height * target.anchorY)
                        // Search results first, with a wide reach, so a near-miss on a pin
                        // picks that pin rather than a neighbor.
                        val pickPin = pinTap
                        if (pickPin != null) {
                            val pin = MapMath.pinAt(cam, vp, pins, at.x, at.y, DoorConfig.PIN_REACH_DP * density)
                            val tag = pin?.tag
                            if (tag != null) {
                                pickPin(tag)
                                return@detectTapGestures
                            }
                        }
                        val (wx, wy) = MapMath.toWorld(cam, vp, at.x, at.y)
                        val reach = 28f * density
                        val hit = drawnPlaces[0].minByOrNull { (it.x - at.x) * (it.x - at.x) + (it.y - at.y) * (it.y - at.y) }
                            ?.takeIf { (it.x - at.x) * (it.x - at.x) + (it.y - at.y) * (it.y - at.y) <= reach * reach }
                        handler(LatLon(WebMercator.lat(wy), WebMercator.lon(wx)), hit)
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val cam = state.camera ?: return@detectTransformGestures
                        state.following = false
                        val z = (cam.zoom + ln(zoom.toDouble()) / ln(2.0)).coerceIn(12.0, 19.0)
                        state.zoom = z
                        state.camera = MapMath.pan(cam, pan.x, pan.y).copy(zoom = z)
                    }
                },
        ) {
            // Reading the tile counters here redraws the map when a tile arrives.
            if (tileVersion < 0 || googleVersion < 0) return@Canvas
            drawRect(Color(palette.background))
            val canvasSize = IntSize(this.size.width.toInt(), this.size.height.toInt())
            val cam = state.camera ?: goalCamera(target, state, canvasSize, tileSize)
            val vp = Viewport(this.size.width, this.size.height, this.size.width / 2, this.size.height * target.anchorY)
            if (paths.size > 600) paths.clear()
            if (texts.size > 300) texts.clear()
            fun vectorTiles(): List<Pair<TileKey, TileGeometry>> {
                val z = MapMath.tileZoom(cam.zoom, DoorConfig.TILE_MAX_ZOOM)
                val tiles = ArrayList<Pair<TileKey, TileGeometry>>()
                for (key in MapMath.visibleTiles(cam, vp, z)) {
                    val g = TileStore.peek(key)
                    if (g != null) {
                        tiles.add(key to g)
                    } else {
                        TileStore.request(key)
                        if (key.z > 0) {
                            val parent = TileKey(key.z - 1, key.x / 2, key.y / 2)
                            TileStore.peek(parent)?.let { p -> if (tiles.none { it.first == parent }) tiles.add(0, parent to p) }
                        }
                    }
                }
                return tiles
            }
            if (google) {
                drawGoogleTiles(cam, vp, if (drawNames) bareLook else look)
                // Google's own place pins are hidden and don't show every place, so when browsing,
                // places are drawn as our own dots from OpenStreetMap, on top of Google's streets.
                // On a turning trip map, so are the street names. (Asking for OpenStreetMap's tiles
                // even while falling back is how the tool notices they're loading again.)
                val overlay = if (showPlaces || (ownNames && google)) vectorTiles() else emptyList()
                drawnPlaces[0] = MapPainter.paint(
                    ComposeMapCanvas(this, measurer, paths, texts), cam, vp, overlay, routes, drawn, palette, density,
                    places = showPlaces, basemap = false, names = drawNames,
                )
                return@Canvas
            }
            drawnPlaces[0] = MapPainter.paint(ComposeMapCanvas(this, measurer, paths, texts), cam, vp, vectorTiles(), routes, drawn, palette, density, places = showPlaces)
        }
        if (google) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 0.5f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
            ) {
                googleProblem?.let { text ->
                    LightText(
                        text = text,
                        variant = LightTextVariant.Fine,
                        maxLines = 3,
                        modifier = Modifier
                            .background(colors.background)
                            .padding(horizontal = 0.4f.gridUnitsAsDp(), vertical = 0.2f.gridUnitsAsDp()),
                    )
                }
                // Google asks for its name and the data credit, in full, on its map.
                LightText(
                    text = (
                        listOf("Google Maps", copyright) +
                            (if (showPlaces) listOf("Places © OpenStreetMap") else emptyList()) +
                            (if (drawNames && !showPlaces) listOf("Names © OpenStreetMap") else emptyList())
                        )
                        .filter { it.isNotBlank() }.joinToString("  ·  "),
                    variant = LightTextVariant.Micro,
                    lighten = true,
                    maxLines = 2,
                    align = TextAlign.Start,
                )
            }
        } else {
            LightText(
                text = DoorConfig.MAP_CREDIT,
                variant = LightTextVariant.Micro,
                lighten = true,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 0.5f.gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()),
            )
        }
        if (!state.following) {
            LightIcon(
                LightIcons.CROSSHAIR,
                size = 2f,
                contentDescription = "Follow me",
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(0.5f.gridUnitsAsDp())
                    .lightClickable { state.following = true },
            )
        }
        overlay()
    }
}

/**
 * Google's tiles under the route: each visible tile, or the one a zoom out while it loads, turned
 * with the map. Only what's on screen is asked for.
 */
private fun DrawScope.drawGoogleTiles(cam: Camera, vp: Viewport, look: GoogleTiles.Look) {
    val z = MapMath.tileZoom(cam.zoom, GoogleTiles.MAX_ZOOM)
    val ready = ArrayList<Pair<TileKey, ImageBitmap>>()
    val standIns = LinkedHashMap<TileKey, ImageBitmap>()
    for (key in MapMath.visibleTiles(cam, vp, z, limit = 20)) {
        val tile = GoogleTiles.peek(key, look)
        if (tile == null || tile.stale) GoogleTiles.request(key, look)
        if (tile != null) {
            ready.add(key to tile.image)
        } else if (key.z > 0) {
            val parent = TileKey(key.z - 1, key.x / 2, key.y / 2)
            if (parent !in standIns) GoogleTiles.peek(parent, look)?.let { standIns[parent] = it.image }
        }
    }
    val rotation = (-cam.bearing).toFloat()
    for ((key, image) in standIns.map { it.key to it.value } + ready) {
        val t = MapMath.tileTransform(cam, key, image.width)
        withTransform({
            translate(vp.anchorX, vp.anchorY)
            rotate(rotation, Offset.Zero)
            translate(t.tx, t.ty)
            scale(t.scale, t.scale, Offset.Zero)
        }) {
            // A pixel of overlap hides hairline seams between neighbouring tiles.
            drawImage(image = image, dstSize = IntSize(image.width + 1, image.height + 1), filterQuality = FilterQuality.Low)
        }
    }
    val corners = listOf(0f to 0f, vp.width to 0f, 0f to vp.height, vp.width to vp.height)
        .map { (sx, sy) -> MapMath.toWorld(cam, vp, sx, sy) }
    GoogleTiles.viewport(
        look,
        z,
        north = WebMercator.lat(corners.minOf { it.second }.coerceIn(0.0, 1.0)),
        south = WebMercator.lat(corners.maxOf { it.second }.coerceIn(0.0, 1.0)),
        east = WebMercator.lon(corners.maxOf { it.first }).coerceIn(-180.0, 180.0),
        west = WebMercator.lon(corners.minOf { it.first }).coerceIn(-180.0, 180.0),
    )
}

private fun goalCamera(target: MapTarget, state: MapState, size: IntSize, tileSize: Double): Camera {
    val fit = target.fit
    if (fit != null && fit.size >= 2) {
        val vp = Viewport(size.width.toFloat(), size.height.toFloat(), size.width / 2f, size.height * target.anchorY)
        MapMath.fitZoom(fit, vp, padding = 36f * (tileSize / 256.0).toFloat(), tileSize = tileSize)?.let { return it }
    }
    return Camera(
        x = WebMercator.x(target.center.lon),
        y = WebMercator.y(target.center.lat),
        zoom = target.zoom ?: state.zoom,
        bearing = target.bearing,
        tileSize = tileSize,
    )
}

private fun argb(c: Color): Long = c.toArgb().toLong() and 0xffffffffL

/** [MapCanvas] on a Compose DrawScope. Tile shapes are built into Paths once and kept. */
private class ComposeMapCanvas(
    private val scope: DrawScope,
    private val measurer: TextMeasurer,
    private val paths: HashMap<String, Path>,
    private val texts: HashMap<String, TextLayoutResult>,
) : MapCanvas {
    override val width: Float get() = scope.size.width
    override val height: Float get() = scope.size.height

    private fun build(parts: List<FloatArray>, close: Boolean): Path {
        val path = Path()
        path.fillType = PathFillType.EvenOdd
        for (p in parts) {
            if (p.size < 4) continue
            path.moveTo(p[0], p[1])
            var i = 2
            while (i + 1 < p.size) {
                path.lineTo(p[i], p[i + 1])
                i += 2
            }
            if (close) path.close()
        }
        return path
    }

    private fun stroke(width: Float, dashed: Boolean) = Stroke(
        width = width,
        cap = StrokeCap.Round,
        join = StrokeJoin.Round,
        pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(width * 3, width * 3), 0f) else null,
    )

    override fun tileShapes(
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
    ) {
        val path = paths.getOrPut(cacheKey) { build(parts, polygon) }
        scope.withTransform({
            translate(anchorX, anchorY)
            rotate(rotation, Offset.Zero)
            translate(t.tx, t.ty)
            scale(t.scale, t.scale, Offset.Zero)
        }) {
            if (polygon) {
                drawPath(path, Color(color), style = Fill)
            } else {
                drawPath(path, Color(color), style = stroke(strokeWidth / t.scale, dashed))
            }
        }
    }

    override fun polyline(points: FloatArray, color: Long, width: Float, dashed: Boolean) {
        if (points.size < 4) return
        scope.drawPath(build(listOf(points), close = false), Color(color), style = stroke(width, dashed))
    }

    override fun circle(x: Float, y: Float, radius: Float, color: Long, stroke: Float) {
        scope.drawCircle(
            color = Color(color),
            radius = radius,
            center = Offset(x, y),
            style = if (stroke > 0f) Stroke(width = stroke) else Fill,
        )
    }

    override fun polygon(points: FloatArray, color: Long) {
        if (points.size < 6) return
        scope.drawPath(build(listOf(points), close = true), Color(color), style = Fill)
    }

    private fun layout(text: String, size: Float): TextLayoutResult = texts.getOrPut("$size|$text") {
        val sp = with(scope) { size.toSp() }
        measurer.measure(text, TextStyle(fontSize = sp))
    }

    override fun textWidth(text: String, size: Float): Float = layout(text, size).size.width.toFloat()

    override fun text(text: String, x: Float, y: Float, angle: Float, size: Float, color: Long, halo: Long) {
        val l = layout(text, size)
        val topLeft = Offset(-l.size.width / 2f, -l.size.height / 2f)
        scope.withTransform({
            translate(x, y)
            rotate(angle, Offset.Zero)
        }) {
            drawText(l, color = Color(halo), topLeft = topLeft, drawStyle = Stroke(width = size * 0.28f, join = StrokeJoin.Round))
            // Fill has to be asked for: left out, Compose keeps the halo's thick outline on the
            // same text, which made every name and pin number bold and blurry.
            drawText(l, color = Color(color), topLeft = topLeft, drawStyle = Fill)
        }
    }
}
