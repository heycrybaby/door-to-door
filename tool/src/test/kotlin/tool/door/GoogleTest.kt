package tool.door

import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import tool.door.api.Google
import tool.door.api.GoogleParse
import tool.door.api.LatLon
import tool.door.api.Mode
import tool.door.api.Polyline
import tool.door.api.SourceKind
import tool.door.api.parseJsonObject
import tool.door.map.MapPalette
import tool.door.store.Quota
import tool.door.trip.Engine
import tool.door.trip.Instructions
import tool.door.trip.Progress
import tool.door.trip.Turn
import tool.door.trip.Views
import tool.door.ui.map.GoogleTiles

/** Fixtures follow the Routes API v2 computeRoutes and Places API (New) searchText responses. */
class GoogleTest {
    private fun line(vararg p: Pair<Double, Double>) = Polyline.encode(p.map { LatLon(it.first, it.second) }, 5)

    private val walk1 = line(40.71720 to -73.95800, 40.71780 to -73.95710)
    private val walk2 = line(40.71780 to -73.95710, 40.71730 to -73.95687)
    private val ride = line(40.71730 to -73.95687, 40.71406 to -73.95028, 40.71279 to -73.95142)
    private val walk3 = line(40.71279 to -73.95142, 40.71200 to -73.95000)

    val routesJson = """
    {
      "routes": [{
        "distanceMeters": 2200,
        "duration": "1080s",
        "legs": [{
          "steps": [
            {"distanceMeters": 95, "staticDuration": "70s", "travelMode": "WALK",
             "polyline": {"encodedPolyline": "$walk1"},
             "startLocation": {"latLng": {"latitude": 40.7172, "longitude": -73.958}},
             "endLocation": {"latLng": {"latitude": 40.7178, "longitude": -73.9571}},
             "navigationInstruction": {"maneuver": "DEPART", "instructions": "Head northeast on N 7th St"}},
            {"distanceMeters": 60, "staticDuration": "50s", "travelMode": "WALK",
             "polyline": {"encodedPolyline": "$walk2"},
             "startLocation": {"latLng": {"latitude": 40.7178, "longitude": -73.9571}},
             "endLocation": {"latLng": {"latitude": 40.7173, "longitude": -73.95687}},
             "navigationInstruction": {"maneuver": "TURN_RIGHT", "instructions": "Turn right onto Bedford Ave\nDestination will be on the left"}},
            {"distanceMeters": 1700, "staticDuration": "540s", "travelMode": "TRANSIT",
             "polyline": {"encodedPolyline": "$ride"},
             "startLocation": {"latLng": {"latitude": 40.7173, "longitude": -73.95687}},
             "endLocation": {"latLng": {"latitude": 40.71279, "longitude": -73.95142}},
             "navigationInstruction": {"instructions": "Subway towards Canarsie - Rockaway Pkwy"},
             "transitDetails": {
               "stopDetails": {
                 "arrivalStop": {"name": "Lorimer St", "location": {"latLng": {"latitude": 40.71406, "longitude": -73.95028}}},
                 "arrivalTime": "2026-12-08T13:24:00Z",
                 "departureStop": {"name": "Bedford Av", "location": {"latLng": {"latitude": 40.7173, "longitude": -73.95687}}},
                 "departureTime": "2026-12-08T13:15:00Z"
               },
               "headsign": "Canarsie - Rockaway Pkwy",
               "headway": "480s",
               "transitLine": {
                 "agencies": [{"name": "MTA New York City Transit", "uri": "http://www.mta.info/"}],
                 "name": "14 St-Canarsie Local",
                 "nameShort": "L",
                 "vehicle": {"name": {"text": "Subway"}, "type": "SUBWAY"}
               },
               "stopCount": 3
             }},
            {"distanceMeters": 160, "staticDuration": "130s", "travelMode": "WALK",
             "polyline": {"encodedPolyline": "$walk3"},
             "startLocation": {"latLng": {"latitude": 40.71279, "longitude": -73.95142}},
             "endLocation": {"latLng": {"latitude": 40.712, "longitude": -73.95}},
             "navigationInstruction": {"maneuver": "TURN_SLIGHT_LEFT", "instructions": "Slight left onto Metropolitan Ave"}}
          ]
        }]
      }]
    }
    """.trimIndent()

    private val requested = Instant.parse("2026-12-08T13:00:00Z")

    private fun parsed() = GoogleParse.routes(parseJsonObject(routesJson)!!, requested).single()

