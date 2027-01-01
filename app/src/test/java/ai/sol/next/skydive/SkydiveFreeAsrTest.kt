// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.canvas.LocalDecodeWindow
import ai.sol.next.canvas.MobileVoiceGate
import ai.sol.next.voice.SenseVoiceResult
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolAsrResult.Failure
import ai.sol.next.voice.SolAsrResult.Kind
import ai.sol.next.voice.SolAsrResult.Text
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolVoiceEngineMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SkydiveFreeAsrTest {
    @Test fun disabledOfflineAndCoolingRoutesNeverSelectOrWarmFreeAsr() {
        val auto = SolRealtimeVoiceConfig()
        assertTrue(SkydiveFreeAsr.selected(auto, cooling = false, offlineReady = false))
        assertFalse(SkydiveFreeAsr.selected(auto.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY), false, false))
        assertFalse(SkydiveFreeAsr.selected(auto.copy(freeCloudVoiceEnabled = false), false, false))
        assertFalse(SkydiveFreeAsr.selected(auto, true, false))
        assertFalse(SkydiveFreeAsr.selected(auto, false, true))
    }

    @Test fun previewOnlyAcceptsAutomaticBuiltInSpeechInSupportedLanguages() {
        val auto = SolRealtimeVoiceConfig()
        fun language(config: SolRealtimeVoiceConfig) = SkydiveFreeAsr.previewLanguage(config, true, false)
        assertEquals("zh", language(auto.copy(asrLanguage = "zh-CN")))
        assertEquals("en", language(auto.copy(asrLanguage = "en-US")))
        assertEquals("auto", language(auto.copy(asrLanguage = "auto")))
        assertNull(language(auto.copy(asrLanguage = "fr")))
        assertNull(language(auto.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY)))
        assertNull(language(auto.copy(engineMode = SolVoiceEngineMode.CUSTOM_REALTIME_API)))
        assertNull(language(auto.copy(freeCloudVoiceEnabled = false)))
        assertNull(language(auto.copy(asrProvider = SolAsrProvider.CUSTOM_OPENAI_COMPAT)))
        assertNull(SkydiveFreeAsr.previewLanguage(auto, installed = false, explicitVoice = false))
        assertNull(SkydiveFreeAsr.previewLanguage(auto, installed = true, explicitVoice = true))
        val speech = SenseVoiceResult(" 停 ", "", "zh", "", "Speech", 1L, 420L, 0.1f)
        assertEquals("停", SkydiveFreeAsr.previewText("zh", speech))
        assertEquals("停", SkydiveFreeAsr.previewText("auto", speech))
        assertEquals("", SkydiveFreeAsr.previewText("en", speech))
        assertEquals("", SkydiveFreeAsr.previewText("zh", speech.copy(text = " … ")))
        assertEquals("", SkydiveFreeAsr.previewText("auto", speech.copy(language = "nospeech")))
        assertEquals("", SkydiveFreeAsr.previewText("zh", speech.copy(audioEvent = "Cough")))
    }

    @Test fun onlyAReadyFinalTranscriptShortensOneUploadAndDoesNotStartANetworkCooldown() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var uploads = 0
        var aborted = 0
        val first = route.recognize(32_000, { true }, { true }, { true }, cloud = {
            uploads++
            try { awaitCancellation() } finally { aborted++ }
        }, local = { error("must not decode twice") }, prepared = " 设备结果 ",
            preparedLater = { throw AssertionError("already claimed") })
        assertEquals("设备结果", first)
        assertEquals(1, uploads)
        assertEquals(1, aborted)
        assertEquals(542L, testScheduler.currentTime)
        for (candidate in listOf(null, " ", "…")) {
            val next = route.recognize(32_000, { true }, { true }, { true },
                { uploads++; delay(850L); Text("cloud", "test") },
                { error("not a valid candidate") }, prepared = candidate)
            assertEquals("cloud", next)
        }
        assertEquals(4, uploads)
        assertEquals(542L + 3 * 850L, testScheduler.currentTime)
    }

    @Test fun cloudDenialEmptyOrSuccessfulReplyAtTheDeadlineTakesPriorityOverAPreview() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var uploads = 0
        suspend fun clip(reply: SolAsrResult) = route.recognize(32_000, { true }, { true }, { true },
            { uploads++; delay(542L); reply }, { error("unexpected local recognition") }, prepared = "停")
        assertTrue(runCatching { clip(Failure(Kind.AUTH)) }.exceptionOrNull() is SkydiveFreeAsr.Denied)
        assertEquals("", clip(Failure(Kind.EMPTY)))
        assertEquals("", clip(Text(" ", "test")))
        assertEquals("cloud", clip(Text("cloud", "test")))
        assertEquals(4, uploads)
    }

    @Test fun aRemovedPackOrRetiredMicrophoneCannotReleaseCachedSpeech() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var current = true
        val denied = runCatching {
            route.recognize(32_000, { current }, { testScheduler.currentTime < 300L }, { true },
                { delay(850L); Failure(Kind.AUTH) }, { error("removed pack") }, prepared = "停")
        }
        assertTrue(denied.exceptionOrNull() is SkydiveFreeAsr.Denied)
        val retired = route.recognize(32_000, { current }, { true }, { true },
            { try { awaitCancellation() } finally { current = false } },
            { error("retired") }, prepared = "过期指令")
        assertEquals("", retired)
        val slot = LiveTranscription()
        val reading = async(start = CoroutineStart.UNDISPATCHED) {
            slot.run {
                route.recognize(32_000, { true }, { true }, { true }, { awaitCancellation() },
                    { error("muted") }, prepared = "停")
            }
        }
        slot.interrupt()
        reading.join()
        assertTrue(reading.isCancelled)
    }

    @Test fun skydiveGateOnlySealsTheExactFinalPcmAndNeverWaitsForAnUnfinishedPreview() = runTest {
        val tone = ByteArray(640)
        repeat(320) { i ->
            val sample = (3_500 * Math.sin(2 * Math.PI * 220 * i / 16_000)).toInt()
            tone[i * 2] = sample.toByte()
            tone[i * 2 + 1] = (sample shr 8).toByte()
        }
        val silence = ByteArray(640)
        for (variant in listOf("same", "late", "truncated", "resumed", "slow")) {
            val gate = MobileVoiceGate(silenceMs = SkydiveUtteranceStitcher.SILENCE_MS)
            val preview = LocalDecodeWindow(this) {
                if (variant == "late") delay(1L)
                if (variant == "slow") delay(1_200L)
                "设备结果"
            }
            repeat(18) { gate.accept(tone) }
            repeat(8) { gate.accept(silence) }
            assertTrue(gate.mayDecodeLocally)
            preview.consider(gate)
            runCurrent()
            if (variant == "resumed") repeat(6) { gate.accept(tone) }
            repeat(17) { gate.accept(silence) }
            assertFalse(gate.active)
            val pcm = gate.audio().let { if (variant == "truncated") it.copyOf(it.size - 2) else it }
            preview.seal(gate, pcm)
            val started = testScheduler.currentTime
            val ready = preview.takeIfReady(pcm)
            assertEquals(variant == "same", ready != null)
            assertEquals(started, testScheduler.currentTime)
            val route = SkydiveFreeAsr { testScheduler.currentTime }
            var uploads = 0
            val result = route.recognize(pcm.size, { true }, { true }, { true },
                { uploads++; delay(850L); Text("cloud", "test") }, { error("second decode") },
                prepared = ready, preparedLater = { preview.takeIfReady(pcm) })
            val hit = variant == "same" || variant == "late"
            assertEquals(if (hit) "设备结果" else "cloud", result)
            assertEquals(if (hit) SkydiveFreeAsr.waitMs(pcm.size, true) else 850L, testScheduler.currentTime - started)
            assertEquals(1, uploads)
            assertNull(preview.takeIfReady(pcm))
            preview.drop(pcm)
            assertNull(preview.take(pcm))
        }
    }

    @Test fun lateTranscriptCancelsOneUploadWithoutPenalizingTheNextClip() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var uploads = 0
        var cancelled = 0
        var probes = 0
        val first = route.recognize(64_000, { true }, { testScheduler.currentTime >= 100L }, { true },
            cloud = { uploads++; try { awaitCancellation() } finally { cancelled++ } },
            local = { error("already decoded") },
            preparedLater = { probes++; " 设备结果 " })
        assertEquals("设备结果", first)
        assertEquals(605L, testScheduler.currentTime)
        assertEquals(1, probes)
        assertEquals(1, cancelled)
        assertEquals("cloud", route.recognize(64_000, { true }, { true }, { true },
            { uploads++; Text("cloud", "test") }, { error("unexpected cooldown") },
            preparedLater = { throw AssertionError("cloud already finished") }))
        assertEquals(2, uploads)
    }

    @Test fun missingInvalidOrFailedLateDecodeKeepsTheOriginalTotalBudget() = runTest {
        for (mode in listOf("absent", "blank", "noise", "failed", "stalled")) {
            val start = testScheduler.currentTime
            val route = SkydiveFreeAsr { testScheduler.currentTime }
            var uploads = 0
            var probes = 0
            var cancelled = 0
            val result = route.recognize(32_000, { true }, { true }, { true },
                cloud = { uploads++; try { awaitCancellation() } finally { cancelled++ } },
                local = { assertEquals(1, cancelled); "normal fallback" },
                preparedLater = {
                    probes++
                    assertEquals(542L, testScheduler.currentTime - start)
                    when (mode) {
                        "blank" -> " "
                        "noise" -> "…"
                        "failed" -> error("preview failed")
                        "stalled" -> awaitCancellation()
                        else -> null
                    }
                })
            assertEquals("normal fallback", result)
            assertEquals(1, uploads)
            assertEquals(1, probes)
            assertEquals(1_850L, testScheduler.currentTime - start)
        }
    }

    @Test fun terminalCloudResultBeforeAtOrDuringTheProbeWins() = runTest {
        for (delayMs in listOf(541L, 542L, 543L)) {
            for (reply in listOf(Failure(Kind.AUTH), Failure(Kind.EMPTY), Text(" ", "test"), Text("cloud", "test"))) {
                val route = SkydiveFreeAsr { testScheduler.currentTime }
                var uploads = 0
                var probes = 0
                val result = runCatching {
                    route.recognize(32_000, { true }, { true }, { true },
                        { uploads++; delay(delayMs); reply }, { error("unexpected decode") },
                        preparedLater = { probes++; delay(2L); "设备结果" })
                }
                assertEquals(1, uploads)
                assertEquals(if (delayMs > 542L) 1 else 0, probes)
                if (reply is Failure && reply.kind == Kind.AUTH) {
                    assertTrue(result.exceptionOrNull() is SkydiveFreeAsr.Denied)
                } else assertEquals((reply as? Text)?.text?.trim().orEmpty(), result.getOrThrow())
            }
        }
    }

    @Test fun muteRetirementOrPackRemovalDuringTheProbeCannotReleaseStaleSpeech() = runTest {
        for (mode in listOf("mute", "retire", "remove", "removeAfterCancel")) {
            val route = SkydiveFreeAsr { testScheduler.currentTime }
            val slot = LiveTranscription()
            var current = true
            var ready = true
            var closed = false
            var probed = false
            val task = async(start = CoroutineStart.UNDISPATCHED) {
                slot.run {
                    route.recognize(32_000, { current }, { ready }, { true }, cloud = {
                        try { delay(900L); Text("cloud", "test") } finally {
                            closed = true
                            if (mode == "removeAfterCancel") ready = false
                        }
                    }, local = { error("unexpected fallback") }, preparedLater = {
                        probed = true
                        when (mode) {
                            "mute" -> awaitCancellation()
                            "retire" -> current = false
                            "remove" -> ready = false
                        }
                        "过期指令"
                    })
                }
            }
            advanceTimeBy(542L)
            runCurrent()
            assertTrue(probed)
            if (mode == "mute") {
                slot.interrupt()
                task.join()
                assertTrue(task.isCancelled)
            } else assertEquals(if (mode == "remove") "cloud" else "", task.await())
            assertTrue(closed)
        }
    }

    @Test fun slowRequestIsCancelledOnceAndOnlyNewClipsCanRetryAfterCooldown() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var uploads = 0
        var cancelled = 0
        var decodes = 0
        suspend fun clip() = route.recognize(32_000, { true }, { true }, { true }, cloud = {
            uploads++
            if (uploads == 1) {
                try { awaitCancellation() } finally { cancelled++ }
            }
            Text("online", "test")
        }, local = { "local-${++decodes}" })
        assertEquals("local-1", clip())
        assertEquals(SkydiveFreeAsr.waitMs(32_000), testScheduler.currentTime)
        assertEquals(1, cancelled)
        advanceTimeBy(9_999L)
        assertEquals("local-2", clip())
        assertEquals(1, uploads)
        advanceTimeBy(1)
        assertEquals("online", clip())
        assertEquals(2, uploads)
        assertEquals(2, decodes)
        assertTrue(SkydiveFreeAsr.waitMs(640_000) > SkydiveFreeAsr.waitMs(32_000))
    }

    @Test fun firstPhraseUsesPackThatFinishedLoadingDuringTheOnlyUpload() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var uploads = 0
        var cancelled = false
        val result = route.recognize(32_000, { true }, { testScheduler.currentTime >= 900 }, { true },
            cloud = {
                uploads++
                try { awaitCancellation() } finally { cancelled = true }
            },
            local = { assertTrue(cancelled); "同一段录音" })
        assertEquals("同一段录音", result)
        assertEquals(1, uploads)
        assertEquals(SkydiveFreeAsr.waitMs(32_000), testScheduler.currentTime)
    }

    @Test fun packRemovedDuringTheUploadKeepsTheOriginalCallAndItsDenial() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var uploads = 0
        val result = runCatching {
            route.recognize(16_000, { true }, { testScheduler.currentTime < 800 }, { true },
                { uploads++; delay(3_000); Failure(Kind.AUTH) }, { error("unavailable decoder") })
        }
        assertTrue(result.exceptionOrNull() is SkydiveFreeAsr.Denied)
        assertEquals(1, uploads)
        assertEquals(3_000L, testScheduler.currentTime)
    }

    @Test fun retiredRecordingDuringWarmupDoesNotDecodeOrDeliverAnything() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var aborted = false
        val result = route.recognize(16_000, { testScheduler.currentTime < 500 }, { testScheduler.currentTime >= 800 },
            { true }, { try { awaitCancellation() } finally { aborted = true } }, { error("retired") })
        assertTrue(aborted)
        assertEquals("", result)
    }

    @Test fun timeoutAbortsTheTrackedCallBeforeDecodingTheSameClip() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        val tracked = CountDownLatch(1)
        val released = CountDownLatch(1)
        // The Call is never executed. Its cancellation releases the fake blocking worker.
        val inert = OkHttpClient().newCall(Request.Builder().url("https://example.invalid/").build())
        val request = object : Call by inert {
            override fun cancel() {
                inert.cancel()
                released.countDown()
            }
        }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            route.recognize(32_000, { true }, { true }, { true }, cloud = {
                LiveAsrRequest.execute {
                    track(request)
                    tracked.countDown()
                    check(released.await(3, TimeUnit.SECONDS))
                    Failure(Kind.NETWORK)
                }
            }, local = {
                assertTrue(inert.isCanceled())
                "local"
            })
        }
        try {
            assertTrue(tracked.await(3, TimeUnit.SECONDS))
            advanceTimeBy(SkydiveFreeAsr.waitMs(32_000))
            runCurrent()
            assertEquals("local", result.await())
        } finally { released.countDown() }
    }

    @Test fun lostNetworkSkipsOnlyThisClipAndAnUnavailablePackKeepsTheCloudDeadline() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        var uploads = 0
        suspend fun slowCloud(): SolAsrResult {
            uploads++
            delay(12_000L)
            return Text("cloud", "test")
        }
        assertEquals("device", route.recognize(16_000, { true }, { true }, { false }, ::slowCloud, { "device" }))
        assertEquals(0, uploads)
        assertEquals("cloud", route.recognize(16_000, { true }, { false }, { false }, ::slowCloud, { error("no model") }))
        assertEquals(1, uploads)
        assertEquals(12_000L, testScheduler.currentTime)
    }

    @Test fun localFailureDoesNotFabricateACommandOrBlockACloudOnlyClip() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        assertEquals("", route.recognize(16_000, { true }, { true }, { true }, { Failure(Kind.NETWORK) }, { " " }))
        assertEquals("cloud", route.recognize(16_000, { true }, { false }, { true },
            { Text("cloud", "test") }, { error("no model") }))
    }

    @Test fun rejectionAndSilenceDoNotSwitchEnginesOrProduceCommands() = runTest {
        val route = SkydiveFreeAsr { 0L }
        suspend fun clip(result: SolAsrResult) = route.recognize(
            32_000, { true }, { true }, { true }, { result }, { error("unexpected local pass") },
        )
        assertTrue(runCatching { clip(Failure(Kind.AUTH)) }.exceptionOrNull() is SkydiveFreeAsr.Denied)
        assertEquals("", clip(Failure(Kind.EMPTY)))
        assertEquals("", clip(Text(" ", "test")))
        assertEquals("next", clip(Text("next", "test")))
    }

    @Test fun rateLimitAndNetworkFailuresKeepSeparateDeadlines() = runTest {
        for ((kind, wait) in listOf(Kind.RATE_LIMITED to 25_000L, Kind.NETWORK to 10_000L)) {
            val route = SkydiveFreeAsr { testScheduler.currentTime }
            assertEquals("local", route.recognize(32_000, { true }, { true }, { true }, { Failure(kind) }, { "local" }))
            advanceTimeBy(wait - 1L)
            assertEquals("next", route.recognize(32_000, { true }, { true }, { true },
                { error("early upload") }, { "next" }))
            advanceTimeBy(1L)
            assertEquals("back", route.recognize(32_000, { true }, { true }, { true },
                { Text("back", "test") }, { error("expired") }))
        }
    }

    @Test fun explicitStopCancelsTheRequestWithoutPenalizingTheNextClip() = runTest {
        val route = SkydiveFreeAsr { testScheduler.currentTime }
        val slot = LiveTranscription()
        val reading = async(start = CoroutineStart.UNDISPATCHED) {
            slot.run {
                route.recognize(32_000, { true }, { true }, { true }, { awaitCancellation() },
                    { error("stopped audio cannot fall back") })
            }
        }
        slot.interrupt()
        reading.join()
        assertTrue(reading.isCancelled)
        assertEquals("fresh", slot.run {
            route.recognize(32_000, { true }, { true }, { true },
                { Text("fresh", "test") }, { error("user cancellation cannot start a cooldown") })
        })
    }

    @Test fun changingCaptureDuringCloudOrLocalRecognitionRetiresTheResult() = runTest {
        val route = SkydiveFreeAsr { 0L }
        var current = true
        assertEquals("", route.recognize(32_000, { current }, { true }, { true },
            { current = false; Failure(Kind.NETWORK) }, { error("stale clip") }))
        current = true
        assertEquals("", route.recognize(32_000, { current }, { true }, { false },
            { error("offline") }, { current = false; "stale" }))
    }
}
