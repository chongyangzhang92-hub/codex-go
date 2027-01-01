// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.canvas.MobileVoiceGate
import ai.sol.next.voice.SolSemanticTurnDetector
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveUtteranceStitcherTest {
    @Test fun completedCommandsAndBareLaunchNeedNoExtraTimer() {
        val turns = SkydiveUtteranceStitcher()
        for (text in listOf("返回", "现在几点", "打开时钟。", "打开时钟，看看秒表。", "打开地图查看路况", "打开邮件查看未读邮件")) {
            assertEquals(text, turns.accept(text, 260L, captureEndedMs = 100L))
            assertEquals(0L, turns.remainingMs(260L))
            assertTrue(turns.pending.isEmpty())
        }
    }

    @Test fun optionalLookAccountsForDecodingButNeverGuessesTheMissingObject() {
        for (text in listOf("打开时钟看看", "请帮我打开地图，看看", "进入相册看一下", "切到图库看看", "打开设置看看")) {
            for (decodeMs in listOf(0L, 80L, 200L, 480L, 1000L)) {
                val turns = SkydiveUtteranceStitcher()
                val now = 1000L + decodeMs
                assertNull(text, turns.accept("$text。", now, captureEndedMs = 1000L))
                val remaining = maxOf(120L, 600L - decodeMs)
                assertEquals(text, remaining, turns.remainingMs(now))
                assertNull(turns.expire(now + remaining - 1, false))
                assertEquals(text, turns.expire(now + remaining, false))
                assertNull(turns.expire(now + remaining, false))
            }
        }
    }

    @Test fun speechOrQueuedAsrInsideTheWindowCanFinishMuchLater() {
        val turns = SkydiveUtteranceStitcher()
        assertNull(turns.accept("打开时钟看看", 1160L, captureEndedMs = 1000L))
        assertNull(turns.expire(1599L, false))
        assertNull(turns.expire(1600L, true))
        assertNull(turns.expire(3950L, true))
        assertEquals("打开时钟看看秒表，不要启动它", turns.accept("看看秒表，不要启动它", 4100L, 3800L))
        assertTrue(turns.pending.isEmpty())
    }

    @Test fun aFollowUpVetoWithNoObjectCanStillBeExtended() {
        val turns = SkydiveUtteranceStitcher()
        assertNull(turns.accept("打开时钟看看", 1160L, captureEndedMs = 1000L))
        assertNull(turns.accept("看看秒表，不要启动", 2150L, 2000L))
        assertEquals(950L, turns.remainingMs(2150L))
        assertEquals("打开时钟看看秒表，不要启动它", turns.accept("它", 3020L, 2900L))
    }

    @Test fun explicitBreaksAmbiguousActionsAndPartialObjectsKeepFullWindow() {
        val cases = listOf(
            "打开设置看看……", "打开相册看看...", "打开时钟看看，", "打开相册：", "打开相册，",
            "看看", "帮我看看", "打开设置然后看看", "打开飞行模式看看", "打开蓝牙看看", "打开权限看看",
            "打开付款码看看", "打开账户密码看看", "打开邮件发送", "打开日历帮我", "输入", "给小林发", "搜一下",
        )
        for (text in cases) {
            val turns = SkydiveUtteranceStitcher()
            assertNull(text, turns.accept(text, 3600L, captureEndedMs = 1000L))
            assertEquals(text, 950L, turns.remainingMs(3600L))
            assertNull(text, turns.expire(4549L, false))
            assertNull(text, turns.expire(4550L, true))
            assertEquals(text, turns.pending, turns.expire(4551L, false))
        }
    }

    @Test fun incompleteSeriesAndHesitationDoNotSpendSpeechTimeAsSilence() {
        val turns = SkydiveUtteranceStitcher()
        assertNull(turns.accept("打开", 0L, 0L))
        assertNull(turns.accept("相册看看", 1900L, 1000L))
        assertEquals(950L, turns.remainingMs(1900L))
        assertNull(turns.accept("呃", 2500L, 2400L))
        assertEquals(950L, turns.remainingMs(2500L))
        assertEquals("打开相册看看今天的照片", turns.accept("今天的照片", 3000L, 2820L))
    }

    @Test fun alreadyCapturedFollowUpPreventsACompleteFirstClauseDispatchingEarly() {
        val turns = SkydiveUtteranceStitcher()
        assertNull(turns.accept("打开日历。", 1110L, 340L, continuationInFlight = true))
        assertEquals(0L, turns.remainingMs(1110L))
        assertNull(turns.expire(2050L, true))
        assertEquals("打开日历看明天的安排", turns.accept("看明天的安排", 2160L, 2050L))
        assertNull(turns.expire(3000L, false))
    }

    @Test fun unknownTimeAndResetCannotBorrowAnOldDeadline() {
        val turns = SkydiveUtteranceStitcher()
        for (time in listOf(null, -1L, 1001L)) {
            assertNull(turns.accept("打开相册看看", 1000L, time))
            assertEquals(950L, turns.remainingMs(1000L))
            turns.reset()
            assertEquals(0L, turns.remainingMs(1000L))
            assertNull(turns.expire(3000L, false))
        }
    }

    @Test fun realGateCanObserveTheNextOnsetAfterAnEightHundredMsPause() {
        val frame = ByteArray(640)
        for (i in 0 until 320) {
            val sample = (8000 * sin(2.0 * PI * i * 250 / 16000)).toInt()
            frame[i * 2] = sample.toByte()
            frame[i * 2 + 1] = (sample shr 8).toByte()
        }
        val quiet = ByteArray(640)
        val gate = MobileVoiceGate(SkydiveUtteranceStitcher.SILENCE_MS)
        repeat(12) { assertFalse(gate.accept(frame)) }
        repeat(16) { assertFalse(gate.accept(quiet)) }
        assertTrue(gate.accept(quiet))
        assertTrue(gate.speechDetected)
        val turns = SkydiveUtteranceStitcher()
        assertNull(turns.accept("打开相册看看", 500L, captureEndedMs = 340L))
        val nextGate = MobileVoiceGate(SkydiveUtteranceStitcher.SILENCE_MS)
        for (time in 360L..940L step 20L) {
            nextGate.accept(if (time <= 800L) quiet else frame)
            assertNull(turns.expire(time, nextGate.active))
        }
        assertTrue(nextGate.active)
        assertEquals("打开相册看看昨天的照片", turns.accept("昨天的照片", 2350L, 1920L))
    }

    @Test fun liveTimerDoesNotChangeTheSharedStreamingDetectorThresholds() {
        val dangling = "打开时钟看看"
        assertEquals(SolSemanticTurnDetector.TurnTier.INCOMPLETE_DANGLING, SolSemanticTurnDetector.classify(dangling))
        assertFalse(SolSemanticTurnDetector.evaluate(dangling, 1400, 1400, false).shouldCommit)
        assertTrue(SolSemanticTurnDetector.evaluate(dangling, 1850, 500, false).shouldCommit)
    }
}
