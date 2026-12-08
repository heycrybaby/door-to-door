package tool.door.map

import tool.door.api.LatLon

/**
 * Where the map should look while it follows: a point, the direction to put at the top, how far
 * down the screen the point sits (0.65 leaves room to see ahead), and a zoom, or [fit] to frame a
 * set of points instead. A null [zoom] keeps whatever zoom the person chose.
 */
data class MapTarget(
    val center: LatLon,
    val bearing: Double = 0.0,
    val anchorY: Float = 0.5f,
    val zoom: Double? = null,
    val fit: List<LatLon>? = null,
    /** How far the map leans back, in degrees, so the way ahead shows in perspective. */
    val tilt: Float = 0f,
)

/** One frame's worth of what the map shows. */
class MapScene(
    val target: MapTarget,
    val routes: List<RouteLine>,
    val markers: List<Marker>,
)
