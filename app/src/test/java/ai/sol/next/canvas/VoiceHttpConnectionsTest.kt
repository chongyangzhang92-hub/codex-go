// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.io.Closeable
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceHttpConnectionsTest {
    // The server leaves its TCP sockets open. Only the client's monotonic clock advances.
    private class Peer : Closeable {
        val now = AtomicLong(100_000L)
        private val server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            (dispatcher as QueueDispatcher).setFailFast(true)
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        private val url = "http://127.0.0.1:${server.port}/speech".toHttpUrl()
        val connections = VoiceHttpConnections(
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY).protocols(listOf(Protocol.HTTP_1_1))
                .retryOnConnectionFailure(false).callTimeout(5, TimeUnit.SECONDS).build(),
            now::get,
        )

        fun open(tag: String, status: Int = 200): Response {
            val reply = MockResponse().setResponseCode(status).setBody(tag)
                .setHeader("Connection", "keep-alive")
                .setHeader("Keep-Alive", "timeout=5")
            if (status == 401) reply.setHeader("WWW-Authenticate", "Basic realm=\"test\"")
            server.enqueue(reply)
            val request = Request.Builder().url(url).post(tag.toRequestBody()).build()
            return connections.forUrl(url).newCall(request).execute()
        }

        fun post(tag: String, status: Int = 200) {
            open(tag, status).use {
                assertEquals(Protocol.HTTP_1_1, it.protocol)
                assertEquals(status, it.code)
                assertEquals(tag, it.body!!.string())
            }
        }

        fun verify(vararg expected: Pair<String, Int>) {
            assertEquals(expected.size, server.requestCount)
            for ((tag, sequence) in expected) {
                val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("POST /speech HTTP/1.1", request.requestLine)
                assertEquals(tag, request.body.readUtf8())
                // MockWebServer starts counting at zero on each accepted socket.
                assertEquals(tag, sequence, request.sequenceNumber)
            }
        }

        override fun close() {
            connections.evictIdleConnections()
            server.shutdown()
        }
    }

    @Test fun immediateAndOneSecondTurnsRenewTheSameSocket() {
        Peer().use { peer ->
            peer.post("first")
            peer.post("second")
            repeat(6) {
                peer.now.addAndGet(1_000)
                peer.post("turn-$it")
            }
            peer.verify("first" to 0, "second" to 1, *Array(6) { "turn-$it" to it + 2 })
        }
    }

    @Test fun advertisedTimeoutAndLongerIdleGapsUseFreshSocketsWithoutReplayingPosts() {
        Peer().use { peer ->
            peer.post("start")
            peer.now.addAndGet(5_000)
            peer.post("at-timeout")
            peer.now.addAndGet(5_001)
            peer.post("after-timeout")
            peer.post("next")
            peer.verify("start" to 0, "at-timeout" to 0, "after-timeout" to 0, "next" to 1)
        }
    }

    @Test fun deniedPostsAreNeverReplayedOnEitherAReusedOrFreshSocket() {
        Peer().use { peer ->
            peer.post("warm")
            peer.post("unauthorized", 401)
            peer.now.addAndGet(5_000)
            peer.post("forbidden", 403)
            peer.verify("warm" to 0, "unauthorized" to 1, "forbidden" to 0)
        }
    }

    @Test fun aNewerSocketCannotExtendAnOlderSocketsKeepAliveWindow() {
        Peer().use { peer ->
            peer.open("older").use { older ->
                peer.now.addAndGet(2_500)
                peer.post("newer")
                assertEquals("older", older.body!!.string())
            }
            peer.now.addAndGet(2_500)
            peer.post("after-older-timeout")
            peer.verify("older" to 0, "newer" to 0, "after-older-timeout" to 0)
        }
    }

    @Test fun evictionRetiresIdleSocketsWithoutInterruptingAnOpenResponse() {
        Peer().use { peer ->
            peer.open("held").use { held ->
                peer.post("parallel")
                peer.connections.evictIdleConnections()
                peer.post("fresh")
                assertEquals("held", held.body!!.string())
            }
            peer.post("again")
            peer.verify("held" to 0, "parallel" to 0, "fresh" to 0, "again" to 1)
        }
    }
}
