package tool.door

import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tool.door.api.GtfsRt
import tool.door.api.Itinerary
import tool.door.api.LatLon
import tool.door.api.Leg
import tool.door.api.Mode
import tool.door.api.MtaSubway
import tool.door.api.RtStatus
import tool.door.api.RtStopTime
import tool.door.api.RtTrain
import tool.door.api.RtVehicle
import tool.door.map.MarkerKind
import tool.door.store.Place
import tool.door.trip.Engine
import tool.door.trip.Fix
import tool.door.trip.LiveMerge
import tool.door.trip.Phase
import tool.door.trip.Progress
import tool.door.trip.RideLine
import tool.door.trip.TrainLive
import tool.door.trip.TrainTracker
import tool.door.trip.TripScene
import tool.door.trip.TripState
import tool.door.trip.Views

/** Following the train you're on from the NYC subway's own feed. */
class TrainTest {
    private val T = Instant.parse("2026-12-09T12:00:00Z")
    private fun t(s: Long): Instant = T.plusSeconds(s)

    /** Made with the official GTFS-realtime bindings (see the commit): two L trains sharing a trip ID, an alert, a southbound train. */
    private val feedBytes = Base64.getDecoder().decode(
        "CgsKAzEuMBjAheXYBhKFAQoGMDAwMDAxGnsKMQoLMDcyMjUwX0wuLk4aCDIwMjYxMjA5KgFMyj4UChAwTCAxMjAyKyBSUFkvOEFWEAESFhIGEJqG5dgGGgYQrobl2AYiBEwxMU4SFhIGEPSG5dgGGgYQiIfl2AYiBEwxME4SFhIGEOyH5dgGGgYQgIjl2AYiBEwwOE4STQoGMDAwMDAyIkMKMQoLMDcyMjUwX0wuLk4aCDIwMjYxMjA5KgFMyj4UChAwTCAxMjAyKyBSUFkvOEFWEAEYDCABKLGF5dgGOgRMMTJOEl0KBjAwMDAwMxpTCjEKCzA3MjI1MF9MLi5OGggyMDI2MTIwOSoBTMo+FAoQMEwgMTIwMisgTVlSLzhBVhABEg4SBhD8heXYBiIETDA2ThIOEgYQ1obl2AYiBEwwNU4SSQoGMDAwMDA0Ij8KMQoLMDcyMjUwX0wuLk4aCDIwMjYxMjA5KgFMyj4UChAwTCAxMjAyKyBNWVIvOEFWEAEou4Xl2AY6BEwwNk4SFgoGYWxlcnQxKgxSCgoICgZEZWxheXMSQAoGMDAwMDA1GjYKGgoLMDcxOTAwX0wuLlMaCDIwMjYxMjA5KgFMEg4SBhDeheXYBiIETDA4UxIIIgRMMTBTKAE=",
    )

    private val p0 = LatLon(40.7070, -73.9400)
    private val p1 = LatLon(40.7070, -73.9300)
    private val p2 = LatLon(40.7070, -73.9200)
    private val p3 = LatLon(40.7070, -73.9100)

    private fun stop(code: String, name: String, pos: LatLon, arr: Instant?, dep: Instant?) =
        TestTrips.stop(name, pos, "us-ny-MTA-NYCSubway_$code", arr, dep, live = true)

    /** A northbound L from Montrose Av to Lorimer St, with the times the feed above predicts. */
    private fun ride(): Leg = Leg(
        mode = Mode.SUBWAY,
        from = stop("L12N", "Montrose Av", p0, null, t(0)),
        to = stop("L08N", "Lorimer St", p3, t(300), null),
        start = t(0), end = t(300), scheduledStart = t(0), scheduledEnd = t(300),
        realTime = true, cancelled = false, distance = null, headsign = "8 Av", lineName = "L",
        routeLongName = null,
        tripId = "20261209_12:04_us-ny-MTA-NYCSubway_AFA25GEN-L047-Weekday-00_072250_L..N01R",
        routeId = "us-ny-MTA-NYCSubway_L", directionId = "0", agencyName = "MTA New York City Transit",
        tripEnd = "8 Av", interline = false,
        stops = listOf(
            stop("L11N", "Grand St", p1, t(90), t(110)),
            stop("L10N", "Graham Av", p2, t(180), t(200)),
        ),
        path = listOf(p0, p1, p2, p3), steps = emptyList(), alerts = emptyList(),
    )

