package tool.door

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tool.door.api.LatLon
import tool.door.api.Mode
import tool.door.api.Parse
import tool.door.api.Polyline
import tool.door.api.parseJsonArray
import tool.door.api.parseJsonObject

/** Fixtures follow the MOTIS 2.11 OpenAPI schema that Transitous serves. */
class ParseTest {
    private val walkLine = Polyline.encode(listOf(LatLon(40.7172, -73.9580), LatLon(40.7178, -73.9571)), 6)
    private val subwayLine = Polyline.encode(
        listOf(LatLon(40.717304, -73.956872), LatLon(40.714063, -73.950275), LatLon(40.712792, -73.951418)), 6,
    )

    val planJson = """
    {
      "requestParameters": {}, "debugOutput": {},
      "from": {"name": "START", "lat": 40.7172, "lon": -73.958, "level": 0, "vertexType": "NORMAL"},
      "to": {"name": "END", "lat": 40.6866, "lon": -73.9776, "level": 0, "vertexType": "NORMAL"},
      "direct": [],
      "itineraries": [{
        "duration": 1920, "startTime": "2026-12-07T23:10:00Z", "endTime": "2026-12-07T23:42:00Z",
        "transfers": 1, "id": "abc",
        "legs": [
          {"mode": "WALK", "startTime": "2026-12-07T23:10:00Z", "endTime": "2026-12-07T23:15:00Z",
           "scheduledStartTime": "2026-12-07T23:10:00Z", "scheduledEndTime": "2026-12-07T23:15:00Z",
           "realTime": false, "scheduled": true, "duration": 300, "distance": 312.5,
           "from": {"name": "START", "lat": 40.7172, "lon": -73.958, "vertexType": "NORMAL"},
           "to": {"name": "Bedford Av", "stopId": "MTA_L08N", "parentId": "MTA_L08", "lat": 40.717304, "lon": -73.956872,
                  "vertexType": "TRANSIT", "departure": "2026-12-07T23:16:00Z", "scheduledDeparture": "2026-12-07T23:15:00Z"},
           "legGeometry": {"points": "$walkLine", "precision": 6, "length": 2},
           "steps": [
             {"relativeDirection": "DEPART", "distance": 100.0, "fromLevel": 0, "toLevel": 0, "streetName": "N 7th St",
              "exit": "", "stayOn": false, "area": false, "polyline": {"points": "$walkLine", "precision": 6, "length": 2}},
             {"relativeDirection": "LEFT", "distance": 212.5, "fromLevel": 0, "toLevel": 0, "streetName": "Bedford Ave",
              "exit": "", "stayOn": false, "area": false, "polyline": {"points": "$walkLine", "precision": 6, "length": 2}}
           ]},
          {"mode": "SUBWAY", "startTime": "2026-12-07T23:16:00Z", "endTime": "2026-12-07T23:18:30Z",
           "scheduledStartTime": "2026-12-07T23:15:00Z", "scheduledEndTime": "2026-12-07T23:17:30Z",
           "realTime": true, "scheduled": true, "duration": 150,
           "headsign": "Canarsie - Rockaway Pkwy", "routeShortName": "L", "displayName": "L", "tripId": "20261207_L_1",
           "routeId": "L", "directionId": "1", "agencyName": "MTA New York City Transit",
           "tripTo": {"name": "Canarsie-Rockaway Pkwy", "lat": 40.6, "lon": -73.9},
           "from": {"name": "Bedford Av", "stopId": "MTA_L08S", "lat": 40.717304, "lon": -73.956872,
                    "departure": "2026-12-07T23:16:00Z", "scheduledDeparture": "2026-12-07T23:15:00Z",
                    "departureTimestampReason": "PREDICTED"},
           "to": {"name": "Lorimer St", "stopId": "MTA_L10S", "lat": 40.714063, "lon": -73.950275,
                  "arrival": "2026-12-07T23:18:30Z", "scheduledArrival": "2026-12-07T23:17:30Z",
                  "arrivalTimestampReason": "PROPAGATED",
                  "alerts": [{"headerText": "L trains run every 12 minutes", "descriptionText": "Planned work.", "effect": "REDUCED_SERVICE"}]},
           "intermediateStops": [],
           "legGeometry": {"points": "$subwayLine", "precision": 6, "length": 3}}
        ]
      }],
      "previousPageCursor": "PREV", "nextPageCursor": "NEXT"
    }
    """.trimIndent()

