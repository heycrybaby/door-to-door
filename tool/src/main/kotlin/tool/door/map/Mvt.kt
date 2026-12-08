package tool.door.map

/**
 * A small reader for Mapbox Vector Tiles (the MVT 2.1 protobuf), enough to draw OpenStreetMap
 * tiles: layers, features, their properties and geometry. It never throws on bad input; a damaged
 * tile decodes as far as it can.
 */
object Mvt {
    const val POINT = 1
    const val LINE = 2
    const val POLYGON = 3

    /** A protobuf value as MVT stores property values. */
    sealed interface Value {
        data class Str(val v: String) : Value
        data class F32(val v: Float) : Value
        data class F64(val v: Double) : Value
        data class I64(val v: Long) : Value
        data class U64(val v: Long) : Value
        data class S64(val v: Long) : Value
        data class Bool(val v: Boolean) : Value
    }

    class RawFeature(val id: Long?, val tags: IntArray, val type: Int, val geometry: IntArray)

    class RawLayer(
        val version: Int,
        val name: String,
        val features: List<RawFeature>,
        val keys: List<String>,
        val values: List<Value>,
        val extent: Int,
    )

    /** A feature ready to draw: its kind, properties and geometry parts in tile units. */
    class Feature(val type: Int, val properties: Map<String, Any>, val parts: List<FloatArray>) {
        fun string(key: String): String? = properties[key] as? String
    }

    class Layer(val name: String, val extent: Int, val features: List<Feature>)

    /** The raw protobuf structure, as the spec's fixtures describe it. */
    fun decodeRaw(bytes: ByteArray): List<RawLayer> {
        val layers = ArrayList<RawLayer>()
        val r = Reader(bytes, 0, bytes.size)
        while (r.more()) {
            val key = r.varint() ?: break
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            if (field == 3 && wire == 2) {
                val (start, end) = r.bytesRange() ?: break
                readLayer(bytes, start, end)?.let(layers::add)
            } else if (!r.skip(wire)) {
                break
            }
        }
        return layers
    }

    /** Layers with decoded geometry and properties. */
    fun decode(bytes: ByteArray, wanted: Set<String>? = null): List<Layer> =
        decodeRaw(bytes).filter { wanted == null || it.name in wanted }.map { raw ->
            Layer(
                name = raw.name,
                extent = raw.extent,
                features = raw.features.mapNotNull { f ->
                    val parts = geometry(f.geometry, f.type)
                    if (parts.isEmpty()) null else Feature(f.type, properties(raw, f), parts)
                },
            )
        }

    private fun readLayer(bytes: ByteArray, start: Int, end: Int): RawLayer? {
        var version = 1
        var name: String? = null
        var extent = 4096
        val features = ArrayList<RawFeature>()
        val keys = ArrayList<String>()
        val values = ArrayList<Value>()
        val r = Reader(bytes, start, end)
        while (r.more()) {
            val key = r.varint() ?: return null
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            when {
                field == 15 && wire == 0 -> version = r.varint()?.toInt() ?: return null
                field == 1 && wire == 2 -> name = r.string() ?: return null
                field == 2 && wire == 2 -> {
                    val (s, e) = r.bytesRange() ?: return null
                    readFeature(bytes, s, e)?.let(features::add)
                }
                field == 3 && wire == 2 -> keys.add(r.string() ?: return null)
                field == 4 && wire == 2 -> {
                    val (s, e) = r.bytesRange() ?: return null
                    values.add(readValue(bytes, s, e) ?: Value.Str(""))
                }
                field == 5 && wire == 0 -> extent = r.varint()?.toInt() ?: return null
                else -> if (!r.skip(wire)) return null
            }
        }
        if (name == null || extent <= 0) return null
        return RawLayer(version, name, features, keys, values, extent)
    }

    private fun readFeature(bytes: ByteArray, start: Int, end: Int): RawFeature? {
        var id: Long? = null
        var type = 0
        val tags = IntList()
        val geometry = IntList()
        val r = Reader(bytes, start, end)
        while (r.more()) {
            val key = r.varint() ?: return null
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            when {
                field == 1 && wire == 0 -> id = r.varint() ?: return null
                field == 2 && wire == 2 -> if (!r.packed(tags)) return null
                field == 2 && wire == 0 -> tags.add(r.varint()?.toInt() ?: return null)
                field == 3 && wire == 0 -> type = r.varint()?.toInt() ?: return null
                field == 4 && wire == 2 -> if (!r.packed(geometry)) return null
                field == 4 && wire == 0 -> geometry.add(r.varint()?.toInt() ?: return null)
                else -> if (!r.skip(wire)) return null
            }
        }
        return RawFeature(id, tags.toArray(), type, geometry.toArray())
    }

    private fun readValue(bytes: ByteArray, start: Int, end: Int): Value? {
        val r = Reader(bytes, start, end)
        var value: Value? = null
        while (r.more()) {
            val key = r.varint() ?: return value
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            value = when {
                field == 1 && wire == 2 -> Value.Str(r.string() ?: return value)
                field == 2 && wire == 5 -> Value.F32(java.lang.Float.intBitsToFloat(r.fixed32() ?: return value))
                field == 3 && wire == 1 -> Value.F64(java.lang.Double.longBitsToDouble(r.fixed64() ?: return value))
                field == 4 && wire == 0 -> Value.I64(r.varint() ?: return value)
                field == 5 && wire == 0 -> Value.U64(r.varint() ?: return value)
                field == 6 && wire == 0 -> Value.S64((r.varint() ?: return value).let { (it ushr 1) xor -(it and 1) })
                field == 7 && wire == 0 -> Value.Bool((r.varint() ?: return value) != 0L)
                else -> if (r.skip(wire)) value else return value
            }
        }
        return value
    }

