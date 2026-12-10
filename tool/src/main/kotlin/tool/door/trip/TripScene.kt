package tool.door.trip

import tool.door.DoorConfig
import kotlin.math.abs
import java.time.Duration
import tool.door.api.LatLon
import tool.door.geo.Geo
import tool.door.map.MapScene
import tool.door.map.MapTarget
import tool.door.map.Marker
import tool.door.map.MarkerKind
import tool.door.map.RouteLine
import tool.door.map.RouteStyle

/**
 * The trip as a live map, the way a sat-nav shows it: the part already done faded, the way ahead
 * bold, you (or your train, underground) and the stops where you get on and off. Pure, so it can be
 * tested without a screen.
 */
object TripScene {
    /** How close each part of the trip starts out: streets on foot, a few stations on a train. */
    fun zoomFor(phase: Phase): Double = when (phase) {
        Phase.WALK -> 17.0
        Phase.WAIT -> 16.5
        Phase.RIDE -> 15.0
        Phase.ARRIVED -> 17.0
    }

    /** The line a leg follows on the map. */
    fun lineOf(engine: Engine, index: Int): List<LatLon> {
        val leg = engine.itinerary.legs[index]
        return if (leg.isTransit) {
            leg.path.takeIf { it.size >= 2 } ?: leg.callingAt.map { it.pos }
        } else {
            engine.route(index).path
        }
    }

