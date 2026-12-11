package tool.door

import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tool.door.api.LatLon
import tool.door.api.Osm
import tool.door.api.PlaceInfo
import tool.door.api.SourceKind
import tool.door.geo.Geo
import tool.door.map.Camera
import tool.door.map.MapMath
import tool.door.map.Marker
import tool.door.map.MarkerKind
import tool.door.map.Poi
import tool.door.map.TileGeometry
import tool.door.map.TileKey
import tool.door.map.TilePlaces
import tool.door.map.Viewport
import tool.door.map.WebMercator

/** The Map screen's quick search from the map's own places, and picking result pins by tap. */
class MapSearchTest {
    // Union Square, Manhattan.
    private val center = LatLon(40.7359, -73.9911)
    private val extent = 4096

    /** The z14 tile under [p], and [p] in that tile's own units. */
    private fun at(p: LatLon): Triple<TileKey, Float, Float> {
        val n = 1 shl 14
        val wx = WebMercator.x(p.lon) * n
        val wy = WebMercator.y(p.lat) * n
        val key = TileKey(14, floor(wx).toInt(), floor(wy).toInt())
        return Triple(key, ((wx - key.x) * extent).toFloat(), ((wy - key.y) * extent).toFloat())
    }

    /** A spot [north] and [east] meters from the center. */
    private fun off(north: Double, east: Double) =
        LatLon(center.lat + north / 111_320.0, center.lon + east / (111_320.0 * kotlin.math.cos(center.lat * Math.PI / 180)))

    private fun tiles(vararg places: Pair<String, Pair<String, LatLon>>): List<Pair<TileKey, TileGeometry>> {
        val byKey = LinkedHashMap<TileKey, MutableList<Poi>>()
        for ((name, kindAt) in places) {
            val (kind, pos) = kindAt
            val (key, x, y) = at(pos)
            byKey.getOrPut(key) { ArrayList() } += Poi(name, kind, x, y, 50)
        }
        return byKey.map { (k, pois) -> k to TileGeometry(extent, emptyMap(), emptyList(), pois.take(1), places = pois) }
    }

    @Test
    fun tilesAroundASearchCoverItNearestFirst() {
        val keys = TilePlaces.keysAround(center, 800.0)
        assertTrue(keys.size in 1..4, "800 m needs at most four z14 tiles, got ${keys.size}")
        assertEquals(at(center).first, keys.first())
        assertTrue(keys.all { it.z == 14 })
    }

    @Test
    fun foodFindsRestaurantsFromTheTilesNearestFirst() {
        val near = off(100.0, 0.0)
        val nearer = off(0.0, 40.0)
        val tiles = tiles(
            "Far Diner" to ("restaurant" to off(0.0, 1_200.0)),
            "Corner Slice" to ("fast_food" to near),
            "Little Kitchen" to ("restaurant" to nearer),
            "Bean There" to ("cafe" to off(20.0, 20.0)),
            "Food Hall" to ("food_court" to off(-300.0, 0.0)),
        )
        // Places past 800 m and kinds that aren't food are left out.
        val found = TilePlaces.find("restaurants", center, 800.0, tiles, 30)
        assertEquals(listOf("Little Kitchen", "Corner Slice", "Food Hall"), found.map { it.name })
        assertEquals("Fast food", found[1].kind)
        assertTrue(Geo.distance(found[0].pos, nearer) < 1.0, "Positions come back from tile units")
        assertTrue(found.all { it.source == SourceKind.TRANSITOUS && it.phone == null })
    }

    @Test
    fun namesAndOddKindsSearchByWords() {
        val tiles = tiles(
            "Joe's Pizza" to ("restaurant" to off(50.0, 0.0)),
            "Pizza Suprema" to ("restaurant" to off(150.0, 0.0)),
            "Smile Dental" to ("dentist" to off(60.0, 60.0)),
        )
        assertEquals(listOf("Joe's Pizza", "Pizza Suprema"), TilePlaces.find("pizza", center, 800.0, tiles, 30).map { it.name })
        assertEquals(listOf("Smile Dental"), TilePlaces.find("dentist", center, 800.0, tiles, 30).map { it.name })
        assertTrue(TilePlaces.find("  ", center, 800.0, tiles, 30).isEmpty())
    }

    @Test
    fun placesRepeatedPastATileEdgeCountOnce() {
        val (key, x, y) = at(off(30.0, 0.0))
        // The same café, once in its own tile and once in the buffer of the tile to its east.
        val own = TileGeometry(extent, emptyMap(), emptyList(), places = listOf(Poi("Edge Café", "cafe", x, y, 1)))
        val east = TileKey(14, key.x + 1, key.y)
        val buffer = TileGeometry(extent, emptyMap(), emptyList(), places = listOf(Poi("Edge Café", "cafe", x - extent, y, 1)))
        val found = TilePlaces.find("coffee", center, 800.0, listOf(key to own, east to buffer), 30)
        assertEquals(1, found.size)
    }

    @Test
    fun twoOfAChainBothShowButOnePlaceMappedTwiceDoesNot() {
        val tiles = tiles(
            "Joe Coffee" to ("cafe" to off(100.0, 0.0)),
            "Joe Coffee" to ("cafe" to off(110.0, 5.0)),
            "Joe Coffee" to ("cafe" to off(-500.0, 0.0)),
        )
        assertEquals(2, TilePlaces.find("coffee", center, 800.0, tiles, 30).size)
    }

