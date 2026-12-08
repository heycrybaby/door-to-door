package tool.door.store

import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import tool.door.api.obj
import tool.door.api.parseJsonObject
import tool.door.api.str

/**
 * Daily counters for calls that cost something: Google requests on the rider's own key, so the
 * tool stays inside Google's free monthly amounts. Kept in a small file, so restarting the tool
 * doesn't reset the day's count.
 */
object Quota {
    private var file: File? = null
    private var day = ""
    private val counts = HashMap<String, Int>()
    private var lastWrite = 0L

    @Synchronized
    fun init(dir: File) {
        file = File(dir, "quota.json")
        val o = runCatching { file?.takeIf { it.exists() }?.readText()?.let(::parseJsonObject) }.getOrNull()
        day = o?.str("day").orEmpty()
        counts.clear()
        o?.obj("counts")?.forEach { (name, value) ->
            value.toString().trim('"').toIntOrNull()?.let { counts[name] = it }
        }
        roll()
    }

    /** How many times [name] was used today. */
    @Synchronized
    fun used(name: String): Int {
        roll()
        return counts[name] ?: 0
    }

    /** Counts one use of [name], unless [limit] is already reached: then false, and nothing counts. */
    @Synchronized
    fun take(name: String, limit: Int): Boolean {
        roll()
        val n = counts[name] ?: 0
        if (n >= limit) return false
        counts[name] = n + 1
        save(force = false)
        return true
    }

    private fun roll() {
        val today = LocalDate.now().toString()
        if (today != day) {
            day = today
            counts.clear()
            save(force = true)
        }
    }

    /** Map tiles count up quickly; the file is rewritten at most every few seconds. */
    private fun save(force: Boolean) {
        val f = file ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastWrite < 3_000) return
        lastWrite = now
        val json = buildJsonObject {
            put("day", day)
            put("counts", buildJsonObject { counts.forEach { (k, v) -> put(k, v) } })
        }
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        } catch (e: IOException) {
            // Counting still works for this session.
        }
    }
}
