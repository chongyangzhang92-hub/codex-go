// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileChatUtterancesTest {
    @Test fun awaitingReplyKeepsTheMicAliveButDoesNotExtendTheSession() {
        val timer = MobileVoiceTimeout(0)
        assertFalse(timer.expired(61_000, awaitingReply = true))
        assertFalse(timer.expired(184_999, awaitingReply = true))
        assertFalse(timer.expired(244_998))
        assertTrue(timer.expired(244_999))
        assertTrue(MobileVoiceTimeout(0).expired(600_000, awaitingReply = true))
    }

    @Test fun correctionsStayOnTheirTurnUntilHaltOrAnswer() {
        val chat = MobileChatUtterances()
        val captured = chat.generation
        assertTrue(chat.current(captured))
        chat.finishTurn()
        assertFalse(chat.current(captured))
        assertFalse(chat.current(null))
        assertTrue(chat.current(chat.generation))
    }

    @Test fun rapidDuplicateFinalIsIgnoredOnlyInsideItsOwnTurn() {
        val turns = MobileChatUtterances()
        assertFalse(turns.hasDelivered)
        assertTrue(turns.accept("继续", 1_000))
        assertTrue(turns.hasDelivered)
        assertFalse(turns.accept("继续", 1_020))
        turns.finishTurn()
        assertTrue(turns.accept("继续", 1_100))
        assertFalse(turns.accept("继续", 1_130))
        assertTrue(turns.accept("换下一条", 1_150))
        assertTrue(turns.accept("换下一条", 2_350))
    }

    @Test fun lateFinalIsConsumedBeforeNewSpeechWithoutAffectingPlayback() {
        val chat = MobileChatUtterances()
        chat.started()
        chat.ended()
        chat.finishTurn()
        assertFalse(chat.current(chat.latest()))
        chat.started()
        chat.ended()
        assertTrue(chat.current(chat.latest()))
        assertFalse(chat.current(chat.completed()))
        assertTrue(chat.current(chat.completed()))
        assertFalse(chat.current(chat.completed()))
    }

    @Test fun queuedWireOnsetKeepsItsOriginalGenerationWhileTheMainThreadIsBusy() {
        val chat = MobileChatUtterances()
        val captured = chat.generation
        chat.finishTurn()
        chat.started(captured)
        chat.ended()
        assertFalse(chat.current(chat.latest()))
        assertFalse(chat.current(chat.completed()))
    }

    @Test fun missingOnsetDoesNotConsumeTheFollowingUtterance() {
        val chat = MobileChatUtterances()
        chat.ended()
        chat.started()
        chat.ended()
        assertFalse(chat.current(chat.completed()))
        assertTrue(chat.current(chat.completed()))
    }
}
