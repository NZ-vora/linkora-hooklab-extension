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
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class PayloadTooLargeException(message: String) : IOException(message)

class MalformedHttpException(message: String) : IOException(message)

data class ParsedHttpRequest(
    val method: String,
    val path: String,
    val version: String,
    val headers: Map<String, String>,
    val body: ByteArray,
)

data class ParsedHttpResponse(
    val statusCode: Int,
    val reasonPhrase: String,
    val headers: Map<String, String>,
    val body: ByteArray,
)

object HttpWireCodec {
    const val MAX_FORWARD_BODY_BYTES = 256 * 1024
    private const val MAX_HEADER_LINE_BYTES = 16 * 1024
    private const val MAX_HEADER_COUNT = 128
    private const val MAX_CHUNKS = 1024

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
        if (parts.size < 2) throw MalformedHttpException("Malformed HTTP request line")
        val method = parts[0].trim().uppercase(Locale.US)
        val rawTarget = parts[1].trim()
        val version = parts.getOrNull(2)?.trim().takeUnless { it.isNullOrEmpty() } ?: "HTTP/1.1"
        val headers = readHeaders(buffered)
        val body = readBody(
            input = buffered,
            headers = headers,
            skipWithoutLength = method == "GET" || method == "HEAD",
            maxBodyBytes = maxBodyBytes,
            readUntilEofAllowed = false,
        )
        return ParsedHttpRequest(
            method = method,
            path = normalizeTarget(rawTarget),
            version = version,
            headers = headers,
            body = body,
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
        val statusCode = parts.getOrNull(1)?.toIntOrNull() ?: throw MalformedHttpException("Malformed status line")
        val reason = parts.getOrNull(2)?.trim().orEmpty().ifEmpty { defaultReason(statusCode) }
        val headers = readHeaders(buffered)
        val noBody = headOnly || statusCode in 100..199 || statusCode == 204 || statusCode == 304
        val body = if (noBody) {
            ByteArray(0)
        } else {
            readBody(
                input = buffered,
                headers = headers,
                skipWithoutLength = false,
                maxBodyBytes = maxBodyBytes,
                readUntilEofAllowed = true,
            )
        }
        return ParsedHttpResponse(
            statusCode = statusCode,
            reasonPhrase = reason,
            headers = headers,
            body = body,
        )
    }

