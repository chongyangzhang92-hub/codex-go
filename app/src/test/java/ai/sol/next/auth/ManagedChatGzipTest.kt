// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import ai.sol.next.bridge.ManagedContextBudget
import ai.sol.next.bridge.ModelWireBytes
import java.util.Base64
import java.util.Random
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

/** Exercise the production request builder without opening a connection or exposing a bearer. */
class ManagedChatGzipTest {
    private val wire = SolModelServiceProtocol
    private val now = 1_800_000_000_000L
    private val choice = ModelServiceSelection("fixture", now)
    private val secret = "go_mt_" + "ab".repeat(32)
    private val text = "测试\n带引号的内容 \"a\" \\ 📱 ".repeat(1400)
    private fun offer(
        headers: List<String> = listOf("gzip"), url: HttpUrl = wire.ticketUrl, code: Int = 200,
        post: Boolean = true, authenticated: Boolean = true,
    ): Boolean {
        val request = Request.Builder().url(url).apply { if (post) post("{}".toRequestBody()) }.build()
        val response = Response.Builder().request(request).protocol(Protocol.HTTP_2).code(code).message("")
            .apply { headers.forEach { addHeader("X-Codex-Go-Chat-Encoding", it) } }.build()
        return ManagedChatGzip.offeredBy(response, authenticated)
    }

    private fun grant(
        offered: Boolean = offer(), selected: ModelServiceSelection? = choice,
        current: () -> Boolean = { true },
    ) = wire.ticket(buildJsonObject {
        put("model", wire.MODEL)
        put("expires_at_ms", now + 300_000L)
        put("ticket", secret)
        if (!offered) put("gzip_chat", true) // Neither the ticket JSON nor the prompt may grant gzip.
    }, now, { now }, selected, gzipChat = offered, current = current)

    private fun payload(prompt: String, stream: Boolean = true) = buildJsonObject {
        put("model", wire.MODEL)
        put("stream", stream)
        put("messages", buildJsonArray {
            add(buildJsonObject { put("role", "user"); put("content", prompt) })
        })
    }

    private fun Request.bytes(): ByteArray {
        val sink = Buffer()
        val payload = requireNotNull(body)
        payload.writeTo(sink)
        assertEquals(payload.contentLength(), sink.size)
        assertEquals("application/json; charset=utf-8", payload.contentType().toString())
        return sink.readByteArray()
    }

    @Test fun onlyOneExplicitResponseHeaderOnAnAuthenticatedTicketCanEnableCompression() = runBlocking {
        val body = JsonObject(payload(text) + ("gzip_chat" to JsonPrimitive(true)))
        assertTrue(offer())
        for (headers in listOf(emptyList(), listOf(""), listOf("true"), listOf("GZIP"), listOf("br"),
            listOf("gzip, br"), listOf("gzip,gzip"), listOf("gzip", "gzip"), listOf("gzip", "br"),
            listOf("gzip;q=1"))) {
            val offered = offer(headers)
            assertFalse(offered)
            grant(offered).use {
                val request = it.chatRequest(body)
                assertNull(request.header("Content-Encoding"))
                assertArrayEquals(ModelWireBytes.encode(body).toByteArray(), request.bytes())
            }
        }
        grant(selected = null).use { assertNull(it.chatRequest(body).header("Content-Encoding")) }
        grant().use { assertEquals("gzip", it.chatRequest(body).header("Content-Encoding")) }
        grant(offered = false).use { assertNull(it.chatRequest(body).header("Content-Encoding")) }
    }

    @Test fun neverAcceptAlternateUrlsStatusesMethodsOrUnauthenticatedResponses() {
        val ticket = wire.ticketUrl
        assertTrue(ticket.isHttps && wire.chatUrl.isHttps)
        assertEquals(ticket.host, wire.chatUrl.host)
        assertEquals(ticket.port, wire.chatUrl.port)
        for (url in listOf(wire.chatUrl, wire.statusUrl, wire.activateUrl, wire.mediaUrl("image"),
            ticket.newBuilder().scheme("http").build(), ticket.newBuilder().host("other.invalid").build(),
            ticket.newBuilder().port(8443).build(), ticket.newBuilder().query("x=1").build(),
            ticket.newBuilder().addPathSegment("other").build())) assertFalse(offer(url = url))
        for (code in listOf(301, 304, 401, 403, 409, 429, 503)) assertFalse(offer(code = code))
        assertFalse(offer(post = false))
        assertFalse(offer(authenticated = false))
    }

