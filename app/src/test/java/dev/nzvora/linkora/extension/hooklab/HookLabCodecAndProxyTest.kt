package dev.nzvora.linkora.extension.hooklab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class HookLabCodecAndProxyTest {
    @Test
    fun masksSensitiveHeadersOnlyWhenEnabled() {
        val headers = linkedMapOf(
            "Content-Type" to "application/json",
            "Authorization" to "Bearer secret_token_value",
            "Stripe-Signature" to "t=1234,v1=abcdef",
        )
        val masked = HookLabFormatter.maskHeaders(headers, redact = true)
        assertTrue(masked.contains("Content-Type: application/json"))
        assertFalse(masked.contains("secret_token_value"))
        assertFalse(masked.contains("v1=abcdef"))

        val unmasked = HookLabFormatter.maskHeaders(headers, redact = false)
        assertTrue(unmasked.contains("Bearer secret_token_value"))
        assertTrue(unmasked.contains("t=1234,v1=abcdef"))
    }

    @Test
    fun redactsHeadersBodiesAndQueryParamsBeforePersistence() {
        val exchange = CapturedExchange(
            id = 42,
            timestampMs = 1764947400000L,
            timeLabel = "23:10:00",
            method = "POST",
            path = "/api/login?token=proxytok&api_key=k_123&page=2",
            statusCode = 200,
            latencyMs = 15,
            modeLabel = "Forward -> :3000",
            requestHeaders = linkedMapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer real_jwt_secret",
                "Cookie" to "sid=supersecret",
                "X-HookLab-Token" to "internal_proxy_secret",
            ),
            requestBody = """{"username":"alice","password":"pw_secret","nested":{"webhook_secret":"whsec_99"}}""",
            responseHeaders = linkedMapOf(
                "Content-Type" to "application/json",
                "Set-Cookie" to "session=xyz",
            ),
            responseBody = """{"access_token":"tok_abc","ok":true}""",
        )

        val redacted = HookLabFormatter.redactExchange(exchange)
        assertFalse(redacted.requestHeaders.containsKey("X-HookLab-Token"))
        assertEquals(HookLabFormatter.REDACTED_VALUE, redacted.requestHeaders["Authorization"])
        assertEquals(HookLabFormatter.REDACTED_VALUE, redacted.requestHeaders["Cookie"])
        assertEquals("application/json", redacted.requestHeaders["Content-Type"])
        assertEquals(HookLabFormatter.REDACTED_VALUE, redacted.responseHeaders["Set-Cookie"])
        assertEquals("/api/login?api_key=<REDACTED>&page=2", redacted.path)
        assertFalse(redacted.requestBody.contains("pw_secret"))
        assertFalse(redacted.requestBody.contains("whsec_99"))
        assertTrue(redacted.requestBody.contains("alice"))
        assertFalse(redacted.responseBody.contains("tok_abc"))
        assertTrue(redacted.responseBody.contains("\"ok\": true"))
    }

    @Test
    fun formatsPrettyJsonAndEscapesCurlSafely() {
        val formatted = HookLabFormatter.prettyBody("""{"a":1,"b":"ok"}""")
        assertTrue(formatted.contains("\n"))
        assertTrue(formatted.contains("\"a\": 1"))

        val exchange = CapturedExchange(
            id = 7,
            timestampMs = 1764947400000L,
            timeLabel = "23:10:00",
            method = "POST",
            path = "/api/test",
            statusCode = 200,
            latencyMs = 12,
            modeLabel = "Forward",
            requestHeaders = mapOf(
                "Host" to "127.0.0.1:8890",
                "Content-Type" to "application/json",
                "Authorization" to "Bearer topsecret",
            ),
            requestBody = """{"msg":"it's fine"}""",
            responseHeaders = emptyMap(),
            responseBody = """{"ok":true}""",
        )
        val curl = HookLabFormatter.buildCurl("http://127.0.0.1:3000", exchange, redact = true)
        assertTrue(curl.contains("curl -X POST 'http://127.0.0.1:3000/api/test'"))
        assertFalse(curl.contains("topsecret"))
        assertTrue(curl.contains("<REDACTED>"))
        assertTrue(curl.contains("'\"'\"'"))
        assertEquals(exchange, CapturedExchange.fromJson(exchange.toJson()))
    }

    @Test
    fun parsesChunkedHttpRequest() {
        val raw = (
            "POST /webhooks/gh HTTP/1.1\r\n" +
                "Host: 127.0.0.1:8890\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Content-Type: application/json\r\n\r\n" +
                "7\r\n{\"ok\":1\r\n" +
                "1\r\n}\r\n" +
                "0\r\n\r\n"
            ).toByteArray(StandardCharsets.US_ASCII)
        val parsed = HttpWireCodec.readRequest(ByteArrayInputStream(raw))!!
        assertEquals("POST", parsed.method)
        assertEquals("/webhooks/gh", parsed.path)
        assertEquals("{\"ok\":1}", String(parsed.body, StandardCharsets.UTF_8))
    }

    @Test
    fun enforcesProxyAuthTokenViaHeaderAndQueryParam() {
        val upstreamHit = AtomicBoolean(false)
        val seenUpstreamHeaders = CopyOnWriteArrayList<Map<String, String>>()
        val seenUpstreamPaths = CopyOnWriteArrayList<String>()
        val upstreamSocket = ServerSocket(0)
        val upstreamPort = upstreamSocket.localPort
        val upstreamThread = thread(isDaemon = true) {
            upstreamSocket.use { server ->
                repeat(2) {
                    server.accept().use { client ->
                        upstreamHit.set(true)
                        val req = HttpWireCodec.readRequest(client.getInputStream())!!
                        seenUpstreamHeaders.add(req.headers)
                        seenUpstreamPaths.add(req.path)
                        HttpWireCodec.writeResponse(
                            client.getOutputStream(),
                            200,
                            "OK",
                            mapOf("Content-Type" to "application/json"),
                            """{"ok":true}""".toByteArray(StandardCharsets.UTF_8),
                        )
                    }
                }
            }
        }

        val captured = CopyOnWriteArrayList<CapturedExchange>()
        val latch = CountDownLatch(2)
        val seq = AtomicLong(1)
        val secretToken = "install-secret-token-xyz"
        val proxy = LocalProxyServer(
            listenPort = 0,
            targetPortProvider = { upstreamPort },
            modeProvider = { CaptureMode.FORWARD },
            authTokenProvider = { secretToken },
            idGenerator = { seq.getAndIncrement() },
            onCaptured = {
                captured.add(it)
                latch.countDown()
            },
        )
        val proxyPort = proxy.start()
        try {
            val missing = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest("GET", "/api/orders", emptyMap(), ""),
            )
            assertEquals(401, missing.statusCode)
            assertFalse(upstreamHit.get())
            assertEquals(0, captured.size)

            val wrong = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest(
                    "GET",
                    "/api/orders",
                    mapOf(HookLabFormatter.PROXY_AUTH_HEADER to "wrong-token"),
                    "",
                ),
            )
            assertEquals(401, wrong.statusCode)
            assertFalse(upstreamHit.get())
            assertEquals(0, captured.size)

            val viaHeader = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest(
                    "GET",
                    "/api/orders?page=1",
                    mapOf(HookLabFormatter.PROXY_AUTH_HEADER to secretToken),
                    "",
                ),
            )
            assertEquals(200, viaHeader.statusCode)

            val viaQuery = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest(
                    "GET",
                    "/api/orders?token=$secretToken&page=2",
                    emptyMap(),
                    "",
                ),
            )
            assertEquals(200, viaQuery.statusCode)

            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertEquals(2, captured.size)
            assertEquals("/api/orders?page=1", seenUpstreamPaths[0])
            assertEquals("/api/orders?page=2", seenUpstreamPaths[1])
            assertFalse(seenUpstreamHeaders[0].keys.any { it.equals(HookLabFormatter.PROXY_AUTH_HEADER, ignoreCase = true) })
        } finally {
            proxy.stop()
            upstreamThread.join(1000)
        }
    }

    @Test
    fun rejectsOversizedContentLengthAndChunkedBodiesBeforeReading() {
        val captured = CopyOnWriteArrayList<CapturedExchange>()
        val seq = AtomicLong(1)
        val proxy = LocalProxyServer(
            listenPort = 0,
            targetPortProvider = { 0 },
            modeProvider = { CaptureMode.SINK },
            authTokenProvider = { null },
            idGenerator = { seq.getAndIncrement() },
            onCaptured = { captured.add(it) },
        )
        val proxyPort = proxy.start()
        try {
            // Declared Content-Length: 999999999 with zero body bytes sent:
            // must return 413 immediately without waiting to drain.
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 1500
                val out = client.getOutputStream()
                out.write(
                    (
                        "POST /_hook/huge HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$proxyPort\r\n" +
                            "Content-Length: 999999999\r\n\r\n"
                        ).toByteArray(StandardCharsets.US_ASCII),
                )
                out.flush()
                val res = HttpWireCodec.readResponse(client.getInputStream(), headOnly = false)
                assertEquals(413, res.statusCode)
            }

            // Chunked request declaring a 16 MiB chunk (ffffff) without body bytes:
            // must return 413 immediately before reading chunk payload.
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 1500
                val out = client.getOutputStream()
                out.write(
                    (
                        "POST /_hook/huge-chunk HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$proxyPort\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n" +
                            "ffffff\r\n"
                        ).toByteArray(StandardCharsets.US_ASCII),
                )
                out.flush()
                val res = HttpWireCodec.readResponse(client.getInputStream(), headOnly = false)
                assertEquals(413, res.statusCode)
            }

            assertEquals(0, captured.size)
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun forwardsToUpstreamAndRecordsCapturedExchange() {
        val upstreamSocket = ServerSocket(0)
        val upstreamPort = upstreamSocket.localPort
        val seenForwardedHeader = CopyOnWriteArrayList<String>()
        val upstreamThread = thread(isDaemon = true) {
            upstreamSocket.use { server ->
                server.accept().use { client ->
                    val req = HttpWireCodec.readRequest(client.getInputStream())!!
                    seenForwardedHeader.add(req.headers["X-Forwarded-By"].orEmpty())
                    val body = """{"echo":"${String(req.body, StandardCharsets.UTF_8)}"}"""
                        .toByteArray(StandardCharsets.UTF_8)
                    HttpWireCodec.writeResponse(
                        client.getOutputStream(),
                        201,
                        "Created",
                        mapOf("Content-Type" to "application/json"),
                        body,
                    )
                }
            }
        }

        val captured = CopyOnWriteArrayList<CapturedExchange>()
        val latch = CountDownLatch(1)
        val seq = AtomicLong(1)
        val proxy = LocalProxyServer(
            listenPort = 0,
            targetPortProvider = { upstreamPort },
            modeProvider = { CaptureMode.FORWARD },
            authTokenProvider = { null },
            idGenerator = { seq.getAndIncrement() },
            onCaptured = {
                captured.add(it)
                latch.countDown()
            },
        )
        val proxyPort = proxy.start()
        try {
            val res = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest(
                    method = "POST",
                    path = "/api/orders",
                    headers = mapOf("Content-Type" to "text/plain"),
                    body = "hello",
                ),
            )
            assertEquals(201, res.statusCode)
            assertEquals("""{"echo":"hello"}""", res.body)
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertEquals(1, captured.size)
            assertEquals("/api/orders", captured[0].path)
            assertEquals(201, captured[0].statusCode)
            assertEquals("HookLab", seenForwardedHeader.firstOrNull())
        } finally {
            proxy.stop()
            upstreamThread.join(1000)
        }
    }

    @Test
    fun sinkRouteCapturesWebhookWithoutUpstream() {
        val captured = CopyOnWriteArrayList<CapturedExchange>()
        val latch = CountDownLatch(1)
        val seq = AtomicLong(10)
        val proxy = LocalProxyServer(
            listenPort = 0,
            targetPortProvider = { 0 },
            modeProvider = { CaptureMode.FORWARD },
            authTokenProvider = { null },
            idGenerator = { seq.getAndIncrement() },
            onCaptured = {
                captured.add(it)
                latch.countDown()
            },
        )
        val proxyPort = proxy.start()
        try {
            val res = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest(
                    method = "POST",
                    path = "/_hook/stripe",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = """{"event":"invoice.paid"}""",
                ),
            )
            assertEquals(202, res.statusCode)
            assertTrue(res.body.contains("\"captured\": true"))
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertEquals(1, captured.size)
            assertEquals("Sink (Capture Only)", captured[0].modeLabel)
            assertEquals("""{"event":"invoice.paid"}""", captured[0].requestBody)
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun reportsServiceUnavailableWhenNoTargetPortAndBadGatewayWhenClosed() {
        val captured = CopyOnWriteArrayList<CapturedExchange>()
        val latch = CountDownLatch(2)
        val seq = AtomicLong(1)
        var targetPort = 0
        val proxy = LocalProxyServer(
            listenPort = 0,
            targetPortProvider = { targetPort },
            modeProvider = { CaptureMode.FORWARD },
            authTokenProvider = { null },
            idGenerator = { seq.getAndIncrement() },
            onCaptured = {
                captured.add(it)
                latch.countDown()
            },
        )
        val proxyPort = proxy.start()
        try {
            val unbound = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest("GET", "/api/ping", emptyMap(), ""),
            )
            assertEquals(503, unbound.statusCode)

            val closedSocket = ServerSocket(0)
            targetPort = closedSocket.localPort
            closedSocket.close()

            val badGw = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:$proxyPort",
                request = ReplayRequest("GET", "/api/ping", emptyMap(), ""),
            )
            assertEquals(502, badGw.statusCode)
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertEquals(2, captured.size)
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun descriptorAndUrlPortMatchContractExpectations() {
        val fields = HookLabExtensionService.descriptorFields
        assertEquals("community.nzvora.hooklab", fields["id"])
        assertEquals("0.1.1", fields["version"])
        assertEquals("2", fields["protocol.min"])
        assertEquals("2", fields["protocol.max"])
        assertEquals("http.inspect.capture.v1,webhook.replay.v1", fields["provides"])
        assertEquals("runtime.http.execute.v1", fields["requires"])
        assertEquals(3000, HookLabFormatter.parsePortFromUrl("http://127.0.0.1:3000/api"))
        assertEquals(null, HookLabFormatter.parsePortFromUrl("http://example.com"))
    }
}
