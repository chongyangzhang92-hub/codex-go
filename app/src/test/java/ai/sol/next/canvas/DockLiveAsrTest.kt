// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.voice.SolAsrResult
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class DockLiveAsrTest {
    private var time = 100L
    private var capture = 4L
    private var current = true
    private var installed = true
    private var uploads = 0
    private var decodes = 0
    private val denials = mutableListOf<Int>()
    private var session = DockLiveAsr { time }

    private suspend fun recognize(
        local: suspend () -> String = { "本地" },
        upload: suspend () -> String,
    ): String? {
        val started = capture
        return session.recognize(started, 32_044, { current && started == capture }, { installed },
            local = { decodes++; local() }, onDenied = { denials.add(it) }) { uploads++; upload() }
    }

    @Test fun explicitAlwaysWinsAndOnlySuccessful404FallbackTemporarilySkipsIt() = runTest {
        assertFalse(session.mayPrepareFallback(capture))
        assertEquals("指定", recognize { " 指定 " })
        assertEquals(0, decodes)
        assertEquals("第一段", recognize({ "第一段" }) { throw SpeechServiceError(404) })
        assertTrue(session.mayPrepareFallback(capture))
        assertFalse(session.mayPrepareFallback(capture + 1))
        time += 7_999
        assertEquals("第二段", recognize({
            assertTrue(session.mayPrepareFallback(capture))
            "第二段"
        }) { error("still cooling") })
        time++
        assertFalse(session.mayPrepareFallback(capture))
        assertEquals("已恢复", recognize { "已恢复" })
        assertEquals(3, uploads)
        assertEquals(2, decodes)
    }

    @Test fun neverShareTheHoldAcrossRecordingPeriodsRoutesOrAnUninstalledModel() = runTest {
        repeat(3) { change ->
            assertEquals("本地", recognize { throw SpeechServiceError(404) })
            when (change) {
                0 -> capture++
                1 -> session = DockLiveAsr { time }
                else -> installed = false
            }
            assertEquals("原端点", recognize { "原端点" })
        }
        assertEquals(6, uploads)
        assertEquals(3, decodes)
    }

    @Test fun unavailableOrEmptyLocalDoesNotExtendTheHoldOrResendTheSameClip() = runTest {
        installed = false
        assertNull(recognize { throw SpeechServiceError(404) })
        installed = true
        assertNull(recognize({ " " }) { throw SpeechServiceError(404) })
        assertEquals("本地", recognize { throw SpeechServiceError(404) })
        assertNull(recognize({ "" }) { error("no second upload") })
        assertFalse(session.mayPrepareFallback(capture))
        assertEquals("重新检查", recognize { "重新检查" })
        assertEquals(4, uploads)
        assertEquals(3, decodes)
    }

    @Test fun refusalSilenceAndInvalidTransportNeverRunLocalOrRetry() = runTest {
        for (code in listOf(400, 401, 402, 403, 407, 413, 422, 429)) {
            assertNull(recognize { throw SpeechServiceError(code) })
        }
        assertNull(recognize { "  " })
        assertNull(recognize { throw SSLHandshakeException("failed") })
        assertEquals(10, uploads)
        assertEquals(0, decodes)
        assertEquals(listOf(401, 403), denials)
    }

    @Test fun callersWithoutADenialHandlerStillReceiveNullWithoutFallback() = runTest {
        assertNull(session.recognize(capture, 32_044, { true }, { true }, { error("denied") },
            { throw SpeechServiceError(401) }))
        assertNull(session.recognize(capture, 32_044, { true }, { true }, { error("empty") }) { "" })
    }

    @Test fun onlyTheCurrentRequestMayReportAuthorizationFailure() = runTest {
        assertNull(recognize { capture++; throw SpeechServiceError(401) })
        assertNull(recognize { current = false; throw SpeechServiceError(403) })
        assertTrue(denials.isEmpty())
        current = true
        installed = false
        assertNull(recognize { throw SpeechServiceError(403) })
        assertNull(recognize { "" })
        assertEquals("已恢复", recognize { "已恢复" })
        assertEquals(listOf(403), denials)
        assertEquals(5, uploads)
        assertEquals(0, decodes)
    }

    @Test fun aLateAuthorizationErrorCannotOutliveCancellation() = runTest {
        val pending = launch {
            recognize {
                try {
                    awaitCancellation()
                } finally {
                    // A transport error may race cancellation of the recording.
                    throw SpeechServiceError(401)
                }
            }
        }
        yield()
        pending.cancelAndJoin()
        assertEquals(1, uploads)
        assertEquals(0, decodes)
        assertTrue(denials.isEmpty())
    }

    @Test fun denialOnCloudOnlyRetryStopsImmediatelyAndReportsOnce() = runTest {
        installed = false
        assertNull(recognize { throw SpeechServiceError(if (uploads == 1) 503 else 401) })
        assertEquals(2, uploads)
        assertEquals(0, decodes)
        assertEquals(listOf(401), denials)
    }

    @Test fun aChangedSelectionCanNeitherDecodeNorReturnOrCacheAnOldClip() = runTest {
        current = false
        assertNull(recognize { error("disabled") })
        current = true
        assertNull(recognize { current = false; "迟到" })
        current = true
        assertNull(recognize { current = false; throw SpeechServiceError(404) })
        assertEquals(0, decodes)
        current = true
        assertNull(recognize({ current = false; "迟到" }) { throw SpeechServiceError(404) })
        current = true
        assertEquals("新设置", recognize { "新设置" })
        assertEquals(4, uploads)
        assertEquals(1, decodes)
    }

    @Test fun onlyCloudOnlyRecordingsRetryTheSelectedEndpoint() = runTest {
        installed = false
        assertEquals("指定", recognize { if (uploads == 1) throw SpeechServiceError(503) else "指定" })
        assertNull(recognize { throw IOException() })
        assertEquals("下一段", recognize { "下一段" })
        assertEquals(5, uploads)
        assertEquals(0, decodes)
        assertNull(recognize { current = false; throw SpeechServiceError(502) })
        assertEquals(6, uploads)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun installedOfflineRecognizerUsesOneLengthBoundedAttemptAndNoTransientRetry() = runTest {
        assertEquals("本地", recognize { awaitCancellation() })
        assertEquals(2_750L, testScheduler.currentTime)
        assertEquals("本地", recognize { throw IOException() })
        assertEquals("本地", recognize { throw SpeechServiceError(503) })
        assertEquals("本地", recognize { throw SpeechServiceError(504) })
        assertEquals(2_750L, testScheduler.currentTime)
        assertNull(recognize { delay(2_749L); throw SpeechServiceError(403) })
        assertEquals("指定", recognize { delay(2_749L); "指定" })
        assertEquals(listOf(403), denials)
        assertEquals(6, uploads)
        assertEquals(4, decodes)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun cloudOnlyRetainsTheFullBudgetAndRemovingThePackDropsALateFallback() = runTest {
        installed = false
        assertNull(recognize { awaitCancellation() })
        assertEquals(30_160L, testScheduler.currentTime)
        assertEquals(2, uploads)
        installed = true
        assertNull(recognize { installed = false; awaitCancellation() })
        assertEquals(3, uploads)
        assertEquals(0, decodes)
    }

    @Test fun cancellingEitherStageDiscardsTheResultAndDoesNotArmCooldown() = runTest {
        val cloud = launch { recognize { awaitCancellation() }; fail("late upload") }
        yield()
        cloud.cancelAndJoin()
        val local = launch {
            recognize({ awaitCancellation() }) { throw SpeechServiceError(404) }
            fail("late local")
        }
        yield()
        local.cancelAndJoin()
        assertEquals("正常", recognize { "正常" })
        assertEquals(3, uploads)
        assertEquals(1, decodes)
        assertTrue(runCatching { recognize { throw CancellationException() } }.exceptionOrNull() is CancellationException)
    }

    @Test fun legacyProviderNeverReinterpretsDenialSilenceOrAnInvalidResult() {
        fun accepts(kind: SolAsrResult.Kind, detail: String) =
            DockLiveAsr.mayDecodeLegacy(SolAsrResult.Failure(kind, detail))
        assertFalse(accepts(SolAsrResult.Kind.AUTH, "http_401"))
        assertFalse(accepts(SolAsrResult.Kind.EMPTY, "empty"))
        assertFalse(accepts(SolAsrResult.Kind.RATE_LIMITED, "http_429"))
        assertFalse(accepts(SolAsrResult.Kind.UNSUPPORTED, "http_402"))
        assertFalse(accepts(SolAsrResult.Kind.NETWORK, "incomplete_response"))
        assertFalse(accepts(SolAsrResult.Kind.NETWORK, "cancelled"))
        assertTrue(accepts(SolAsrResult.Kind.UNSUPPORTED, "http_404"))
        assertTrue(accepts(SolAsrResult.Kind.NETWORK, "SocketTimeoutException"))
    }
}
