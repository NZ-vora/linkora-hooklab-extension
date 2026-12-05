package dev.nzvora.linkora.extension.hooklab

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

data class ParsedHttpRequest(
    val method: String,
    val path: String,
    val version: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val bodyTruncated: Boolean,
)

data class ParsedHttpResponse(
    val statusCode: Int,
    val reasonPhrase: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val bodyTruncated: Boolean,
)

object HttpWireCodec {
    const val MAX_FORWARD_BODY_BYTES = 256 * 1024
    private const val MAX_HEADER_LINE_BYTES = 16 * 1024
    private const val MAX_HEADER_COUNT = 128

    private val hopByHopHeaders = setOf(
        "connection",
        "keep-alive",
        "proxy-authenticate",
        "proxy-authorization",
        "te",
        "trailers",
        "transfer-encoding",
        "upgrade",
    )

    fun readRequest(input: InputStream, maxBodyBytes: Int = MAX_FORWARD_BODY_BYTES): ParsedHttpRequest? {
        val buffered = input as? BufferedInputStream ?: BufferedInputStream(input)
        val requestLine = readAsciiLine(buffered) ?: return null
        if (requestLine.isEmpty()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw IOException("Malformed HTTP request line")
        val method = parts[0].trim().uppercase(Locale.US)
        val rawTarget = parts[1].trim()
        val version = parts.getOrNull(2)?.trim().takeUnless { it.isNullOrEmpty() } ?: "HTTP/1.1"
        val headers = readHeaders(buffered)
        val bodyResult = readBody(buffered, headers, method == "GET" || method == "HEAD", maxBodyBytes)
        return ParsedHttpRequest(
            method = method,
            path = normalizeTarget(rawTarget),
            version = version,
            headers = headers,
            body = bodyResult.first,
            bodyTruncated = bodyResult.second,
        )
    }

    fun readResponse(
        input: InputStream,
        headOnly: Boolean,
        maxBodyBytes: Int = MAX_FORWARD_BODY_BYTES,
    ): ParsedHttpResponse {
        val buffered = input as? BufferedInputStream ?: BufferedInputStream(input)
        val statusLine = readAsciiLine(buffered) ?: throw IOException("Empty HTTP response from upstream")
        val parts = statusLine.split(' ', limit = 3)
        val statusCode = parts.getOrNull(1)?.toIntOrNull() ?: throw IOException("Malformed status line")
        val reason = parts.getOrNull(2)?.trim().orEmpty().ifEmpty { defaultReason(statusCode) }
        val headers = readHeaders(buffered)
        val noBody = headOnly || statusCode in 100..199 || statusCode == 204 || statusCode == 304
        val bodyResult = if (noBody) {
            ByteArray(0) to false
        } else {
            readBody(buffered, headers, readUntilEofAllowed = true, maxBodyBytes = maxBodyBytes)
        }
        return ParsedHttpResponse(
            statusCode = statusCode,
            reasonPhrase = reason,
            headers = headers,
            body = bodyResult.first,
            bodyTruncated = bodyResult.second,
        )
    }

    fun writeUpstreamRequest(
        output: OutputStream,
        request: ParsedHttpRequest,
        targetPort: Int,
    ) {
        val sb = StringBuilder()
        sb.append(request.method).append(' ').append(request.path).append(" HTTP/1.1\r\n")
        sb.append("Host: 127.0.0.1:").append(targetPort).append("\r\n")
        request.headers.forEach { (key, value) ->
            val lower = key.lowercase(Locale.US)
            if (lower == "host" || lower == "content-length" || lower in hopByHopHeaders) return@forEach
            sb.append(key).append(": ").append(value).append("\r\n")
        }
        sb.append("X-Forwarded-By: HookLab\r\n")
        sb.append("Connection: close\r\n")
        if (request.body.isNotEmpty() || request.method in setOf("POST", "PUT", "PATCH")) {
            sb.append("Content-Length: ").append(request.body.size).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        if (request.body.isNotEmpty()) {
            output.write(request.body)
        }
        output.flush()
    }

    fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        reasonPhrase: String,
        headers: Map<String, String>,
        body: ByteArray,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reasonPhrase).append("\r\n")
        headers.forEach { (key, value) ->
            val lower = key.lowercase(Locale.US)
            if (lower == "content-length" || lower in hopByHopHeaders) return@forEach
            sb.append(key).append(": ").append(value).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    fun decodeTextPreview(bytes: ByteArray, capBytes: Int = HookLabFormatter.MAX_STORED_BODY_BYTES): Pair<String, Boolean> {
        if (bytes.isEmpty()) return "" to false
        val truncated = bytes.size > capBytes
        val slice = if (truncated) bytes.copyOf(capBytes) else bytes
        val text = String(slice, StandardCharsets.UTF_8)
        return (if (truncated) "$text\n... [truncated]" else text) to truncated
    }

    fun defaultReason(code: Int): String = when (code) {
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        204 -> "No Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        422 -> "Unprocessable Entity"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "HTTP $code"
    }

    private fun normalizeTarget(raw: String): String {
        if (raw.startsWith("/")) return raw
        return try {
            val uri = java.net.URI(raw)
            val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
            if (uri.rawQuery != null) "$path?${uri.rawQuery}" else path
        } catch (_: Exception) {
            "/$raw"
        }
    }

    private fun readHeaders(input: BufferedInputStream): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        var count = 0
        while (count < MAX_HEADER_COUNT) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                val existingKey = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) }
                if (existingKey != null) {
                    headers[existingKey] = "${headers[existingKey]}, $value"
                } else {
                    headers[name] = value
                }
                count++
            }
        }
        return headers
    }

    private fun readBody(
        input: BufferedInputStream,
        headers: Map<String, String>,
        skipWithoutLength: Boolean = false,
        maxBodyBytes: Int,
        readUntilEofAllowed: Boolean = false,
    ): Pair<ByteArray, Boolean> {
        val transferEncoding = headerValue(headers, "Transfer-Encoding")?.lowercase(Locale.US).orEmpty()
        if ("chunked" in transferEncoding) {
            return readChunkedBody(input, maxBodyBytes)
        }
        val contentLength = headerValue(headers, "Content-Length")?.toIntOrNull()
        if (contentLength != null) {
            if (contentLength <= 0) return ByteArray(0) to false
            return readFixedBytes(input, contentLength, maxBodyBytes)
        }
        if (skipWithoutLength || !readUntilEofAllowed) {
            return ByteArray(0) to false
        }
        return readUntilEof(input, maxBodyBytes)
    }

    private fun readFixedBytes(input: BufferedInputStream, total: Int, maxBodyBytes: Int): Pair<ByteArray, Boolean> {
        val cap = minOf(total, maxBodyBytes)
        val out = ByteArrayOutputStream(cap)
        val buf = ByteArray(4096)
        var remaining = total
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read == -1) break
            val canKeep = maxBodyBytes - out.size()
            if (canKeep > 0) {
                out.write(buf, 0, minOf(read, canKeep))
            }
            remaining -= read
        }
        return out.toByteArray() to (total > maxBodyBytes)
    }

    private fun readChunkedBody(input: BufferedInputStream, maxBodyBytes: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        var truncated = false
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val sizeHex = sizeLine.substringBefore(';').trim()
            val chunkSize = sizeHex.toIntOrNull(16) ?: throw IOException("Malformed chunk size: $sizeHex")
            if (chunkSize == 0) {
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            var remaining = chunkSize
            val buf = ByteArray(4096)
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read == -1) throw IOException("Unexpected EOF inside chunk")
                val canKeep = maxBodyBytes - out.size()
                if (canKeep > 0) {
                    out.write(buf, 0, minOf(read, canKeep))
                }
                if (read > canKeep) truncated = true
                remaining -= read
            }
            readAsciiLine(input)
        }
        return out.toByteArray() to truncated
    }

    private fun readUntilEof(input: BufferedInputStream, maxBodyBytes: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var truncated = false
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            val canKeep = maxBodyBytes - out.size()
            if (canKeep > 0) {
                out.write(buf, 0, minOf(read, canKeep))
            }
            if (read > canKeep) truncated = true
        }
        return out.toByteArray() to truncated
    }

    private fun headerValue(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= MAX_HEADER_LINE_BYTES) {
                    throw IOException("HTTP line exceeded maximum length")
                }
                out.write(b)
            }
            b = input.read()
        }
        return String(out.toByteArray(), StandardCharsets.US_ASCII)
    }
}

