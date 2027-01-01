// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class LocalDecodeWindowTest {
    private val quiet = ByteArray(640)
    private fun tone(peak: Int) = ByteArray(640).apply {
        repeat(320) { i ->
            val x = (sin(2 * PI * 220 * i / 16000) * peak).toInt()
            this[i*2] = x.toByte()
            this[i*2+1] = (x shr 8).toByte()
        }
    }
    private fun pause(g: MobileVoiceGate, w: LocalDecodeWindow) {
        repeat(18) { assertFalse(g.accept(tone(if (it % 2 == 0) 2600 else 7200))) }
        repeat(8) {
            assertFalse(g.accept(quiet))
            w.consider(g)
        }
        assertTrue(g.active)
        assertTrue(g.mayDecodeLocally)
    }
    private fun finish(g: MobileVoiceGate): ByteArray {
        repeat(36) { if (g.accept(quiet)) return g.audio() }
        error("gate still active")
    }

    private fun phrase(gate: MobileVoiceGate, length: Int = 58) {
        repeat(length - 2) { assertFalse(gate.accept(tone(8000))) }
        assertFalse(gate.accept(tone(6000)))
        assertFalse(gate.accept(tone(2600)))
    }

    @Test fun explicitPreviewNeverChangesEndpointAndOnlyTheExactAuthorizedWavCanClaimIt() = runTest {
        for (case in listOf("hit", "pending", "changed", "retired", "expired", "disabled")) {
            val gate = MobileVoiceGate.liveChat()
            val baseline = MobileVoiceGate.liveChat()
            val turns = MobileChatUtterances()
            var enabled = case != "disabled"
            var attempts = 0
            val window = LocalDecodeWindow(this, cacheOnlyWhile = { enabled && turns.current(it) }) {
                attempts++
                if (case == "pending") awaitCancellation()
                "帮我查一下，" // An incomplete phrase would veto an early cut on a local-only route.
            }
            phrase(gate)
            phrase(baseline)
            repeat(17) {
                assertFalse(gate.accept(quiet))
                assertFalse(baseline.accept(quiet))
                window.consider(gate, generation = turns.generation)
                runCurrent()
            }
            assertTrue(gate.accept(quiet))
            assertTrue(baseline.accept(quiet))
            assertArrayEquals(baseline.audio(), gate.audio())
            assertEquals(if (enabled) 1 else 0, attempts)
            val wav = ai.sol.next.voice.encodePcm16ToWav(gate.audio())
            if (case == "changed") wav[44] = (wav[44].toInt() xor 1).toByte()
            window.seal(gate, wav, wav = true)
            if (case == "retired") turns.finishTurn()
            if (case == "expired") enabled = false
            assertNull(window.takeBackup(wav.copyOf()))
            val start = currentTime
            assertEquals(if (case == "hit") "帮我查一下，" else null, window.takeBackup(wav))
            assertEquals(start, currentTime)
            assertNull(window.takeBackup(wav))
        }
    }

    @Test fun directProviderStillGetsTheClipBeforeAnyCachedFallbackAndDenialCannotConsumeIt() = runTest {
        for (status in listOf(200, 401, 403, 404)) {
            val asr = ConversationAsr { currentTime }
            val http = HttpFallbackWindow { currentTime }
            val gate = MobileVoiceGate()
            var decodes = 0
            val window = LocalDecodeWindow(this, cacheOnlyWhile = { http.active() }) { decodes++; "备用" }
            asr.recognize({ true }, explicitFallback = http, local = { "先前" }) { throw SpeechServiceError(404) }
            pause(gate, window)
            runCurrent()
            val wav = ai.sol.next.voice.encodePcm16ToWav(finish(gate))
            window.seal(gate, wav, wav = true)
            val events = mutableListOf<String>()
            val result = try {
                asr.recognize({ true }, explicitFallback = http, local = {
                    events += "fallback"
                    window.takeBackup(wav) ?: error("Expected an exact cache hit")
                }) {
                    events += "upload"
                    if (status != 200) throw SpeechServiceError(status)
                    "云端"
                }
            } finally {
                window.drop(wav)
            }
            assertEquals(1, decodes)
            assertEquals(if (status == 404) listOf("upload", "fallback") else listOf("upload"), events)
            when (status) {
                200 -> assertEquals(ConversationAsrResult.Text("云端", false), result)
                404 -> assertEquals(ConversationAsrResult.Text("备用", true), result)
                else -> assertEquals(ConversationAsrIssue.DENIED, (result as ConversationAsrResult.Miss).issue)
            }
            assertNull(window.take(wav))
        }
    }

    @Test fun obviousMidSentencePausesDoNotSplitFollowUpsOrPublishTheFirstDecode() = runTest {
        for (gap in 18..25) for (overlap in listOf(false, true)) {
            val g = MobileVoiceGate.liveChat()
            val baseline = MobileVoiceGate()
            if (overlap) {
                repeat(5) { g.accept(tone(6600)); baseline.accept(tone(6600)) }
                g.trackFollowUp { true }
            }
            val inputs = mutableListOf<ByteArray>()
            val w = LocalDecodeWindow(this) { pcm ->
                inputs += pcm
                if (inputs.size == 1) "请告诉我什么叫做。" else "请告诉我什么叫做潮汐。"
            }
            phrase(g)
            phrase(baseline)
            repeat(gap) {
                assertFalse(g.accept(quiet))
                assertFalse(baseline.accept(quiet))
                w.consider(g, localOnly = true)
                runCurrent()
            }
            assertEquals(1, inputs.size)
            // A short last syllable alone would not even reach the onset threshold.
            phrase(g, 4)
            phrase(baseline, 4)
            repeat(16) {
                assertFalse(g.accept(quiet))
                assertFalse(baseline.accept(quiet))
                w.consider(g, localOnly = true)
                runCurrent()
            }
            val final = finish(g)
            assertArrayEquals(finish(baseline), final)
            assertEquals(2, inputs.size)
            assertArrayEquals(inputs.last(), final)
            w.seal(g, final)
            assertNull(w.take(inputs.first()))
            assertEquals("请告诉我什么叫做潮汐。", w.take(final))
            assertNull(w.take(final))
        }
    }

    @Test fun incompletePreviewMayOnlyVetoTheEarlyCutNotExtendTheNormalDeadline() = runTest {
        for (phrase in listOf("帮我打开设置。", "帮我查一下，", "然后。", "could you find", "我要查的是。", "给我发给", "先看看…", "告诉我所谓的")) {
            val gate = MobileVoiceGate.liveChat()
            val w = LocalDecodeWindow(this) { phrase }
            phrase(gate)
            repeat(25) {
                assertFalse(phrase, gate.accept(quiet))
                w.consider(gate, localOnly = true)
                runCurrent()
            }
            assertTrue(phrase, gate.accept(quiet))
            val clip = gate.audio()
            w.seal(gate,clip)
            assertEquals(phrase,w.take(clip))
        }
    }

    @Test fun completePhrasesRetainTheirFastReleaseWithoutWaitingForCloudBackup() = runTest {
        for (waiting in listOf(false,true)) {
            val gate = MobileVoiceGate.liveChat()
            val w = LocalDecodeWindow(this) { if (waiting) awaitCancellation() else "上海是哪个省的？" }
            phrase(gate)
            repeat(17) {
                assertFalse(gate.accept(quiet))
                w.consider(gate, localOnly = !waiting)
                runCurrent()
            }
            assertTrue(gate.accept(quiet))
            w.reset()
        }
    }

    @Test fun latePreviewCannotShortenALaterPauseEvenIfNoMorePassesRemain() = runTest {
        val gate = MobileVoiceGate.liveChat()
        val go = CompletableDeferred<Unit>()
        val w = LocalDecodeWindow(this) { go.await(); "天气怎么样？" }
        phrase(gate)
        repeat(8) {
            assertFalse(gate.accept(quiet))
            w.consider(gate, localOnly = true)
        }
        runCurrent()
        phrase(gate, 8)
        go.complete(Unit)
        runCurrent()
        repeat(25) { assertFalse(gate.accept(quiet)) }
        assertTrue(gate.accept(quiet))
        val clip = gate.audio()
        w.seal(gate,clip)
        assertNull(w.take(clip))
    }

    @Test fun playbackTailCanExpireOneFrameLateWithoutChangingTheFinalPcm() = runTest {
        val playback = MobilePlaybackGuard()
        assertTrue(playback.complete(playback.start("上一句", 0L), 0L))
        val gate = MobileVoiceGate.liveChat()
        val onset = playback.capture(1L, 330L)
        if (onset.nearPlayback) gate.keepFullTail()
        val decoded = mutableListOf<ByteArray>()
        val window = LocalDecodeWindow(this) { decoded += it; "下一句" }
        repeat(18) { assertFalse(gate.accept(tone(3200))) }
        repeat(8) { assertFalse(gate.accept(quiet)) }
        assertTrue(gate.mayDecodeLocally)
        assertFalse(playback.canPrimeLocal(830L))
        val expected = gate.audio()
        assertFalse(gate.accept(quiet))
        assertTrue(gate.canStartLocalDecode)
        assertTrue(playback.canPrimeLocal(850L))
        do {
            window.consider(gate)
            runCurrent()
        } while (!gate.accept(quiet))
        assertTrue(onset.nearPlayback)
        assertEquals(520, gate.trailingQuietMs)
        assertArrayEquals(expected, decoded.single())
        val clip = gate.audio()
        assertArrayEquals(expected, clip)
        window.seal(gate, clip)
        assertNull(window.takeIfReady(expected))
        assertEquals("下一句", window.takeIfReady(clip))
        assertNull(window.take(clip))
    }

    @Test fun priorPassFinishingDuringTheNextPauseDoesNotLoseTheLongerPhrase() = runTest {
        val gate = MobileVoiceGate.liveChat()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val window = LocalDecodeWindow(this, nanos = { currentTime * 1_000_000L }) { bytes ->
            if (++calls == 1) release.await()
            bytes.size.toString()
        }
        pause(gate, window)
        runCurrent()
        pause(gate, window)
        runCurrent()
        assertEquals(1, calls)
        release.complete(Unit)
        runCurrent()
        assertFalse(gate.accept(quiet))
        window.consider(gate)
        runCurrent()
        val clip = finish(gate)
        window.seal(gate, clip)
        assertEquals(2, calls)
        assertEquals(clip.size.toString(), window.takeIfReady(clip))
        assertNull(window.take(clip))
    }

    @Test fun decoderBecomingAvailableOutsideTheRetryWindowWaitsForFinalRecognition() = runTest {
        for (lateFrames in listOf(6, 7)) {
            val gate = MobileVoiceGate.liveChat()
            var calls = 0
            val window = LocalDecodeWindow(this) { calls++; "ready" }
            repeat(18) { assertFalse(gate.accept(tone(3200))) }
            repeat(8) { assertFalse(gate.accept(quiet)) }
            val retained = gate.retainedPcmBytes
            repeat(lateFrames) { assertFalse(gate.accept(quiet)) }
            assertEquals(retained, gate.retainedPcmBytes)
            do {
                window.consider(gate)
                runCurrent()
            } while (!gate.accept(quiet))
            val clip = gate.audio()
            window.seal(gate, clip)
            assertEquals(if (lateFrames == 6) 1 else 0, calls)
            assertEquals(if (lateFrames == 6) "ready" else null, window.takeIfReady(clip))
        }
    }

    @Test fun aQueuedOrClaimedClipDoesNotShareItsDecoderWithTheNextOne() = runTest {
        for (claimed in listOf(false, true)) {
            val first = MobileVoiceGate.liveChat()
            val next = MobileVoiceGate.liveChat()
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val window = LocalDecodeWindow(this) {
                val number = ++calls
                if (number == 1 && claimed) release.await()
                number.toString()
            }
            pause(first, window)
            runCurrent()
            val old = finish(first)
            window.seal(first, old)
            window.reset()
            val consumer = if (claimed) async(start = CoroutineStart.UNDISPATCHED) { window.take(old) } else null
            pause(next, window)
            runCurrent()
            assertEquals(1, calls)
            release.complete(Unit)
            assertEquals("1", if (consumer != null) consumer.await() else window.take(old))
            assertFalse(next.accept(quiet))
            window.consider(next)
            runCurrent()
            val clip = finish(next)
            window.seal(next, clip)
            assertEquals(2, calls)
            assertNull(window.take(old))
            assertEquals("2", window.takeIfReady(clip))
        }
    }

    @Test fun retryFramesDoNotRepeatAnEmptyDecodeOrExtendTheTwoPassBudget() = runTest {
        val gate = MobileVoiceGate.liveChat()
        var calls = 0
        val window = LocalDecodeWindow(this) { if (++calls == 1) "" else "stale" }
        repeat(3) { clause ->
            repeat(18) { assertFalse(gate.accept(tone(3200))) }
            repeat(8) { assertFalse(gate.accept(quiet)) }
            repeat(3) {
                assertFalse(gate.accept(quiet))
                window.consider(gate)
                runCurrent()
            }
            assertEquals(minOf(clause + 1, 2), calls)
        }
        val clip = finish(gate)
        window.seal(gate, clip)
        assertNull(window.take(clip))
    }

    @Test fun finalReferenceIsRequiredAndClaimableOnlyOnce() = runTest {
        val g = MobileVoiceGate()
        var decoded = 0
        val w = LocalDecodeWindow(this) { decoded++; delay(145); "answer" }
        pause(g,w)
        val early = g.audio()
        advanceTimeBy(160)
        assertEquals(1,decoded)
        assertNull(w.take(early))
        val pcm = finish(g)
        assertArrayEquals(pcm,early)
        w.seal(g,pcm)
        assertNull(w.take(early))
        val before = currentTime
        assertEquals("answer",w.take(pcm))
        assertEquals(before,currentTime)
        assertNull(w.take(pcm))
    }
    @Test fun candidateNeedsAllTheSameSamplesAndTheSameQueuedWav() = runTest {
        for (change in listOf("none", "first", "last", "short", "extra", "empty")) {
            val g = MobileVoiceGate()
            val window = LocalDecodeWindow(this) { if (change == "empty") "  " else "本地识别" }
            pause(g, window)
            runCurrent()
            val wav = ai.sol.next.voice.encodePcm16ToWav(finish(g)).let { bytes ->
                when (change) {
                    "first" -> bytes.apply { this[44] = (this[44].toInt() xor 1).toByte() }
                    "last" -> bytes.apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
                    "short" -> bytes.copyOf(bytes.size - 1)
                    "extra" -> bytes.copyOf(bytes.size + 1)
                    else -> bytes
                }
            }
            window.seal(g, wav, wav = true)
            assertNull(window.takeIfReady(wav.copyOf()))
            assertEquals(if (change == "none") "本地识别" else null, window.takeIfReady(wav))
            assertNull(window.take(wav))
        }
    }

    @Test fun aSlowCandidateNeverDelaysUploadAndDropsOnCloudSuccess() = runTest {
        val g = MobileVoiceGate()
        var released = false
        val w = LocalDecodeWindow(this) {
            try { delay(700); "不使用" } finally { released = true }
        }
        pause(g, w)
        runCurrent()
        val wav = ai.sol.next.voice.encodePcm16ToWav(finish(g))
        w.seal(g, wav, wav = true)
        val start = currentTime
        assertNull(w.takeIfReady(wav))
        assertEquals(start, currentTime)
        assertFalse(released)
        w.drop(wav)
        runCurrent()
        assertTrue(released)
        assertNull(w.take(wav))
    }

    @Test fun cloudFallbackNeverRunsThreePasses() = runTest {
        for (pauses in listOf(2,3)) {
            val g = MobileVoiceGate(340)
            var count = 0
            val w = LocalDecodeWindow(this) { "${++count}" }
            repeat(pauses) { pause(g,w); runCurrent() }
            val pcm = finish(g)
            w.seal(g,pcm)
            assertEquals(2,count)
            assertEquals(if (pauses == 2) "2" else null,w.take(pcm))
        }
    }
    @Test fun longLocalInstructionsGetOneMoreBoundedPassOnlyOnFastDecoders() = runTest {
        for (local in listOf(true, false)) for (cost in listOf(120L, 250L)) for (parts in 3..4) {
            val g = MobileVoiceGate(340)
            var count = 0
            val w = LocalDecodeWindow(this, nanos = { currentTime * 1_000_000L }) { pcm ->
                count++
                delay(cost)
                pcm.size.toString()
            }
            repeat(parts) {
                repeat(65) { assertFalse(g.accept(tone(if (it % 2 == 0) 2600 else 7200))) }
                repeat(14) {
                    assertFalse(g.accept(quiet))
                    w.consider(g, localOnly = local)
                    runCurrent()
                }
                advanceUntilIdle()
            }
            val extended = cost < 250 && local
            assertEquals(if (extended) 3 else 2, count)
            val clip = finish(g)
            w.seal(g, clip)
            assertEquals(if (extended && parts == 3) clip.size.toString() else null, w.takeIfReady(clip))
        }
    }

    @Test fun shortLocalPausesDoNotUseTheLongInstructionBudget() = runTest {
        val g = MobileVoiceGate(340)
        var count = 0
        val w = LocalDecodeWindow(this) { (++count).toString() }
        repeat(3) {
            repeat(20) { assertFalse(g.accept(tone(if (it % 2 == 0) 2600 else 7200))) }
            repeat(8) {
                assertFalse(g.accept(quiet))
                w.consider(g, localOnly = true)
                runCurrent()
            }
        }
        val clip = finish(g)
        w.seal(g, clip)
        assertEquals(2, count)
        assertNull(w.take(clip))
    }

    @Test fun multiClauseVoiceReservesTheSecondPassForTheFullUtterance() = runTest {
        val g = MobileVoiceGate.liveChat()
        var count = 0
        val w = LocalDecodeWindow(this) { (++count).toString() }
        repeat(3) { clause ->
            repeat(64) { assertFalse(g.accept(tone(if (it % 2 == 0) 2600 else 7200))) }
            repeat(if (clause == 0) 14 else if (clause == 1) 15 else 16) {
                assertFalse(g.accept(quiet))
                w.consider(g)
                runCurrent()
            }
            assertEquals(if (clause < 2) 1 else 2, count)
        }
        val pcm = finish(g)
        w.seal(g, pcm)
        assertEquals("2", w.takeIfReady(pcm))
        assertNull(w.take(pcm))
    }

    @Test fun staleChangedOrAbandonedClipMustNeverBeHeard() = runTest {
        for (case in 0..3) {
            val g = MobileVoiceGate()
            val w = LocalDecodeWindow(this) { "not for playback" }
            pause(g,w)
            runCurrent()
            val pcm = finish(g)
            when (case) {
                0 -> { pcm[0] = (pcm[0].toInt() xor 1).toByte(); w.seal(g,pcm) }
                1 -> { w.reset(); w.seal(g,pcm) }
                2 -> w.seal(MobileVoiceGate(),pcm)
                3 -> { w.seal(g,pcm); w.drop(pcm) }
            }
            assertNull(w.take(pcm))
        }
    }
    @Test fun faultyAndEmptyDecodeFallBackToFinalPass() = runTest {
        for (failure in listOf(false,true)) {
            val w = LocalDecodeWindow(this) { if (failure) error("preload") else " " }
            val g = MobileVoiceGate()
            pause(g,w)
            val pcm = finish(g)
            w.seal(g,pcm)
            assertNull(w.take(pcm))
        }
    }
    @Test fun aSlowDeviceRetainsFirstResultButDisablesFurtherWork() = runTest {
        var calls = 0
        val w = LocalDecodeWindow(this, nanos = { currentTime * 1_000_000L }) {
            calls++
            delay(510)
            "complete"
        }
        repeat(2) { index ->
            val g = MobileVoiceGate()
            pause(g,w)
            advanceUntilIdle()
            val pcm = finish(g)
            w.seal(g,pcm)
            assertEquals(if (index == 0) "complete" else null,w.take(pcm))
        }
        assertEquals(1,calls)
    }

    @Test fun localFinalsRestoreOverlapAfterAStallOnlyOnceTheCpuRecovers() = runTest {
        var attempts = 0
        var finals = 0
        val window = LocalDecodeWindow(this, nanos = { currentTime * 1_000_000L }) {
            delay(if (attempts++ == 0) 510 else 90)
            "done"
        }
        suspend fun turn(): String? {
            val g = MobileVoiceGate()
            pause(g, window)
            advanceUntilIdle()
            val pcm = finish(g)
            window.seal(g, pcm)
            return window.take(pcm)
        }
        assertEquals("done", turn())
        assertNull(turn())
        repeat(2) { index ->
            assertEquals("actual", window.finalDecode(48_000) { finals++; delay(170); "actual" })
            assertEquals(if (index == 0) null else "done", turn())
        }
        assertEquals(2, finals)
        assertEquals(2, attempts)
    }

    @Test fun shortEmptyFailedOrSlowWorkCannotRevivePreview() = runTest {
        for (cause in listOf("short", "blank", "slow", "fail", "cancel")) {
            var attempts = 0
            val window = LocalDecodeWindow(this, nanos = { currentTime * 1_000_000L }) {
                attempts++
                delay(550)
                "done"
            }
            val first = MobileVoiceGate()
            pause(first, window)
            advanceUntilIdle()
            val initial = finish(first)
            window.seal(first, initial)
            assertEquals("done", window.take(initial))
            window.finalDecode(40_000) { delay(60); "real phrase" }
            val result = runCatching {
                window.finalDecode(if (cause == "short") 10_000 else 40_000) {
                    delay(if (cause == "slow") 250 else 75)
                    when (cause) {
                        "fail" -> error("decoder unavailable")
                        "cancel" -> throw CancellationException("closed")
                        "blank" -> "   "
                        else -> "words"
                    }
                }
            }
            assertEquals(cause in listOf("fail", "cancel"), result.isFailure)
            window.finalDecode(40_000) { delay(60); "another phrase" }
            val g = MobileVoiceGate()
            pause(g, window)
            advanceUntilIdle()
            val pcm = finish(g)
            window.seal(g, pcm)
            assertNull(cause, window.take(pcm))
            assertEquals(1, attempts)
        }
    }

    @Test fun noSpeculationOnSilenceOrBackgroundHum() = runTest {
        var calls = 0
        val w = LocalDecodeWindow(this) { calls++; "noise" }
        val g = MobileVoiceGate()
        repeat(100) { g.accept(quiet); w.consider(g) }
        runCurrent()
        assertEquals(0,calls)
    }
}
