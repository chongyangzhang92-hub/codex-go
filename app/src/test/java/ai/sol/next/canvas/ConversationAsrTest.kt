// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.auth.ModelServiceDenied
import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.auth.ModelStatusFailure
import ai.sol.next.auth.StatusProblem
import ai.sol.next.voice.encodePcm16ToWav
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ConversationAsrTest {
    @Test fun missingEndpointPermitsOnlySamePeriodPreviewsAndNeverSuppressesChatUploads() = runTest {
        var time = 200L
        val asr = ConversationAsr { time }
        val http = HttpFallbackWindow { time }
        var uploads = 0
        var locals = 0
        suspend fun request(status: Int, text: String = "本地") = asr.recognize(
            current = { true }, explicitFallback = http, local = { locals++; text },
        ) {
            uploads++
            if (status != 200) throw SpeechServiceError(status)
            "云端"
        }
        assertFalse(http.active())
        assertTrue(request(404, " ") is ConversationAsrResult.Miss)
        assertFalse(http.active())
        assertEquals(ConversationAsrResult.Text("本地", true), request(404))
        assertTrue(http.active())
        assertFalse(HttpFallbackWindow { time }.active())
        time += 7_999L
        assertTrue(http.active())
        time++
        assertFalse(http.active())
        request(404)
        assertTrue(http.active())
        assertEquals(ConversationAsrResult.Text("云端", false), request(200))
        assertFalse(http.active())
        assertEquals(4, uploads)
        assertEquals(3, locals)
        for (code in listOf(401, 403)) {
            request(404)
            val before = locals
            assertEquals(ConversationAsrIssue.DENIED, (request(code) as ConversationAsrResult.Miss).issue)
            assertEquals(before, locals)
            assertFalse(http.active())
        }
        assertEquals(8, uploads)
    }

    @Test fun directPreviewCannotSurviveRetirementOrAnUnrelatedFallback() = runTest {
        val asr = ConversationAsr { 100L }
        val http = HttpFallbackWindow { 100L }
        for (mode in listOf("cancel", "retire", "network", "blank", "revoke")) {
            asr.recognize({ true }, explicitFallback = http, local = { "先前" }) { throw SpeechServiceError(404) }
            assertTrue(http.active())
            var active = true
            val job = async(start = CoroutineStart.UNDISPATCHED) {
                asr.recognize({ active }, explicitFallback = http, local = {
                    if (mode == "revoke") active = false
                    if (mode == "blank") "" else "备用"
                }) {
                    when (mode) {
                        "cancel" -> awaitCancellation()
                        "retire" -> active = false
                        "network" -> throw java.io.IOException()
                    }
                    throw SpeechServiceError(404)
                }
            }
            if (mode == "cancel") {
                yield()
                job.cancelAndJoin()
            } else job.await()
            assertFalse(mode, http.active())
        }
    }

    @Test fun transcriptsRequireACompleteStringAndAnErrorFreeEnvelope() {
        fun decode(raw: String) = conversationTranscript(raw.encodeToByteArray())
        assertEquals("继续", decode("""{"text":" 继续 "}"""))
        assertEquals("", decode("""{"data":{"text":" <|zh|> "}}"""))
        for (invalid in listOf(
            "", "null", "{}", "[]", "{", """{"text":null}""", """{"text":true}""", """{"text":1}""",
            """{"data":{"text":false}}""", """{"text":null,"data":{"text":"ignored"}}""",
            """{"error":"denied","text":"ignored"}""", """{"text":"partial"}part""",
        )) assertTrue(invalid, runCatching { decode(invalid) }.isFailure)
        assertTrue(runCatching { conversationTranscript("""{"text":"long"}""".encodeToByteArray(), 3) }.isFailure)
        assertTrue(runCatching { conversationTranscript(byteArrayOf(-1)) }.isFailure)
    }

    @Test fun noSamplesAndAnUpstreamBlankAreDifferentFromTransportFailures() = runBlocking<Unit> {
        assertFalse(hasConversationSamples(ByteArray(0), false))
        assertFalse(hasConversationSamples(encodePcm16ToWav(ByteArray(800)), true))
        val samples = byteArrayOf(1, 0, -1, -1, 0, -128)
        val wav = encodePcm16ToWav(samples)
        assertTrue(hasConversationSamples(wav, true))
        assertArrayEquals(shortArrayOf(1, -1, Short.MIN_VALUE), MobileLiveTalk.pcm16LeToShortArray(wav, 44))
        val reasons = mapOf(
            SpeechServiceError(429) to ConversationAsrIssue.RATE_LIMIT,
            SpeechServiceError(413) to ConversationAsrIssue.TOO_LONG,
            SpeechServiceError(422) to ConversationAsrIssue.REJECTED,
            SocketTimeoutException() to ConversationAsrIssue.TIMEOUT,
            IllegalArgumentException() to ConversationAsrIssue.RESPONSE,
            ModelStatusFailure(StatusProblem.RATE_LIMIT) to ConversationAsrIssue.RATE_LIMIT,
            ModelServiceUnavailable(httpStatus = 504) to ConversationAsrIssue.TIMEOUT,
        )
        for ((error, expected) in reasons) {
            var calls = 0
            val result = ConversationAsr { 0L }.recognize({ true }) { calls++; throw error }
            assertEquals(expected, (result as ConversationAsrResult.Miss).issue)
            assertEquals(1, calls)
            assertFalse(result.message().contains("没听清"))
        }
        val timeout = ConversationAsr { 0L }.recognize({ true }, timeoutMs = 5L) { awaitCancellation() }
        assertEquals(ConversationAsrIssue.TIMEOUT, (timeout as ConversationAsrResult.Miss).issue)
    }

    @Test fun blankRateLimitInvalidJsonAndTimeoutEachPermitOnlyOneLocalPass() = runBlocking<Unit> {
        val failures: List<() -> String> = listOf(
            { " " },
            { throw SpeechServiceError(429) },
            { conversationTranscript("""{"text":null}""".encodeToByteArray()) },
            { throw SocketTimeoutException() },
        )
        for (failure in failures) {
            var cloud = 0
            var local = 0
            var notices = 0
            val result = ConversationAsr { 0L }.recognize(
                { true }, local = { local++; "本地结果" }, onLocal = { notices++ },
            ) { cloud++; failure() }
            assertEquals(ConversationAsrResult.Text("本地结果", local = true), result)
            assertEquals(1, cloud)
            assertEquals(1, local)
            assertEquals(1, notices)
        }
        assertEquals(9000L, conversationAsrBudget(9000, 32044, false))
        assertEquals(2750L, conversationAsrBudget(9000, 32044, true))
    }

    @Test fun onlyAnExactSponsoredCandidateShortensTheUploadWait() = runTest {
        val fourSeconds = 128_044
        assertEquals(12_000L, conversationAsrBudget(12_000, fourSeconds, false, true))
        assertEquals(3_500L, conversationAsrBudget(12_000, fourSeconds, true))
        assertEquals(730L, conversationAsrBudget(12_000, fourSeconds, true, true))
        assertEquals(350L, conversationAsrBudget(350, fourSeconds, true, true))
        for (mode in listOf("success", "timeout", "denied")) {
            var uploads = 0
            var fallback = 0
            var closed = false
            val start = testScheduler.currentTime
            val result = ConversationAsr { 0L }.recognize(
                { true }, timeoutMs = conversationAsrBudget(12_000, fourSeconds, true, true),
                confirm = { true }, local = { fallback++; "本地" },
            ) {
                uploads++
                try {
                    delay(if (mode == "timeout") 2_000L else 565L)
                    if (mode == "denied") throw SpeechServiceError(403)
                    "云端"
                } finally { closed = true }
            }
            assertTrue(closed)
            assertEquals(1, uploads)
            assertEquals(if (mode == "timeout") 1 else 0, fallback)
            when (mode) {
                "success" -> assertEquals(ConversationAsrResult.Text("云端", false), result)
                "timeout" -> assertEquals(ConversationAsrResult.Text("本地", true), result)
                else -> assertEquals(ConversationAsrIssue.DENIED, (result as ConversationAsrResult.Miss).issue)
            }
            assertEquals(if (mode == "timeout") 730L else 565L, testScheduler.currentTime - start)
        }
    }

    @Test fun sealingOneMillisecondBeforeOrAfterLocalCompletionUsesTheSameShortDeadline() = runTest {
        val short = conversationAsrBudget(12_000, 96_044, true, true)
        val full = conversationAsrBudget(12_000, 96_044, true)
        for (readyAt in listOf(-1L, 1L, short - 1, short + 1)) {
            val start = testScheduler.currentTime
            var cached = readyAt < 0L
            var probes = 0
            var uploads = 0
            var local = 0
            var closed = false
            val result = ConversationAsr { 0L }.recognize(
                { true }, timeoutMs = if (cached) short else full, confirm = { true },
                local = { assertTrue(closed); local++; "本地" },
                sponsoredProbeMs = short, sponsoredReady = {
                    probes++
                    cached = testScheduler.currentTime - start >= readyAt
                    cached
                },
            ) {
                uploads++
                try { awaitCancellation() } finally { closed = true }
            }
            assertEquals(ConversationAsrResult.Text("本地", true), result)
            assertEquals(1, uploads)
            assertEquals(1, local)
            assertEquals(if (readyAt < 0) 0 else 1, probes)
            assertEquals(if (readyAt < short) 667L else 3250L, testScheduler.currentTime - start)
        }
    }

    @Test fun unavailablePreviewKeepsTheSameRequestAndStartsTheBudgetAfterAuthorization() = runTest {
        for (mode in listOf("missing", "failed", "no-local", "no-relay")) {
            val start = testScheduler.currentTime
            var uploads = 0
            var probes = 0
            val result = ConversationAsr { 0L }.recognize(
                { true }, timeoutMs = 500, sponsoredProbeMs = 120,
                confirm = if (mode == "no-relay") null else { { delay(160); true } },
                local = if (mode == "no-local") null else { { fail("unexpected fallback"); "" } },
                sponsoredReady = {
                    probes++
                    assertEquals(280L, testScheduler.currentTime - start)
                    if (mode == "failed") error("preview failed")
                    false
                },
            ) { uploads++; delay(400); "云端" }
            assertEquals(ConversationAsrResult.Text("云端", false), result)
            assertEquals(1, uploads)
            assertEquals(if (mode.startsWith("no-")) 0 else 1, probes)
        }
    }

    @Test fun probeClaimsOnlyTheQueuedWavOnceAndLateHttpCannotContaminateTheNextClip() = runTest {
        for (changed in listOf(false, true)) {
            val gate = MobileVoiceGate()
            val window = LocalDecodeWindow(this) { delay(1); "本地" }
            repeat(18) { frame ->
                val peak = if (frame % 2 == 0) 2600 else 7200
                gate.accept(ByteArray(640).apply {
                    repeat(320) { i ->
                        val x = (kotlin.math.sin(2 * kotlin.math.PI * 220 * i / 16000) * peak).toInt()
                        this[2 * i] = x.toByte()
                        this[2 * i + 1] = (x shr 8).toByte()
                    }
                })
            }
            val quiet = ByteArray(640)
            for (frame in 1..36) {
                if (gate.accept(quiet)) break
                window.consider(gate)
            }
            assertFalse(gate.active)
            val wav = encodePcm16ToWav(gate.audio())
            if (changed) wav[44] = (wav[44].toInt() xor 1).toByte()
            window.seal(gate, wav, wav = true)
            var cached = window.takeIfReady(wav)
            assertNull(cached)
            val asr = ConversationAsr { 0L }
            val reply = CompletableDeferred<String>()
            launch { delay(150); reply.complete("云端") }
            val result = asr.recognize(
                { true }, timeoutMs = 500, confirm = { true }, sponsoredProbeMs = 100,
                sponsoredReady = { cached = window.takeIfReady(wav); cached != null },
                local = { checkNotNull(cached) },
            ) { reply.await() }
            assertNull(window.take(wav))
            assertEquals(if (changed) ConversationAsrResult.Text("云端", false)
                else ConversationAsrResult.Text("本地", true), result)
            assertEquals(ConversationAsrResult.Text("新回复", false),
                asr.recognize({ true }) { delay(100); "新回复" })
        }
    }

    @Test fun responseBeforeAtOrDuringTheProbeWinsIncludingAuthorizationFailures() = runTest {
        for (status in listOf(200, 401, 403)) for (arrival in listOf(99L, 100L, 101L)) {
            var uploads = 0
            var probes = 0
            val result = ConversationAsr { 0L }.recognize(
                { true }, timeoutMs = 500, confirm = { true }, sponsoredProbeMs = 100,
                sponsoredReady = { probes++; delay(2); true },
                local = { fail("cloud response already available"); "" },
            ) {
                uploads++
                delay(arrival)
                if (status != 200) throw SpeechServiceError(status)
                "云端"
            }
            assertEquals(1, uploads)
            assertEquals(if (arrival > 100) 1 else 0, probes)
            if (status == 200) assertEquals(ConversationAsrResult.Text("云端", false), result)
            else assertEquals(ConversationAsrIssue.DENIED, (result as ConversationAsrResult.Miss).issue)
        }
    }

    @Test fun cancellationOrRetirementDuringTheProbeCannotUseEitherTranscript() = runTest {
        for (mode in listOf("cancel", "retire", "revoke")) {
            val asr = ConversationAsr { 0L }
            val probing = CompletableDeferred<Unit>()
            val late = CompletableDeferred<String>()
            var valid = true
            var closed = false
            val task = async {
                asr.recognize(
                    { valid }, timeoutMs = 500, confirm = { true }, sponsoredProbeMs = 100,
                    sponsoredReady = {
                        probing.complete(Unit)
                        if (mode == "revoke") valid = false else awaitCancellation()
                        true
                    },
                    local = { fail("retired clip"); "" },
                ) { try { late.await() } finally { closed = true } }
            }
            probing.await()
            if (mode == "cancel") task.cancelAndJoin() else {
                if (mode == "retire") { valid = false; asr.retireTurn() }
                assertSame(ConversationAsrResult.Retired, task.await())
            }
            assertTrue(closed)
            late.complete("过期")
            assertEquals(ConversationAsrResult.Text("新回复", false), asr.recognize({ true }) { "新回复" })
        }
    }

    @Test fun denialOrRevocationDuringHttpCancellationPreventsEarlyFallback() = runTest {
        for (denied in listOf(true, false)) {
            var valid = true
            val result = ConversationAsr { 0L }.recognize(
                { valid }, timeoutMs = 500, confirm = { true }, sponsoredProbeMs = 100,
                sponsoredReady = { true }, local = { fail("unauthorized"); "" },
            ) {
                try { awaitCancellation() } finally {
                    if (denied) throw SpeechServiceError(403)
                    valid = false
                }
            }
            if (denied) assertEquals(ConversationAsrIssue.DENIED, (result as ConversationAsrResult.Miss).issue)
            else assertSame(ConversationAsrResult.Retired, result)
        }
    }

    @Test fun aPhoneWithoutALocalRecognizerCanRecordWhileStatusIsPendingButCannotUploadEarly() = runTest {
        for (mode in listOf("ok", "unavailable", "timeout", "retired")) {
            var uploads = 0
            var allowed = true
            var checked = false
            var checks = 0
            val readiness = SpeechReadiness(this, localReady = false) {
                checks++
                delay(if (mode == "timeout") 6_000L else 1_400L)
                checked = true
                mode != "unavailable"
            }
            val asr = ConversationAsr { 0L }
            val first = async {
                asr.recognize({ allowed }, confirm = readiness::confirmed) {
                    assertTrue(checked)
                    uploads++
                    "收到"
                }
            }
            delay(1_000)
            assertFalse(first.isCompleted)
            assertEquals(0, uploads)
            if (mode == "retired") {
                allowed = false
                asr.retireTurn()
            }
            val result = first.await()
            assertEquals(1, checks)
            when (mode) {
                "ok" -> assertEquals(ConversationAsrResult.Text("收到", false), result)
                "retired" -> assertEquals(ConversationAsrResult.Retired, result)
                else -> assertEquals(ConversationAsrResult.Unavailable, result)
            }
            assertEquals(if (mode == "ok") 1 else 0, uploads)
            readiness.close()
        }
    }

    @Test fun missingManualEndpointUsesTheSameClipOnceAndDoesNotReplaceTheSelectedRoute() = runTest {
        val asr = ConversationAsr { 0L }
        val calls = mutableListOf<String>()
        val first = asr.recognize({ true }, local = { calls += "local-A"; "第一句" }) {
            calls += "provider-A"
            throw SpeechServiceError(404)
        }
        assertEquals(ConversationAsrResult.Text("第一句", local = true), first)
        val next = asr.recognize({ true }, local = { fail("provider recovered"); "" }) {
            calls += "provider-B"
            "第二句"
        }
        assertEquals(ConversationAsrResult.Text("第二句", local = false), next)
        assertEquals(listOf("provider-A", "local-A", "provider-B"), calls)
        var sameSession = true
        val late = asr.recognize({ sameSession }, local = {
            sameSession = false
            "过期内容"
        }) { throw SpeechServiceError(404) }
        assertSame(ConversationAsrResult.Retired, late)
    }

    @Test fun permissionChangesOrRetiredTurnsCannotFallBackOrDeliver() = runBlocking<Unit> {
        val asr = ConversationAsr { 0L }
        var local = 0
        for (denied in listOf(SpeechServiceError(401), SpeechServiceError(402), SpeechServiceError(403), ModelServiceDenied())) {
            val result = asr.recognize({ true }, local = { local++; "unsafe" }) { throw denied }
            assertEquals(ConversationAsrIssue.DENIED, (result as ConversationAsrResult.Miss).issue)
        }
        var valid = true
        assertSame(ConversationAsrResult.Retired, asr.recognize(
            { valid }, local = { local++; "unsafe" },
        ) { valid = false; "" })
        valid = true
        assertSame(ConversationAsrResult.Retired, asr.recognize(
            { valid }, local = { local++; "unsafe" }, onLocal = { valid = false },
        ) { "" })
        assertEquals(0, local)
        val chat = MobileChatUtterances()
        val first = chat.generation
        val late = asr.recognize({ chat.current(first) }, local = { chat.finishTurn(); "late" }) { "" }
        assertSame(ConversationAsrResult.Retired, late)
    }

    @Test fun repeatedFailuresExplainRecoveryAndSuccessClearsTheStreak() = runBlocking<Unit> {
        val asr = ConversationAsr { 0L }
        suspend fun blank() = asr.recognize({ true }, local = { "" }) { "" } as ConversationAsrResult.Miss
        assertEquals(1, blank().count)
        val repeated = blank()
        assertEquals(ConversationAsrIssue.EMPTY, repeated.issue)
        assertEquals(ConversationAsrIssue.LOCAL_EMPTY, repeated.localIssue)
        assertTrue(repeated.message().contains("麦克风"))
        assertTrue(repeated.message().contains("仍在听"))
        assertEquals(ConversationAsrResult.Text("ok", false), asr.recognize({ true }) { "ok" })
        assertEquals(1, blank().count)
    }

    @Test fun muteAndImmediateResumeRetireQueuedClipsAndCancelTheCurrentUpload() = runBlocking<Unit> {
        val capture = ConversationCapture()
        val original = capture.period.value
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val job = launch {
            capture.period.collectLatest { period ->
                if (period.muted) return@collectLatest
                if (period === original) {
                    try {
                        ConversationAsr { 0L }.recognize({ capture.current(period) }) {
                            started.complete(Unit)
                            awaitCancellation()
                        }
                    } finally { cancelled.complete(Unit) }
                } else resumed.complete(Unit)
            }
        }
        try {
            withTimeout(2000) {
                started.await()
                capture.setMuted(true)
                assertFalse(capture.current(original))
                val silent = capture.period.value
                capture.setMuted(false)
                assertFalse(capture.current(silent))
                assertFalse(capture.current(original))
                cancelled.await()
                resumed.await()
                val live = capture.period.value
                assertTrue(capture.current(live))
                capture.setMuted(false)
                assertTrue(capture.current(live))
                val result = ConversationAsr { 0L }.recognizeLocal({ capture.current(live) }) {
                    capture.setMuted(true)
                    capture.setMuted(false)
                    "stale local result"
                }
                assertSame(ConversationAsrResult.Retired, result)
            }
        } finally { job.cancelAndJoin() }
    }

    @Test fun replyCancelsOldUploadWithoutLosingTheNextTurnOrFallingBack() = runBlocking<Unit> {
        val turns = MobileChatUtterances()
        val asr = ConversationAsr { 0L }
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val captured = turns.generation
        var uploads = 0
        val first = async {
            asr.recognize({ turns.current(captured) }, timeoutMs = 18_000L, local = {
                fail("A retired clip must not start a local decode")
                ""
            }) {
                uploads++
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
        withTimeout(2_000L) {
            started.await()
            turns.finishTurn()
            asr.retireTurn()
            cancelled.await()
            assertSame(ConversationAsrResult.Retired, first.await())
            assertSame(ConversationAsrResult.Retired, asr.recognize({ turns.current(captured) }) {
                uploads++
                "queued old audio"
            })
            val next = turns.generation
            assertEquals(ConversationAsrResult.Text("继续", false), asr.recognize({ turns.current(next) }) {
                uploads++
                "继续"
            })
            assertEquals(2, uploads)
        }
    }

    @Test fun relayMustBeConfirmedAndTheOriginalCaptureMustStillBeLive() = runBlocking<Unit> {
        val asr = ConversationAsr { 0L }
        var localCalls = 0
        var uploads = 0
        suspend fun local(): String { localCalls++; return "本地" }
        suspend fun cloud(): String { uploads++; return "云端" }
        assertSame(ConversationAsrResult.Unavailable, asr.recognize(
            { true }, confirm = { false }, upload = ::cloud,
        ))
        assertEquals(ConversationAsrResult.Text("本地", true), asr.recognize(
            { true }, local = ::local, confirm = { false }, upload = ::cloud,
        ))
        for (confirmed in listOf(true, false)) {
            val capture = ConversationCapture()
            val before = capture.period.value
            assertSame(ConversationAsrResult.Retired, asr.recognize(
                { capture.current(before) }, local = ::local, confirm = {
                    capture.setMuted(true)
                    capture.setMuted(false)
                    confirmed
                }, upload = ::cloud,
            ))
        }
        assertEquals(0, uploads)
        assertEquals(1, localCalls)
        assertEquals(ConversationAsrResult.Text("云端", false), asr.recognize(
            { true }, local = ::local, confirm = { true }, upload = ::cloud,
        ))
        assertEquals(1, uploads)
        assertEquals(1, localCalls)
    }

    @Test fun cancellationDuringRelayProbeNeverSendsAudioOrStartsLocalDecode() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val asr = ConversationAsr { 0L }
        val waiting = async {
            asr.recognize({ true }, local = { error("unexpected local decode") }, confirm = {
                started.complete(Unit)
                awaitCancellation()
            }) { error("unexpected upload") }
        }
        withTimeout(2_000) {
            started.await()
            waiting.cancelAndJoin()
            assertTrue(waiting.isCancelled)
            assertEquals(ConversationAsrResult.Text("下一轮", false), asr.recognize(
                { true }, confirm = { true },
            ) { "下一轮" })
        }
    }

    @Test fun retiringTheFirstClipLeavesTheSharedRelayProbeForTheSecond() = runTest {
        val answer = CompletableDeferred<Boolean>()
        val waiting = CompletableDeferred<Unit>()
        val readiness = SpeechReadiness(this) { answer.await() }
        val turns = MobileChatUtterances()
        val asr = ConversationAsr { 0L }
        val captured = turns.generation
        var uploads = 0
        val old = async {
            asr.recognize({ turns.current(captured) }, confirm = {
                waiting.complete(Unit)
                readiness.confirmed()
            }) { uploads++; "第一句" }
        }
        waiting.await()
        turns.finishTurn()
        asr.retireTurn()
        assertSame(ConversationAsrResult.Retired, old.await())
        answer.complete(true)
        assertEquals(ConversationAsrResult.Text("第二句", false), asr.recognize(
            { true }, confirm = readiness::confirmed,
        ) { uploads++; "第二句" })
        assertEquals(1, uploads)
    }

    @Test fun relayTimeoutUsesTheRecordedClipOnceAndNeverUploadsQueuedClips() = runTest {
        var checks = 0
        var localPasses = 0
        var uploads = 0
        val readiness = SpeechReadiness(this) { checks++; awaitCancellation() }
        val asr = ConversationAsr { 0L }
        repeat(2) {
            assertEquals(ConversationAsrResult.Text("本地", true), asr.recognize(
                { true }, local = { localPasses++; "本地" }, confirm = readiness::confirmed,
            ) { uploads++; "云端" })
        }
        assertEquals(1, checks)
        assertEquals(2, localPasses)
        assertEquals(0, uploads)
    }

    @Test fun pendingRepliesAndNarrationSuppressEmptyAndDelayedNotices() {
        val guard = MobilePlaybackGuard()
        val quiet = guard.capture(0, 0)
        assertFalse(guard.mayShowAsrNotice(quiet, 1, awaitingReply = true))
        assertTrue(guard.mayShowAsrNotice(quiet, 1, awaitingReply = false))
        val token = guard.start("正在回答", 10)
        val playing = guard.capture(0, 20)
        assertFalse(guard.mayShowAsrNotice(playing, 30, awaitingReply = false))
        assertTrue(guard.complete(token, 40))
        assertFalse(guard.mayShowAsrNotice(playing, 10_000, awaitingReply = false))
    }
}
