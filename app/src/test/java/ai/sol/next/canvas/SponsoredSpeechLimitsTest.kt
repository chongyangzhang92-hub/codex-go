// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.canvas.SponsoredAction.ASR
import ai.sol.next.canvas.SponsoredAction.TTS
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class SponsoredSpeechLimitsTest {
    private var now = 0L
    private var wall = 0L
    private val limits = SponsoredSpeechLimits({ now }, { wall })

    // In-memory responses only. The gate runs before any request is enqueued.
    private fun reject(
        action: SponsoredAction,
        error: String,
        retry: String? = null,
        status: Int = 429,
        date: String? = null,
    ): SpeechServiceError {
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid/voice").build())
            .protocol(Protocol.HTTP_1_1).code(status).message("failed")
            .body("""{"error":"$error"}""".toResponseBody("application/json; charset=utf-8".toMediaType()))
        if (retry != null) response.header("Retry-After", retry)
        if (date != null) response.header("Date", date)
        return response.build().use { limits.failure(action, it) }
    }

    private fun blocked(action: SponsoredAction): SpeechServiceError =
        assertThrows(SpeechServiceError::class.java) { limits.check(action) }

    @Test fun dailyQuotasApplyToOnlyTheRequestedOperation() {
        reject(TTS, "daily_limit", "900")
        limits.check(ASR)
        assertEquals(SponsoredLimit.DAILY, blocked(TTS).sponsoredLimit)
        reject(ASR, "daily_limit", "1800")
        now = 900_000L
        limits.check(TTS)
        assertEquals(SponsoredLimit.DAILY, blocked(ASR).sponsoredLimit)
        now = 1_800_000L
        limits.check(ASR)
    }

    @Test fun sharedLimitUsesOneLocalDecodePerClipAndNeverSlidesTheDeadline() = runTest {
        val asr = ConversationAsr { now }
        var uploads = 0
        var decodes = 0
        suspend fun hear() = asr.recognize({ true }, local = { decodes++; "本地" }) {
            limits.check(ASR)
            uploads++
            if (uploads == 1) throw reject(ASR, "rate_limited", "60")
            "云端"
        }
        val local = ConversationAsrResult.Text("本地", true)
        assertEquals(local, hear())
        assertEquals(SponsoredLimit.RATE, blocked(TTS).sponsoredLimit)
        now = 59_999L
        assertEquals(local, hear())
        assertEquals(1, uploads)
        assertEquals(2, decodes)
        now++
        limits.check(TTS)
        assertEquals(ConversationAsrResult.Text("云端", false), hear())
        assertEquals(2, uploads)
        assertEquals(2, decodes)
    }

    @Test fun sharedBusyAndUpstreamBusyHaveDifferentScopes() {
        reject(TTS, "busy", "3")
        assertEquals(SponsoredLimit.BUSY, blocked(ASR).sponsoredLimit)
        now = 3_000L
        limits.check(ASR)
        limits.check(TTS)
        reject(ASR, "provider_busy", status = 503)
        assertEquals(SponsoredLimit.BUSY, blocked(ASR).sponsoredLimit)
        limits.check(TTS)
        now += 5_000L
        limits.check(ASR)
        assertNull(reject(TTS, "not_configured", status = 503).sponsoredLimit)
        limits.check(TTS)
    }

    @Test fun noLocalEngineReportsTheSpecificCauseAndKeepsListening() = runTest {
        val asr = ConversationAsr { now }
        suspend fun issue(): ConversationAsrIssue {
            val miss = asr.recognize({ true }) {
                limits.check(ASR)
                error("unexpected upload")
            } as ConversationAsrResult.Miss
            assertTrue(miss.message().contains("仍在听"))
            return miss.issue
        }
        reject(TTS, "busy", "2")
        assertEquals(ConversationAsrIssue.BUSY, issue())
        now += 2_000L
        reject(TTS, "rate_limited", "2")
        assertEquals(ConversationAsrIssue.RATE_LIMIT, issue())
        now += 2_000L
        reject(ASR, "daily_limit", "500")
        assertEquals(ConversationAsrIssue.DAILY_LIMIT, issue())
    }

    @Test fun absoluteDateUsesServerTimeAndOverlappingResponsesCannotShortenIt() {
        reject(ASR, "rate_limited", "Wed, 21 Oct 2015 07:28:10 GMT", date = "Wed, 21 Oct 2015 07:28:00 GMT")
        reject(TTS, "busy", "2")
        wall = Long.MAX_VALUE
        now = 9_999L
        assertEquals(SponsoredLimit.RATE, blocked(TTS).sponsoredLimit)
        now++
        limits.check(ASR)
        limits.check(TTS)
    }

    @Test fun missingHeaderUsesUtcDayOrTheSharedMinuteAndErrorsStayBounded() {
        wall = 86_399_000L
        reject(ASR, "daily_limit")
        assertEquals(SponsoredLimit.DAILY, blocked(ASR).sponsoredLimit)
        now = 1_000L
        limits.check(ASR)
        reject(ASR, "x".repeat(2048), "invalid")
        now += 59_999L
        assertEquals(SponsoredLimit.RATE, blocked(TTS).sponsoredLimit)
        now++
        limits.check(TTS)
        reject(TTS, "rate_limited", "999999999999999999999999")
        assertEquals(SponsoredLimit.RATE, blocked(ASR).sponsoredLimit)
    }

    @Test fun deniedSessionOverridesLimitsAndNeverFallsBackOrLeaksToAnotherCall() = runTest {
        reject(ASR, "daily_limit", "1000")
        val asr = ConversationAsr { now }
        for (status in listOf(401, 403)) {
            reject(TTS, "sign_in_required", status = status)
            assertFalse(limits.permitted())
            assertEquals(status, blocked(ASR).status)
            var decodes = 0
            val result = asr.recognize({ true }, local = { decodes++; "本地" }) {
                limits.check(ASR)
                error("unexpected upload")
            }
            assertEquals(ConversationAsrIssue.DENIED, (result as ConversationAsrResult.Miss).issue)
            assertEquals(0, decodes)
        }
        SponsoredSpeechLimits({ now }).check(ASR)
    }

    @Test fun explicitProvidersKeepTheirOwnThrottle() = runTest {
        val asr = ConversationAsr { now }
        var uploads = 0
        suspend fun hear() = asr.recognize({ true }) { uploads++; throw SpeechServiceError(429) }
        hear()
        now = 4_999L
        hear()
        assertEquals(1, uploads)
        now++
        hear()
        assertEquals(2, uploads)
    }
}