    @Test
    fun readsAPlanWithStepsLiveTimesAndAlerts() {
        val plan = Parse.plan(parseJsonObject(planJson)!!)
        assertEquals(1, plan.itineraries.size)
        assertEquals("PREV", plan.earlierCursor)
        assertEquals("NEXT", plan.laterCursor)
        assertNull(plan.walkOnly)
        val it = plan.itineraries[0]
        assertEquals(1, it.transfers)
        assertEquals(Instant.parse("2026-12-07T23:42:00Z"), it.end)
        val walk = it.legs[0]
        assertEquals(Mode.WALK, walk.mode)
        assertEquals(2, walk.steps.size)
        assertEquals("LEFT", walk.steps[1].direction)
        assertEquals("Bedford Ave", walk.steps[1].street)
        assertEquals(2, walk.path.size)
        assertNull(walk.lineName)
        val ride = it.legs[1]
        assertEquals(Mode.SUBWAY, ride.mode)
        assertEquals("L", ride.lineName)
        assertEquals("Canarsie - Rockaway Pkwy", ride.toward)
        assertTrue(ride.from.liveDeparture)
        assertTrue(ride.to.liveArrival)
        assertEquals(Instant.parse("2026-12-07T23:18:30Z"), ride.arrives)
        assertEquals(1, ride.allAlerts.size)
        assertEquals("L trains run every 12 minutes", ride.allAlerts[0].header)
        assertEquals(3, ride.path.size)
        assertTrue(it.hasLiveData)
        assertTrue(it.raw.contains("\"tripId\":\"20261207_L_1\""))
        // What gets saved reads back the same.
        val again = Parse.itinerary(parseJsonObject(it.raw)!!)!!
        assertEquals(it.legs.size, again.legs.size)
        assertEquals(it.legs[1].tripId, again.legs[1].tripId)
    }

    @Test
    fun readsGeocoderMatches() {
        val json = """
        [{"type": "PLACE", "name": "BAM Howard Gilman Opera House", "id": "node/1", "lat": 40.6863, "lon": -73.9776,
          "tokens": [[0, 3]], "street": "Lafayette Avenue", "houseNumber": "30", "score": 1.2,
          "areas": [{"name": "Brooklyn", "adminLevel": 6, "matched": false, "default": true},
                    {"name": "Fort Greene", "adminLevel": 10, "matched": false, "unique": true}]},
         {"type": "ADDRESS", "name": "Lafayette Avenue", "id": "a/2", "lat": 40.68, "lon": -73.97, "tokens": [],
          "street": "Lafayette Avenue", "houseNumber": "651", "score": 1, "areas": [{"name": "Brooklyn", "adminLevel": 6, "matched": false, "default": true}]},
         {"type": "STOP", "name": "Lafayette Av", "id": "MTA_A43", "lat": 40.686113, "lon": -73.973946, "tokens": [], "score": 1,
          "modes": ["SUBWAY"], "areas": []},
         {"type": "PLACE", "name": "", "id": "x", "lat": 1, "lon": 2, "tokens": [], "areas": [], "score": 0}]
        """.trimIndent()
        val m = Parse.matches(parseJsonArray(json)!!)
        assertEquals(3, m.size)
        assertEquals("30 Lafayette Avenue, Fort Greene, Brooklyn", m[0].detail)
        assertEquals("651 Lafayette Avenue", m[1].name)
        assertEquals("Brooklyn", m[1].detail)
        assertEquals("Subway station", m[2].detail)
        assertEquals("MTA_A43", m[2].id)
    }

    @Test
    fun readsDeparturesAndBadInputQuietly() {
        val json = """
        {"stopTimes": [
          {"place": {"name": "Metropolitan Av", "stopId": "MTA_G29S", "lat": 40.71, "lon": -73.95,
                     "departure": "2026-12-07T23:32:00Z", "scheduledDeparture": "2026-12-07T23:31:00Z"},
           "mode": "SUBWAY", "realTime": true, "headsign": "Church Av", "tripId": "G1", "routeId": "G", "directionId": "1",
           "routeShortName": "G", "cancelled": false, "tripCancelled": false},
          {"place": {"name": "x"}, "mode": "BUS"}
        ], "place": {"name": "Metropolitan Av", "lat": 40.71, "lon": -73.95}, "previousPageCursor": "", "nextPageCursor": ""}
        """.trimIndent()
        val d = Parse.departures(parseJsonObject(json)!!)
        assertEquals(1, d.size)
        assertEquals("G", d[0].lineName)
        assertEquals(Instant.parse("2026-12-07T23:32:00Z"), d[0].time)
        assertTrue(d[0].live)
        assertNull(Parse.itinerary(parseJsonObject("{\"legs\": []}")!!))
        assertNull(parseJsonObject("not json"))
        assertNotNull(Parse.instant("2026-12-07T18:00:00-05:00"))
        assertNull(Parse.instant("yesterday"))
        assertEquals(Mode.RAIL, Mode.parse("REGIONAL_RAIL"))
        assertEquals(Mode.SUBWAY, Mode.parse("METRO"))
        assertEquals(Mode.TRANSIT, Mode.parse("SOMETHING_NEW"))
    }
}