    /**
     * [lastBearing] keeps the map steady when there is nothing to tell the direction by. With
     * [northUp] the map never turns.
     */
    fun build(s: TripState, engine: Engine, northUp: Boolean, lastBearing: Double): MapScene {
        val legs = s.itinerary.legs
        val i = s.progress.legIndex
        val phase = engine.phase(s.progress, s.now)
        val gps = engine.usable(s.fix, s.now)
        val routes = ArrayList<RouteLine>()
        val markers = ArrayList<Marker>()

        for (k in legs.indices) {
            if (k == i) continue
            val style = when {
                k < i -> RouteStyle.DONE
                legs[k].isTransit -> RouteStyle.RIDE_AHEAD
                else -> RouteStyle.WALK_AHEAD
            }
            routes += RouteLine(lineOf(engine, k), style)
        }
        for ((k, leg) in legs.withIndex()) {
            if (!leg.isTransit || k < i) continue
            markers += Marker(leg.from.pos, MarkerKind.STOP)
            leg.stops.forEach { markers += Marker(it.pos, MarkerKind.STOP) }
            markers += Marker(leg.to.pos, MarkerKind.STOP)
        }
        markers += Marker(legs.lastOrNull()?.to?.pos ?: s.destination.pos, MarkerKind.DESTINATION)

        var center: LatLon
        var bearing: Double?
        // On foot you sit low on the screen, so more of the way ahead shows.
        var anchorY = 0.7f
        var you: Marker?

        when (phase) {
            Phase.WALK -> {
                val route = engine.route(i)
                val along = Views.walk(engine, s.progress, s.now, s.fix, s.destination.name)?.along ?: 0.0
                val m = s.motion
                val course = m?.freshCourse(s.now)?.takeIf { m.moving }
                val ahead0 = route.bearingAt(along)
                val forward = course != null && ahead0 != null && abs(Geo.turn(ahead0, course)) < 50.0
                // Between readings, carry you on along the route at your own pace, so the pointer
                // keeps up with you instead of catching up every reading.
                val lead = if (gps != null && s.progress.onRoute && forward && m != null) {
                    val since = Duration.between(gps.time, s.now).toMillis() / 1000.0
                    m.speed * since.coerceIn(0.0, DoorConfig.PREDICT_MAX_SECONDS)
                } else {
                    0.0
                }
                val shown = (along + lead).coerceAtMost(route.length)
                routes += RouteLine(Geo.slice(route.path, route.cumulative, 0.0, shown), RouteStyle.DONE)
                routes += RouteLine(Geo.slice(route.path, route.cumulative, shown, route.length), RouteStyle.WALK_AHEAD)
                val onRoute = route.pointAt(shown)
                if (gps != null && s.progress.onRoute) {
                    // On the route: sit on it and look along it, so GPS wobble doesn't shake the map.
                    // The pointer shows the way you're actually walking when that's not along it.
                    center = onRoute
                    bearing = route.bearingAt(shown)
                    val pointer = if (course != null && !forward) course else bearing
                    you = Marker(onRoute, MarkerKind.YOU, heading = pointer, accuracy = gps.accuracy)
                } else if (gps != null) {
                    // Off it: show where you really are, turned toward the way back.
                    center = gps.pos
                    val back = route.pointAt((along + 30.0).coerceAtMost(route.length))
                    bearing = if (Geo.distance(gps.pos, back) > 5.0) Geo.bearing(gps.pos, back) else route.bearingAt(along)
                    you = Marker(gps.pos, MarkerKind.YOU, heading = course ?: bearing, accuracy = gps.accuracy)
                } else {
                    val rough = s.fix?.takeIf {
                        it.accuracy <= DoorConfig.ROUGH_ACCURACY &&
                            Duration.between(it.time, s.now).seconds <= DoorConfig.FRESH_FIX_SECONDS
                    }
                    bearing = route.bearingAt(along)
                    if (rough != null) {
                        // A first rough position while GPS sharpens: shown with its wide circle.
                        center = rough.pos
                        you = Marker(rough.pos, MarkerKind.YOU, heading = course ?: bearing, accuracy = rough.accuracy)
                    } else {
                        // No GPS: where you should be by now, drawn hollow.
                        center = onRoute
                        you = Marker(onRoute, MarkerKind.YOU_ESTIMATED, heading = bearing)
                    }
                }
            }
            Phase.WAIT -> {
                val leg = legs[i]
                val line = lineOf(engine, i)
                routes += RouteLine(line, RouteStyle.RIDE_AHEAD)
                val near = gps?.takeIf { Geo.distance(it.pos, leg.from.pos) < 300.0 }
                center = near?.pos ?: leg.from.pos
                // Turned the way the train will go.
                bearing = Geo.bearingAt(line, Geo.cumulative(line), 0.0, lookAhead = 150.0)
                you = if (near != null) {
                    Marker(near.pos, MarkerKind.YOU, accuracy = near.accuracy)
                } else {
                    Marker(leg.from.pos, MarkerKind.YOU_ESTIMATED)
                }
                anchorY = 0.55f
            }
            Phase.RIDE -> {
                val leg = legs[i]
                val v = Views.vehicle(leg, s.now)
                if (v != null) {
                    val end = v.cumulative.last()
                    // Above ground, a sharp, fresh GPS fix on the line is where you are. Underground,
                    // the subway's own feed says where your train is. Failing both, the timetable.
                    val onLine = s.fix?.takeIf {
                        it.accuracy <= DoorConfig.RIDE_GPS_ACCURACY &&
                            Duration.between(it.time, s.now).seconds <= DoorConfig.RIDE_GPS_SECONDS
                    }?.let { fix -> Geo.project(v.line, v.cumulative, fix.pos) }
                        ?.takeIf { it.offset <= DoorConfig.RIDE_GPS_OFF_LINE }
                    val live = TrainTracker.usable(s.train, leg, s.now)?.let { TrainTracker.locate(leg, it, s.now) }
                    val along = (onLine?.along ?: live?.along ?: v.along).coerceIn(0.0, end)
                    val pos = onLine?.point ?: live?.pos ?: v.pos
                    routes += RouteLine(Geo.slice(v.line, v.cumulative, 0.0, along), RouteStyle.DONE)
                    routes += RouteLine(Geo.slice(v.line, v.cumulative, along, end), RouteStyle.RIDE_AHEAD)
                    bearing = Geo.bearingAt(v.line, v.cumulative, along, lookAhead = 200.0)
                    center = pos
                    you = if (onLine != null || live != null) {
                        // You're on that train: the pointer rides the line, facing the way it goes.
                        Marker(pos, MarkerKind.YOU, heading = bearing)
                    } else {
                        Marker(pos, MarkerKind.VEHICLE)
                    }
                } else {
                    routes += RouteLine(lineOf(engine, i), RouteStyle.RIDE_AHEAD)
                    center = leg.from.pos
                    bearing = null
                    you = null
                }
                anchorY = 0.55f
            }
            Phase.ARRIVED -> {
                center = legs.lastOrNull()?.to?.pos ?: s.destination.pos
                bearing = null
                you = gps?.let { Marker(it.pos, MarkerKind.YOU, accuracy = it.accuracy) }
                anchorY = 0.5f
            }
        }
        you?.let { markers += it }
        val turned = if (northUp) 0.0 else bearing ?: lastBearing
        // While walking, the map leans back like a navigation view, whether it turns with you or
        // stays north up (as Google's always does).
        val tilt = if (phase == Phase.WALK) DoorConfig.MAP_TILT_DEGREES else 0f
        return MapScene(MapTarget(center = center, bearing = turned, anchorY = anchorY, tilt = tilt), routes, markers)
    }

    /** Frames the whole trip, for the overview before starting. */
    fun overview(engine: Engine): MapScene {
        val legs = engine.itinerary.legs
        val routes = ArrayList<RouteLine>()
        val markers = ArrayList<Marker>()
        val points = ArrayList<LatLon>()
        for (k in legs.indices) {
            val line = lineOf(engine, k)
            points += line
            routes += RouteLine(line, if (legs[k].isTransit) RouteStyle.RIDE_AHEAD else RouteStyle.WALK_AHEAD)
            if (legs[k].isTransit) {
                markers += Marker(legs[k].from.pos, MarkerKind.STOP)
                markers += Marker(legs[k].to.pos, MarkerKind.STOP)
            }
        }
        val start = legs.firstOrNull()?.from?.pos
        val end = legs.lastOrNull()?.to?.pos
        if (end != null) markers += Marker(end, MarkerKind.DESTINATION)
        if (start != null) markers += Marker(start, MarkerKind.YOU_ESTIMATED)
        val center = start ?: end ?: LatLon(0.0, 0.0)
        return MapScene(MapTarget(center = center, fit = points.ifEmpty { null }), routes, markers)
    }
}
