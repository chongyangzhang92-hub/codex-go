// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.voice

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** Opt-in, one per built-in Skydive speech stream. The first request and
 * media setup share a soft deadline. Playback itself is never shortened. */
internal class SkydiveSpeechLead<V : Any>(
    private val current: () -> Boolean,
    private val elapsed: () -> Long,
    private val report: (String, Long) -> Unit,
) {
    companion object {
        const val WAIT_MS = 1_500L
        private const val MIN_SETUP_MS = 250L

        fun eligible(config: SolRealtimeVoiceConfig, explicitVoice: Boolean) =
            !explicitVoice && config.engineMode == SolVoiceEngineMode.AUTO && config.useBuiltInFreeCloudVoice &&
                !config.customRealtimeConfigured && !config.cloudTtsEnabled &&
                config.cloudTtsProvider == SolTtsProvider.SYSTEM_BUILTIN

        fun offline(target: Locale, actual: Locale?, network: Boolean?, features: Set<String>?) =
            target.language.isNotBlank() && actual?.language == target.language &&
                (target.script.isBlank() || actual.script.isBlank() || actual.script == target.script) &&
                network == false && features != null && "notInstalled" !in features && "networkTts" !in features
    }

    // The first worker can be queued behind a previous stream's blocking DNS
    // lookup. Closing the gate and registering the real Call must be atomic.
    private sealed interface Upload {
        data object Waiting : Upload
        class Registered(val abort: () -> Unit) : Upload
        data object Closed : Upload
    }

    private val began = elapsed()
    private val first = AtomicBoolean(true)
    private val started = AtomicBoolean()
    private val upload = AtomicReference<Upload>(Upload.Waiting)
    @Volatile private var denied = false
    @Volatile var pinned: V? = null
        private set

    /** Claim in producer order, before workers can race to start their requests. */
    fun claim() = if (first.compareAndSet(true, false)) this else null
    fun allowed() = !denied && current()
    fun deny() { denied = true }

    suspend fun prefetch(permits: Semaphore, fetch: suspend () -> ByteArray?): ByteArray? =
        permits.withPermit {
            currentCoroutineContext().ensureActive()
            if (upload.get() === Upload.Waiting && allowed()) fetch() else null
        }

    /** The transport checks isCanceled immediately after this callback, before execute. */
    fun track(abort: () -> Unit) {
        val call = Upload.Registered(abort)
        if (!upload.compareAndSet(Upload.Waiting, call)) return abort()
        if (!allowed() && upload.compareAndSet(call, Upload.Closed)) abort()
    }

    private fun remainingMs() = (WAIT_MS - (elapsed() - began)).coerceIn(0L, WAIT_MS)

    /** Probe the bound system voice only on a stall. A player that started
     * while the probe was running keeps the original playback deadline. */
    fun setupLimit(offline: suspend () -> V?) =
        EncodedSpeechPlayback.SetupLimit(remainingMs().coerceAtLeast(MIN_SETUP_MS)) { claim ->
            if (!allowed() || started.get()) return@SetupLimit
            val proof = offline() ?: return@SetupLimit
            currentCoroutineContext().ensureActive()
            if (allowed() && !started.get() && claim()) {
                pinned = proof
                report("prepare_deadline", elapsed() - began)
            }
        }

    suspend fun audio(request: Deferred<ByteArray?>, offline: suspend () -> V?): ByteArray? {
        try {
            if (!allowed()) return null
            val early = withTimeoutOrNull(remainingMs()) { request.await() }
            if (!allowed() || started.get()) return null
            if (early == null && !request.isCompleted) {
                val proof = offline()
                currentCoroutineContext().ensureActive()
                if (!allowed() || started.get()) return null
                if (proof != null && !request.isCompleted) {
                    // A completed response during the voice check wins. Once we
                    // commit to fallback, even bytes returned by abort are stale.
                    val previous = upload.getAndSet(Upload.Closed)
                    if (previous === Upload.Closed) return null
                    pinned = proof
                    if (previous is Upload.Registered) previous.abort() else request.cancel()
                    report("deadline", elapsed() - began)
                    return null
                }
            }
            val bytes = early ?: request.await()
            if (!allowed()) return null
            if (bytes != null && bytes.isNotEmpty()) report("audio", elapsed() - began)
            return bytes
        } finally {
            // A stopped/replaced consumer must not leave a waiter in the shared
            // semaphore. The owning stream cancels already registered calls.
            if (upload.getAndSet(Upload.Closed) === Upload.Waiting && !request.isCompleted) request.cancel()
        }
    }

    fun permitsFallback(verified: () -> V?): Boolean {
        if (!allowed() || started.get()) return false
        val expected = pinned ?: return true
        return expected == verified() && allowed() && !started.get()
    }

    fun started(local: Boolean) {
        if (started.compareAndSet(false, true) && allowed())
            report(if (local) "system_start" else "player_start", elapsed() - began)
    }
}