    fun writeUpstreamRequest(
        output: OutputStream,
        request: ParsedHttpRequest,
        targetPort: Int,
    ) {
        val sb = StringBuilder()
        val cleanPath = HookLabFormatter.stripQueryParam(request.path, HookLabFormatter.PROXY_AUTH_QUERY_PARAM)
        sb.append(request.method).append(' ').append(cleanPath).append(" HTTP/1.1\r\n")
        sb.append("Host: 127.0.0.1:").append(targetPort).append("\r\n")
        request.headers.forEach { (key, value) ->
            val lower = key.lowercase(Locale.US)
            if (lower == "host" ||
                lower == "content-length" ||
                lower == HookLabFormatter.PROXY_AUTH_HEADER.lowercase(Locale.US) ||
                lower in hopByHopHeaders
            ) {
                return@forEach
            }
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

    fun headerValue(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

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
        413 -> "Payload Too Large"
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
        skipWithoutLength: Boolean,
        maxBodyBytes: Int,
        readUntilEofAllowed: Boolean,
    ): ByteArray {
        val transferEncoding = headerValue(headers, "Transfer-Encoding")?.lowercase(Locale.US).orEmpty()
        if ("chunked" in transferEncoding) {
            return readChunkedBody(input, maxBodyBytes)
        }
        val rawLength = headerValue(headers, "Content-Length")
        if (rawLength != null) {
            val contentLength = rawLength.trim().toLongOrNull()
            if (contentLength == null || contentLength < 0L) {
                throw MalformedHttpException("Invalid Content-Length header")
            }
            if (contentLength > maxBodyBytes.toLong()) {
                throw PayloadTooLargeException(
                    "Declared Content-Length ($contentLength bytes) exceeds $maxBodyBytes byte limit",
                )
            }
            if (contentLength == 0L) return ByteArray(0)
            return readFixedBytes(input, contentLength.toInt())
        }
        if (skipWithoutLength || !readUntilEofAllowed) {
            return ByteArray(0)
        }
        return readUntilEof(input, maxBodyBytes)
    }

    private fun readFixedBytes(input: BufferedInputStream, total: Int): ByteArray {
        val out = ByteArrayOutputStream(total)
        val buf = ByteArray(4096)
        var remaining = total
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read == -1) {
                throw MalformedHttpException("Unexpected EOF before Content-Length satisfied")
            }
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun readChunkedBody(input: BufferedInputStream, maxBodyBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var chunkCount = 0
        while (true) {
            if (++chunkCount > MAX_CHUNKS) {
                throw PayloadTooLargeException("Chunk count exceeded maximum ($MAX_CHUNKS)")
            }
            val sizeLine = readAsciiLine(input) ?: throw MalformedHttpException("Unexpected EOF in chunked stream")
            val sizeHex = sizeLine.substringBefore(';').trim()
            val chunkSize = sizeHex.toLongOrNull(16)
            if (chunkSize == null || chunkSize < 0L) {
                throw MalformedHttpException("Malformed chunk size: $sizeHex")
            }
            if (chunkSize == 0L) {
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            val remainingBudget = maxBodyBytes.toLong() - out.size().toLong()
            if (chunkSize > remainingBudget) {
                throw PayloadTooLargeException(
                    "Declared chunk size ($chunkSize bytes) exceeds remaining $maxBodyBytes byte limit",
                )
            }
            var remaining = chunkSize.toInt()
            val buf = ByteArray(4096)
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read == -1) throw MalformedHttpException("Unexpected EOF inside chunk")
                out.write(buf, 0, read)
                remaining -= read
            }
            val crlf = readAsciiLine(input) ?: throw MalformedHttpException("Missing chunk terminator")
            if (crlf.isNotEmpty()) throw MalformedHttpException("Malformed chunk terminator")
        }
        return out.toByteArray()
    }

    private fun readUntilEof(input: BufferedInputStream, maxBodyBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            if (out.size() + read > maxBodyBytes) {
                throw PayloadTooLargeException("Stream body exceeded $maxBodyBytes byte limit")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= MAX_HEADER_LINE_BYTES) {
                    throw MalformedHttpException("HTTP line exceeded maximum length")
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
    private val authTokenProvider: () -> String?,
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
            } catch (e: PayloadTooLargeException) {
                writeJsonError(
                    socket.getOutputStream(),
                    413,
                    "Payload Too Large",
                    "payload_too_large",
                    e.message ?: "Request body exceeded limit",
                )
                return
            } catch (e: Exception) {
                writeJsonError(
                    socket.getOutputStream(),
                    400,
                    "Bad Request",
                    "bad_request",
                    e.message ?: "Malformed HTTP request",
                )
                return
            }

            val expectedToken = authTokenProvider()?.takeIf { it.isNotEmpty() }
            if (expectedToken != null && !isAuthorized(req, expectedToken)) {
                writeJsonError(
                    socket.getOutputStream(),
                    401,
                    "Unauthorized",
                    "unauthorized",
                    "Missing or invalid ${HookLabFormatter.PROXY_AUTH_HEADER} header or ?${HookLabFormatter.PROXY_AUTH_QUERY_PARAM}= query token.",
                )
                return
            }

            val captureId = idGenerator()
            val mode = modeProvider()
            val targetPort = targetPortProvider()
            val cleanPath = HookLabFormatter.stripQueryParam(req.path, HookLabFormatter.PROXY_AUTH_QUERY_PARAM)
            val isSink = mode == CaptureMode.SINK ||
                cleanPath == "/_hook" ||
                cleanPath.startsWith("/_hook/") ||
                cleanPath.startsWith("/_hook?")

            val (resStatus, resReason, resHeaders, resBytes, modeLabel) = if (isSink) {
                val jsonBytes = JSONObject().apply {
                    put("ok", true)
                    put("captured", true)
                    put("id", captureId)
                    put("method", req.method)
                    put("path", cleanPath)
                }.toString(2).toByteArray(StandardCharsets.UTF_8)
                ResponseTuple(
                    202,
                    "Accepted",
                    linkedMapOf("Content-Type" to "application/json; charset=utf-8", "X-HookLab-Sink" to "captured"),
                    jsonBytes,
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

            val rawExchange = CapturedExchange(
                id = captureId,
                timestampMs = startedMs,
                timeLabel = HookLabFormatter.formatTime(startedMs),
                method = req.method,
                path = cleanPath,
                statusCode = resStatus,
                latencyMs = latency,
                modeLabel = modeLabel,
                requestHeaders = req.headers,
                requestBody = reqBodyText,
                responseHeaders = resHeaders,
                responseBody = resBodyText,
                truncated = reqTrunc || resBodyTrunc,
            )
            onCaptured(HookLabFormatter.stripProxyAuthFromExchange(rawExchange))
        }
    }

    private fun isAuthorized(req: ParsedHttpRequest, expectedToken: String): Boolean {
        val headerToken = HttpWireCodec.headerValue(req.headers, HookLabFormatter.PROXY_AUTH_HEADER)?.trim()
        val queryToken = HookLabFormatter.extractQueryParam(req.path, HookLabFormatter.PROXY_AUTH_QUERY_PARAM)?.trim()
        val candidate = headerToken?.takeIf { it.isNotEmpty() } ?: queryToken ?: return false
        return MessageDigest.isEqual(
            expectedToken.toByteArray(StandardCharsets.UTF_8),
            candidate.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun writeJsonError(
        output: OutputStream,
        status: Int,
        reason: String,
        errorCode: String,
        message: String,
    ) {
        val body = JSONObject().apply {
            put("error", errorCode)
            put("message", message)
        }.toString(2).toByteArray(StandardCharsets.UTF_8)
        runCatching {
            HttpWireCodec.writeResponse(
                output,
                status,
                reason,
                mapOf("Content-Type" to "application/json; charset=utf-8"),
                body,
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
                "Forward Failed -> :$targetPort",
            )
        }
    }

    private data class ResponseTuple(
        val status: Int,
        val reason: String,
        val headers: Map<String, String>,
        val body: ByteArray,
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
