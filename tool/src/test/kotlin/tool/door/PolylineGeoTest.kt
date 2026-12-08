package tool.door

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import tool.door.api.LatLon
import tool.door.api.Polyline
import tool.door.geo.Geo
import tool.door.map.Camera
import tool.door.map.MapMath
import tool.door.map.Viewport
import tool.door.map.WebMercator

class PolylineGeoTest {
    private fun near(a: Double, b: Double, tol: Double) = assertTrue(abs(a - b) <= tol, "expected $a ≈ $b")

    @Test
    fun decodesGooglesExampleAtPrecision5() {
        val points = Polyline.decode("_p~iF~ps|U_ulLnnqC_mqNvxq`@", 5)
        assertEquals(3, points.size)
        near(points[0].lat, 38.5, 1e-9)
        near(points[0].lon, -120.2, 1e-9)
        near(points[2].lat, 43.252, 1e-9)
        near(points[2].lon, -126.453, 1e-9)
    }

    @Test
    fun decodesPrecision6And7LikeTheReferenceEncoder() {
        // Reference strings from the Python "polyline" package.
        for ((encoded, precision) in listOf("ap~slAhxfalCe^anA" to 6, "sizpgWb|luak@{vHsuW" to 7)) {
            val p = Polyline.decode(encoded, precision)
            assertEquals(2, p.size, "precision $precision")
            near(p[0].lat, 40.714001, 1e-6)
            near(p[0].lon, -73.961365, 1e-6)
            near(p[1].lat, 40.7145, 1e-6)
            near(p[1].lon, -73.9601, 1e-6)
        }
    }

    @Test
    fun encodeRoundTripsAndDamageIsSurvived() {
        val pts = listOf(LatLon(40.70, -73.99), LatLon(40.7012345, -73.98765), LatLon(-33.9, 151.2))
        val back = Polyline.decode(Polyline.encode(pts, 6), 6)
        assertEquals(3, back.size)
        pts.zip(back).forEach { (a, b) -> near(a.lat, b.lat, 1e-6); near(a.lon, b.lon, 1e-6) }
        // A cut-off string keeps the whole points before the cut.
        val cut = Polyline.decode("_p~iF~ps|U_ulLnn", 5)
        assertEquals(1, cut.size)
        assertEquals(0, Polyline.decode("", 6).size)
    }

    @Test
    fun distanceBearingAndCompass() {
        near(Geo.distance(LatLon(40.0, -74.0), LatLon(41.0, -74.0)), 111_195.0, 50.0)
        near(Geo.bearing(LatLon(40.0, -74.0), LatLon(41.0, -74.0)), 0.0, 1e-6)
        near(Geo.bearing(LatLon(40.0, -74.0), LatLon(40.0, -73.0)), 89.68, 0.05)
        assertEquals("east", Geo.compass(89.7))
        assertEquals("northwest", Geo.compass(-40.0))
        near(Geo.turn(350.0, 10.0), 20.0, 1e-9)
        near(Geo.turn(10.0, 350.0), -20.0, 1e-9)
    }

    @Test
    fun projectsOntoAPathAndWalksAlongIt() {
        // Two blocks: 200 m north, then 100 m east (roughly, in Brooklyn).
        val a = LatLon(40.7000, -73.9500)
        val b = LatLon(40.7018, -73.9500)
        val c = LatLon(40.7018, -73.94882)
        val path = listOf(a, b, c)
        val cum = Geo.cumulative(path)
        near(cum[1], 200.2, 1.0)
        near(cum[2], cum[1] + 99.5, 1.5)
        val p = Geo.project(path, cum, LatLon(40.7009, -73.9502), )!!
        near(p.along, 100.1, 1.0)
        near(p.offset, 16.9, 1.0)
        assertEquals(0, p.segment)
        val mid = Geo.pointAt(path, cum, cum[1] + 50)
        near(mid.lat, 40.7018, 1e-6)
        near(Geo.bearingAt(path, cum, 10.0)!!, 0.0, 0.5)
        near(Geo.bearingAt(path, cum, cum[1] + 20)!!, 90.0, 1.0)
        val slice = Geo.slice(path, cum, 50.0, cum[1] + 10)
        assertEquals(3, slice.size)
    }

    @Test
    fun cameraMathRoundTrips() {
        val p = LatLon(40.7128, -74.0060)
        near(WebMercator.lat(WebMercator.y(p.lat)), p.lat, 1e-9)
        near(WebMercator.lon(WebMercator.x(p.lon)), p.lon, 1e-9)
        val vp = Viewport(360f, 200f, 180f, 130f)
        for (bearing in listOf(0.0, 37.0, 90.0, 213.0)) {
            val cam = Camera.at(p, 17.0, bearing)
            val s = MapMath.toScreen(cam, vp, LatLon(40.7135, -74.0050))
            val (wx, wy) = MapMath.toWorld(cam, vp, s[0], s[1])
            near(WebMercator.lat(wy), 40.7135, 1e-7)
            near(WebMercator.lon(wx), -74.0050, 1e-7)
        }
        // Heading east: a point due east of the camera sits straight above it.
        val east = MapMath.toScreen(Camera.at(p, 17.0, 90.0), vp, LatLon(p.lat, p.lon + 0.001))
        near(east[0].toDouble(), 180.0, 0.5)
        assertTrue(east[1] < 130f)
        // Dragging the map right moves the camera west.
        val panned = MapMath.pan(Camera.at(p, 17.0, 0.0), 100f, 0f)
        assertTrue(WebMercator.lon(panned.x) < p.lon)
        val tiles = MapMath.visibleTiles(Camera.at(p, 17.0, 30.0), vp, 14)
        assertTrue(tiles.isNotEmpty() && tiles.size <= 4, "tiles: $tiles")
        val fit = MapMath.fitZoom(listOf(LatLon(40.70, -73.99), LatLon(40.75, -73.95)), vp, 20f)!!
        assertTrue(fit.zoom in 11.0..14.0, "zoom ${fit.zoom}")
    }
}
