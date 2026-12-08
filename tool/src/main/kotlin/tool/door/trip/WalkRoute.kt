package tool.door.trip

import tool.door.DoorConfig
import tool.door.api.Leg
import tool.door.api.LatLon
import tool.door.api.Step
import tool.door.geo.Geo

/**
 * A walking leg laid out for guidance: one line through all its steps, and where along that line
 * each step (each turn) begins.
 */
class WalkRoute(val leg: Leg) {
    val steps: List<Step>
    val path: List<LatLon>
    val cumulative: DoubleArray
    val length: Double

    /** Meters along [path] where each of [steps] begins. */
    val stepStarts: DoubleArray

    /** Walking speed this leg was planned with, in meters per second. */
    val speed: Double

    init {
        val usable = leg.steps.isNotEmpty() && leg.steps.all { it.path.size >= 2 }
        if (usable) {
            val points = ArrayList<LatLon>()
            val startIndex = IntArray(leg.steps.size)
            for ((i, step) in leg.steps.withIndex()) {
                if (points.isNotEmpty() && Geo.distance(points.last(), step.path.first()) < 1.0) {
                    startIndex[i] = points.size - 1
                    points.addAll(step.path.drop(1))
                } else {
                    startIndex[i] = points.size
                    points.addAll(step.path)
                }
            }
            endAtDoor(points)
            path = points
            cumulative = Geo.cumulative(points)
            steps = leg.steps
            stepStarts = DoubleArray(steps.size) { cumulative[startIndex[it]] }
        } else {
            val points = ArrayList(leg.path.ifEmpty { listOf(leg.from.pos, leg.to.pos) })
            if (points.size == 1) points.add(leg.to.pos)
            endAtDoor(points)
            path = points
            cumulative = Geo.cumulative(points)
            steps = leg.steps
            // Steps without their own lines: spread them by their stated lengths.
            val stated = steps.sumOf { it.distance }.takeIf { it > 0 } ?: 1.0
            val scale = cumulative.last() / stated
            var at = 0.0
            stepStarts = DoubleArray(steps.size) { i ->
                val start = at
                at += steps[i].distance * scale
                start
            }
        }
        length = cumulative.last()
        val planned = leg.distance?.takeIf { it > 0 } ?: length
        speed = if (leg.seconds > 0 && planned > 0) (planned / leg.seconds).coerceIn(0.5, 2.5) else DoorConfig.DEFAULT_WALK_SPEED
    }

    /** Routes often stop at the nearest street; finish at the actual door or stop. */
    private fun endAtDoor(points: MutableList<LatLon>) {
        if (points.isEmpty() || Geo.distance(points.last(), leg.to.pos) > 15.0) points.add(leg.to.pos)
    }

    /**
     * Where [p] falls on the route. Looks first near [hint] (where the rider was last time), so a
     * route that doubles back doesn't jump ahead, then falls back to the whole route.
     */
    fun locate(p: LatLon, hint: Double?): Geo.Projection? {
        if (hint != null) {
            val near = Geo.project(path, cumulative, p, hint - 60.0, hint + 400.0)
            if (near != null && near.offset <= 35.0) return near
        }
        return Geo.project(path, cumulative, p)
    }

    /** Index of the step being walked at [along]. */
    fun stepAt(along: Double): Int {
        var index = 0
        for (i in stepStarts.indices) if (stepStarts[i] <= along + 1.0) index = i
        return index
    }

    fun pointAt(along: Double): LatLon = Geo.pointAt(path, cumulative, along)

    fun bearingAt(along: Double): Double? = Geo.bearingAt(path, cumulative, along)
}