    private fun properties(layer: RawLayer, f: RawFeature): Map<String, Any> {
        val out = HashMap<String, Any>()
        var i = 0
        while (i + 1 < f.tags.size) {
            val k = layer.keys.getOrNull(f.tags[i])
            val v = layer.values.getOrNull(f.tags[i + 1])
            if (k != null && v != null) {
                out[k] = when (v) {
                    is Value.Str -> v.v
                    is Value.F32 -> v.v.toDouble()
                    is Value.F64 -> v.v
                    is Value.I64 -> v.v
                    is Value.U64 -> v.v
                    is Value.S64 -> v.v
                    is Value.Bool -> v.v
                }
            }
            i += 2
        }
        return out
    }

    /**
     * Runs the geometry commands (MoveTo, LineTo, ClosePath with zigzag deltas) into parts: one
     * point per part for points, one line per part for lines, one ring per part for polygons.
     */
    fun geometry(commands: IntArray, type: Int): List<FloatArray> {
        val parts = ArrayList<FloatArray>()
        var current = FloatList()
        var x = 0
        var y = 0
        var i = 0
        fun flush(minPoints: Int) {
            if (current.size / 2 >= minPoints) parts.add(current.toArray())
            current = FloatList()
        }
        while (i < commands.size) {
            val cmd = commands[i++]
            val id = cmd and 7
            val count = cmd ushr 3
            when (id) {
                1 -> { // MoveTo
                    if (type != POINT) flush(if (type == POLYGON) 3 else 2)
                    repeat(count) {
                        if (i + 1 >= commands.size) return parts.also { flush(if (type == POINT) 1 else 2) }
                        x += zigzag(commands[i++])
                        y += zigzag(commands[i++])
                        if (type == POINT) {
                            parts.add(floatArrayOf(x.toFloat(), y.toFloat()))
                        } else {
                            current.add(x.toFloat(), y.toFloat())
                        }
                    }
                }
                2 -> { // LineTo
                    if (type == POINT) return parts
                    repeat(count) {
                        if (i + 1 >= commands.size) return parts.also { flush(2) }
                        x += zigzag(commands[i++])
                        y += zigzag(commands[i++])
                        current.add(x.toFloat(), y.toFloat())
                    }
                }
                7 -> { // ClosePath
                    if (type == POLYGON) flush(3)
                }
                else -> return parts
            }
        }
        flush(if (type == POLYGON) 3 else 2)
        return parts
    }

    private fun zigzag(n: Int): Int = (n ushr 1) xor -(n and 1)

    /** A cursor over a slice of a protobuf message. */
    private class Reader(val b: ByteArray, var pos: Int, val end: Int) {
        fun more() = pos < end

        fun varint(): Long? {
            var result = 0L
            var shift = 0
            while (pos < end && shift < 64) {
                val byte = b[pos++].toInt() and 0xff
                result = result or ((byte and 0x7f).toLong() shl shift)
                if (byte < 0x80) return result
                shift += 7
            }
            return null
        }

        fun fixed32(): Int? {
            if (pos + 4 > end) return null
            var v = 0
            for (k in 0 until 4) v = v or ((b[pos + k].toInt() and 0xff) shl (8 * k))
            pos += 4
            return v
        }

        fun fixed64(): Long? {
            if (pos + 8 > end) return null
            var v = 0L
            for (k in 0 until 8) v = v or ((b[pos + k].toLong() and 0xff) shl (8 * k))
            pos += 8
            return v
        }

        fun bytesRange(): Pair<Int, Int>? {
            val len = varint() ?: return null
            if (len < 0 || pos + len > end) return null
            val start = pos
            pos += len.toInt()
            return start to pos
        }

        fun string(): String? {
            val (s, e) = bytesRange() ?: return null
            return String(b, s, e - s, Charsets.UTF_8)
        }

        fun packed(into: IntList): Boolean {
            val (s, e) = bytesRange() ?: return false
            val inner = Reader(b, s, e)
            while (inner.more()) into.add(inner.varint()?.toInt() ?: return false)
            return true
        }

        fun skip(wire: Int): Boolean = when (wire) {
            0 -> varint() != null
            1 -> if (pos + 8 <= end) { pos += 8; true } else false
            2 -> bytesRange() != null
            5 -> if (pos + 4 <= end) { pos += 4; true } else false
            else -> false
        }
    }

    private class IntList {
        private var data = IntArray(16)
        var size = 0
            private set

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }

        fun toArray(): IntArray = data.copyOf(size)
    }

    private class FloatList {
        private var data = FloatArray(32)
        var size = 0
            private set

        fun add(x: Float, y: Float) {
            if (size + 2 > data.size) data = data.copyOf(data.size * 2)
            data[size++] = x
            data[size++] = y
        }

        fun toArray(): FloatArray = data.copyOf(size)
    }
}