    private fun train(status: RtStatus, stopId: String, stamp: Instant, vararg ahead: Pair<String, Instant>) = RtTrain(
        entityId = "1", tripId = "072250_L..N", routeId = "L", startDate = "20261209", trainId = null,
        stopTimes = ahead.map { (id, at) -> RtStopTime(id, at, at.plusSeconds(20)) },
        vehicle = RtVehicle(status, stopId, null, stamp),
    )

    private fun live(train: RtTrain, at: Instant, departed: Map<Int, Instant> = emptyMap()) =
        TrainLive(ride().tripId!!, train, at, departed)

    @Test
    fun readsTheFeed() {
        val feed = GtfsRt.parse(feedBytes)
        assertEquals(T, feed.timestamp)
        assertEquals(3, feed.trains.size)
        val a = feed.trains[0]
        assertEquals("072250_L..N", a.tripId)
        assertEquals("0L 1202+ RPY/8AV", a.trainId)
        assertEquals(listOf("L11N", "L10N", "L08N"), a.stopTimes.map { it.stopId })
        assertEquals(t(90), a.stopTimes[0].arrival)
        assertEquals(RtStatus.STOPPED_AT, a.vehicle!!.status)
        assertEquals("L12N", a.vehicle!!.stopId)
        // Same trip ID, other train: its own position, paired by order.
        val b = feed.trains[1]
        assertEquals("0L 1202+ MYR/8AV", b.trainId)
        assertEquals(RtStatus.IN_TRANSIT_TO, b.vehicle!!.status)
        assertEquals("L06N", b.vehicle!!.stopId)
        // A skipped stop has no prediction.
        assertEquals(listOf("L08S"), feed.trains[2].stopTimes.map { it.stopId })
    }

    @Test
    fun findsTheTrainForTheRide() {
        val leg = ride()
        assertEquals(MtaSubway.TrainKey("072250", "L", 'N'), MtaSubway.key(leg.tripId))
        assertEquals(MtaSubway.TrainKey("103550", "7", 'S'), MtaSubway.key("103550_7..S"))
        assertEquals(MtaSubway.TrainKey("060000", "GS", 'N'), MtaSubway.key("060000_GS.N"))
        assertEquals(listOf("nyct%2Fgtfs-l"), MtaSubway.feedsFor("L"))
        assertTrue(MtaSubway.covers(leg))
        assertFalse(MtaSubway.covers(TestTrips.itinerary().legs[1]))
        assertEquals("L12N", MtaSubway.stopCode(leg.from))
        assertTrue(MtaSubway.sameStop("L12N", "L12"))
        assertFalse(MtaSubway.sameStop("L12N", "L12S"))
        // Two trains share the trip ID; the one whose predictions fit this ride is ours.
        val found = MtaSubway.find(GtfsRt.parse(feedBytes), leg)!!
        assertEquals("0L 1202+ RPY/8AV", found.trainId)
        // Another day's trip with the same ID isn't.
        assertNull(MtaSubway.find(GtfsRt.parse(feedBytes), leg.copy(tripId = "20261210_12:04_x_072250_L..N01R")))
    }

