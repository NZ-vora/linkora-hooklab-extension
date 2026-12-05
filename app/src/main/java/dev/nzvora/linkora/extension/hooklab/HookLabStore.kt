package dev.nzvora.linkora.extension.hooklab

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONArray
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object HookLabStore {
    private const val PREFS_NAME = "hooklab_extension_private"
    private const val CAPTURES_FILE = "hooklab_captures.json"
    private const val MAX_CAPTURES = 200

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val secureRandom = SecureRandom()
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
        val redact = p.getBoolean("redactSecrets", true)
        val list = loadCapturesLocked(context, redact)
        val errors = list.count { it.statusCode >= 400 }
        val avgMs = if (list.isEmpty()) 0 else list.sumOf { it.latencyMs } / list.size
        val token = getOrCreateAuthTokenLocked(p)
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
            redactSecrets = redact,
            requireAuthToken = p.getBoolean("requireAuthToken", true),
            proxyAuthToken = token,
            darkTheme = p.getBoolean("darkTheme", false),
            totalCaptured = list.size,
            errorCount = errors,
            avgLatencyMs = avgMs,
        )
    }

    fun captures(context: Context): List<CapturedExchange> = synchronized(lock) {
        val redact = prefs(context).getBoolean("redactSecrets", true)
        loadCapturesLocked(context, redact).toList()
    }

    fun nextCaptureId(context: Context): Long = synchronized(lock) {
        val p = prefs(context)
        val redact = p.getBoolean("redactSecrets", true)
        val list = loadCapturesLocked(context, redact)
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

    fun awaitProxyStarted(context: Context, timeoutMs: Long = 5_000L): HookLabSnapshot {
        val latch = CountDownLatch(1)
        val listener: () -> Unit = {
            val s = snapshot(context)
            if (s.proxyRunning || s.proxyError.isNotBlank()) {
                latch.countDown()
            }
        }
        addListener(listener)
        try {
            val initial = snapshot(context)
            if (initial.proxyRunning || initial.proxyError.isNotBlank()) {
                return initial
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return snapshot(context)
        } finally {
            removeListener(listener)
        }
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
            val p = prefs(context)
            p.edit().putBoolean("redactSecrets", enabled).apply()
            if (enabled) {
                val list = loadCapturesLocked(context, redact = true)
                val scrubbed = list.map { HookLabFormatter.redactExchange(it) }
                if (scrubbed != list) {
                    list.clear()
                    list.addAll(scrubbed)
                    persistCapturesLocked(context, list)
                }
            }
        }
        notifyListeners()
    }

    fun setRequireAuthToken(context: Context, required: Boolean) {
        synchronized(lock) {
            prefs(context).edit().putBoolean("requireAuthToken", required).apply()
        }
        notifyListeners()
    }

    fun rotateAuthToken(context: Context): String {
        val next = synchronized(lock) {
            val p = prefs(context)
            val generated = generateToken()
            p.edit().putString("proxyAuthToken", generated).apply()
            generated
        }
        notifyListeners()
        return next
    }

    fun setDarkTheme(context: Context, enabled: Boolean) {
        synchronized(lock) {
            prefs(context).edit().putBoolean("darkTheme", enabled).apply()
        }
        notifyListeners()
    }

    fun recordCapture(context: Context, exchange: CapturedExchange) {
        synchronized(lock) {
            val redact = prefs(context).getBoolean("redactSecrets", true)
            val sanitized = if (redact) {
                HookLabFormatter.redactExchange(exchange)
            } else {
                HookLabFormatter.stripProxyAuthFromExchange(exchange)
            }
            val list = loadCapturesLocked(context, redact)
            list.add(0, sanitized)
            while (list.size > MAX_CAPTURES) {
                list.removeAt(list.lastIndex)
            }
            persistCapturesLocked(context, list)
        }
        notifyListeners()
    }

    fun clearCaptures(context: Context) {
        synchronized(lock) {
            val redact = prefs(context).getBoolean("redactSecrets", true)
            val list = loadCapturesLocked(context, redact)
            list.clear()
            persistCapturesLocked(context, list)
        }
        notifyListeners()
    }

    private fun getOrCreateAuthTokenLocked(p: SharedPreferences): String {
        val existing = p.getString("proxyAuthToken", null)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val generated = generateToken()
        p.edit().putString("proxyAuthToken", generated).apply()
        return generated
    }

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun loadCapturesLocked(context: Context, redact: Boolean): MutableList<CapturedExchange> {
        cachedCaptures?.let { return it }
        val file = File(context.applicationContext.filesDir, CAPTURES_FILE)
        val parsed = mutableListOf<CapturedExchange>()
        var changedOnLoad = false
        if (file.exists()) {
            runCatching {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val raw = CapturedExchange.fromJson(obj)
                    val clean = if (redact) {
                        HookLabFormatter.redactExchange(raw)
                    } else {
                        HookLabFormatter.stripProxyAuthFromExchange(raw)
                    }
                    if (clean != raw) changedOnLoad = true
                    parsed.add(clean)
                }
            }
        }
        cachedCaptures = parsed
        if (changedOnLoad) {
            persistCapturesLocked(context, parsed)
        }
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