    @Test
    fun theSlowSearchFillsInWithoutRenumbering() {
        fun place(name: String, pos: LatLon, phone: String? = null, hours: String? = null, kind: String = "Restaurant") =
            PlaceInfo(name = name, kind = kind, address = null, pos = pos, source = SourceKind.TRANSITOUS, phone = phone, hours = hours)
        val shown = listOf(place("Little Kitchen", off(0.0, 40.0)), place("Corner Slice", off(100.0, 0.0)))
        val found = listOf(
            place("Far Diner", off(0.0, 1_200.0)),
            place("Corner Slice", off(110.0, 10.0), phone = "+1 212-555-0100", hours = "Mo-Su 11:00-23:00", kind = "Pizza fast food")
                .copy(address = "1 Example Street"),
            place("Side Street Grill", off(0.0, 900.0)),
        )
        val merged = Osm.merge(shown, found, center, 30)
        assertEquals(listOf("Little Kitchen", "Corner Slice", "Side Street Grill", "Far Diner"), merged.map { it.name })
        val slice = merged[1]
        assertEquals("+1 212-555-0100", slice.phone)
        assertEquals("Mo-Su 11:00-23:00", slice.hours)
        assertEquals("1 Example Street", slice.address)
        assertEquals("Pizza fast food", slice.kind)
        // The pin stays where the map put it.
        assertEquals(shown[1].pos, slice.pos)
        assertEquals(3, Osm.merge(shown, found, center, 3).size)
    }

    @Test
    fun aTapNearAPinPicksThatPinAndTheNearestWins() {
        val cam = Camera(WebMercator.x(center.lon), WebMercator.y(center.lat), 16.5, bearing = 0.0, tileSize = 256.0 * 2.6)
        val vp = Viewport(1080f, 1000f, 540f, 500f)
        val a = Marker(off(0.0, 40.0), MarkerKind.PLACE, label = "1", tag = 0)
        val b = Marker(off(0.0, 70.0), MarkerKind.PLACE, label = "2", tag = 1)
        val you = Marker(center, MarkerKind.YOU)
        val pins = listOf(a, b, you)
        val sa = MapMath.toScreen(cam, vp, a.pos)
        val reach = 44f * 2.6f
        // A miss of 30 dp still picks the pin.
        assertEquals(0, MapMath.pinAt(cam, vp, pins, sa[0], sa[1] + 30f * 2.6f, reach)?.tag)
        val sb = MapMath.toScreen(cam, vp, b.pos)
        assertEquals(1, MapMath.pinAt(cam, vp, pins, sb[0] + 5f, sb[1], reach)?.tag)
        // Far from every pin: nothing, and your own marker never counts.
        assertNull(MapMath.pinAt(cam, vp, pins, 540f, 500f + 200f * 2.6f, reach))
        val sy = MapMath.toScreen(cam, vp, you.pos)
        assertNull(MapMath.pinAt(cam, vp, listOf(you), sy[0], sy[1], reach))
    }

    @Test
    fun theAreaOnScreenIsWhatSearchThisAreaCovers() {
        val cam = Camera(WebMercator.x(center.lon), WebMercator.y(center.lat), 16.5, bearing = 0.0, tileSize = 256.0 * 2.6)
        val vp = Viewport(1080f, 1000f, 540f, 500f)
        val area = MapMath.area(cam, vp)
        assertTrue(Geo.distance(area.center, center) < 1.0)
        // About half a meter a pixel here: a 1080 × 1000 px map reaches about 360 m to its corners.
        assertTrue(area.radius in 300.0..420.0, "radius ${area.radius}")
        assertTrue(area.contains(off(200.0, 200.0)))
        assertTrue(!area.contains(off(400.0, 0.0)))
        assertTrue(area.contains(off(270.0, 0.0), pad = 0.1))
        assertTrue(area.south < center.lat && center.lat < area.north && area.west < center.lon && center.lon < area.east)
    }

    @Test
    fun searchThisAreaShowsOnlyOnceTheMapHasMovedEnough() {
        val vp = Viewport(1080f, 1000f, 540f, 500f)
        fun at(p: LatLon, zoom: Double) = MapMath.area(Camera(WebMercator.x(p.lon), WebMercator.y(p.lat), zoom, 0.0, 256.0 * 2.6), vp)
        val searched = at(center, 16.5)
        assertTrue(!at(off(30.0, 30.0), 16.5).differsFrom(searched), "A nudge isn't a new area")
        assertTrue(at(off(300.0, 0.0), 16.5).differsFrom(searched), "Panned a few blocks")
        assertTrue(at(center, 17.5).differsFrom(searched), "Zoomed in a step")
        assertTrue(at(center, 15.5).differsFrom(searched), "Zoomed out a step")
        assertTrue(!at(center, 16.7).differsFrom(searched), "A tiny pinch isn't")
    }

    @Test
    fun kindsAreTheSameForBothSearches() {
        assertEquals(setOf("restaurant", "fast_food", "food_court"), Osm.kindValues("Restaurants"))
        assertEquals(setOf("cafe"), Osm.kindValues("coffee"))
        assertNull(Osm.kindValues("joe's pizza"))
    }
}