    @Test
    fun routeBecomesWalkRideWalk() {
        val it = parsed()
        assertEquals(SourceKind.GOOGLE, it.source)
        assertEquals(listOf(Mode.WALK, Mode.SUBWAY, Mode.WALK), it.legs.map { leg -> leg.mode })
        assertEquals(0, it.transfers)

        val ride = it.legs[1]
        assertEquals("L", ride.lineName)
        assertEquals("14 St-Canarsie Local", ride.routeLongName)
        assertEquals("Canarsie - Rockaway Pkwy", ride.headsign)
        assertEquals("MTA New York City Transit", ride.agencyName)
        assertEquals("Bedford Av", ride.from.name)
        assertEquals("Lorimer St", ride.to.name)
        assertEquals(Instant.parse("2026-12-08T13:15:00Z"), ride.departs)
        assertEquals(Instant.parse("2026-12-08T13:24:00Z"), ride.arrives)
        assertEquals(3, ride.stopCount)
        assertEquals(3, ride.rideStops)
        assertTrue(ride.stops.isEmpty())
        assertEquals(3, ride.path.size)
    }

    @Test
    fun walksAreTimedAroundTheRide() {
        val it = parsed()
        val first = it.legs[0]
        // 120 s of walking, reaching the stop two minutes before the 13:15 train.
        assertEquals(Instant.parse("2026-12-08T13:11:00Z"), first.start)
        assertEquals(Instant.parse("2026-12-08T13:13:00Z"), first.end)
        assertEquals("Bedford Av", first.to.name)
        assertEquals(155.0, first.distance)
        val last = it.legs[2]
        assertEquals(Instant.parse("2026-12-08T13:24:00Z"), last.start)
        assertEquals(Instant.parse("2026-12-08T13:26:10Z"), last.end)
        assertEquals("END", last.to.name)
        assertEquals(it.legs[0].start, it.start)
        assertEquals(last.end, it.end)
    }

    @Test
    fun walkNeverStartsBeforeTheTimeAskedFor() {
        val late = Instant.parse("2026-12-08T13:14:00Z")
        val it = GoogleParse.routes(parseJsonObject(routesJson)!!, late).single()
        assertEquals(late, it.legs[0].start)
    }

    @Test
    fun googleSentencesAndTurnsCarryThrough() {
        val steps = parsed().legs[0].steps
        assertEquals(listOf("DEPART", "RIGHT"), steps.map { it.direction })
        val right = Instructions.forStep(steps[1])
        assertEquals(Turn.RIGHT, right.turn)
        // Only the first line of Google's sentence is shown.
        assertEquals("Turn right onto Bedford Ave", right.text)
        assertEquals("SLIGHTLY_LEFT", parsed().legs[2].steps.single().direction)
    }

    @Test
    fun savedTripReadsBackTheSame() {
        val it = parsed()
        val again = GoogleParse.saved(parseJsonObject(it.raw!!)!!)
        assertNotNull(again)
        again!!
        assertEquals(it.legs.map { leg -> leg.start }, again.legs.map { leg -> leg.start })
        assertEquals(it.legs.map { leg -> leg.mode }, again.legs.map { leg -> leg.mode })
        assertEquals(SourceKind.GOOGLE, again.source)
    }

    @Test
    fun rideWithoutNamedStopsIsEstimatedByTheClock() {
        val it = parsed()
        val engine = Engine(it)
        val progress = Progress(legIndex = 1)
        val atStart = Views.ride(engine, progress, Instant.parse("2026-12-08T13:15:00Z"))!!
        assertTrue(atStart.estimated)
        assertEquals(3, atStart.stopsLeft)
        assertEquals("Lorimer St", atStart.nextStop.name)
        val third = Views.ride(engine, progress, Instant.parse("2026-12-08T13:18:30Z"))!!
        assertEquals(2, third.stopsLeft)
        val nearlyThere = Views.ride(engine, progress, Instant.parse("2026-12-08T13:23:00Z"))!!
        assertEquals(1, nearlyThere.stopsLeft)
        val after = Views.ride(engine, progress, Instant.parse("2026-12-08T13:30:00Z"))!!
        assertEquals(1, after.stopsLeft)
    }

    @Test
    fun placesBecomeMatches() {
        val json = """
        {"places": [
          {"id": "ChIJ123", "displayName": {"text": "Brooklyn Museum", "languageCode": "en"},
           "shortFormattedAddress": "200 Eastern Pkwy, Brooklyn",
           "formattedAddress": "200 Eastern Pkwy, Brooklyn, NY 11238, USA",
           "location": {"latitude": 40.6712, "longitude": -73.9636},
           "primaryTypeDisplayName": {"text": "Art museum", "languageCode": "en"}},
          {"id": "ChIJ456", "formattedAddress": "1 Main St, Brooklyn, NY 11201, USA",
           "shortFormattedAddress": "1 Main St, Brooklyn",
           "location": {"latitude": 40.7033, "longitude": -73.9903}},
          {"id": "nowhere", "displayName": {"text": "No location"}}
        ]}
        """.trimIndent()
        val matches = GoogleParse.places(parseJsonObject(json)!!)
        assertEquals(2, matches.size)
        val museum = matches[0]
        assertEquals("Brooklyn Museum", museum.name)
        assertEquals("ChIJ123", museum.id)
        assertEquals("Art museum · 200 Eastern Pkwy, Brooklyn", museum.detail)
        assertEquals(LatLon(40.6712, -73.9636), museum.pos)
        assertEquals("1 Main St, Brooklyn", matches[1].name)
        assertEquals("", matches[1].detail)
    }

