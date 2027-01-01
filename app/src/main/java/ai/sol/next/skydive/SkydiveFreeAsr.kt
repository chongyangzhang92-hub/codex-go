// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.voice.SenseVoiceResult
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolCloudAsrEngine
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolVoiceEngineMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** One ordered consumer on the built-in Skydive transcription route. */
internal class SkydiveFreeAsr(private val elapsed: () -> Long) {
    class Denied : Exception()

    companion object {
        fun selected(config: SolRealtimeVoiceConfig, cooling: Boolean, offlineReady: Boolean) =
            config.engineMode != SolVoiceEngineMode.LOCAL_ONLY && config.useBuiltInFreeCloudVoice &&
                !cooling && !offlineReady

        private val offlineLanguages = setOf("zh", "en", "yue", "ja", "ko")

        fun previewLanguage(config: SolRealtimeVoiceConfig, installed: Boolean, explicitVoice: Boolean): String? {
            if (!installed || explicitVoice || !config.useBuiltInFreeCloudVoice ||
                config.engineMode != SolVoiceEngineMode.AUTO || config.customRealtimeConfigured ||
                config.hasCloudAsrConfigured || (config.asrProvider != SolAsrProvider.SYSTEM_NATIVE &&
                    config.asrProvider != SolAsrProvider.SOL_FREE_CLOUD)) return null
            // Use the same normalization as the upload. An unsupported language
            // must never silently become auto-detection on the shorter deadline.
            return SolCloudAsrEngine.normalizeLanguageCode(config.asrLanguage)
                .takeIf { it == "auto" || it in offlineLanguages }
        }

        fun previewText(language: String, decoded: SenseVoiceResult): String {
            if (decoded.language !in offlineLanguages || language != "auto" && decoded.language != language ||
                decoded.audioEvent.isNotBlank() && decoded.audioEvent != "Speech") return ""
            return decoded.text.trim().takeIf { it.any(Char::isLetterOrDigit) }.orEmpty()
        }

        // 16 kHz mono PCM16. Only a ready transcript of the exact final clip
        // can shorten the normal grace period for an in-flight cloud request.
        fun waitMs(pcmBytes: Int, prepared: Boolean = false) = minOf(5_500L,
            if (prepared) 480L + pcmBytes / 512L else 1_600L + pcmBytes / 128L)
    }

    private var localUntil = 0L

    suspend fun recognize(
        pcmBytes: Int,
        current: () -> Boolean,
        localReady: () -> Boolean,
        online: () -> Boolean,
        cloud: suspend () -> SolAsrResult,
        local: suspend () -> String,
        prepared: String? = null,
        preparedLater: (suspend () -> String?)? = null,
    ): String {
        suspend fun live(): Boolean {
            currentCoroutineContext().ensureActive()
            return current()
        }
        if (!live()) return ""
        val ready = localReady()
        fun validPreview(text: String?) = text?.trim()?.takeIf { it.any(Char::isLetterOrDigit) }
        var cached = if (ready) validPreview(prepared) else null
        suspend fun decode(): String {
            if (!live()) return ""
            val preview = cached
            val text = if (preview != null) preview.takeIf { localReady() }.orEmpty() else local().trim()
            return if (live()) text else ""
        }
        // A cancelled HTTP call deliberately does not trip the global breaker.
        // Avoid paying its timeout on every subsequent utterance in this call.
        if (ready && (elapsed() < localUntil || !online())) return decode()
        var yieldedToPreview = false
        val result = coroutineScope {
            // The offline decoder can finish warming while the first upload
            // is in flight. Time out only the wait, never start a second upload.
            val request = async(start = CoroutineStart.UNDISPATCHED) { cloud() }
            val budget = waitMs(pcmBytes, cached != null)
            val probeMs = waitMs(pcmBytes, prepared = true)
            withTimeoutOrNull(budget) wait@{
                if (preparedLater != null && cached == null && probeMs < budget) {
                    // The probe only claims a completed decode of this exact clip.
                    // A miss continues the same await inside the original budget.
                    withTimeoutOrNull(probeMs) { request.await() }?.let { return@wait it }
                    if (request.isCompleted) return@wait request.await()
                    if (!live()) return@wait null
                    if (localReady()) {
                        val later = try {
                            validPreview(preparedLater())
                        } catch (error: Exception) {
                            if (error is CancellationException || error is Denied) throw error
                            null
                        }
                        if (!live()) return@wait null
                        if (later != null && localReady()) {
                            cached = later
                            return@wait null
                        }
                    }
                }
                request.await()
            } ?: when {
                !live() -> {
                    request.cancelAndJoin()
                    null
                }
                request.isCompleted || !localReady() -> request.await()
                else -> {
                    request.cancelAndJoin()
                    // A terminal result, including a denial, wins a cancellation race.
                    if (!request.isCancelled) request.await()
                    else if (cached != null) {
                        // A healthy connection can exceed the short preview
                        // budget. Do not penalize subsequent unrelated clips.
                        yieldedToPreview = true
                        null
                    } else SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "timeout")
                }
            }
        } ?: return if (yieldedToPreview) decode() else ""
        if (!live()) return ""
        val failure = when (result) {
            is SolAsrResult.Text -> {
                localUntil = 0L
                return result.text.trim()
            }
            is SolAsrResult.Failure -> result.kind
        }
        when (failure) {
            SolAsrResult.Kind.AUTH -> throw Denied()
            SolAsrResult.Kind.EMPTY -> return ""
            SolAsrResult.Kind.NETWORK -> if (localReady()) localUntil = elapsed() + 10_000L
            SolAsrResult.Kind.RATE_LIMITED -> if (localReady()) localUntil = elapsed() + 25_000L
            SolAsrResult.Kind.UNSUPPORTED -> Unit
        }
        return decode()
    }
}