    @Test fun usesOnlyFixedChatAndPreservesEventStreamResponseHeadersAndExactJson() = runBlocking {
        grant().use { ticket ->
            for (streaming in listOf(true, false)) {
                val body = payload(text, streaming)
                val request = ticket.chatRequest(body)
                assertEquals(wire.chatUrl, request.url)
                assertEquals("POST", request.method)
                assertEquals("gzip", request.header("Content-Encoding"))
                assertEquals(if (streaming) "identity" else null, request.header("Accept-Encoding"))
                assertEquals(if (streaming) "text/event-stream" else "application/json", request.header("Accept"))
                assertEquals("no-store", request.header("Cache-Control"))
                assertNull(request.header("Authorization"))
                assertNull(request.header("X-Codex-Go-Chat-Encoding"))
                assertFalse(request.toString().contains(secret))
                assertTrue(request.body!!.isOneShot())
                val encoded = request.bytes()
                val raw = ModelWireBytes.encode(body).toByteArray()
                assertTrue(encoded.size * 5 < raw.size)
                assertArrayEquals(raw, GZIPInputStream(encoded.inputStream()).use { it.readBytes() })
            }
        }
    }

    @Test fun imageDataAndNumberSpellingSurviveRoundTrip() = runBlocking {
        val photo = ByteArray(390_000).also { Random(37L).nextBytes(it) }
        val url = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(photo)
        val body = buildJsonObject {
            put("model", wire.MODEL)
            put("temperature", Json.parseToJsonElement("1.00"))
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", url) })
                        })
                    })
                })
            })
        }
        grant().use {
            val req = it.chatRequest(body)
            assertEquals("gzip", req.header("Content-Encoding"))
            val raw = GZIPInputStream(req.bytes().inputStream()).use { stream -> stream.readBytes() }
            assertArrayEquals(body.toString().toByteArray(), raw)
            val parsed = Json.parseToJsonElement(raw.decodeToString()).jsonObject
            val image = parsed.getValue("messages").jsonArray.single().jsonObject
                .getValue("content").jsonArray.single().jsonObject.getValue("image_url").jsonObject
                .getValue("url").jsonPrimitive.content
            assertArrayEquals(photo, Base64.getDecoder().decode(image.substringAfter(',')))
        }
    }

    @Test fun smallAndIncompressibleBodiesUseOriginalBytesAndNoEncoding() = runBlocking {
        grant().use {
            val small = payload("短消息")
            val request = it.chatRequest(small)
            assertNull(request.header("Content-Encoding"))
            assertArrayEquals(small.toString().toByteArray(), request.bytes())
        }
        assertNull(ManagedChatGzip.compress(ByteArray(ManagedChatGzip.MIN_BYTES - 1).toByteString()))
        assertNotNull(ManagedChatGzip.compress(ByteArray(ManagedChatGzip.MIN_BYTES).toByteString()))
        val entropy = ByteArray(96 * 1024).also { Random(43L).nextBytes(it) }
        assertNull(ManagedChatGzip.compress(entropy.toByteString()))
    }

    @Test fun uncompressedBudgetIsEnforcedBeforeAnyPossibleSizeReduction() = runBlocking {
        val fit = ManagedContextBudget.MAX_BYTES.toInt() - ModelWireBytes.encode(payload("")).size
        grant().use {
            assertEquals("gzip", it.chatRequest(payload("x".repeat(fit))).header("Content-Encoding"))
            val error = runCatching { it.chatRequest(payload("x".repeat(fit + 1))) }.exceptionOrNull()
            assertEquals(413, (error as ModelServiceUnavailable).httpStatus)
            val escaped = runCatching { it.chatRequest(payload("\n".repeat(fit / 2 + 1))) }.exceptionOrNull()
            assertEquals(413, (escaped as ModelServiceUnavailable).httpStatus)
        }
    }

    @Test fun revokedClosedWrongModelAndCancelledOperationsNeverObtainARequest() = runBlocking {
        var current = true
        val ticket = grant { current }
        val body = payload(text)
        val wrong = JsonObject(body + ("model" to JsonPrimitive("go-other")))
        assertTrue(runCatching { ticket.chatRequest(wrong) }.exceptionOrNull() is ModelServiceUnavailable)
        current = false
        assertTrue(runCatching { ticket.chatRequest(body) }.exceptionOrNull() is ModelServiceDenied)
        current = true
        ticket.close()
        val error = runCatching { ticket.chatRequest(body) }.exceptionOrNull()
        assertTrue(error is UnsentManagedRequest && error.expired)
        grant().use { active ->
            var encoded = false
            val cancelled = launch {
                cancel()
                active.chatRequest(body)
                encoded = true
            }
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            assertFalse(encoded)
        }
    }
}
