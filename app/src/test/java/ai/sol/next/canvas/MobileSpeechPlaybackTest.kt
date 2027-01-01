// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MobileSpeechPlaybackTest {
    @Test fun prepareTimeoutAllowsOneLocalReadAndIgnoresLateCallbacks() = runTest {
        val read = MobileSpeechPlayback()
        lateinit var player: MobileSpeechPlayback.Part
        var starts = 0
        val result = async { read.play({ true }, { player = it }, { starts++ }) }
        runCurrent()
        assertFalse(read.claimFallback { true })
        advanceTimeBy(MobileSpeechPlayback.PREPARE_TIMEOUT_MS - 1)
        assertFalse(result.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(result.isCompleted)
        assertFalse(result.await())
        assertTrue(read.claimFallback { true })
        player.prepared()
        player.complete(true)
        runCurrent()
        assertFalse(read.claimFallback { true })
        assertFalse(read.play({ true }, { it.prepared() }, { starts++ }))
        assertEquals(0, starts)
    }

    @Test fun decoderErrorOrFailedStartDoesNotCountAsPlayback() = runTest {
        val failedPrepare = MobileSpeechPlayback()
        assertFalse(failedPrepare.play({ true }, { it.complete(false) }, { error("unexpected start") }))
        assertEquals(0L, testScheduler.currentTime)
        assertTrue(failedPrepare.claimFallback { true })

        val failedStart = MobileSpeechPlayback()
        val error = runCatching {
            failedStart.play({ true }, { it.prepared() }, { throw IllegalStateException("start") })
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertFalse(failedStart.claimFallback { false })
        assertTrue(failedStart.claimFallback { true })
    }

    @Test fun cancellationWakesPreparationAndBeatsQueuedReadyCallback() = runTest {
        for (readyQueued in listOf(false, true)) {
            val read = MobileSpeechPlayback()
            lateinit var player: MobileSpeechPlayback.Part
            var starts = 0
            val result = async { read.play({ true }, { player = it }, { starts++ }) }
            runCurrent()
            if (readyQueued) player.prepared()
            read.cancel()
            runCurrent()
            assertTrue(result.isCompleted)
            player.prepared()
            assertFalse(result.await())
            assertEquals(0, starts)
            assertFalse(read.claimFallback { true })
        }
    }

    @Test fun cancelledWaiterAndRevokedPolicyNeverStartAudio() = runTest {
        for (cancelWaiter in listOf(true, false)) {
            val read = MobileSpeechPlayback()
            lateinit var player: MobileSpeechPlayback.Part
            var allowed = true
            var starts = 0
            val result = async { read.play({ allowed }, { player = it }, { starts++ }) }
            runCurrent()
            player.prepared()
            if (cancelWaiter) {
                result.cancelAndJoin()
            } else {
                allowed = false
                assertFalse(result.await())
                assertFalse(read.claimFallback { allowed })
            }
            player.complete(true)
            runCurrent()
            assertEquals(0, starts)
        }
    }

    @Test fun longPlaybackSurvivesPrepareDeadlineAndLaterDecoderFailureCannotReplayIt() = runTest {
        val read = MobileSpeechPlayback()
        lateinit var first: MobileSpeechPlayback.Part
        var starts = 0
        val result = async {
            MobileSpeechQueue.read(
                parts = listOf("first", "second"),
                allowed = { true },
                synthesize = { it.toByteArray() },
                play = { bytes, _ ->
                    read.play(
                        allowed = { true },
                        prepare = {
                            if (String(bytes) == "first") {
                                first = it
                                it.prepared()
                            } else it.complete(false)
                        },
                        start = { starts++ },
                    )
                },
            )
        }
        runCurrent()
        first.prepared()
        advanceTimeBy(MobileSpeechPlayback.PREPARE_TIMEOUT_MS * 2)
        assertFalse(result.isCompleted)
        first.complete(true)
        assertFalse(result.await())
        assertEquals(1, starts)
        assertFalse(read.claimFallback { true })
    }

    @Test fun errorOrCancelAfterStartEndsWaitWithoutLocalReplay() = runTest {
        for (cancel in listOf(false, true)) {
            val read = MobileSpeechPlayback()
            lateinit var player: MobileSpeechPlayback.Part
            var started = false
            val result = async {
                read.play({ true }, { it.prepared() }, { started = true }, { player = it })
            }
            runCurrent()
            assertTrue(started)
            if (cancel) read.cancel() else player.complete(false)
            runCurrent()
            assertTrue(result.isCompleted)
            player.complete(true)
            assertFalse(result.await())
            assertFalse(read.claimFallback { true })
        }
    }
}
