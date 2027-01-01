// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** One read, possibly split across several in-memory MediaPlayers. */
internal class MobileSpeechPlayback {
    companion object {
        const val PREPARE_TIMEOUT_MS = 4_000L
        private const val PLAYBACK_TIMEOUT_MS = 360_000L
    }

    class Part {
        internal val ready = CompletableDeferred<Boolean>()
        internal val ended = CompletableDeferred<Boolean>()
        val finished get() = ended.isCompleted

        fun prepared() { ready.complete(true) }
        fun complete(ok: Boolean) {
            ended.complete(ok)
            ready.complete(false) // Decoder failure can precede onPrepared.
        }
    }

    private val lock = Any()
    private var active: Part? = null
    private var startedAny = false
    private var closed = false

    fun cancel() {
        val part = synchronized(lock) {
            closed = true
            active.also { active = null }
        }
        part?.complete(false)
    }

    fun claimFallback(allowed: () -> Boolean): Boolean = synchronized(lock) {
        if (closed || startedAny || active != null || !allowed()) return false
        closed = true
        true
    }

    suspend fun play(
        allowed: () -> Boolean,
        prepare: (Part) -> Unit,
        start: () -> Unit,
        onStarted: (Part) -> Unit = {},
        lead: SponsoredSpeechLead? = null,
    ): Boolean {
        val context = currentCoroutineContext()
        context.ensureActive()
        val part = Part()
        synchronized(lock) {
            if (closed || active != null) return false
            active = part
        }
        try {
            val prepared = withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
                prepare(part)
                lead?.awaitPrepared(part.ready) ?: part.ready.await()
            }
            if (prepared != true || !allowed()) return false
            // Only this waiter can start audio. A late callback cannot race a
            // timeout, a replacement turn, or a switch to local speech.
            synchronized(lock) {
                if (closed || active !== part || part.finished || !context.isActive) return false
                start()
                startedAny = true
            }
            if (!part.finished && context.isActive) onStarted(part)
            return withTimeoutOrNull(PLAYBACK_TIMEOUT_MS) { part.ended.await() } == true
        } finally {
            synchronized(lock) { if (active === part) active = null }
            part.complete(false)
        }
    }
}