    @Test
    fun placesTheTrainFromTheFeed() {
        val leg = ride()
        val line = RideLine.of(leg)!!
        // Standing at Grand St, whatever the timetable says.
        val standing = TrainTracker.locate(leg, live(train(RtStatus.STOPPED_AT, "L11N", t(85), "L10N" to t(180)), t(150)), t(150))!!
        assertEquals(1, standing.atStop)
        assertEquals(p1, standing.pos)
        // Left Grand St at 120 s, due at Graham Av at 200 s: halfway at 160 s.
        val moving = live(train(RtStatus.IN_TRANSIT_TO, "L10N", t(120), "L10N" to t(200)), t(160), mapOf(1 to t(120)))
        val half = TrainTracker.locate(leg, moving, t(160))!!
        assertNull(half.atStop)
        assertEquals(2, half.next)
        val mid = (line.stopAlong[1] + line.stopAlong[2]) / 2
        assertTrue(kotlin.math.abs(half.along - mid) < 1.0, "halfway, was ${half.along} not $mid")
        // Held in the tunnel past its predicted arrival: it waits short of the platform.
        val held = TrainTracker.locate(leg, moving, t(400))!!
        assertTrue(held.along < line.stopAlong[2] - 50.0)
        assertTrue(held.along > line.stopAlong[1] + 0.9 * (line.stopAlong[2] - line.stopAlong[1]) - 1.0)
        // Past the ride's stops altogether: nothing to place.
        assertNull(TrainTracker.locate(leg, live(train(RtStatus.STOPPED_AT, "L03N", t(500)), t(500)), t(500)))
    }

    @Test
    fun notesWhenTheTrainPullsOut() {
        val leg = ride()
        val before = TrainTracker.observe(null, train(RtStatus.STOPPED_AT, "L11N", t(95), "L10N" to t(190)), leg, t(110))
        assertTrue(before.departed.isEmpty())
        val after = TrainTracker.observe(before, train(RtStatus.IN_TRANSIT_TO, "L10N", t(118), "L10N" to t(195)), leg, t(125))
        assertEquals(t(118), after.departed[1])
        // Its predictions and the time it left go onto the ride.
        val merged = LiveMerge.applyTrain(leg, after)
        assertEquals(t(118), merged.stops[0].departure)
        assertEquals(t(195), merged.stops[1].arrival)
    }

    @Test
    fun rideViewAndMapFollowTheTrain() {
        val leg = ride()
        val itinerary = Itinerary("sub", leg.start, leg.end, 0, listOf(leg), "{}")
        val engine = Engine(itinerary)
        // By the timetable it's between Grand St and Graham Av at 150 s; the feed says it's still at Grand St.
        val l = live(train(RtStatus.STOPPED_AT, "L11N", t(140), "L10N" to t(210)), t(150))
        val ride = Views.ride(engine, Progress(), t(150), l)!!
        assertEquals("Grand St", ride.atStop?.name)
        assertEquals(2, ride.stopsLeft)
        val dest = Place(name = "Lorimer St", detail = "", pos = p3)
        val withFeed = TripState(itinerary, dest, null, t(0), Progress(), t(150), null, train = l)
        val scene = TripScene.build(withFeed, engine, northUp = false, lastBearing = 0.0)
        val you = scene.markers.first { it.kind == MarkerKind.YOU }
        assertEquals(p1, you.pos)
        // Without the feed: the timetable's guess, drawn as the train.
        val timetable = TripScene.build(withFeed.copy(train = null), engine, northUp = false, lastBearing = 0.0)
        assertTrue(timetable.markers.none { it.kind == MarkerKind.YOU })
        assertTrue(timetable.markers.any { it.kind == MarkerKind.VEHICLE })
        // A GPS fix from the street 25 s ago isn't taken for where the train is now.
        val stale = Fix(p0, 15.0, t(125))
        val staleScene = TripScene.build(withFeed.copy(fix = stale), engine, northUp = false, lastBearing = 0.0)
        assertEquals(p1, staleScene.markers.first { it.kind == MarkerKind.YOU }.pos)
        // A fresh, sharp fix on the line (up on a viaduct) wins.
        val above = Fix(LatLon(40.70702, -73.9250), 10.0, t(149))
        val aboveScene = TripScene.build(withFeed.copy(fix = above), engine, northUp = false, lastBearing = 0.0)
        val shown = aboveScene.markers.first { it.kind == MarkerKind.YOU }.pos
        assertTrue(kotlin.math.abs(shown.lon - -73.9250) < 0.0002)
        assertEquals(Phase.RIDE, engine.phase(Progress(), t(150)))
    }
}
