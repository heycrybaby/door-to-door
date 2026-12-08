package tool.door.location

import android.Manifest
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.thelightphone.sdk.callRemoteServiceMethod
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.getOrNull
import tool.door.DoorConfig
import tool.door.api.LatLon
import tool.door.api.num
import tool.door.api.long
import tool.door.api.parseJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import tool.door.trip.Fix

/**
 * GPS through LightOS. LightOS keeps listening while any tool has asked in the last minute or so,
 * so the feed renews that request every [DoorConfig.LOCATION_LEASE_RENEW_SECONDS] and reads the
 * latest position every couple of seconds. It runs only while a screen that needs it is showing.
 */
object LocationFeed {
    enum class Status { UNKNOWN, NO_PERMISSION, SEARCHING, OK, UNAVAILABLE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var users = 0

    private val _fix = MutableStateFlow<Fix?>(null)

    /** The latest position; older ones stay until a newer one arrives. */
    val fix: StateFlow<Fix?> = _fix.asStateFlow()

    /** Gaps, in ms, between the last few new positions LightOS handed over. */
    private val gaps = ArrayDeque<Long>()

    /**
     * How often LightOS has been giving a new position, as a typical gap in seconds, or null
     * before there are enough readings. Settings shows it.
     */
    val typicalGapSeconds: Double?
        @Synchronized get() = if (gaps.size < 5) null else gaps.sorted()[gaps.size / 2] / 1000.0

    @Synchronized
    private fun noteGap(ms: Long) {
        if (ms <= 0 || ms > 60_000) return
        gaps.addLast(ms)
        while (gaps.size > 40) gaps.removeFirst()
    }

    private val _status = MutableStateFlow(Status.UNKNOWN)
    val status: StateFlow<Status> = _status.asStateFlow()

    private var warm = false
    private var saveFile: java.io.File? = null
    private var savedAt = 0L

    /** Where you were when the tool last had a position, kept across restarts. */
    @Volatile
    private var lastSaved: Fix? = null

    /** Loads where you last were, so planning can start from it before GPS answers. */
    fun init(filesDir: java.io.File) {
        val f = java.io.File(filesDir, "door/last-position.json")
        saveFile = f
        runCatching {
            val o = parseJsonObject(f.readText()) ?: return
            val lat = o.num("lat") ?: return
            val lon = o.num("lon") ?: return
            val at = o.long("at") ?: return
            lastSaved = Fix(LatLon(lat, lon), o.num("accuracy") ?: 999.0, Instant.ofEpochMilli(at))
        }
    }

    private fun remember(fix: Fix) {
        lastSaved = fix
        val now = System.currentTimeMillis()
        if (now - savedAt < 60_000) return
        savedAt = now
        val f = saveFile ?: return
        val json = buildJsonObject {
            put("lat", fix.pos.lat)
            put("lon", fix.pos.lon)
            put("accuracy", fix.accuracy)
            put("at", fix.time.toEpochMilli())
        }
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(json.toString())
        }
    }

    /**
     * GPS on while the tool is open, so it has found the satellites by the time you've picked
     * where to go. [cool] turns it off when the tool goes to the background.
     */
    @Synchronized
    fun warm() {
        if (warm) return
        warm = true
        acquire()
    }

    @Synchronized
    fun cool() {
        if (!warm) return
        warm = false
        release()
    }

    /** The latest position if it's from the last [maxAgeSeconds], without waiting. */
    fun recent(maxAgeSeconds: Long = 120): Fix? =
        _fix.value?.takeIf { it.time.isAfter(Instant.now().minusSeconds(maxAgeSeconds)) }

    /**
     * A rough idea of where you are while GPS is still searching: your last position from the
     * past [maxAgeMinutes], else the default place set in LightOS.
     */
    suspend fun lastKnown(maxAgeMinutes: Long = 60): LatLon? {
        val cutoff = Instant.now().minusSeconds(maxAgeMinutes * 60)
        (_fix.value ?: lastSaved)?.takeIf { it.time.isAfter(cutoff) }?.let { return it.pos }
        return defaultLocation()
    }

