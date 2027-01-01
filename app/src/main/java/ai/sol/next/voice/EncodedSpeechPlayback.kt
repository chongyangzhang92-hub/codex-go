// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors

/** An encoded clip may fail after speech has become audible. Only a pre-start failure can be retried. */
internal enum class EncodedSpeechResult(val consumed: Boolean) {
    NOT_STARTED(false), INTERRUPTED(true), COMPLETED(true);

    fun unheardTail(chunks: List<String>, index: Int): String {
        val first = if (consumed) index + 1 else index
        return chunks.subList(first, chunks.size).joinToString("")
    }
}

/**
 * Serializes native player access off the main thread. Neither the Android callbacks nor stop()
 * wait for native calls. The caller's coroutine owns both timeouts, including blocked setup.
 */
internal class EncodedSpeechPlayback(
    private val startupTimeoutMs: Long = 5_000L,
    private val completionGraceMs: Long = 3_000L,
) {
    interface Player {
        fun prepareAsync(prepared: () -> Unit, finished: (Boolean) -> Unit)
        fun start()
        fun durationMs(): Long
        fun release()
    }

    /** A late setup may yield only if the caller has a verified alternative.
     * The claim and beginStart compete for the same clip, even if start blocks. */
    class SetupLimit(val waitMs: Long, val onTimeout: suspend (claim: () -> Boolean) -> Unit)

    private class Clip {
        var player: Player? = null // Only accessed on the player thread.
        val ready = CompletableDeferred<Boolean>()
        val duration = CompletableDeferred<Long?>()
        val ended = CompletableDeferred<Unit>()
        private var starting = false
        private var result: EncodedSpeechResult? = null

        fun fail() { finish() }

        @Synchronized fun beginStart(): Boolean {
            if (result != null) return false
            starting = true
            return true
        }

        @Synchronized fun preparing() = !starting && result == null

        fun expireSetup(): Boolean {
            synchronized(this) {
                if (starting || result != null) return false
                result = EncodedSpeechResult.NOT_STARTED
            }
            finish()
            return true
        }

        fun finish(completed: Boolean = false, startThrew: Boolean = false): EncodedSpeechResult {
            val outcome = synchronized(this) {
                result ?: when {
                    !starting || startThrew -> EncodedSpeechResult.NOT_STARTED
                    completed -> EncodedSpeechResult.COMPLETED
                    else -> EncodedSpeechResult.INTERRUPTED
                }.also { result = it }
            }
            // Wake all phases, including stop during setup or a callback inside start().
            ready.complete(false)
            duration.complete(null)
            ended.complete(Unit)
            return outcome
        }
    }

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "sol-voice-player").apply { isDaemon = true }
    }
    private val lock = Any()
    @Volatile private var active: Clip? = null
    private var closed = false

    suspend fun play(
        isCurrent: () -> Boolean,
        setupLimit: SetupLimit? = null,
        create: () -> Player,
    ): EncodedSpeechResult {
        val clip = Clip()
        synchronized(lock) {
            if (closed || active != null) return EncodedSpeechResult.NOT_STARTED
            active = clip
        }
        try {
            val duration = withTimeoutOrNull(startupTimeoutMs) {
                val startup = currentCoroutineContext()
                fun current() = startup.isActive && active === clip && isCurrent() &&
                    startup.isActive && active === clip
                submit(clip) {
                    if (!current()) return@submit clip.fail()
                    val player = create()
                    clip.player = player // Own it before any setup that can throw.
                    if (!current()) return@submit clip.fail()
                    player.prepareAsync({ clip.ready.complete(true) }, { clip.finish(it) })
                }
                val timer = setupLimit?.takeIf { it.waitMs < startupTimeoutMs }?.let { limit ->
                    launch {
                        delay(limit.waitMs)
                        if (clip.preparing() && current()) {
                            limit.onTimeout { current() && clip.expireSetup() }
                        }
                    }
                }
                try {
                    if (!clip.ready.await()) return@withTimeoutOrNull null
                    submit(clip) {
                        val player = checkNotNull(clip.player)
                        if (!current() || !clip.beginStart()) return@submit clip.fail()
                        try {
                            player.start()
                        } catch (_: Exception) {
                            clip.finish(startThrew = true)
                            return@submit
                        }
                        if (!clip.ended.isCompleted) {
                            clip.duration.complete(runCatching { player.durationMs() }.getOrDefault(0L))
                        }
                    }
                    clip.duration.await()
                } finally {
                    timer?.cancel()
                }
            }
            if (duration != null) {
                withTimeoutOrNull(if (duration > 0) duration + completionGraceMs else 90_000L) { clip.ended.await() }
            }
            return clip.finish()
        } finally {
            detach(clip)
        }
    }

    private fun submit(clip: Clip, operation: () -> Unit) {
        synchronized(lock) {
            if (active !== clip) return
            worker.execute {
                try {
                    operation()
                } catch (_: Exception) {
                    clip.finish()
                }
            }
        }
    }

    private fun detach(clip: Clip) {
        synchronized(lock) {
            if (active !== clip) return
            active = null
            worker.execute {
                runCatching { clip.player?.release() }
                clip.player = null
            }
        }
        clip.finish()
    }

    fun stop() { active?.let(::detach) }

    fun shutdown() {
        synchronized(lock) { closed = true }
        stop()
        worker.shutdown() // Drain already queued releases; never join from the main thread.
    }
}
