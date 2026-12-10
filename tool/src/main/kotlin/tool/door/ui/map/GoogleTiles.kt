package tool.door.ui.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import tool.door.DoorConfig
import tool.door.api.GoogleParse
import tool.door.api.LatLon
import tool.door.api.long
import tool.door.api.parseJsonObject
import tool.door.api.str
import tool.door.geo.Geo
import tool.door.map.MapPalette
import tool.door.map.TileKey
import tool.door.store.DoorStore
import tool.door.store.Quota

/**
 * Google's own map, drawn under routes that came from Google: Google's terms only let its routes
 * and places be shown on a Google map. These are Map Tiles API 2D tiles on the rider's key,
 * styled in LightOS greys. Only tiles on screen are fetched, each one counts against a daily cap,
 * and a tile stays on the phone only as long as Google's cache headers allow.
 */
object GoogleTiles {
    const val TILES = "google-tiles"

    /** Deepest tile zoom asked for. */
    const val MAX_ZOOM = 20

    private const val SESSIONS = "google-tile-sessions"
    private const val VIEWPORTS = "google-tile-viewports"
    private const val SESSIONS_PER_DAY = 20
    private const val VIEWPORTS_PER_DAY = 200
    private const val SESSION_URL = "https://tile.googleapis.com/v1/createSession"
    private const val TILE_URL = "https://tile.googleapis.com/v1/2dtiles"
    private const val VIEWPORT_URL = "https://tile.googleapis.com/tile/v1/viewport"
    private const val MEMORY_TILES = 32
    private const val DISK_BYTES = 30L * 1024 * 1024
    private const val RETRY_MS = 30_000L
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** A tile already on screen isn't fetched again sooner than this, whatever its headers say. */
    private const val KEEP_DRAWING_MS = 15 * 60_000L

    /** The copyright line is asked for again at most this often, and only when the view moved. */
    private const val VIEWPORT_GAP_MS = 60_000L

    /** One styling of the map. Light and dark each get their own session and tiles. */
    class Look internal constructor(val id: String, internal val styles: JsonArray)

    /** A tile ready to draw. Once [stale], it still draws while a fresh copy is fetched. */
    class Tile internal constructor(val image: ImageBitmap, internal val refreshAt: Long) {
        val stale: Boolean get() = System.currentTimeMillis() >= refreshAt
    }

    private data class TileId(val look: String, val key: TileKey)

    private class Session(val token: String, val expiresAt: Long, val keyTag: String)

    private class Stored(val bytes: ByteArray, val expiresAt: Long, val etag: String?)