    @Synchronized
    fun acquire() {
        users++
        if (job?.isActive == true) return
        job = scope.launch { run() }
    }

    /** Starts GPS again if someone wants it but it stopped, e.g. before permission was granted. */
    @Synchronized
    fun retry() {
        if (users > 0 && job?.isActive != true) job = scope.launch { run() }
    }

    @Synchronized
    fun release() {
        users = (users - 1).coerceAtLeast(0)
        if (users == 0) {
            job?.cancel()
            job = null
        }
    }

    suspend fun hasPermission(): Boolean =
        checkPermission(Manifest.permission.ACCESS_FINE_LOCATION).getOrNull()?.permissionResult ==
            LightServiceMethod.GetPermission.Result.Granted

    private suspend fun run() {
        if (!hasPermission()) {
            _status.value = Status.NO_PERMISSION
            return
        }
        if (_status.value != Status.OK) _status.value = Status.SEARCHING
        var lastLease = 0L
        try {
            while (scope.isActive) {
                val now = System.currentTimeMillis()
                if (now - lastLease >= DoorConfig.LOCATION_LEASE_RENEW_SECONDS * 1000) {
                    val lease = callRemoteServiceMethod(LightServiceMethod.RequestLocationUpdates, Unit)
                    if (lease.getOrNull() == null) {
                        // LightOS turned the request down: the trip screen says so and guides by the timetable.
                        _status.value = Status.UNAVAILABLE
                    }
                    lastLease = now
                }
                read()?.let { fresh ->
                    val old = _fix.value
                    if (old == null || fresh.time.isAfter(old.time)) {
                        if (old != null) noteGap(fresh.time.toEpochMilli() - old.time.toEpochMilli())
                        _fix.value = fresh
                        remember(fresh)
                    }
                    _status.value = Status.OK
                }
                delay(DoorConfig.LOCATION_POLL_MS)
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                callRemoteServiceMethod(LightServiceMethod.ReleaseLocationUpdates, Unit)
            }
        }
    }

    private suspend fun read(): Fix? {
        val r = callRemoteServiceMethod(LightServiceMethod.GetCurrentLocation, Unit).getOrNull() ?: return null
        val lat = r.latitude ?: return null
        val lon = r.longitude ?: return null
        if (lat == 0.0 && lon == 0.0) return null
        return Fix(
            pos = LatLon(lat, lon),
            accuracy = r.accuracyMeters ?: 999.0,
            time = r.timestampMs?.let(Instant::ofEpochMilli) ?: Instant.now(),
        )
    }

    /**
     * A position to plan from: a recent one if LightOS has it, else a fresh one (waiting up to
     * [waitMs]), else null.
     */
    suspend fun current(maxAgeSeconds: Long = 120, waitMs: Long = 12_000): Fix? {
        if (!hasPermission()) {
            _status.value = Status.NO_PERMISSION
            return null
        }
        val cutoff = Instant.now().minusSeconds(maxAgeSeconds)
        _fix.value?.takeIf { it.time.isAfter(cutoff) }?.let { return it }
        read()?.takeIf { it.time.isAfter(cutoff) }?.let {
            _fix.value = it
            return it
        }
        acquire()
        try {
            return withTimeoutOrNull(waitMs) {
                var found: Fix? = null
                while (found == null) {
                    found = _fix.value?.takeIf { it.time.isAfter(cutoff) }
                    if (found == null) delay(500)
                }
                found
            }
        } finally {
            release()
        }
    }

    /** The default location the person set in LightOS, for planning without GPS. */
    suspend fun defaultLocation(): LatLon? {
        val r = callRemoteServiceMethod(LightServiceMethod.GetDefaultLocation, Unit).getOrNull() ?: return null
        val lat = r.latitude ?: return null
        val lon = r.longitude ?: return null
        if (lat == 0.0 && lon == 0.0) return null
        return LatLon(lat, lon)
    }
}
