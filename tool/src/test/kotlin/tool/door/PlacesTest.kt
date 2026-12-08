package tool.door

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tool.door.api.GoogleParse
import tool.door.api.LatLon
import tool.door.api.Osm
import tool.door.api.SourceKind
import tool.door.api.parseJsonObject
import tool.door.map.MapPalette
import tool.door.ui.map.GoogleTiles

/** Fixtures follow Overpass's JSON output and Places API (New) searchText with photos. */
class PlacesTest {
    private val overpass = """
    {"elements": [
      {"type": "node", "id": 1, "lat": 40.7061, "lon": -73.9229,
       "tags": {"name": "Sey Coffee", "amenity": "cafe", "addr:housenumber": "18", "addr:street": "Grattan Street",
                "phone": "+1 347-871-1611", "opening_hours": "Mo-Su 08:00-17:00"}},
      {"type": "way", "id": 2, "center": {"lat": 40.7065, "lon": -73.9240},
       "tags": {"name": "Roberta's", "amenity": "restaurant", "cuisine": "pizza", "contact:phone": "+1 718-417-1118;+1 718-000-0000"}},
      {"type": "node", "id": 3, "lat": 40.7070, "lon": -73.9250, "tags": {"amenity": "bench"}},
      {"type": "node", "id": 4, "lat": 40.7061, "lon": -73.9229,
       "tags": {"name": "Sey Coffee", "amenity": "cafe"}}
    ]}
    """.trimIndent()

    @Test
    fun overpassPlacesKeepPhoneHoursAndAddress() {
        val places = Osm.parse(parseJsonObject(overpass)!!)
        assertEquals(2, places.size)
        val sey = places[0]
        assertEquals("Sey Coffee", sey.name)
        assertEquals("Cafe", sey.kind)
        assertEquals("18 Grattan Street", sey.address)
        assertEquals("+1 347-871-1611", sey.phone)
        assertEquals("Mo-Su 08:00-17:00", sey.hours)
        val pizza = places[1]
        assertEquals("Pizza restaurant", pizza.kind)
        assertEquals("+1 718-417-1118", pizza.phone)
        assertEquals(LatLon(40.7065, -73.9240), pizza.pos)
    }

    @Test
    fun namesMatchLooselyAndOnlyNearby() {
        val places = Osm.parse(parseJsonObject(overpass)!!)
        val here = LatLon(40.7062, -73.9230)
        assertEquals("Sey Coffee", Osm.match("SEY Coffee", here, places)?.name)
        assertEquals("Roberta's", Osm.match("Roberta’s Pizza", LatLon(40.7066, -73.9241), places)?.name)
        assertNull(Osm.match("Blue Bottle Coffee", here, places))
        // Same name, but far away: not the same place.
        assertNull(Osm.match("Sey Coffee", LatLon(40.7200, -73.9500), places))
    }

    @Test
    fun googlePlacesCarryTheirPhoto() {
        val json = """
        {"places": [{"id": "ChIJ1", "displayName": {"text": "Sey Coffee"},
          "shortFormattedAddress": "18 Grattan St, Brooklyn",
          "location": {"latitude": 40.7061, "longitude": -73.9229},
          "primaryTypeDisplayName": {"text": "Coffee shop"},
          "photos": [{"name": "places/ChIJ1/photos/AbC", "widthPx": 4032, "heightPx": 3024,
                      "authorAttributions": [{"displayName": "Jamie R", "uri": "https://maps.google.com/x"}]}]}]}
        """.trimIndent()
        val p = GoogleParse.placeInfos(parseJsonObject(json)!!).single()
        assertEquals("Coffee shop", p.kind)
        assertEquals("18 Grattan St, Brooklyn", p.address)
        assertEquals(SourceKind.GOOGLE, p.source)
        assertEquals("places/ChIJ1/photos/AbC", p.photo?.name)
        assertEquals("Jamie R", p.photo?.author)
    }

    @Test
    fun browsingGoogleShowsItsPlacesWhileTripsHideThem() {
        val palette = MapPalette.from(0xffffffffL, 0xff000000L)
        fun hidesPoi(look: GoogleTiles.Look) = look.styles.toString().contains("\"featureType\":\"poi\",\"elementType\":\"labels\",\"stylers\":[{\"visibility\":\"off\"}]")
        assertTrue(hidesPoi(GoogleTiles.look(palette)))
        assertTrue(!hidesPoi(GoogleTiles.look(palette, places = true)))
        assertTrue(GoogleTiles.look(palette).id != GoogleTiles.look(palette, places = true).id)
    }
}
