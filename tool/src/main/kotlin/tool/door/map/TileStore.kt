package tool.door.map

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import tool.door.DoorConfig

/**
 * Map tiles from the OSM US tile service, kept on the phone so the map still draws with no signal
 * on routes you've walked before. Follows the service's rules: it says who is asking, keeps
 * tiles for the day the server allows, backs off when told to, and never downloads ahead.
 */
object TileStore {
    private const val MEMORY_TILES = 40
    private const val DISK_BYTES = 40L * 1024 * 1024
    private const val FRESH_MS = 24L * 60 * 60 * 1000
    private const val RETRY_MS = 30_000L
    private const val TROUBLE_AFTER = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(2)
    private var dir: File? = null

    private val memory = object : LinkedHashMap<TileKey, TileGeometry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TileKey, TileGeometry>) = size > MEMORY_TILES
    }
    private val pending = HashSet<TileKey>()
    private val failedAt = HashMap<TileKey, Long>()

    @Volatile
    private var pausedUntil = 0L

    private val _version = MutableStateFlow(0)

    /** Goes up each time a tile arrives, so the map knows to draw again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    /** Goes up each time a tile arrives or fails, so a search waiting on tiles knows to look again. */
    private val settled = MutableStateFlow(0)

    private var failuresInRow = 0
    private val _trouble = MutableStateFlow(false)

    /**
     * The tile server isn't answering (several failures in a row, or it asked us to wait). Google
     * trips then go back to Google's own street names, which need the map north up.
     */
    val trouble: StateFlow<Boolean> = _trouble.asStateFlow()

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
        val d = File(filesDir, "door/tiles")
        dir = d
        scope.launch { trimDisk(d) }
    }

    fun peek(key: TileKey): TileGeometry? = synchronized(memory) { memory[key] }

    /** Starts loading [key] if it isn't loaded, loading, or recently failed. */
    fun request(key: TileKey) {
        val now = System.currentTimeMillis()
        synchronized(memory) {
            if (memory.containsKey(key) || key in pending) return
            val failed = failedAt[key]
            if (failed != null && now - failed < RETRY_MS) return
            pending.add(key)
        }
        scope.launch {
            val geometry = try {
                permits.withPermit { load(key) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            synchronized(memory) {
                pending.remove(key)
                if (geometry != null) {
                    memory[key] = geometry
                    failedAt.remove(key)
                    failuresInRow = 0
                } else {
                    failedAt[key] = System.currentTimeMillis()
                    failuresInRow++
                }
                _trouble.value = failuresInRow >= TROUBLE_AFTER || System.currentTimeMillis() < pausedUntil
            }
            if (geometry != null) _version.value = _version.value + 1
            settled.update { it + 1 }
        }
    }

    /**
     * The tiles under a search, waiting up to [waitMs] for any still loading. Only the tiles the
     * search covers are asked for, the same ones the map shows for that spot. Tiles that don't
     * arrive in time are left out.
     */
    suspend fun gather(keys: List<TileKey>, waitMs: Long): List<Pair<TileKey, TileGeometry>> {
        keys.forEach(::request)
        withTimeoutOrNull(waitMs) {
            settled.first { keys.all { k -> peek(k) != null || !loading(k) } }
        }
        return keys.mapNotNull { k -> peek(k)?.let { k to it } }
    }

    private fun loading(key: TileKey): Boolean = synchronized(memory) { key in pending }

    private suspend fun load(key: TileKey): TileGeometry? {
        val file = dir?.let { File(it, "${key.z}/${key.x}/${key.y}.mvt") }
        val cached = file?.takeIf { it.exists() }
        val fresh = cached != null && System.currentTimeMillis() - cached.lastModified() < FRESH_MS
        var bytes: ByteArray? = if (cached != null) runCatching { cached.readBytes() }.getOrNull() else null
        if (!fresh) {
            // Stale or missing: ask the server. Offline, the old copy (if any) still draws.
            val fetched = fetch(key)
            if (fetched != null) {
                bytes = fetched
                if (file != null) save(file, fetched)
            }
        }
        val data = bytes ?: return null
        if (data.isEmpty()) return TileGeometry.EMPTY
        return MapStyle.build(Mvt.decode(data, MapStyle.LAYERS))
    }

    private suspend fun fetch(key: TileKey): ByteArray? {
        if (System.currentTimeMillis() < pausedUntil) return null
        val url = DoorConfig.TILE_URL
            .replace("{z}", key.z.toString())
            .replace("{x}", key.x.toString())
            .replace("{y}", key.y.toString())
        return try {
            val response = client.request {
                method = HttpMethod.Get
                url(url)
                header(HttpHeaders.UserAgent, DoorConfig.USER_AGENT)
                header(HttpHeaders.Referrer, DoorConfig.CONTACT_URL)
            }
            when (response.status.value) {
                200 -> response.body<ByteArray>()
                204, 404 -> ByteArray(0)
                429 -> {
                    pausedUntil = System.currentTimeMillis() + 5 * 60_000L
                    null
                }
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun save(file: File, bytes: ByteArray) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: IOException) {
            // A tile that can't be cached is still drawn this time.
        }
    }

    /** Keeps the cache under [DISK_BYTES] by dropping the least recently used tiles. */
    private fun trimDisk(d: File) {
        val files = d.walkTopDown().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total <= DISK_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_BYTES * 3 / 4) break
            total -= f.length()
            f.delete()
        }
    }
}
