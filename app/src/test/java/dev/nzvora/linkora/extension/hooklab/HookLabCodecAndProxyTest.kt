package dev.nzvora.linkora.extension.hooklab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        assertFalse(parsed.bodyTruncated)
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
        assertEquals("2", fields["protocol.min"])
        assertEquals("2", fields["protocol.max"])
        assertEquals("http.inspect.capture.v1,webhook.replay.v1", fields["provides"])
        assertEquals("runtime.http.execute.v1", fields["requires"])
        assertEquals(3000, HookLabFormatter.parsePortFromUrl("http://127.0.0.1:3000/api"))
        assertEquals(null, HookLabFormatter.parsePortFromUrl("http://example.com"))
    }
}