    @Test
    fun errorMessagesAreReadOut() {
        val body = """{"error": {"code": 403, "message": "Map Tiles API has not been used in project 1 before or it is disabled.", "status": "PERMISSION_DENIED"}}"""
        assertEquals("Map Tiles API has not been used in project 1 before or it is disabled.", GoogleParse.errorMessage(body))
        assertNull(GoogleParse.errorMessage("<html>Bad gateway</html>"))
    }

    @Test
    fun sameRideMatchesLineAndStop() {
        val leg = parsed().legs[1]
        val sameNearby = leg.copy(from = leg.from.copy(pos = LatLon(40.7174, -73.9569)))
        assertTrue(Google.sameRide(leg, sameNearby))
        assertFalse(Google.sameRide(leg, leg.copy(lineName = "G", routeLongName = "Crosstown")))
        assertFalse(Google.sameRide(leg, leg.copy(from = leg.from.copy(name = "1 Av", pos = LatLon(40.7307, -73.9817)))))
    }

    @Test
    fun quotaCountsCapsAndSurvivesRestart() {
        val dir = Files.createTempDirectory("quota").toFile()
        Quota.init(dir)
        repeat(3) { assertTrue(Quota.take("test-a", 3)) }
        assertFalse(Quota.take("test-a", 3))
        assertEquals(3, Quota.used("test-a"))
        assertEquals(0, Quota.used("test-b"))
        // A new run the same day picks the count up again.
        File(dir, "quota.json").writeText("""{"day":"${LocalDate.now()}","counts":{"test-a":2}}""")
        Quota.init(dir)
        assertEquals(2, Quota.used("test-a"))
        // A new day starts from zero.
        File(dir, "quota.json").writeText("""{"day":"2000-01-01","counts":{"test-a":99}}""")
        Quota.init(dir)
        assertEquals(0, Quota.used("test-a"))
        dir.deleteRecursively()
    }

    @Test
    fun mapStyleIsGreyAndFollowsTheTheme() {
        val light = GoogleTiles.look(MapPalette.from(0xffffffffL, 0xff000000L))
        val dark = GoogleTiles.look(MapPalette.from(0xff000000L, 0xffffffffL))
        assertTrue(light.id != dark.id)
        assertEquals(light.id, GoogleTiles.look(MapPalette.from(0xffffffffL, 0xff000000L)).id)
        val rules = light.styles.map { it.jsonObject }
        val first = rules.first()["stylers"]!!.jsonArray.single().jsonObject
        assertEquals("-100", first["saturation"]!!.jsonPrimitive.content)
        val colors = rules.flatMap { r -> r["stylers"]!!.jsonArray.mapNotNull { s -> (s as JsonObject)["color"]?.jsonPrimitive?.content } }
        assertTrue(colors.isNotEmpty())
        assertTrue(colors.all { Regex("#[0-9a-f]{6}").matches(it) }, colors.toString())
        assertTrue(colors.all { c -> c.substring(1, 3) == c.substring(3, 5) && c.substring(3, 5) == c.substring(5, 7) }, "greys only: $colors")
        assertTrue("#ffffff" in colors)
        val features = rules.mapNotNull { it["featureType"]?.jsonPrimitive?.content }.toSet()
        assertTrue(setOf("road", "water", "transit.line", "poi").all { it in features })
    }

    @Test
    fun aMapThatTurnsHasNoWordsPaintedIn() {
        val p = MapPalette.from(0xffffffffL, 0xff000000L)
        val named = GoogleTiles.look(p)
        val bare = GoogleTiles.look(p, names = false)
        // A different look, cached apart from the named one.
        assertTrue(named.id != bare.id)
        // The last rule wins: every label off.
        val last = bare.styles.last().jsonObject
        assertEquals(null, last["featureType"])
        assertEquals("labels", last["elementType"]!!.jsonPrimitive.content)
        assertEquals("off", last["stylers"]!!.jsonArray.single().jsonObject["visibility"]!!.jsonPrimitive.content)
        assertTrue(named.styles.none { r -> r.jsonObject["featureType"] == null && r.jsonObject["elementType"]?.jsonPrimitive?.content == "labels" })
    }
}
