// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.voice

import ai.sol.next.voice.EncodedSpeechResult.COMPLETED
import ai.sol.next.voice.EncodedSpeechResult.INTERRUPTED
import ai.sol.next.voice.EncodedSpeechResult.NOT_STARTED
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class EncodedSpeechPlaybackTest {
    private class Fake : EncodedSpeechPlayback.Player {
        val preparing = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val starts = AtomicInteger()
        val releases = AtomicInteger()
        lateinit var ready: () -> Unit
        lateinit var finish: (Boolean) -> Unit
        var onPrepare: () -> Unit = {}
        var onStart: () -> Unit = {}
        var readDuration: () -> Long = { 1_000L }
        var onRelease: () -> Unit = {}

        override fun prepareAsync(prepared: () -> Unit, finished: (Boolean) -> Unit) {
            ready = prepared
            finish = finished
            preparing.complete(Unit)
            onPrepare()
        }

        override fun start() {
            starts.incrementAndGet()
            onStart()
            started.complete(Unit)
        }

        override fun durationMs() = readDuration()

        override fun release() {
            releases.incrementAndGet()
            released.complete(Unit)
            onRelease()
        }

        suspend fun assertReleased(startCalls: Int) {
            released.await()
            assertEquals(startCalls, starts.get())
            assertEquals(1, releases.get())
        }
    }

    private fun scenario(
        startupTimeoutMs: Long = 5_000L,
        completionGraceMs: Long = 3_000L,
        body: suspend CoroutineScope.(EncodedSpeechPlayback) -> Unit,
    ) = runBlocking {
        val playback = EncodedSpeechPlayback(startupTimeoutMs, completionGraceMs)
        try {
            withTimeout(8_000L) { body(playback) }
        } finally {
            playback.shutdown()
        }
    }

    @Test fun fallbackSkipsOnlyConsumedChunksIncludingAnInterruptedFirstOrLastClip() {
        val chunks = listOf("甲。", "乙。", "丙。")
        assertEquals("甲。乙。丙。", NOT_STARTED.unheardTail(chunks, 0))
        assertEquals("乙。丙。", NOT_STARTED.unheardTail(chunks, 1))
        assertEquals("乙。丙。", INTERRUPTED.unheardTail(chunks, 0))
        assertEquals("丙。", INTERRUPTED.unheardTail(chunks, 1))
        assertEquals("", INTERRUPTED.unheardTail(chunks, 2))
    }

    @Test fun setupExceptionAndErrorCallbackBeforeStartReleaseAndAllowFallback() = scenario { playback ->
        for (throwSetup in listOf(true, false)) {
            val player = Fake().apply {
                onPrepare = { if (throwSetup) error("setup") else finish(false) }
                onRelease = { error("native cleanup failed") }
            }
            val result = playback.play({ true }) { player }
            assertEquals(NOT_STARTED, result)
            assertFalse(result.consumed)
            player.assertReleased(0)
        }
    }

    @Test fun startThrowsBeforeAcceptanceAllowsFallback() = scenario { playback ->
        val player = Fake().apply {
            onPrepare = { ready() }
            onStart = { error("could not start") }
        }
        assertEquals(NOT_STARTED, playback.play({ true }) { player })
        player.assertReleased(1)
    }

    @Test fun errorAfterStartIsConsumedButDoesNotClaimCompletion() = scenario { playback ->
        val player = Fake()
        val result = async { playback.play({ true }) { player } }
        player.preparing.await()
        player.ready()
        player.started.await()
        player.finish(false)
        player.finish(true)
        assertEquals(INTERRUPTED, result.await())
        assertTrue(result.await().consumed)
        player.assertReleased(1)
    }

    @Test fun synchronousCallbacksDuringStartAreHonouredExactlyOnce() = scenario { playback ->
        for (ok in listOf(false, true)) {
            val player = Fake().apply {
                onPrepare = { ready(); ready() }
                onStart = { finish(ok); finish(!ok) }
            }
            assertEquals(if (ok) COMPLETED else INTERRUPTED, playback.play({ true }) { player })
            player.assertReleased(1)
        }
    }

    @Test fun unavailableDurationDoesNotReplayOrCutOffAudio() = scenario { playback ->
        val durationRead = CompletableDeferred<Unit>()
        val player = Fake().apply {
            onPrepare = { ready() }
            readDuration = { durationRead.complete(Unit); error("no metadata") }
        }
        val result = async { playback.play({ true }) { player } }
        durationRead.await()
        assertFalse(result.isCompleted)
        player.finish(true)
        assertEquals(COMPLETED, result.await())
        player.assertReleased(1)
    }

    @Test fun staleBeforeCreateAndRevokedWhilePreparingNeverStart() = scenario { playback ->
        val player = Fake()
        val current = AtomicBoolean(false)
        val created = AtomicInteger()
        assertEquals(NOT_STARTED, playback.play(current::get) { created.incrementAndGet(); player })
        assertEquals(0, created.get())
        current.set(true)
        val result = async { playback.play(current::get) { player } }
        player.preparing.await()
        current.set(false)
        player.ready()
        assertEquals(NOT_STARTED, result.await())
        player.assertReleased(0)
    }

    @Test fun stopBeforeReadyIsIdempotentAndLateEventsCannotCompleteReplacement() = scenario { playback ->
        val old = Fake()
        val first = async { playback.play({ true }) { old } }
        old.preparing.await()
        playback.stop()
        playback.stop()
        assertEquals(NOT_STARTED, first.await())
        old.assertReleased(0)
        val next = Fake()
        val second = async { playback.play({ true }) { next } }
        next.preparing.await()
        old.ready()
        old.finish(true)
        next.ready()
        next.started.await()
        old.finish(false)
        next.finish(true)
        assertEquals(COMPLETED, second.await())
        next.assertReleased(1)
        assertEquals(1, old.releases.get())
    }

    @Test fun cancellationWhilePreparingOrPlayingReleasesAndPropagates() = scenario { playback ->
        for (start in listOf(false, true)) {
            val player = Fake()
            val result = async { playback.play({ true }) { player } }
            player.preparing.await()
            if (start) {
                player.ready()
                player.started.await()
            }
            result.cancelAndJoin()
            assertTrue(result.isCancelled)
            player.ready()
            player.finish(true)
            player.assertReleased(if (start) 1 else 0)
        }
    }

    @Test fun shutdownDuringPlaybackConsumesClipAndPreventsNewCreation() = scenario { playback ->
        val player = Fake().apply { onPrepare = { ready() } }
        val result = async { playback.play({ true }) { player } }
        player.started.await()
        playback.shutdown()
        assertEquals(INTERRUPTED, result.await())
        player.assertReleased(1)
        assertEquals(NOT_STARTED, playback.play({ true }) { error("shutdown") })
    }

    @Test fun missingCompletionTimesOutAsInterruptedNotSuccessful() = scenario(completionGraceMs = 0) { playback ->
        val player = Fake().apply {
            onPrepare = { ready() }
            readDuration = { 1L }
        }
        val outcome = playback.play({ true }) { player }
        assertEquals(INTERRUPTED, outcome)
        assertTrue(outcome.consumed)
        player.assertReleased(1)
    }

    @Test fun cancelDuringPreparationReleasesBeforeNextCreationWithoutBlockingStop() = scenario { playback ->
        val unblock = CountDownLatch(1)
        val released = AtomicBoolean(false)
        val old = Fake().apply {
            onRelease = {
                unblock.await(5, TimeUnit.SECONDS)
                released.set(true)
            }
        }
        val next = Fake().apply {
            onPrepare = { ready() }
            onStart = { finish(true) }
        }
        val first = async { playback.play({ true }) { old } }
        old.preparing.await()
        val second = try {
            playback.stop()
            old.released.await()
            assertEquals(NOT_STARTED, first.await())
            assertFalse(released.get())
            async(start = CoroutineStart.UNDISPATCHED) {
                playback.play({ true }) { check(released.get()); next }
            }
        } finally {
            unblock.countDown()
        }
        assertEquals(COMPLETED, second.await())
        old.assertReleased(0)
        next.assertReleased(1)
    }

    @Test fun stopDuringBlockedSetupCannotStartAfterItUnblocks() = scenario { playback ->
        val unblock = CountDownLatch(1)
        val old = Fake().apply {
            onPrepare = { ready(); unblock.await(5, TimeUnit.SECONDS) }
        }
        try {
            val result = async { playback.play({ true }) { old } }
            old.preparing.await()
            playback.stop()
            assertEquals(NOT_STARTED, result.await())
            old.finish(true)
            assertFalse(old.released.isCompleted)
        } finally {
            unblock.countDown()
        }
        old.assertReleased(0)
    }

    @Test fun timeoutIncludesBlockedNativeSetupAndRejectsLatePreparedCallback() = scenario(1_000L) { playback ->
        val unblock = CountDownLatch(1)
        val player = Fake().apply {
            onPrepare = { unblock.await(6, TimeUnit.SECONDS); ready() }
        }
        try {
            val result = async { playback.play({ true }) { player } }
            player.preparing.await()
            assertEquals(NOT_STARTED, result.await())
            assertFalse(player.released.isCompleted)
        } finally {
            unblock.countDown()
        }
        player.assertReleased(0)
    }

    @Test fun verifiedFallbackWinsBeforeAQueuedStartAndIsBoundToOneVoice() = scenario { playback ->
        var elapsed = 0L
        val events = mutableListOf<String>()
        val lead = SkydiveSpeechLead<String>({ true }, { elapsed }) { event, _ -> events += event }
        val unblock = CountDownLatch(1)
        val player = Fake().apply {
            onPrepare = { ready(); unblock.await(5, TimeUnit.SECONDS) }
        }
        elapsed = 1_490L
        val limit = lead.setupLimit { player.preparing.await(); "voice A" }
        try {
            val result = playback.play({ true }, limit) { player }
            assertEquals(NOT_STARTED, result)
            assertTrue(lead.permitsFallback { "voice A" })
            assertFalse(lead.permitsFallback { "voice B" })
            lead.started(local = true)
            assertFalse(lead.permitsFallback { "voice A" })
            assertFalse(player.released.isCompleted)
        } finally {
            unblock.countDown()
        }
        player.assertReleased(0)
        player.ready()
        player.finish(true)
        assertEquals(listOf("prepare_deadline", "system_start"), events)
    }

    @Test fun aStartInsideTheOfflineProbeCannotBeCutOffOrReplayed() = scenario { playback ->
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val player = Fake().apply {
            onStart = { entered.complete(Unit); unblock.await(5, TimeUnit.SECONDS) }
        }
        val claimed = CompletableDeferred<Boolean>()
        val limit = EncodedSpeechPlayback.SetupLimit(1L) { claim ->
            player.preparing.await()
            player.ready()
            entered.await()
            claimed.complete(claim())
        }
        val outcome = async { playback.play({ true }, limit) { player } }
        try {
            assertFalse(claimed.await())
            assertFalse(outcome.isCompleted)
        } finally {
            unblock.countDown()
        }
        player.started.await()
        player.finish(true)
        assertEquals(COMPLETED, outcome.await())
        player.assertReleased(1)
    }

    @Test fun missingOfflineVoiceKeepsTheOriginalPlayerAndFastSetupSkipsTheProbe() = scenario { playback ->
        for (fast in listOf(false, true)) {
            val player = Fake()
            val checked = CompletableDeferred<Unit>()
            val limit = EncodedSpeechPlayback.SetupLimit(if (fast) 4_000L else 1L) { checked.complete(Unit) }
            val outcome = async { playback.play({ true }, limit) { player } }
            player.preparing.await()
            if (!fast) checked.await()
            assertFalse(outcome.isCompleted)
            player.ready()
            player.started.await()
            player.finish(true)
            assertEquals(COMPLETED, outcome.await())
            assertEquals(!fast, checked.isCompleted)
            player.assertReleased(1)
        }
    }

    @Test fun stopWhileCheckingTheAlternativeCancelsOnlyThePendingSetup() = scenario { playback ->
        val player = Fake()
        val checking = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val limit = EncodedSpeechPlayback.SetupLimit(1L) {
            checking.complete(Unit)
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val outcome = async { playback.play({ true }, limit) { player } }
        player.preparing.await()
        checking.await()
        playback.stop()
        assertEquals(NOT_STARTED, outcome.await())
        assertTrue(cancelled.isCompleted)
        player.ready()
        player.assertReleased(0)
    }
}
