// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.voice.SolSemanticTurnDetector
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * One capture period, one on-device recognizer. No provisional text goes to
 * the renderer, the network, or an action handler. The producer is the single
 * recorder thread. The ordered ASR consumer can claim the exact final clip once.
 */
internal class LocalDecodeWindow(
    private val scope: CoroutineScope,
    private val nanos: () -> Long = System::nanoTime,
    // An explicit HTTP provider still owns the endpoint and every upload decision.
    // This predicate is read on the recorder thread. Keep it free of IO and locks.
    private val cacheOnlyWhile: ((Long) -> Boolean)? = null,
    private val decode: suspend (ByteArray) -> String,
) {
    private class Pass(val bytes: ByteArray, val text: Deferred<String?>, val generation: Long)
    val cacheOnly: Boolean get() = cacheOnlyWhile != null
    private var gate: MobileVoiceGate? = null
    private var attempts = 0
    @Volatile private var longestPassNanos = 0L
    private var fastFinals = 0
    private val fastLimitNanos = 250_000_000L

    // A transient stall (model warm-up, GC, CPU contention) must not turn
    // off overlapping recognition for the rest of a call. Observe the exact
    // local work that was required anyway. Never probe by decoding extra
    // audio, and never use network latency as a signal about the CPU.
    suspend fun finalDecode(pcmBytes: Int, run: suspend () -> String): String {
        if (longestPassNanos < fastLimitNanos) return run()
        val started = nanos()
        var usable = false
        try {
            val result = run()
            currentCoroutineContext().ensureActive()
            usable = pcmBytes >= 16_000 * 2 && result.isNotBlank()
            return result
        } finally {
            record(nanos() - started, completedPhrase = usable)
        }
    }

    @Synchronized
    private fun record(elapsed: Long, completedPhrase: Boolean) {
        if (elapsed >= fastLimitNanos || elapsed <= 0 || !completedPhrase) {
            fastFinals = 0
            longestPassNanos = maxOf(longestPassNanos, elapsed)
            return
        }
        if (longestPassNanos >= fastLimitNanos && ++fastFinals >= 2) {
            // Two consecutive, nontrivial final decodes were fast again.
            // Any subsequent slow run immediately restores the old limits.
            longestPassNanos = elapsed
            fastFinals = 0
        }
    }
    // A consumer may already have claimed a sealed clip while its decoder
    // is still running. A later frame can retry once that work has ended.
    @Volatile private var decoding = false
    private var pending: Pass? = null
    private val finalPass = AtomicReference<Pass?>()

    fun consider(candidate: MobileVoiceGate, localOnly: Boolean = false, generation: Long = 0L) {
        if (decoding || longestPassNanos >= 500_000_000L || !candidate.canStartLocalDecode || finalPass.get() != null) return
        if (cacheOnlyWhile?.invoke(generation) == false) return
        if (candidate !== gate) attempts = 0
        // With local recognition a long instruction can have two clause
        // breaks before the actual end. Move the otherwise mandatory final
        // pass into the last pause only on fast devices. Never overlap two
        // decoders, spend this extra pass on an upload, or run a fourth one.
        if (attempts >= 3 || attempts == 2 && (!localOnly || longestPassNanos >= fastLimitNanos)) return
        // During one pause the retained PCM stops growing. Check its size
        // before copying, even when the first decode returned no text.
        val retained = candidate.retainedPcmBytes
        if (retained <= 0 || attempts == 2 && retained < 4 * 16_000 * 2) return
        if (candidate === gate && pending?.bytes?.size == retained) return
        val pcm = candidate.audio()
        attempts++
        gate = candidate
        // The local recognizer has a head start, so it can veto a premature
        // split without another decode. The capture thread never parses text,
        // suspends on recognition, or accepts a hint from an earlier pause.
        // A cloud request never waits on a local backup. Only a completed
        // backup can veto its early pause, and neither sends provisional text.
        // A fallback for an explicit provider must never change even one frame of the upload.
        val hint = if (cacheOnlyWhile == null) candidate.checkLocalPause(waitForLocal = localOnly) else null
        val scheduled = nanos()
        decoding = true
        val task = scope.async {
            try {
                currentCoroutineContext().ensureActive()
                if (cacheOnlyWhile?.invoke(generation) == false) return@async null
                val text = decode(pcm).takeIf { it.isNotBlank() }
                if (cacheOnlyWhile?.invoke(generation) == false) return@async null
                if (text != null && hint != null) hint.complete = isCompletePhrase(text)
                text
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A temporary local error is handled on the regular final path.
                null
            } finally {
                // Include time waiting for the CPU, not just recognizer execution.
                val elapsed = nanos() - scheduled
                if (elapsed >= fastLimitNanos) record(elapsed, completedPhrase = false)
            }
        }
        task.invokeOnCompletion { decoding = false }
        pending = Pass(pcm, task, generation)
    }

    // ASR can insert a full stop in the middle of a sentence. Classify the
    // words without it, retaining explicit continuation markers and colons.
    private fun isCompletePhrase(text: String): Boolean {
        if (text.length > 192 || SolSemanticTurnDetector.hasContinuationMarker(text)) return false
        val words = text.trim().trimEnd('。', '.', '!', '！', '?', '？').trimEnd()
        return when (SolSemanticTurnDetector.classify(words)) {
            SolSemanticTurnDetector.TurnTier.COMPLETE_STANDARD ->
                !words.endsWith("是") && !words.endsWith("叫做") && !words.endsWith("什么叫") &&
                    !words.endsWith("所谓的") && !words.endsWith("解释一下")
            SolSemanticTurnDetector.TurnTier.COMPLETE_ATOMIC -> true
            else -> false
        }
    }

    /** Called before the producer publishes a clip. A resumption of speech,
     * an ADC spike or even a one-byte discrepancy invalidates the candidate. */
    fun seal(source: MobileVoiceGate, clip: ByteArray, wav: Boolean = false) {
        val pass = pending ?: return
        pending = null
        // The capture thread alone creates these canonical, uncompressed WAVs.
        // Verify every PCM byte, but key delivery to the actual queued array.
        val matches = source === gate && !source.active && if (!wav) pass.bytes.contentEquals(clip)
            else clip.size == 44 + pass.bytes.size && pass.bytes.indices.all { clip[it + 44] == pass.bytes[it] }
        gate = null
        if (!matches || !finalPass.compareAndSet(null, Pass(clip, pass.text, pass.generation))) pass.text.cancel()
    }

    /** Never wait for speculative decoding on the network's critical path. */
    suspend fun takeIfReady(clip: ByteArray): String? {
        val pass = finalPass.get() ?: return null
        return if (pass.bytes === clip && pass.text.isCompleted) take(clip) else null
    }

    /** Only called inside the provider's existing, authorized local fallback. */
    suspend fun takeBackup(clip: ByteArray): String? {
        val eligible = cacheOnlyWhile ?: return null
        val pass = finalPass.get()?.takeIf { it.bytes === clip } ?: return null
        return try {
            if (!eligible(pass.generation)) null else takeIfReady(clip)?.takeIf { eligible(pass.generation) }
        } finally {
            // Do not queue a late speculative pass ahead of the normal final decode.
            drop(clip)
        }
    }

    suspend fun take(clip: ByteArray): String? {
        val pass = finalPass.get() ?: return null
        if (pass.bytes !== clip || !finalPass.compareAndSet(pass, null)) return null
        return try {
            pass.text.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    fun drop(clip: ByteArray) {
        val pass = finalPass.get() ?: return
        if (pass.bytes === clip && finalPass.compareAndSet(pass, null)) pass.text.cancel()
    }

    /** Recorder-thread only. Already published work belongs to the consumer. */
    fun reset() {
        pending?.text?.cancel()
        pending = null
        gate = null
    }
}
