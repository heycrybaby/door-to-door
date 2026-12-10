package tool.door.api

/**
 * Reads the Protocol Buffers wire format, just far enough for GTFS-realtime: walk the fields of a
 * message, read numbers and strings, step into sub-messages, skip the rest. Unknown fields are
 * skipped, so a feed with extensions or newer fields still reads.
 */
class ProtoReader(
    private val bytes: ByteArray,
    private var pos: Int = 0,
    private val end: Int = bytes.size,
) {
    var field = 0
        private set
    var wireType = 0
        private set

    /** Moves to the next field; false at the end of the message. */
    fun next(): Boolean {
        if (pos >= end) return false
        val key = varint()
        field = (key ushr 3).toInt()
        wireType = (key and 7L).toInt()
        if (field == 0) throw ProtoException("field 0")
        return true
    }

    fun varint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            if (pos >= end) throw ProtoException("truncated number")
            val b = bytes[pos++].toInt() and 0xff
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
            if (shift >= 64) throw ProtoException("number too long")
        }
    }

    fun string(): String {
        val len = length()
        val s = String(bytes, pos, len, Charsets.UTF_8)
        pos += len
        return s
    }

    /** The current field as a message of its own. */
    fun message(): ProtoReader {
        val len = length()
        val inner = ProtoReader(bytes, pos, pos + len)
        pos += len
        return inner
    }

    fun skip() {
        when (wireType) {
            0 -> varint()
            1 -> pos += 8
            2 -> {
                // Read the length first: it moves the position past itself.
                val len = length()
                pos += len
            }
            5 -> pos += 4
            else -> throw ProtoException("wire type $wireType")
        }
        if (pos > end) throw ProtoException("truncated field")
    }

    private fun length(): Int {
        if (wireType != 2) throw ProtoException("field $field is not a message or string")
        val len = varint()
        if (len < 0 || pos + len > end) throw ProtoException("bad length")
        return len.toInt()
    }
}

class ProtoException(message: String) : Exception(message)