    /** A tile response: [bytes] is null when Google said the stored copy is still current. */
    private class Fetched(val bytes: ByteArray?, val maxAgeSeconds: Long, val noStore: Boolean, val etag: String?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(2)
    private val sessionLock = Mutex()
    private var dir: File? = null

    private val memory = object : LinkedHashMap<TileId, Tile>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TileId, Tile>) = size > MEMORY_TILES
    }
    private val pending = HashSet<TileId>()
    private val failedAt = HashMap<TileId, Long>()
    private val sessions = HashMap<String, Session>()

    @Volatile
    private var pausedUntil = 0L

    @Volatile
    private var keyTag = ""

    private var lastViewport: Triple<String, Int, LatLon>? = null
    private var lastViewportAt = 0L

    private val _version = MutableStateFlow(0)
    private val _copyright = MutableStateFlow("")
    private val _problem = MutableStateFlow<String?>(null)

    /** Goes up each time a tile arrives, so the map knows to draw again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    /** Google's data credit for the area on screen, such as "Map data ©2026 Google". */
    val copyright: StateFlow<String> = _copyright.asStateFlow()

    /** Why Google's map isn't drawing, in words for the rider; null while it works. */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    private val client: HttpClient by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000L
                socketTimeoutMillis = 20_000L
                requestTimeoutMillis = 25_000L
            }
        }
    }

    fun init(filesDir: File) {
        if (dir != null) return
        val d = File(filesDir, "door/google-tiles")
        dir = d
        scope.launch { trimDisk(d) }
    }

    /**
     * Google's map in the same greys as the OpenStreetMap one, with shop and business pins off.
     * Without [names], no words at all: the tool draws upright street names over it, so the map
     * can turn the way you're going without turning the names on their side.
     */
    fun look(p: MapPalette, places: Boolean = false, names: Boolean = true): Look {
        val styles = buildJsonArray {
            rule(saturation = -100)
            rule(element = "geometry", color = p.background)
            rule("landscape.man_made", "geometry", color = p.building)
            rule("poi.park", "geometry", color = p.park)
            rule("water", "geometry", color = p.water)
            rule("road", "geometry.stroke", visible = false)
            rule("road", "geometry.fill", color = p.roadMinor)
            rule("road.arterial", "geometry.fill", color = p.roadMedium)
            rule("road.highway", "geometry.fill", color = p.roadMajor)
            rule("transit.line", "geometry", color = p.rail)
            rule("administrative", "geometry", visible = false)
            rule(element = "labels.text.fill", color = p.label)
            rule(element = "labels.text.stroke", color = p.background)
            if (!places) {
                rule("poi", "labels", visible = false)
                rule("poi.park", "labels.text", visible = true)
            } else {
                // Browsing: make sure Google's businesses and their names are drawn.
                rule("poi", "labels", visible = true)
                rule("poi.business", visible = true)
            }
            rule("road", "labels.icon", visible = false)
            if (!names) rule(element = "labels", visible = false)
        }
        return Look("v1-" + styles.toString().hashCode().toUInt().toString(16), styles)
    }

    private fun JsonArrayBuilder.rule(
        feature: String? = null,
        element: String? = null,
        color: Long? = null,
        visible: Boolean? = null,
        saturation: Int? = null,
    ) {
        addJsonObject {
            if (feature != null) put("featureType", feature)
            if (element != null) put("elementType", element)
            putJsonArray("stylers") {
                if (saturation != null) addJsonObject { put("saturation", saturation) }
                if (color != null) addJsonObject { put("color", hex(color)) }
                if (visible != null) addJsonObject { put("visibility", if (visible) "on" else "off") }
            }
        }
    }

    fun peek(key: TileKey, look: Look): Tile? = synchronized(memory) { memory[TileId(look.id, key)] }

    /** Fetches [key] if it isn't here, is stale, or isn't already on its way. */
    fun request(key: TileKey, look: Look) {
        val id = TileId(look.id, key)
        val now = System.currentTimeMillis()
        synchronized(memory) {
            val have = memory[id]
            if (have != null && now < have.refreshAt) return
            if (id in pending) return
            val failed = failedAt[id]
            if (failed != null && now - failed < RETRY_MS) return
            pending.add(id)
        }
        scope.launch {
            val tile = try {
                permits.withPermit { load(id, look) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            synchronized(memory) {
                pending.remove(id)
                if (tile != null) {
                    memory[id] = tile
                    failedAt.remove(id)
                } else {
                    failedAt[id] = System.currentTimeMillis()
                }
            }
            if (tile != null) _version.value = _version.value + 1
        }
    }

    /**
     * Keeps [copyright] right for what's on screen. Asks Google only when the view has moved a
     * long way or changed zoom a lot, and not more than once a minute.
     */
    fun viewport(look: Look, zoom: Int, north: Double, south: Double, east: Double, west: Double) {
        val center = LatLon((north + south) / 2, (east + west) / 2)
        val now = System.currentTimeMillis()
        synchronized(memory) {
            val last = lastViewport
            val moved = last == null || last.first != look.id || abs(last.second - zoom) >= 2 ||
                Geo.distance(last.third, center) > 3_000.0
            if (!moved && _copyright.value.isNotEmpty()) return
            if (now - lastViewportAt < VIEWPORT_GAP_MS) return
            lastViewport = Triple(look.id, zoom, center)
            lastViewportAt = now
        }
        scope.launch {
            try {
                fetchViewport(look, zoom, north, south, east, west)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The line is asked for again when the view next moves.
            }
        }
    }

    private suspend fun fetchViewport(look: Look, zoom: Int, north: Double, south: Double, east: Double, west: Double) {
        val key = apiKey() ?: return
        val session = session(look, key) ?: return
        if (!Quota.take(VIEWPORTS, VIEWPORTS_PER_DAY)) return
        val url = "$VIEWPORT_URL?session=${enc(session.token)}&key=${enc(key)}&zoom=$zoom" +
            "&north=${deg(north)}&south=${deg(south)}&east=${deg(east)}&west=${deg(west)}"
        val response = send {
            method = HttpMethod.Get
            url(url)
        } ?: return
        val text = textOf(response) ?: return
        if (response.status.value != 200) return
        parseJsonObject(text)?.str("copyright")?.trim()?.takeIf { it.isNotEmpty() }?.let { _copyright.value = it }
    }

    private suspend fun load(id: TileId, look: Look): Tile? {
        val now = System.currentTimeMillis()
        val stored = readStored(id)
        if (stored != null && stored.expiresAt > now) {
            return decode(stored.bytes, maxOf(stored.expiresAt, now + KEEP_DRAWING_MS))
        }
        val key = apiKey() ?: return null
        val fetched = fetchTile(id, look, key, stored?.etag, retried = false) ?: return null
        val bytes = fetched.bytes ?: stored?.bytes ?: return null
        val expiresAt = now + fetched.maxAgeSeconds * 1000
        if (!fetched.noStore && (fetched.maxAgeSeconds > 0 || fetched.etag != null)) {
            writeStored(id, fetched.bytes, expiresAt, fetched.etag)
        } else {
            deleteStored(id)
        }
        _problem.value = null
        return decode(bytes, maxOf(expiresAt, now + KEEP_DRAWING_MS))
    }

    private suspend fun fetchTile(id: TileId, look: Look, key: String, etag: String?, retried: Boolean): Fetched? {
        if (System.currentTimeMillis() < pausedUntil) return null
        val session = session(look, key) ?: return null
        if (!Quota.take(TILES, DoorConfig.GOOGLE_TILES_PER_DAY)) {
            report("That's today's ${DoorConfig.GOOGLE_TILES_PER_DAY} Google map tiles, to keep your key free. The map is back tomorrow.")
            return null
        }
        val k = id.key
        val response = send {
            method = HttpMethod.Get
            url("$TILE_URL/${k.z}/${k.x}/${k.y}?session=${enc(session.token)}&key=${enc(key)}")
            if (etag != null) header(HttpHeaders.IfNoneMatch, etag)
        } ?: return null
        val status = response.status.value
        val cache = response.headers[HttpHeaders.CacheControl].orEmpty().lowercase(Locale.US)
        val maxAge = Regex("""max-age=(\d+)""").find(cache)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val noStore = "no-store" in cache
        val newTag = response.headers[HttpHeaders.ETag]
        return when (status) {
            200 -> {
                val bytes = try {
                    response.body<ByteArray>()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return null
                }
                Fetched(bytes, if ("no-cache" in cache) 0L else maxAge, noStore, newTag)
            }
            304 -> Fetched(null, maxAge, noStore, newTag ?: etag)
            else -> {
                val text = textOf(response).orEmpty()
                if (!retried && status in 400..404 && text.contains("session", ignoreCase = true)) {
                    // Sessions last about two weeks: start a new one and try once more.
                    dropSession(look)
                    return fetchTile(id, look, key, etag, retried = true)
                }
                fail(status, text)
                null
            }
        }
    }

    /** The key from Settings. A new key clears an old key's pause and problem. */
    private fun apiKey(): String? {
        val key = DoorStore.settings.value.googleKey.trim()
        if (key.isEmpty()) {
            report("Add your Google API key in Settings to see Google's map.")
            return null
        }
        val tag = tag(key)
        if (tag != keyTag) {
            keyTag = tag
            pausedUntil = 0L
            _problem.value = null
            synchronized(memory) { failedAt.clear() }
        }
        return key
    }

    private suspend fun session(look: Look, key: String): Session? = sessionLock.withLock {
        val tag = tag(key)
        val now = System.currentTimeMillis()
        val known = sessions[look.id] ?: readSession(look.id)
        if (known != null && known.keyTag == tag && known.expiresAt - DAY_MS > now) {
            sessions[look.id] = known
            return@withLock known
        }
        if (now < pausedUntil) return@withLock null
        if (!Quota.take(SESSIONS, SESSIONS_PER_DAY)) {
            report("Google's map couldn't start today. It will try again tomorrow.")
            return@withLock null
        }
        val created = createSession(look, key, tag) ?: return@withLock null
        sessions[look.id] = created
        writeSession(look.id, created)
        created
    }

    private suspend fun dropSession(look: Look) {
        sessionLock.withLock {
            sessions.remove(look.id)
            sessionFile(look.id)?.delete()
        }
    }

    private suspend fun createSession(look: Look, key: String, tag: String): Session? {
        val body = buildJsonObject {
            put("mapType", "roadmap")
            put("language", "en-US")
            put("region", "US")
            // Labels sized for a sharp phone screen, on 512-pixel tiles.
            put("scale", "scaleFactor2x")
            put("highDpi", true)
            put("styles", look.styles)
        }
        val response = send {
            method = HttpMethod.Post
            url("$SESSION_URL?key=${enc(key)}")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        } ?: return null
        val text = textOf(response) ?: return null
        val status = response.status.value
        if (status != 200) {
            fail(status, text)
            return null
        }
        val o = parseJsonObject(text) ?: return null
        val token = o.str("session") ?: return null
        val expiry = o.str("expiry")?.toLongOrNull() ?: o.long("expiry") ?: (System.currentTimeMillis() / 1000 + 13 * 86_400L)
        return Session(token, expiry * 1000, tag)
    }

    private fun fail(status: Int, text: String) {
        val message = GoogleParse.errorMessage(text)
        when (status) {
            400, 401, 403 -> {
                pausedUntil = System.currentTimeMillis() + 10 * 60_000L
                report("Google turned the key down for the map: ${message ?: "check that Map Tiles API is allowed for it"}")
            }
            429 -> {
                pausedUntil = System.currentTimeMillis() + 5 * 60_000L
                report("Google's map limit for this key was reached. Trying again in a few minutes.")
            }
            // Anything else is a hiccup: the tile is tried again shortly.
            else -> Unit
        }
    }

    private fun report(text: String) {
        _problem.value = text
    }

    private suspend fun send(block: HttpRequestBuilder.() -> Unit): HttpResponse? = try {
        client.request(block)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        null
    } catch (e: Exception) {
        null
    }

    private suspend fun textOf(response: HttpResponse): String? = try {
        response.bodyAsText()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun decode(bytes: ByteArray, refreshAt: Long): Tile? {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        val bitmap: Bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return Tile(bitmap.asImageBitmap(), refreshAt)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** An ARGB colour as Google's "#rrggbb". */
    private fun hex(c: Long): String = "#" + (c and 0xffffffL).toString(16).padStart(6, '0')

    private fun deg(v: Double): String = "%.6f".format(Locale.US, v)

    /** A short fingerprint of the key, so files can tell keys apart without holding one. */
    private fun tag(key: String): String = key.hashCode().toUInt().toString(16)

    private fun tileFile(id: TileId): File? = dir?.let { File(it, "${id.look}/${id.key.z}/${id.key.x}/${id.key.y}.png") }

    private fun metaFile(tile: File): File = File(tile.parentFile, tile.name + ".meta")

    private fun sessionFile(lookId: String): File? = dir?.let { File(it, "$lookId/session.json") }

    private fun readStored(id: TileId): Stored? {
        val f = tileFile(id)?.takeIf { it.exists() } ?: return null
        return try {
            val meta = metaFile(f).readText().lines()
            val expiresAt = meta.getOrNull(0)?.trim()?.toLongOrNull() ?: return null
            Stored(f.readBytes(), expiresAt, meta.getOrNull(1)?.trim()?.ifEmpty { null })
        } catch (e: IOException) {
            null
        }
    }

    /** Saves a tile and when it expires; with no [bytes] (a 304), only the expiry moves. */
    private fun writeStored(id: TileId, bytes: ByteArray?, expiresAt: Long, etag: String?) {
        val f = tileFile(id) ?: return
        try {
            f.parentFile?.mkdirs()
            if (bytes != null) writeAtomically(f, bytes)
            writeAtomically(metaFile(f), "$expiresAt\n${etag.orEmpty()}".toByteArray())
        } catch (e: IOException) {
            // A tile that can't be kept is still drawn this time.
        }
    }

    private fun deleteStored(id: TileId) {
        val f = tileFile(id) ?: return
        f.delete()
        metaFile(f).delete()
    }

    private fun readSession(lookId: String): Session? {
        val o = runCatching { sessionFile(lookId)?.takeIf { it.exists() }?.readText()?.let(::parseJsonObject) }.getOrNull()
            ?: return null
        val token = o.str("token") ?: return null
        val expiresAt = o.long("expiresAt") ?: return null
        val tag = o.str("keyTag") ?: return null
        return Session(token, expiresAt, tag)
    }

    private fun writeSession(lookId: String, s: Session) {
        val f = sessionFile(lookId) ?: return
        val json = buildJsonObject {
            put("token", s.token)
            put("expiresAt", s.expiresAt)
            put("keyTag", s.keyTag)
        }
        try {
            f.parentFile?.mkdirs()
            writeAtomically(f, json.toString().toByteArray())
        } catch (e: IOException) {
            // The session is kept in memory for this run.
        }
    }

    private fun writeAtomically(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    /**
     * Drops tiles past their expiry that can't be checked with Google cheaply (no ETag), anything
     * a month past expiry, then the least recently used until the cache is under [DISK_BYTES].
     */
    private fun trimDisk(d: File) {
        val now = System.currentTimeMillis()
        val kept = ArrayList<File>()
        for (f in d.walkTopDown().filter { it.isFile && it.name.endsWith(".png") }) {
            val meta = metaFile(f)
            val lines = runCatching { meta.readText().lines() }.getOrNull()
            val expiresAt = lines?.getOrNull(0)?.trim()?.toLongOrNull()
            val etag = lines?.getOrNull(1)?.trim().orEmpty()
            val gone = expiresAt == null || (expiresAt < now && etag.isEmpty()) || expiresAt < now - 30 * DAY_MS
            if (gone) {
                f.delete()
                meta.delete()
            } else {
                kept.add(f)
            }
        }
        var total = kept.sumOf { it.length() }
        if (total <= DISK_BYTES) return
        for (f in kept.sortedBy { it.lastModified() }) {
            if (total <= DISK_BYTES * 3 / 4) break
            total -= f.length()
            f.delete()
            metaFile(f).delete()
        }
    }
}
