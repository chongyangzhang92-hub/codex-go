// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.voice.SolAsrResult
import java.io.IOException
import java.nio.charset.CharacterCodingException
import javax.net.ssl.SSLException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** The ordered consumer is the only writer. Publish period and deadline together to the recorder. */
internal class HttpFallbackWindow(private val elapsed: () -> Long) {
    private class Hold(val capture: Long, val deadline: Long)
    @Volatile private var hold: Hold? = null

    fun active(capture: Long = 0L): Boolean {
        val current = hold ?: return false
        return current.capture == capture && elapsed() < current.deadline
    }

    fun clear() { hold = null }

    // Only a new HTTP 404 followed by a successful local transcription can start this timer.
    fun recovered404(failedAt: Long, capture: Long = 0L) {
        hold = Hold(capture, failedAt + 8_000L)
    }
}

/** One ordered recorder, pinned to one manually selected transcription endpoint. */
internal class DockLiveAsr(private val elapsed: () -> Long) {
    companion object {
        fun mayDecodeLegacy(error: SolAsrResult.Failure): Boolean = when (error.kind) {
            SolAsrResult.Kind.UNSUPPORTED -> error.detail == "http_404"
            SolAsrResult.Kind.NETWORK -> error.detail != "incomplete_response" &&
                error.detail != "cancelled" && !error.detail.startsWith("SSL")
            else -> false
        }
    }

    private val missing = HttpFallbackWindow(elapsed)
    fun mayPrepareFallback(capture: Long) = missing.active(capture)

    // Keep both positional and trailing-lambda calls to the original API.
    suspend fun recognize(
        capture: Long,
        wavBytes: Int,
        current: () -> Boolean,
        localReady: () -> Boolean,
        local: suspend () -> String,
        upload: suspend () -> String,
    ) = recognize(capture, wavBytes, current, localReady, local, {}, upload)

    suspend fun recognize(
        capture: Long,
        wavBytes: Int,
        current: () -> Boolean,
        localReady: () -> Boolean,
        local: suspend () -> String,
        onDenied: (Int) -> Unit,
        upload: suspend () -> String,
    ): String? {
        suspend fun valid(): Boolean {
            currentCoroutineContext().ensureActive()
            return current()
        }
        suspend fun offline(): String? {
            if (!valid() || !localReady() || !valid()) return null
            val text = local().trim()
            return text.takeIf { valid() && it.isNotEmpty() && localReady() && valid() }
        }
        if (!valid()) return null
        val ready = localReady()
        if (ready && missing.active(capture)) {
            // Never renew this deadline with a local result. On failure the
            // next utterance must recheck the selected endpoint immediately.
            var success = false
            try {
                return offline()?.also { success = true }
            } finally {
                if (!success) missing.clear()
            }
        }
        missing.clear()
        val budget = conversationAsrBudget(15_000L, wavBytes, ready)
        repeat(2) { attempt ->
            if (!valid()) return null
            try {
                val text = withTimeoutOrNull(budget) { upload().trim() }
                if (text != null) return text.takeIf { valid() && it.isNotEmpty() }
            } catch (failure: SpeechServiceError) {
                // SpeechServiceError is an IOException. Classify HTTP first so a
                // refusal, malformed request or rate limit can never be retried.
                when (failure.status) {
                    401, 403 -> {
                        // Back on the caller's dispatcher. A late denial belongs
                        // only to the capture that actually made this request.
                        if (valid()) onDenied(failure.status)
                        return null
                    }
                    404 -> {
                        if (!ready) return null
                        val failedAt = elapsed()
                        return offline()?.also { missing.recovered404(failedAt, capture) }
                    }
                    408, 502, 503, 504 -> Unit
                    else -> return null
                }
            } catch (_: CharacterCodingException) {
                return null
            } catch (_: SSLException) {
                return null
            } catch (_: IOException) {
                // Ordinary transport failure. Only cloud-only sessions retry.
            }
            if (!valid()) return null
            if (ready || localReady()) return offline()
            if (attempt == 0) delay(160L)
        }
        return null
    }
}