class LocalProxyServer(
    private val listenPort: Int,
    private val targetPortProvider: () -> Int,
    private val modeProvider: () -> CaptureMode,
    private val idGenerator: () -> Long,
    private val onCaptured: (CapturedExchange) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null

    val actualPort: Int
        get() = serverSocket?.localPort ?: listenPort

    val isRunning: Boolean
        get() = running.get()

    fun start(): Int {
        if (running.get()) return actualPort
        val loopback = InetAddress.getByName("127.0.0.1")
        val socket = ServerSocket(listenPort, 32, loopback)
        serverSocket = socket
        executor = Executors.newFixedThreadPool(8)
        running.set(true)
        acceptThread = thread(name = "hooklab-proxy-${socket.localPort}", isDaemon = true) {
            while (running.get() && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    executor?.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (running.get()) {
                        // Socket closed during shutdown or transient accept error.
                    }
                }
            }
        }
        return socket.localPort
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        acceptThread = null
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 10_000
            val startedMs = System.currentTimeMillis()
            val req = try {
                HttpWireCodec.readRequest(socket.getInputStream()) ?: return
            } catch (e: Exception) {
                val errBody = JSONObject().apply {
                    put("error", "bad_request")
                    put("message", e.message ?: "Malformed HTTP request")
                }.toString(2).toByteArray(StandardCharsets.UTF_8)
                runCatching {
                    HttpWireCodec.writeResponse(
                        socket.getOutputStream(),
                        400,
                        "Bad Request",
                        mapOf("Content-Type" to "application/json; charset=utf-8"),
                        errBody,
                    )
                }
                return
            }

            val captureId = idGenerator()
            val mode = modeProvider()
            val targetPort = targetPortProvider()
            val isSink = mode == CaptureMode.SINK || req.path == "/_hook" || req.path.startsWith("/_hook/") || req.path.startsWith("/_hook?")

            val (resStatus, resReason, resHeaders, resBytes, resTruncated, modeLabel) = if (isSink) {
                val jsonBytes = JSONObject().apply {
                    put("ok", true)
                    put("captured", true)
                    put("id", captureId)
                    put("method", req.method)
                    put("path", req.path)
                }.toString(2).toByteArray(StandardCharsets.UTF_8)
                ResponseTuple(
                    202,
                    "Accepted",
                    linkedMapOf("Content-Type" to "application/json; charset=utf-8", "X-HookLab-Sink" to "captured"),
                    jsonBytes,
                    false,
                    "Sink (Capture Only)",
                )
            } else if (targetPort !in 1..65535) {
                val jsonBytes = JSONObject().apply {
                    put("error", "no_target_project")
                    put("message", "No Linkora project port is configured. Switch to Webhook Sink mode or open from a running project.")
                }.toString(2).toByteArray(StandardCharsets.UTF_8)
                ResponseTuple(
                    503,
                    "Service Unavailable",
                    linkedMapOf("Content-Type" to "application/json; charset=utf-8"),
                    jsonBytes,
                    false,
                    "Unbound (:0)",
                )
            } else {
                forwardUpstream(req, targetPort)
            }

            runCatching {
                HttpWireCodec.writeResponse(socket.getOutputStream(), resStatus, resReason, resHeaders, resBytes)
            }

            val latency = (System.currentTimeMillis() - startedMs).toInt().coerceAtLeast(1)
            val (reqBodyText, reqTrunc) = HttpWireCodec.decodeTextPreview(req.body)
            val (resBodyText, resBodyTrunc) = HttpWireCodec.decodeTextPreview(resBytes)

            onCaptured(
                CapturedExchange(
                    id = captureId,
                    timestampMs = startedMs,
                    timeLabel = HookLabFormatter.formatTime(startedMs),
                    method = req.method,
                    path = req.path,
                    statusCode = resStatus,
                    latencyMs = latency,
                    modeLabel = modeLabel,
                    requestHeaders = req.headers,
                    requestBody = reqBodyText,
                    responseHeaders = resHeaders,
                    responseBody = resBodyText,
                    truncated = req.bodyTruncated || reqTrunc || resTruncated || resBodyTrunc,
                ),
            )
        }
    }

    private fun forwardUpstream(request: ParsedHttpRequest, targetPort: Int): ResponseTuple {
        return try {
            Socket("127.0.0.1", targetPort).use { upstream ->
                upstream.soTimeout = 10_000
                HttpWireCodec.writeUpstreamRequest(upstream.getOutputStream(), request, targetPort)
                val parsed = HttpWireCodec.readResponse(upstream.getInputStream(), request.method == "HEAD")
                ResponseTuple(
                    parsed.statusCode,
                    parsed.reasonPhrase,
                    parsed.headers,
                    parsed.body,
                    parsed.bodyTruncated,
                    "Forward -> :$targetPort",
                )
            }
        } catch (e: Exception) {
            val errBytes = JSONObject().apply {
                put("error", "bad_gateway")
                put("target", "127.0.0.1:$targetPort")
                put("message", e.message ?: "Upstream connection failed")
            }.toString(2).toByteArray(StandardCharsets.UTF_8)
            ResponseTuple(
                502,
                "Bad Gateway",
                linkedMapOf("Content-Type" to "application/json; charset=utf-8"),
                errBytes,
                false,
                "Forward Failed -> :$targetPort",
            )
        }
    }

    private data class ResponseTuple(
        val status: Int,
        val reason: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val truncated: Boolean,
        val modeLabel: String,
    )
}

