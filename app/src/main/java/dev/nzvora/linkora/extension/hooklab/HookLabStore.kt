package dev.nzvora.linkora.extension.hooklab

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

object HookLabStore {
    private const val PREFS_NAME = "hooklab_extension_private"
    private const val CAPTURES_FILE = "hooklab_captures.json"
    private const val MAX_CAPTURES = 200

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private var cachedCaptures: MutableList<CapturedExchange>? = null
    @Volatile
    private var liveProxyRunning = false

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun snapshot(context: Context): HookLabSnapshot = synchronized(lock) {
        val p = prefs(context)
        val list = loadCapturesLocked(context)
        val errors = list.count { it.statusCode >= 400 }
        val avgMs = if (list.isEmpty()) 0 else list.sumOf { it.latencyMs } / list.size
        HookLabSnapshot(
            projectId = p.getString("projectId", "").orEmpty(),
            projectName = p.getString("projectName", "").orEmpty(),
            localPort = p.getInt("localPort", 0).takeIf { it in 1..65535 } ?: 0,
            projectSource = p.getString("projectSource", "").orEmpty(),
            proxyPort = p.getInt("proxyPort", HookLabSnapshot.DEFAULT_PROXY_PORT)
                .takeIf { it in 1024..65535 } ?: HookLabSnapshot.DEFAULT_PROXY_PORT,
            proxyRunning = liveProxyRunning,
            proxyError = p.getString("proxyError", "").orEmpty(),
            captureMode = CaptureMode.fromWire(p.getString("captureMode", CaptureMode.FORWARD.wireValue)),
            redactSecrets = p.getBoolean("redactSecrets", true),
            darkTheme = p.getBoolean("darkTheme", false),
            totalCaptured = list.size,
            errorCount = errors,
            avgLatencyMs = avgMs,
        )
    }

    fun captures(context: Context): List<CapturedExchange> = synchronized(lock) {
        loadCapturesLocked(context).toList()
    }

    fun findCapture(context: Context, id: Long): CapturedExchange? = synchronized(lock) {
        loadCapturesLocked(context).firstOrNull { it.id == id }
    }

    fun nextCaptureId(context: Context): Long = synchronized(lock) {
        val p = prefs(context)
        val list = loadCapturesLocked(context)
        val maxExisting = list.maxOfOrNull { it.id } ?: 0L
        val current = p.getLong("nextCaptureId", 1L).coerceAtLeast(maxExisting + 1L)
        p.edit().putLong("nextCaptureId", current + 1L).apply()
        current
    }

    fun applyHostProject(
        context: Context,
        projectId: String,
        projectName: String,
        localPort: Int,
        source: String,
    ) {
        synchronized(lock) {
            val p = prefs(context)
            val prevId = p.getString("projectId", "").orEmpty()
            val prevName = p.getString("projectName", "").orEmpty()
            val prevPort = p.getInt("localPort", 0)
            val nextId = projectId.trim().take(128).ifEmpty { prevId }
            val nextName = projectName.trim().take(128).ifEmpty { prevName }
            val nextPort = if (localPort in 1..65535) localPort else prevPort
            p.edit()
                .putString("projectId", nextId)
                .putString("projectName", nextName)
                .putInt("localPort", nextPort)
                .putString("projectSource", source)
                .apply()
        }
        notifyListeners()
    }

    fun updateProxyState(
        context: Context,
        running: Boolean,
        port: Int? = null,
        error: String = "",
    ) {
        synchronized(lock) {
            liveProxyRunning = running
            val editor = prefs(context).edit()
                .putString("proxyError", error.take(300))
            if (port != null && port in 1024..65535) {
                editor.putInt("proxyPort", port)
            }
            editor.apply()
        }
        notifyListeners()
    }

    fun setCaptureMode(context: Context, mode: CaptureMode) {
        synchronized(lock) {
            prefs(context).edit().putString("captureMode", mode.wireValue).apply()
        }
        notifyListeners()
    }

    fun setProxyPort(context: Context, port: Int) {
        if (port !in 1024..65535) return
        synchronized(lock) {
            prefs(context).edit().putInt("proxyPort", port).apply()
        }
        notifyListeners()
    }

    fun setRedactSecrets(context: Context, enabled: Boolean) {
        synchronized(lock) {
            prefs(context).edit().putBoolean("redactSecrets", enabled).apply()
        }
        notifyListeners()
    }

    fun setDarkTheme(context: Context, enabled: Boolean) {
        synchronized(lock) {
            prefs(context).edit().putBoolean("darkTheme", enabled).apply()
        }
        notifyListeners()
    }

    fun recordCapture(context: Context, exchange: CapturedExchange) {
        synchronized(lock) {
            val list = loadCapturesLocked(context)
            list.add(0, exchange)
            while (list.size > MAX_CAPTURES) {
                list.removeAt(list.lastIndex)
            }
            persistCapturesLocked(context, list)
        }
        notifyListeners()
    }

    fun clearCaptures(context: Context) {
        synchronized(lock) {
            val list = loadCapturesLocked(context)
            list.clear()
            persistCapturesLocked(context, list)
        }
        notifyListeners()
    }

    private fun loadCapturesLocked(context: Context): MutableList<CapturedExchange> {
        cachedCaptures?.let { return it }
        val file = File(context.applicationContext.filesDir, CAPTURES_FILE)
        val parsed = mutableListOf<CapturedExchange>()
        if (file.exists()) {
            runCatching {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    parsed.add(CapturedExchange.fromJson(obj))
                }
            }
        }
        cachedCaptures = parsed
        return parsed
    }

    private fun persistCapturesLocked(context: Context, list: List<CapturedExchange>) {
        val dir = context.applicationContext.filesDir
        val target = File(dir, CAPTURES_FILE)
        val temp = File(dir, "$CAPTURES_FILE.tmp")
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        temp.writeText(arr.toString(), Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.writeText(arr.toString(), Charsets.UTF_8)
            temp.delete()
        }
    }
}
