// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MobilePlaybackGuardTest {
    private val guard = MobilePlaybackGuard()
    private val reply = "已经打开购物车，如果你需要，可以说结束语音。"
    private val first = "今天公园适合散步。"
    private val second = "记得带伞，以防阵雨。"
    private val crossing = "适合散步，记得带伞"

    @Test fun failedPlaybackIsNotANaturalEndAndStaleFailuresCannotStopTheNextOutput() {
        val old = guard.start(first, 10)
        val capture = guard.capture(2, 20)
        assertTrue(guard.complete(old, 100, successful = false))
        assertFalse(guard.playing)
        assertFalse(guard.canPrimeLocal(1299))
        assertTrue(guard.canPrimeLocal(1300))
        assertFalse(guard.outsidePlayback(capture, 1301))
        val next = guard.start(second, 1302)
        assertFalse(guard.complete(old, 1303, successful = false))
        assertTrue(guard.playing)
        val overlap = guard.capture(2, 1304)
        assertFalse(overlap.adjacent)
        assertTrue(guard.complete(next, 1310))
        assertTrue(guard.outsidePlayback(overlap, 2160))
    }

    @Test fun earlierFailedOutputCanOutlastTheNextNaturalRelease() {
        val old = guard.start(first, 0)
        assertTrue(guard.complete(old, 100, successful = false))
        val next = guard.start(second, 200)
        val onset = guard.capture(2, 210)
        assertFalse(onset.adjacent)
        assertTrue(guard.complete(next, 300))
        assertFalse(guard.outsidePlayback(onset, 1150))
        assertTrue(guard.outsidePlayback(onset, 1300))
    }

    @Test fun onlyTheSameNaturallyFinishedOutputCanQualifyAFollowUp() {
        val token = guard.start(reply, 10)
        val speech = guard.capture(8, 100)
        assertFalse(guard.outsidePlayback(speech, 5000))
        assertTrue(guard.complete(token, 5100))
        assertFalse(guard.outsidePlayback(speech, 5949))
        assertTrue(guard.outsidePlayback(speech, 5950))
        assertTrue(guard.ignore(reply, false, speech, 5999))
        val next = guard.start(second, 6000)
        val overlap = guard.capture(9, 6010)
        assertFalse(guard.outsidePlayback(speech, 6230))
        assertTrue(guard.complete(next, 6300))
        assertFalse(guard.outsidePlayback(speech, 9000))
        assertTrue(guard.outsidePlayback(overlap, 9000))
        guard.start(first, 10000)
        val interrupted = guard.capture(9, 10020)
        assertTrue(guard.interrupt(11000))
        assertFalse(guard.outsidePlayback(interrupted, 15000))
    }

    @Test fun adjacentEchoIsRecognizedOnEitherSideOfTheSplitIncludingDelayedFinal() {
        assertFalse(MobileVoiceRules.echo(crossing, first))
        assertFalse(MobileVoiceRules.echo(crossing, second))
        val token = guard.start(first, 0)
        val before = guard.capture(3, 100)
        assertTrue(guard.complete(token, 200))
        val next = guard.start(second, 300)
        val after = guard.capture(3, 350)
        assertTrue(guard.ignore(crossing, true, before, 400))
        assertTrue(guard.ignore(crossing, false, before, 500))
        assertTrue(guard.ignore(crossing, false, after, 600))
        assertTrue(guard.complete(next, 900))
        assertTrue(guard.ignore(crossing, false, after, 15_000))
    }

    @Test fun crossingRequiresBothAnAdjacentStartAndAnOnsetNearTheBoundary() {
        for (gap in listOf(500L, 501L)) {
            val local = MobilePlaybackGuard()
            val token = local.start(first, 0)
            val before = local.capture(3, 100)
            assertTrue(local.complete(token, 200))
            local.start(second, 200 + gap)
            assertEquals(gap == 500L, local.ignore(crossing, false, before, 800))
            assertEquals(gap == 500L, local.ignore(crossing, false, local.capture(3, 750), 810))
            // Still inside the longer textual echo window, outside the first piece's acoustic tail.
            assertFalse(local.ignore(crossing, false, local.capture(3, 1050), 1100))
            assertFalse(local.ignore(crossing, false, null, 1100))
        }
    }

    @Test fun interruptionAndInterveningOutputsNeverCreateASyntheticReference() {
        for (interrupted in listOf(true, false)) {
            val local = MobilePlaybackGuard()
            val token = local.start(first, 0)
            val before = local.capture(1, 100)
            if (interrupted) {
                assertTrue(local.interrupt(200))
            } else {
                assertTrue(local.complete(token, 200))
                assertTrue(local.complete(local.start("中间的另一段", 205), 250))
            }
            local.start(second, 300)
            assertFalse(local.ignore(crossing, false, before, 350))
            assertFalse(local.ignore(crossing, false, local.capture(1, 320), 360))
        }
    }

    @Test fun reversedNonContiguousOrEditedWordsAreNotBoundaryEchoes() {
        assertTrue(guard.complete(guard.start(first, 0), 100))
        guard.start(second, 120)
        val onset = guard.capture(1, 160)
        for (text in listOf("记得带伞适合散步", "适合散步以防阵雨", "适合散步还是记得带伞", "适合散步不要带伞")) {
            assertFalse(text, guard.ignore(text, false, onset, 300))
        }
    }

    @Test fun explicitControlsAndCorrectionsAreNotSilencedByJoiningTwoFragments() {
        for ((left, right, command) in listOf(
            Triple("用户想要停止", "朗读以及播放音乐", "停止朗读"),
            Triple("这段内容准备结束", "语音播报很清楚", "结束语音"),
            Triple("检测时请不要继续", "发送消息以免重复", "不要继续发送消息"),
            Triple("请把上一句改成", "明天出发可以吗", "上一句改成明天出发"),
            Triple("The label reads do not", "send this note twice", "Do not send this"),
        )) {
            val local = MobilePlaybackGuard()
            assertTrue(local.complete(local.start(left, 0), 100))
            local.start(right, 120)
            assertFalse(command, local.ignore(command, false, local.capture(2, 150), 400))
        }
    }

    @Test fun settledFollowUpCanDecodeEarlyWithoutLosingEchoReferences() {
        val token = guard.start(reply, 0)
        val during = guard.capture(11, 100)
        assertTrue(during.nearPlayback)
        assertTrue(guard.complete(token, 200))
        assertTrue(guard.capture(11, 1049).nearPlayback)
        val followUp = guard.capture(11, 1050)
        assertFalse(followUp.nearPlayback)
        assertEquals(reply, followUp.text)
        assertTrue(guard.ignore("已经打开购物车", false, followUp, 5200))
        assertFalse(guard.ignore("查一下火车时刻", false, followUp, 5200))
        assertTrue(during.nearPlayback)
    }

    @Test fun earlyFollowUpOutlastsSpeakerWithoutRetiringItsEchoCheck() {
        assertTrue(guard.canPrimeLocal(0))
        val token = guard.start(reply, 1)
        val onset = guard.capture(5, 20)
        assertFalse(guard.canPrimeLocal(1500))
        assertTrue(guard.complete(token, 1501))
        assertFalse(guard.canPrimeLocal(2350))
        assertTrue(guard.canPrimeLocal(2351))
        assertTrue(onset.nearPlayback)
        assertTrue(guard.ignore("已经打开购物车", false, onset, 12_000))
        assertFalse(guard.ignore("查一下火车时刻", false, onset, 12_000))
        guard.start(second, 12_001)
        assertFalse(guard.canPrimeLocal(12_002))
    }

    @Test fun directFallbackCanPrepareAFollowUpOnlyAfterTheSameNarrationSettles() {
        val spoken = guard.start(reply, 100)
        val during = guard.capture(3, 200)
        assertFalse(guard.canPrimeBackup(during, 500))
        assertTrue(guard.complete(spoken, 600))
        val replyDuringTail = guard.capture(3, 800)
        assertFalse(guard.canPrimeBackup(replyDuringTail, 1449))
        assertTrue(guard.canPrimeBackup(during, 1450))
        assertTrue(guard.canPrimeBackup(replyDuringTail, 1450))
        assertTrue(guard.ignore("已经打开购物车", false, during, 7200))
        assertFalse(guard.ignore("查一下火车时刻", false, replyDuringTail, 7200))
        guard.start(second, 8000)
        val interrupted = guard.capture(3, 8050)
        assertTrue(guard.interrupt(8200))
        assertFalse(guard.canPrimeBackup(during, 10000))
        assertFalse(guard.canPrimeBackup(interrupted, 10000))
        assertTrue(guard.canPrimeBackup(guard.capture(4, 10000), 10010))
    }

    @Test fun interruptedOutputAlsoRetainsItsTailAcrossReaderChanges() {
        guard.start(reply, 0)
        assertTrue(guard.interrupt(100))
        val next = guard.start("第二段内容", 125)
        assertTrue(guard.complete(next, 180))
        assertTrue(guard.capture(3, 1299).nearPlayback)
        assertFalse(guard.canPrimeLocal(1299))
        assertTrue(guard.canPrimeLocal(1300))
        val later = guard.capture(3, 1300)
        assertFalse(later.nearPlayback)
        assertTrue(guard.ignore("结束语音", false, later, 7000))
        assertTrue(guard.ignore("第二段内容", false, later, 7000))
    }

    @Test fun hearingTheSpeakerDoesNotStopOrEndTheSession() {
        val token = guard.start(reply, 0)
        val onset = guard.capture(1, 40)
        assertTrue(guard.playing)
        for (text in listOf("已经打开", "已经打开购物车如果需要", "结束语音", "")) {
            assertTrue(guard.ignore(text, true, onset, 60))
            assertTrue(guard.ignore(text, false, onset, 90))
        }
        assertTrue(guard.playing)
        assertTrue(guard.complete(token, 100))
        assertTrue(guard.ignore("打开购物车", false, onset, 18_000))
        assertFalse(guard.ignore("打开购物车", false, guard.capture(1, 18_000), 18_010))
    }

    @Test fun userCanStillInterruptWithDifferentSpeechAndShortFinals() {
        guard.start(reply, 0)
        val onset = guard.capture(4, 5)
        assertTrue(guard.ignore("等", true, onset, 6))
        assertFalse(guard.ignore("等一下", true, onset, 9))
        assertFalse(guard.ignore("停", false, onset, 11))
        assertFalse(guard.ignore("不要发消息", false, onset, 12))
        assertTrue(guard.interrupt(20))
        assertFalse(guard.playing)
        assertTrue(guard.ignore("结束语音", false, null, 4019))
        assertFalse(guard.ignore("结束语音", false, null, 4020))
        assertFalse(guard.ignore("问", true, null, 4020))
    }

    @Test fun replacingPlaybackRejectsTheReadersOldCallbacksAndTail() {
        val old = guard.start(reply, 100)
        assertTrue(guard.interrupt(300))
        assertFalse(guard.complete(old, 300))
        val next = guard.start("现在开始第二段朗读", 301)
        assertFalse(guard.complete(old, 302))
        assertTrue(guard.playing)
        val onset = guard.capture(17, 303)
        assertTrue(guard.ignore("结束语音", false, onset, 304))
        assertTrue(guard.ignore("现在开始", true, onset, 305))
        assertTrue(guard.complete(next, 340))
        assertTrue(guard.ignore("第二段", false, null, 3339))
        assertFalse(guard.ignore("第二段", false, null, 3340))
        assertFalse(guard.complete(next, 3500))
    }

    @Test fun delayedFinalStaysWithItsOwnMicrophoneTurn() {
        val turns = MobileChatUtterances()
        val old = guard.start(reply, 0)
        turns.started(turns.generation, guard.capture(turns.generation, 10))
        turns.ended()
        guard.complete(old, 100)
        turns.finishTurn()
        turns.started(turns.generation, guard.capture(turns.generation, 5000))
        turns.ended()
        assertTrue(guard.ignore("打开购物车", false, turns.firstCapture(), 5010))
        assertFalse(guard.ignore("打开购物车", false, turns.latestCapture(), 5010))
        assertFalse(turns.current(turns.completed()))
        assertFalse(guard.ignore("打开购物车", false, turns.firstCapture(), 5020))
        assertTrue(turns.current(turns.completed()))
        assertNull(turns.firstCapture())
    }

    @Test fun aNewNegationChangesAnOtherwiseMatchingRequest() {
        assertFalse(MobileVoiceRules.echo("不要打开购物车", "打开购物车"))
        assertFalse(MobileVoiceRules.echo("别打开购物车", "已经打开购物车"))
        assertFalse(MobileVoiceRules.echo("Don't send the draft", "Send the draft"))
        assertTrue(MobileVoiceRules.echo("不要打开购物车", "你的指令是，不要打开购物车。"))
        assertTrue(MobileVoiceRules.echo("停止朗读", "您可以说，停止朗读"))
    }

    @Test fun playbackStartingDuringAnOpenMicTurnIsAlsoChecked() {
        val onset = guard.capture(null, 0)
        guard.start(reply, 10)
        assertTrue(guard.ignore("购物车", false, onset, 21))
        assertFalse(guard.ignore("换一家店", false, onset, 22))
    }
}