object HttpReplayClient {
    fun execute(baseUrl: String, request: ReplayRequest, timeoutMs: Int = 10_000): ReplayResult {
        val startedMs = System.currentTimeMillis()
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = if (request.path.startsWith("/")) request.path else "/${request.path}"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$cleanBase$cleanPath").openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                requestMethod = request.method
                request.headers.forEach { (k, v) ->
                    if (!k.equals("Host", ignoreCase = true) && !k.equals("Content-Length", ignoreCase = true)) {
                        setRequestProperty(k, v)
                    }
                }
                if (request.method in setOf("POST", "PUT", "PATCH", "DELETE") && request.body.isNotEmpty()) {
                    doOutput = true
                    outputStream.use { it.write(request.body.toByteArray(StandardCharsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val rawBytes = stream?.use { readBounded(it, HookLabFormatter.MAX_STORED_BODY_BYTES) } ?: ByteArray(0)
            val resHeaders = linkedMapOf<String, String>()
            conn.headerFields.forEach { (key, values) ->
                if (key != null && !values.isNullOrEmpty()) {
                    resHeaders[key] = values.joinToString(", ")
                }
            }
            val latency = (System.currentTimeMillis() - startedMs).toInt().coerceAtLeast(1)
            ReplayResult(
                statusCode = code,
                latencyMs = latency,
                headers = resHeaders,
                body = String(rawBytes, StandardCharsets.UTF_8),
            )
        } catch (e: Exception) {
            val latency = (System.currentTimeMillis() - startedMs).toInt().coerceAtLeast(1)
            val msg = e.message ?: e.javaClass.simpleName
            ReplayResult(
                statusCode = 502,
                latencyMs = latency,
                headers = mapOf("Content-Type" to "application/json"),
                body = JSONObject().apply {
                    put("error", "replay_failed")
                    put("target", "$cleanBase$cleanPath")
                    put("message", msg)
                }.toString(2),
                error = msg,
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBounded(input: InputStream, capBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < capBytes) {
            val read = input.read(buf, 0, minOf(buf.size, capBytes - out.size()))
            if (read == -1) break
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}
