// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OpenChatSpeechTest {
    private val speech = OpenChatSpeech()
    private val guard = MobilePlaybackGuard()
    private val start = guard.capture(12L, 1L)

    @Test fun onlySameLiveClipWithFreshAudioCanCrossExactlyOnce() = runBlocking {
        speech.frame(start, true, 100, 12)
        val hold = checkNotNull(speech.onAnswer(12, 105))
        assertNull(speech.onAnswer(12, 105))
        repeat(7) { assertSame(start, speech.frame(start, true, 107L + it, 13)) }
        speech.drained()
        repeat(5) { i ->
            assertSame(start, speech.frame(start, true, 120L + 20 * i, 13))
            speech.drained()
        }
        assertFalse(hold.isCompleted)
        val next = speech.frame(start, true, 220L, 13)
        assertTrue(hold.await())
        val pending = checkNotNull(speech.recognition(hold))
        assertFalse(pending.isCompleted)
        speech.seal()
        speech.finished(start)
        assertFalse(pending.isCompleted)
        speech.finished(next)
        assertTrue(pending.isCompleted)
        assertNull(speech.recognition(hold))
        assertTrue(next.continued)
        assertEquals(13L, next.generation)
        assertEquals(12L, start.generation)
        assertNull(speech.onAnswer(13, 221L))
        assertSame(next, speech.frame(next, true, 240L, 13))
    }

    @Test fun streamingFirstClauseWaitsForSpeechWithoutTakingTheFinalAnswerHold() {
        assertFalse(speech.deferPrefix(12, 98L))
        speech.frame(start, true, 100L, 12L)
        assertTrue(speech.deferPrefix(12, 105L))
        assertFalse(speech.deferPrefix(13, 105L))
        speech.frame(start, false, 120L, 12L)
        assertTrue(speech.deferPrefix(12, 140L))
        assertNull(speech.onAnswer(12, 140L))
        assertFalse(speech.deferPrefix(12, 161L))
        speech.frame(start, true, 171L, 12L)
        assertTrue(speech.deferPrefix(12, 172L))
        assertNotNull(speech.onAnswer(12, 173L))
        assertFalse(speech.deferPrefix(12, 174L))
        speech.clear()
        assertFalse(speech.deferPrefix(12, 175L))
        speech.frame(start, true, 180L, 12L)
        speech.seal()
        assertFalse(speech.deferPrefix(12, 181L))
    }

    @Test fun replyInsideAWordGapStillRequiresFreshContinuousSpeech() = runBlocking {
        for (gap in 1..11) {
            val stream = OpenChatSpeech()
            repeat(12) { stream.frame(start, true, it * 20L, 12) }
            repeat(gap) { stream.frame(start, false, 240L + it * 20, 12) }
            val answer = 220L + gap * 20
            assertTrue(stream.deferPrefix(12, answer))
            val pending = checkNotNull(stream.onAnswer(12, answer))
            stream.drained()
            repeat(5) { i -> assertSame(start, stream.frame(start, true, answer + 20L * (i + 1), 13)) }
            assertFalse(pending.isCompleted)
            val next = stream.frame(start, true, answer + 120L, 13)
            assertTrue(pending.await())
            assertTrue(next.continued)
            assertEquals(13L, next.generation)
            stream.finished(next)
        }
    }

    @Test fun quietBreakOnlyBuysTimeForTheOriginalLiveRecorder() = runBlocking {
        for (mode in 0..4) {
            val stream = OpenChatSpeech()
            repeat(12) { stream.frame(start, true, it * 20L, 12) }
            repeat(9) { stream.frame(start, false, 240L + it * 20, 12) }
            val hold = checkNotNull(stream.onAnswer(12, 405))
            if (mode != 2) stream.drained()
            if (mode == 3) stream.clear()
            val captured = if (mode == 1) guard.capture(12, 406) else start
            repeat(12) { i ->
                val voice = mode != 0 && (mode != 4 || i % 2 == 0)
                assertSame(captured, stream.frame(captured, voice, 420L + i * 20, 13))
            }
            if (mode == 0) assertTrue(hold.isCompleted)
            stream.seal()
            assertFalse(hold.await())
        }
    }

    @Test fun sparseOrStaleQuietAudioCannotBlockACompletedReply() {
        repeat(9) { speech.frame(start, true, it * 20L, 12) }
        speech.frame(start, false, 180L, 12)
        assertNull(speech.onAnswer(12, 185))
        repeat(15) { speech.frame(start, true, 200L + it * 20, 12) }
        speech.frame(start, false, 500, 12)
        assertNull(speech.onAnswer(12, 561))
        assertNull(speech.onAnswer(13, 565))
        repeat(12) { speech.frame(start, false, 520L + it * 20, 12) }
        assertNull(speech.onAnswer(12, 741))
        speech.seal()
        assertNull(speech.onAnswer(12, 742))
    }

    @Test fun sealedSilentAndStaleAudioNeverDelayReading() {
        assertNull(speech.onAnswer(12, 100))
        speech.frame(start, true, 100, 12)
        assertNull(speech.onAnswer(13, 102))
        assertNull(speech.onAnswer(12, 161))
        speech.frame(start, false, 162, 12)
        assertNull(speech.onAnswer(12, 162))
        speech.frame(start, true, 200, 12)
        speech.clear()
        assertNull(speech.onAnswer(12, 201))
    }

    @Test fun backlogOrMissingFramesCannotRebindSpeech() = runBlocking {
        speech.frame(start, true, 10, 12)
        val hold = checkNotNull(speech.onAnswer(12, 12))
        repeat(12) { assertSame(start, speech.frame(start, true, 30L + 15 * it, 13)) }
        speech.drained()
        repeat(6) { assertSame(start, speech.frame(start, it != 2, 210L + 20 * it, 13)) }
        assertFalse(hold.isCompleted)
        assertSame(start, speech.frame(start, true, 380, 13))
        assertFalse(hold.await())
    }

    @Test fun separatedSoundsNeverAddUpToAnInterruption() = runBlocking {
        speech.frame(start, true, 100, 12)
        val hold = checkNotNull(speech.onAnswer(12, 105))
        speech.drained()
        repeat(5) { assertSame(start, speech.frame(start, true, 120L + 20 * it, 13)) }
        repeat(8) { assertSame(start, speech.frame(start, false, 220L + 20 * it, 13)) }
        assertSame(start, speech.frame(start, true, 380L, 13))
        speech.seal()
        assertFalse(hold.await())
    }

    @Test fun mutingAtRecognitionTimeReleasesTheHeldAnswer() = runBlocking {
        speech.frame(start, true, 100, 12)
        val hold = checkNotNull(speech.onAnswer(12, 105))
        speech.drained()
        repeat(6) { speech.frame(start, true, 120L + 20 * it, 13) }
        assertTrue(hold.await())
        val pending = checkNotNull(speech.recognition(hold))
        assertFalse(pending.isCompleted)
        speech.clear()
        assertTrue(pending.isCompleted)
        assertNull(speech.recognition(hold))
    }

    @Test fun muteChangeStopAndDifferentRecordingCannotReusePermission() = runBlocking {
        repeat(3) { which ->
            speech.frame(start, true, 100, 12)
            val hold = checkNotNull(speech.onAnswer(12, 105))
            speech.drained()
            val sample = if (which == 0) guard.capture(12, 107) else start
            if (which == 1) speech.clear()
            repeat(9) {
                val generation = if (which == 2) 14L else 13L
                assertSame(sample, speech.frame(sample, true, 120L + 20 * it, generation))
            }
            speech.clear()
            assertFalse(hold.await())
        }
    }

    @Test fun guardReferencesAndCorrectionRulesRemainInForce() {
        val token = guard.start("打开购物车", 0)
        val during = guard.capture(12, 3)
        speech.frame(during, true, 12, 12)
        assertNull(speech.onAnswer(12, 13))
        guard.complete(token, 15)
        val later = guard.capture(12, 1000).continueIn(13)
        assertTrue(guard.ignore("打开购物车", false, later, 5000))
        assertTrue(guard.correctsPrevious("更正，只回答两个字"))
        assertTrue(guard.correctsPrevious("不要发"))
        assertTrue(guard.correctsPrevious("把上一句改成明天出发"))
        assertTrue(guard.correctsPrevious("等一下"))
        assertTrue(guard.correctsPrevious("确认。"))
        assertFalse(guard.correctsPrevious("法国的首都是哪里？"))
        assertTrue(guard.correctsPrevious("please stop"))
        assertFalse(guard.correctsPrevious("中国的首都是哪里"))
        val turns = MobileChatUtterances()
        turns.accept("发消息", 12)
        turns.finishTurn()
        assertTrue(turns.sameAsLast("发消息。"))
        turns.accept("打开时钟，看看秒表", 2000)
        assertTrue(turns.sameAsLast("打开时钟看看 秒表。"))
        assertFalse(turns.sameAsLast("打开时钟，看看闹钟"))
    }

    @Test fun repeatedWordsAreOnlyAReplayAcrossOneOpenSpeechBoundary() {
        val turns = MobileChatUtterances()
        assertFalse(turns.repeatedAcrossReply("请看清单", true))
        assertTrue(turns.accept("请看清单。", 0L))
        assertFalse(turns.repeatedAcrossReply("请看清单。", true))
        turns.finishTurn()
        assertTrue(turns.repeatedAcrossReply(" 请看清单！ ", true))
        assertFalse(turns.repeatedAcrossReply("请看清单。", false))
        turns.finishTurn()
        assertFalse(turns.repeatedAcrossReply("请看清单。", true))
        assertTrue(turns.accept("请看清单。", 1_300L))
    }

    @Test fun aChangedAmountSignCaseOrNegationIsNotAnExactReplay() {
        for ((original, change) in listOf(
            "打开收件箱" to "不要打开收件箱",
            "放大1.2倍" to "放大12倍",
            "移动-3" to "移动3",
            "open A" to "open a",
            "启动计时" to "停止计时",
            "？" to "！",
        )) {
            val turns = MobileChatUtterances()
            assertTrue(turns.accept(original, 1L))
            turns.finishTurn()
            assertFalse(change, turns.repeatedAcrossReply(change, true))
        }
    }
}
