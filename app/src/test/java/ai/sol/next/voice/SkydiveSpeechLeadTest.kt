// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.voice

import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class SkydiveSpeechLeadTest {
    @Test fun onlyFreeAutomaticSpeechWithoutOverridesQualifies() {
        val auto = SolRealtimeVoiceConfig()
        fun ok(c: SolRealtimeVoiceConfig) = SkydiveSpeechLead.eligible(c, explicitVoice = false)
        assertTrue(ok(auto))
        assertFalse(SkydiveSpeechLead.eligible(auto, explicitVoice = true))
        assertFalse(ok(auto.copy(freeCloudVoiceEnabled = false)))
        assertFalse(ok(auto.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY)))
        assertFalse(ok(auto.copy(engineMode = SolVoiceEngineMode.CUSTOM_REALTIME_API)))
        assertFalse(ok(auto.copy(cloudTtsEnabled = true)))
        assertFalse(ok(auto.copy(cloudTtsProvider = SolTtsProvider.OPENAI_COMPAT_TTS)))
    }

    @Test fun actualInstalledVoiceMustBeOfflineAndMatchTheClause() {
        val zh = Locale.forLanguageTag("zh-Hans-CN")
        fun ready(locale: Locale?, network: Boolean? = false, flags: Set<String>? = emptySet()) =
            SkydiveSpeechLead.offline(zh, locale, network, flags)
        assertTrue(ready(zh))
        assertFalse(ready(Locale.US))
        assertFalse(ready(Locale.forLanguageTag("zh-Hant-TW")))
        assertFalse(ready(null))
        assertFalse(ready(zh, true))
        assertFalse(ready(zh, null))
        assertFalse(ready(zh, flags = null))
        assertFalse(ready(zh, flags = setOf("notInstalled")))
        assertFalse(ready(zh, flags = setOf("networkTts")))
    }

    @Test fun onlyTheFirstSocketIsAbortedAndTheExactVoiceMustStillBeReady() = runTest {
        val events = mutableListOf<Pair<String, Long>>()
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { s, t -> events += s to t }
        assertSame(lead, lead.claim())
        assertNull(lead.claim())
        val audio = CompletableDeferred<ByteArray?>()
        var aborted = 0
        lead.track { aborted++; audio.complete(null) }
        assertNull(lead.audio(audio) { "engine A" })
        assertEquals(1_500L, testScheduler.currentTime)
        assertEquals(1, aborted)
        assertFalse(lead.permitsFallback { "engine B" })
        assertFalse(lead.permitsFallback { null })
        assertTrue(lead.permitsFallback { "engine A" })
        delay(75)
        lead.started(local = true)
        lead.started(local = false)
        assertFalse(lead.permitsFallback { "engine A" })
        assertEquals(listOf("deadline" to 1_500L, "system_start" to 1_575L), events)
    }

    @Test fun timelyAudioLeavesTheUnusedBudgetForSetupWithoutInspectingVoices() = runTest {
        val events = mutableListOf<Pair<String, Long>>()
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { s, t -> events += s to t }
        val bytes = byteArrayOf(1, 2, 3)
        val audio = async<ByteArray?>(start = CoroutineStart.UNDISPATCHED) { delay(380); bytes }
        lead.track { error("must not cancel a received response") }
        assertSame(bytes, lead.audio(audio) { error("no need to inspect system voices") })
        assertEquals(listOf("audio" to 380L), events)
        assertEquals(1_120L, lead.setupLimit { error("still preparing") }.waitMs)
        delay(1_800L)
        lead.started(local = false)
        assertFalse(lead.permitsFallback { "engine A" })
        assertEquals(listOf("audio" to 380L, "player_start" to 2_180L), events)
    }

    @Test fun queuedTimeCountsButLateAudioStillGetsASetupWindow() = runTest {
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        val request = CompletableDeferred<ByteArray?>()
        lead.track { request.complete(null) }
        delay(320L)
        assertNull(lead.audio(request) { "offline" })
        assertEquals(1_500L, testScheduler.currentTime)

        val late = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        val audio = async<ByteArray?> { delay(1_490L); byteArrayOf(1) }
        assertNotNull(late.audio(audio) { error("timely audio") })
        val limit = late.setupLimit { "voice A" }
        assertEquals(250L, limit.waitMs)
        delay(limit.waitMs)
        limit.onTimeout { true }
        assertTrue(late.permitsFallback { "voice A" })
        assertFalse(late.permitsFallback { "voice B" })
        assertFalse(late.permitsFallback { null })
    }

    @Test fun firstClauseWaitingBehindTwoOldCallsCanExpireWithoutEverUploading() = runTest {
        val permits = Semaphore(2, acquiredPermits = 2)
        val events = mutableListOf<String>()
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { event, _ -> events += event }
        var uploads = 0
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            lead.prefetch(permits) { uploads++; byteArrayOf(1) }
        }
        val release = launch { delay(5_000L); repeat(2) { permits.release() } }
        assertNull(lead.audio(queued) { "bound" })
        assertEquals(1_500L, testScheduler.currentTime)
        assertTrue(lead.permitsFallback { "bound" })
        assertFalse(lead.permitsFallback { "replacement" })
        assertEquals(0, permits.availablePermits)
        assertTrue(queued.isCancelled)
        release.join()
        queued.join()
        assertEquals(0, uploads)
        assertEquals(2, permits.availablePermits)
        assertEquals(listOf("deadline"), events)
    }

    @Test fun unavailableOfflineVoiceKeepsTheSingleQueuedRequest() = runTest {
        val permits = Semaphore(1, acquiredPermits = 1)
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        var uploads = 0
        val queued = async {
            lead.prefetch(permits) {
                lead.track { error("the approved original request must run") }
                uploads++
                byteArrayOf(2)
            }
        }
        launch { delay(2_000L); permits.release() }
        assertArrayEquals(byteArrayOf(2), lead.audio(queued) { null })
        assertEquals(2_000L, testScheduler.currentTime)
        assertEquals(1, uploads)
        assertNull(lead.pinned)
    }

    @Test fun callRegisteringDuringVoiceCheckIsCancelledOnceAndLateAudioIsIgnored() = runTest {
        val permits = Semaphore(1, acquiredPermits = 1)
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        var cancellations = 0
        val incomplete = CompletableDeferred<ByteArray?>()
        val queued = async {
            lead.prefetch(permits) {
                lead.track { cancellations++ }
                incomplete.await()
            }
        }
        launch { delay(1_510L); permits.release() }
        assertNull(lead.audio(queued) { delay(35L); "bound" })
        assertEquals(1, cancellations)
        assertTrue(lead.permitsFallback { "bound" })
        incomplete.complete(byteArrayOf(3))
        queued.join()
        assertEquals(1, cancellations)
        assertEquals(1, permits.availablePermits)
    }

    @Test fun aCallConstructedAfterTheDeadlineIsCancelledBeforeExecute() = runTest {
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        var cancellations = 0
        var uploads = 0
        val http = OkHttpClient.Builder().addInterceptor {
            uploads++
            error("a closed first clause must not reach the transport")
        }.build()
        val client = SolFreeCloudVoiceClient("https://example.invalid", asrHttp = http, ttsHttp = http)
        val pending = async {
            lead.prefetch(Semaphore(1)) {
                // Creating an OkHttp call is synchronous. Model a worker that cannot
                // observe coroutine cancellation until it registers the call.
                withContext(NonCancellable) {
                    delay(1_650L)
                    client.synthesizeSpeech("test", onCall = { call ->
                        lead.track { cancellations++; call.cancel() }
                        assertTrue(call.isCanceled())
                    })
                }
            }
        }
        assertNull(lead.audio(pending) { "bound" })
        assertEquals(1_500L, testScheduler.currentTime)
        pending.join()
        assertEquals(1, cancellations)
        assertEquals(0, uploads)
        assertTrue(lead.permitsFallback { "bound" })
    }

    @Test fun bytesDeliveredSynchronouslyByCancelCannotReplaceTheClaimedOfflineVoice() = runTest {
        val events = mutableListOf<String>()
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { event, _ -> events += event }
        val response = CompletableDeferred<ByteArray?>()
        lead.track { response.complete(byteArrayOf(4)) }
        assertNull(lead.audio(response) { "verified" })
        assertEquals(listOf("deadline"), events)
        assertTrue(lead.permitsFallback { "verified" })
        assertFalse(lead.permitsFallback { "another" })
        assertTrue(lead.allowed()) // Only the first request closed. Subsequent clauses remain valid.
        lead.started(local = true)
        assertFalse(lead.permitsFallback { "verified" })
    }

    @Test fun registrationAndDeadlineCannotLoseOrDoubleCancelTheCall() = runBlocking {
        repeat(64) {
            var now = 0L
            val lead = SkydiveSpeechLead<String>({ true }, { now }) { _, _ -> }
            val pending = CompletableDeferred<ByteArray?>()
            val ready = CompletableDeferred<Unit>()
            val aborted = AtomicInteger()
            val registering = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                ready.await()
                lead.track { aborted.incrementAndGet() }
            }
            now = SkydiveSpeechLead.WAIT_MS
            assertNull(lead.audio(pending) { ready.complete(Unit); "bound" })
            registering.await()
            pending.cancel()
            assertEquals(1, aborted.get())
            assertTrue(lead.permitsFallback { "bound" })
        }
    }

    @Test fun queuedRequestRechecksTheGenerationAndDenialEvenWhenNoVoiceWasReady() = runTest {
        for (denied in listOf(false, true)) {
            val permits = Semaphore(1, acquiredPermits = 1)
            var current = true
            val lead = SkydiveSpeechLead<String>({ current }, { testScheduler.currentTime }) { _, _ -> }
            val pending = async {
                lead.prefetch(permits) { error("the original session is no longer authorized") }
            }
            launch {
                delay(1_700L)
                if (denied) lead.deny() else current = false
                permits.release()
            }
            assertNull(lead.audio(pending) { null })
            assertNull(lead.pinned)
            assertFalse(lead.permitsFallback { "verified" })
            assertEquals(1, permits.availablePermits)
        }
    }

    @Test fun aStopGenerationChangeOrDenialWhileQueuedCannotSendOrSpeakLater() = runTest {
        for (mode in listOf("stop", "replaced", "denied")) {
            val permits = Semaphore(1, acquiredPermits = 1)
            var current = true
            val lead = SkydiveSpeechLead<String>({ current }, { testScheduler.currentTime }) { _, _ -> }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                lead.prefetch(permits) { error("stale request") }
            }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                lead.audio(queued) {
                    if (mode == "denied") lead.deny() else current = false
                    "bound"
                }
            }
            if (mode == "stop") {
                current = false
                waiting.cancelAndJoin()
            } else assertNull(waiting.await())
            permits.release()
            queued.join()
            assertFalse(lead.permitsFallback { "bound" })
            assertNull(lead.pinned)
            assertEquals(1, permits.availablePermits)
        }
    }

    @Test fun failedProbeRevocationOrLostClaimCannotPinAnOfflineVoice() = runTest {
        for (mode in listOf("absent", "revoked", "denied", "started", "lost")) {
            var current = true
            var claims = 0
            val lead = SkydiveSpeechLead<String>({ current }, { testScheduler.currentTime }) { _, _ -> }
            val limit = lead.setupLimit {
                when (mode) {
                    "revoked" -> current = false
                    "denied" -> lead.deny()
                    "started" -> lead.started(local = false)
                }
                if (mode == "absent") null else "offline"
            }
            limit.onTimeout { claims++; false }
            assertNull(lead.pinned)
            assertEquals(if (mode == "lost") 1 else 0, claims)
            if (mode in listOf("revoked", "denied", "started")) assertFalse(lead.permitsFallback { "offline" })
        }
    }

    @Test fun aCancelledBlockingTransportCannotHoldUpFallbackOrStartLatePlayback() = runTest {
        val events = mutableListOf<String>()
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { s, _ -> events += s }
        val audio = CompletableDeferred<ByteArray?>()
        var cancelled = false
        lead.track { cancelled = true }
        assertNull(lead.audio(audio) { "ready" })
        assertTrue(cancelled)
        assertEquals(1_500L, testScheduler.currentTime)
        assertTrue(lead.permitsFallback { "ready" })
        lead.started(local = true)
        audio.complete(byteArrayOf(1))
        assertEquals(listOf("deadline", "system_start"), events)
        assertFalse(lead.permitsFallback { "ready" })
    }

    @Test fun noReadyVoiceLeavesTheOriginalRequestAlone() = runTest {
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        val audio = async<ByteArray?> { delay(3_200L); byteArrayOf(3) }
        lead.track { error("must keep waiting") }
        assertArrayEquals(byteArrayOf(3), lead.audio(audio) { null })
        assertEquals(3_200L, testScheduler.currentTime)
        assertNull(lead.pinned)
    }

    @Test fun audioArrivingWhileCheckingTheEngineWinsTheRace() = runTest {
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        val audio = async<ByteArray?> { delay(1_510L); byteArrayOf(7) }
        lead.track { error("completed request") }
        assertArrayEquals(byteArrayOf(7), lead.audio(audio) { delay(30L); "ready" })
        assertNull(lead.pinned)
    }

    @Test fun aDenialRacingCancellationNeverGrantsLocalPlayback() = runTest {
        val lead = SkydiveSpeechLead<String>({ true }, { testScheduler.currentTime }) { _, _ -> }
        val audio = CompletableDeferred<ByteArray?>()
        lead.track { lead.deny(); audio.complete(null) }
        assertNull(lead.audio(audio) { "ready" })
        assertFalse(lead.allowed())
        assertFalse(lead.permitsFallback { "ready" })
    }

    @Test fun transportDistinguishesAnExplicitDenialFromServerFailureWithoutRetrying() {
        for (status in listOf(401, 403, 503)) {
            val lead = SkydiveSpeechLead<String>({ true }, { 0L }) { _, _ -> }
            var uploads = 0
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                uploads++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("test").body("".toResponseBody()).build()
            }.build()
            val client = SolFreeCloudVoiceClient("https://example.invalid", asrHttp = http, ttsHttp = http)
            assertNull(client.synthesizeSpeech("test", onDenied = lead::deny))
            assertEquals(1, uploads)
            assertEquals(status == 503, lead.permitsFallback { "ready" })
        }
    }

    @Test fun stopOrAReplacedVoiceSessionCannotInitiateFallback() = runTest {
        var current = true
        val lead = SkydiveSpeechLead<String>({ current }, { testScheduler.currentTime }) { _, _ -> }
        val audio = CompletableDeferred<ByteArray?>()
        lead.track { error("the owning session handles explicit stop") }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { lead.audio(audio) { "ready" } }
        current = false
        waiting.cancelAndJoin()
        audio.complete(null)
        assertFalse(lead.permitsFallback { "ready" })
        assertNull(lead.pinned)
        assertEquals(0L, testScheduler.currentTime)
    }
}
