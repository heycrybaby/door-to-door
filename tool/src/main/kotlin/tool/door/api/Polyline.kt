package tool.door.api

import kotlin.math.pow

/**
 * Decodes Google's encoded polyline format, which MOTIS uses for leg and step geometry. MOTIS
 * says which precision it used (6 for the current API, 7 for the oldest), so it is a parameter.
 * Coordinates are accumulated as Long, which precision 7 needs. A damaged string returns the
 * points read before the damage rather than throwing.
 */
object Polyline {
    fun decode(encoded: String, precision: Int = 6): List<LatLon> {
        if (encoded.isEmpty()) return emptyList()
        val factor = 10.0.pow(precision)
        val out = ArrayList<LatLon>(encoded.length / 4)
        var index = 0
        var lat = 0L
        var lon = 0L
        while (index < encoded.length) {
            val dLat = next(encoded, index) ?: break
            index = dLat.second
            val dLon = next(encoded, index) ?: break
            index = dLon.second
            lat += dLat.first
            lon += dLon.first
            out.add(LatLon(lat / factor, lon / factor))
        }
        return out
    }

    /** Reads one signed value starting at [start]; returns it and the index after it. */
    private fun next(s: String, start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var i = start
        while (true) {
            if (i >= s.length || shift > 60) return null
            val b = s[i++].code - 63
            if (b < 0 || b > 63) return null
            result = result or ((b and 0x1f).toLong() shl shift)
            shift += 5
            if (b < 0x20) break
        }
        val value = if (result and 1L != 0L) (result shr 1).inv() else result shr 1
        return value to i
    }

    /** The reverse, for tests and for saving trips compactly. */
    fun encode(points: List<LatLon>, precision: Int = 6): String {
        val factor = 10.0.pow(precision)
        val sb = StringBuilder()
        var lastLat = 0L
        var lastLon = 0L
        for (p in points) {
            val lat = Math.round(p.lat * factor)
            val lon = Math.round(p.lon * factor)
            write(sb, lat - lastLat)
            write(sb, lon - lastLon)
            lastLat = lat
            lastLon = lon
        }
        return sb.toString()
    }

    private fun write(sb: StringBuilder, value: Long) {
        var v = if (value < 0) (value shl 1).inv() else value shl 1
        while (v >= 0x20) {
            sb.append((((v and 0x1f) or 0x20) + 63).toInt().toChar())
            v = v shr 5
        }
        sb.append((v + 63).toInt().toChar())
    }
}
