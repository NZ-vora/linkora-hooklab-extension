package dev.nzvora.linkora.extension.hooklab

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CaptureMode(val wireValue: String, val label: String) {
    FORWARD("forward", "Proxy Forward"),
    SINK("sink", "Webhook Sink");

    companion object {
        fun fromWire(value: String?): CaptureMode =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: FORWARD
    }
}

data class CapturedExchange(
    val id: Long,
    val timestampMs: Long,
    val timeLabel: String,
    val method: String,
    val path: String,
    val statusCode: Int,
    val latencyMs: Int,
    val modeLabel: String,
    val requestHeaders: Map<String, String>,
    val requestBody: String,
    val responseHeaders: Map<String, String>,
    val responseBody: String,
    val truncated: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("timeLabel", timeLabel)
        put("method", method)
        put("path", path)
        put("statusCode", statusCode)
        put("latencyMs", latencyMs)
        put("modeLabel", modeLabel)
        put("requestHeaders", mapToJson(requestHeaders))
        put("requestBody", requestBody)
        put("responseHeaders", mapToJson(responseHeaders))
        put("responseBody", responseBody)
        put("truncated", truncated)
    }

    companion object {
        fun fromJson(obj: JSONObject): CapturedExchange = CapturedExchange(
            id = obj.optLong("id", 0L),
            timestampMs = obj.optLong("timestampMs", 0L),
            timeLabel = obj.optString("timeLabel", ""),
            method = obj.optString("method", "GET"),
            path = obj.optString("path", "/"),
            statusCode = obj.optInt("statusCode", 0),
            latencyMs = obj.optInt("latencyMs", 0),
            modeLabel = obj.optString("modeLabel", ""),
            requestHeaders = jsonToMap(obj.optJSONObject("requestHeaders")),
            requestBody = obj.optString("requestBody", ""),
            responseHeaders = jsonToMap(obj.optJSONObject("responseHeaders")),
            responseBody = obj.optString("responseBody", ""),
            truncated = obj.optBoolean("truncated", false),
        )

        private fun mapToJson(map: Map<String, String>): JSONObject = JSONObject().apply {
            map.forEach { (k, v) -> put(k, v) }
        }

        private fun jsonToMap(obj: JSONObject?): Map<String, String> {
            if (obj == null) return emptyMap()
            val out = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out[key] = obj.optString(key, "")
            }
            return out
        }
    }
}

data class ReplayRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
)

data class ReplayResult(
    val statusCode: Int,
    val latencyMs: Int,
    val headers: Map<String, String>,
    val body: String,
    val error: String? = null,
)

data class HookLabSnapshot(
    val projectId: String = "",
    val projectName: String = "",
    val localPort: Int = 0,
    val projectSource: String = "",
    val proxyPort: Int = DEFAULT_PROXY_PORT,
    val proxyRunning: Boolean = false,
    val proxyError: String = "",
    val captureMode: CaptureMode = CaptureMode.FORWARD,
    val redactSecrets: Boolean = true,
    val darkTheme: Boolean = false,
    val totalCaptured: Int = 0,
    val errorCount: Int = 0,
    val avgLatencyMs: Int = 0,
) {
    companion object {
        const val DEFAULT_PROXY_PORT = 8890
        const val SOURCE_LINKORA = "linkora"
        const val SOURCE_MANUAL = "manual"
    }
}

object HookLabFormatter {
    const val MAX_STORED_BODY_BYTES = 64 * 1024
    private val sensitiveHeaderNames = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "stripe-signature",
        "x-hub-signature-256",
        "x-hub-signature",
        "x-telegram-bot-api-secret-token",
        "x-webhook-secret",
    )

    fun formatTime(timestampMs: Long): String {
        val formatter = SimpleDateFormat("HH:mm:ss", Locale.US)
        return formatter.format(Date(timestampMs))
    }

    fun maskHeaders(headers: Map<String, String>, redact: Boolean): String {
        if (headers.isEmpty()) return "(no headers)"
        return headers.entries.joinToString("\n") { (key, value) ->
            val shown = if (redact && key.lowercase(Locale.US) in sensitiveHeaderNames) {
                val prefix = value.take(6)
                "$prefix••••••••"
            } else {
                value
            }
            "$key: $shown"
        }
    }

    fun prettyBody(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "(empty body)"
        return try {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                else -> raw
            }
        } catch (_: Exception) {
            raw
        }
    }

    fun formatHeadersJson(headers: Map<String, String>): String {
        val json = JSONObject()
        headers.forEach { (k, v) ->
            if (!k.equals("Host", ignoreCase = true) && !k.equals("Content-Length", ignoreCase = true)) {
                json.put(k, v)
            }
        }
        return json.toString(2)
    }

    fun parseHeadersJson(jsonText: String): Map<String, String> {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val json = JSONObject(trimmed)
        val out = linkedMapOf<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next().trim()
            if (key.isNotEmpty() && !key.contains('\r') && !key.contains('\n')) {
                val value = json.optString(key, "").replace("\r", "").replace("\n", " ")
                out[key] = value
            }
        }
        return out
    }

    fun buildCurl(baseUrl: String, exchange: CapturedExchange, redact: Boolean): String {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = if (exchange.path.startsWith("/")) exchange.path else "/${exchange.path}"
        val parts = mutableListOf("curl -X ${exchange.method} ${shellQuote("$cleanBase$cleanPath")}")
        exchange.requestHeaders.forEach { (k, v) ->
            if (k.equals("Host", ignoreCase = true) || k.equals("Content-Length", ignoreCase = true)) return@forEach
            val value = if (redact && k.lowercase(Locale.US) in sensitiveHeaderNames) {
                "<REDACTED>"
            } else {
                v
            }
            parts.add("-H ${shellQuote("$k: $value")}")
        }
        if (exchange.requestBody.isNotEmpty()) {
            parts.add("--data-raw ${shellQuote(exchange.requestBody)}")
        }
        return parts.joinToString(" \\\n  ")
    }

    fun parsePortFromUrl(url: String?): Int? {
        if (url.isNullOrBlank()) return null
        return try {
            val uri = java.net.URI(url.trim())
            if (uri.port in 1..65535) uri.port else null
        } catch (_: Exception) {
            null
        }
    }

    private fun shellQuote(value: String): String =
        "'${value.replace("'", "'\"'\"'")}'"
}
