package tool.door

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import tool.door.map.Bucket
import tool.door.map.MapStyle
import tool.door.map.Mvt

/**
 * The first four tiles are fixtures 018, 019, 022 and 038 from mapbox/mvt-fixtures (CC0). The
 * last is a small OpenMapTiles-style tile made for this test.
 */
class MvtTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val line = hex("1a2d78020a0568656c6c6f12120801120200001802220809040412001010001a0568656c6c6f22070a05776f726c64")
    private val polygon = hex("1a2e78020a0568656c6c6f12130801120200001803220909060c120a0c182c0f1a0568656c6c6f22070a05776f726c64")
    private val multiPolygon = hex(
        "1a4678020a0568656c6c6f122b080112020000180322210900001a1400001413000f0916021a1200001211000f09040d1a0008080000070f1a0568656c6c6f22070a05776f726c64",
    )
    private val allValues = hex(
        "1aaa0178020a0568656c6c6f12190801120e0000010102020303040405050606180122030932221a0c737472696e675f76616c75651a0a626f6f6c5f76616c75651a09696e745f76616c75651a0c646f75626c655f76616c75651a0b666c6f61745f76616c75651a0a73696e745f76616c75651a0a75696e745f76616c756522060a04656c6c6f2202380122022006220919ae47e17a14aef33f2205156666464022043097de0a2204288caf05",
    )
    private val streets = hex(
        "1a340a0577617465721216120200001803220e0900001ad00f0000d00fcf0f000f1a05636c61737322070a05726976657228802078021ac9010a0e7472616e73706f72746174696f6e1211120200001802220909c801c8010aa82d001211120200011802220909c80190030a00e02b121612060002010302041802220a09900390030ac801c80112141204000501061802220a09e807e8070ac801a0061a05636c6173731a08737562636c6173731a076272756e6e656c22090a077072696d61727922070a056d696e6f7222090a077472616e73697422080a0673756277617922080a0674756e6e656c22060a047061746822090a07666f6f7477617928802078021a9c010a137472616e73706f72746174696f6e5f6e616d6512131204000001011802220909c801c8010aa82d00121812060002010302031802220c09c80190031200f80a28e8201a05636c6173731a046e616d651a0a6e616d653a6c6174696e22090a077072696d61727922100a0e426564666f7264204176656e756522070a056d696e6f7222120a104e6f727468203774682053747265657428802078021a250a086275696c64696e6712141803221009a01fa01f1ac8010000c801c701000f28802078021a250a03706f69120b12020000180122030914141a046e616d6522060a04436166652880207802",
    )

    @Test
    fun readsTheRawProtobufLikeTheFixturesSay() {
        val raw = Mvt.decodeRaw(line)
        assertEquals(1, raw.size)
        val layer = raw[0]
        assertEquals("hello", layer.name)
        assertEquals(2, layer.version)
        assertEquals(4096, layer.extent)
        assertEquals(listOf("hello"), layer.keys)
        assertEquals(listOf<Mvt.Value>(Mvt.Value.Str("world")), layer.values)
        val f = layer.features.single()
        assertEquals(1L, f.id)
        assertEquals(listOf(0, 0), f.tags.toList())
        assertEquals(Mvt.LINE, f.type)
        assertEquals(listOf(9, 4, 4, 18, 0, 16, 16, 0), f.geometry.toList())
    }

    @Test
    fun runsGeometryCommands() {
        val l = Mvt.decode(line).single().features.single()
        assertEquals(listOf(2f, 2f, 2f, 10f, 10f, 10f), l.parts.single().toList())
        val p = Mvt.decode(polygon).single().features.single()
        assertEquals(listOf(3f, 6f, 8f, 12f, 20f, 34f), p.parts.single().toList())
        val mp = Mvt.decode(multiPolygon).single().features.single()
        assertEquals(3, mp.parts.size)
        assertEquals(listOf(11f, 11f, 20f, 11f, 20f, 20f, 11f, 20f), mp.parts[1].toList())
        assertEquals(listOf(13f, 13f, 13f, 17f, 17f, 17f, 17f, 13f), mp.parts[2].toList())
    }

    @Test
    fun readsEveryValueType() {
        val props = Mvt.decode(allValues).single().features.single().properties
        assertEquals("ello", props["string_value"])
        assertEquals(true, props["bool_value"])
        assertEquals(6L, props["int_value"])
        assertTrue(abs((props["double_value"] as Double) - 1.23) < 1e-12)
        assertTrue(abs((props["float_value"] as Double) - 3.1) < 1e-6)
        assertEquals(-87948L, props["sint_value"])
        assertEquals(87948L, props["uint_value"])
    }

    @Test
    fun survivesGarbage() {
        assertEquals(0, Mvt.decode(ByteArray(0)).size)
        assertEquals(0, Mvt.decodeRaw(byteArrayOf(0x1a, 0x7f, 0x01)).size)
        // Cut anywhere, a tile decodes what it can and never throws.
        for (cut in streets.indices step 7) Mvt.decode(streets.copyOf(cut))
        assertEquals(0, Mvt.geometry(intArrayOf(9, 4), Mvt.LINE).size)
        assertEquals(0, Mvt.geometry(intArrayOf(5, 1, 1), Mvt.POLYGON).size)
    }

    @Test
    fun sortsStreetsIntoWhatTheMapDraws() {
        val g = MapStyle.build(Mvt.decode(streets, MapStyle.LAYERS))
        assertEquals(4096, g.extent)
        assertEquals(1, g.buckets[Bucket.WATER]?.size)
        assertEquals(1, g.buckets[Bucket.ROAD_MAJOR]?.size)
        assertEquals(1, g.buckets[Bucket.ROAD_MINOR]?.size)
        assertEquals(1, g.buckets[Bucket.PATH]?.size)
        assertEquals(1, g.buckets[Bucket.BUILDING]?.size)
        // The subway runs in a tunnel, so it isn't drawn.
        assertEquals(null, g.buckets[Bucket.RAIL])
        assertEquals(listOf("Bedford Avenue", "North 7th Street"), g.labels.map { it.text })
        val minor = g.labels[1]
        // Its longest stretch is the second one, running down the tile.
        assertTrue(minor.angle > 80f && minor.angle < 100f, "angle ${minor.angle}")
        assertTrue(minor.room > 2000f)
    }
}
