// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class LiveTranscriptionTest {
    @Test fun stoppingRecognitionDoesNotEndTheConsumerOrInvalidateTheNextClip() = runBlocking {
        val slot = LiveTranscription()
        val started = CompletableDeferred<Unit>()
        val waiting = async {
            try {
                slot.run { started.complete(Unit); awaitCancellation() }
            } catch (_: CancellationException) {
                ensureActive()
            }
            slot.run { "next" }
        }
        started.await()
        slot.interrupt()
        assertEquals("next", withTimeout(2000) { waiting.await() })
    }

    @Test fun lateFinalizerCannotCancelTheReplacement() = runBlocking {
        val slot = LiveTranscription()
        val old = async(start = CoroutineStart.UNDISPATCHED) { slot.run { awaitCancellation() } }
        val newer = async(start = CoroutineStart.UNDISPATCHED) { slot.run { awaitCancellation() } }
        withTimeout(2000) { old.join() }
        assertTrue(old.isCancelled)
        assertTrue(newer.isActive)
        slot.interrupt()
        withTimeout(2000) { newer.join() }
        assertTrue(newer.isCancelled)
    }

    @Test fun interruptAbortsBlockedSocketWithoutWaitingForTheReadDeadline() = runBlocking {
        val slot = LiveTranscription()
        val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        MockWebServer().use { server ->
            for (viaClient in listOf(false,true)) {
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val observed = AtomicReference<Call>()
                val pending = async {
                    slot.run {
                        LiveAsrRequest.execute {
                            val call = (if (viaClient) client(http) else http).newCall(
                                Request.Builder().url(server.url("/clip")).build())
                            if (!viaClient) track(call)
                            observed.set(call)
                            call.execute().use { it.body!!.string() }
                        }
                    }
                }
                assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(3,TimeUnit.SECONDS) })
                slot.interrupt()
                withTimeout(2000) { pending.join() }
                assertTrue(pending.isCancelled)
                assertTrue(observed.get().isCanceled())
                assertTrue(slot.run { true })
            }
            assertEquals(2, server.requestCount)
        }
    }
}
