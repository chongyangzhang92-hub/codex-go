// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.auth.ModelServiceDenied
import ai.sol.next.auth.ModelServiceOfferChanged
import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.auth.ModelStatusFailure
import ai.sol.next.auth.StatusProblem
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.charset.CharacterCodingException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Even when mute and resume are conflated by StateFlow, the resumed mic has a fresh
 * identity. Its queue, VAD window and results cannot inherit any earlier samples. */
internal class ConversationCapture {
    class Period(val muted: Boolean)
    private val changes = MutableStateFlow(Period(false))
    val period = changes.asStateFlow()

    fun setMuted(muted: Boolean) {
        if (changes.value.muted != muted) changes.value = Period(muted)
    }

    fun current(captured: Period) = !captured.muted && captured === period.value
}

// Capture supplies canonical 16 kHz mono PCM16, with a 44-byte WAV header for HTTP.
// Empty buffers have no speech to recognize. All acoustic decisions stay in MobileVoiceGate.
internal fun hasConversationSamples(clip: ByteArray, wav: Boolean): Boolean {
    val start = if (wav) 44 else 0
    if (clip.size <= start || (clip.size - start) % 2 != 0) return false
    for (i in start until clip.size) if (clip[i] != 0.toByte()) return true
    return false
}

internal fun MobilePlaybackGuard.mayShowAsrNotice(
    capture: MobilePlaybackGuard.Capture?, now: Long, awaitingReply: Boolean,
) = !awaitingReply && !playing && !ignore("", false, capture, now)

// Allow slower uploads for longer utterances. Only shorten the network wait if
// an authorized on-device recognizer can still consume the same audio.
internal fun conversationAsrBudget(
    timeoutMs: Long,
    wavBytes: Int,
    localReady: Boolean,
    sponsoredCandidate: Boolean = false,
): Long {
    if (!localReady) return timeoutMs
    val bytes = (wavBytes - 44).coerceAtLeast(0)
    // Only the default relay with a nonempty transcript of this exact clip
    // in hand can yield early. A loaded pack alone is not a transcript.
    val deadline = if (sponsoredCandidate) 480L + bytes / 512L else 2500L + bytes / 128L
    return minOf(timeoutMs, deadline)
}

internal enum class ConversationAsrIssue(val label: String, val recovery: String) {
    SILENCE("没有检测到讲话", "请靠近麦克风"),
    EMPTY("识别服务未返回文字", "请检查语音模型或切换本地识别"),
    RATE_LIMIT("语音服务限流", "请稍后再说或切换本地识别"),
    DAILY_LIMIT("云端识别已达每日限额", "请切换本地识别或稍后再试"),
    BUSY("语音服务繁忙", "请稍后再说或切换本地识别"),
    TIMEOUT("语音识别超时", "请检查网络或切换本地识别"),
    TOO_LONG("录音过长", "请分段说"),
    REJECTED("服务无法处理这段录音", "请缩短录音或检查语音模型"),
    RESPONSE("语音服务返回格式异常", "请检查语音模型或切换本地识别"),
    NETWORK("语音连接失败", "请检查网络或切换本地识别"),
    SECURE_CONNECTION("语音安全连接失败", "请检查服务地址和网络"),
    SERVICE("语音服务暂不可用", "请检查语音服务或切换本地识别"),
    LOCAL_EMPTY("本地未识别出文字", "请靠近麦克风或检查输入设备"),
    LOCAL_ERROR("本地识别不可用", "请检查离线语音包"),
    DENIED("语音服务授权不可用", "请检查登录和语音模型权限"),
}

internal sealed interface ConversationAsrResult {
    data class Text(val text: String, val local: Boolean) : ConversationAsrResult
    data class Miss(
        val issue: ConversationAsrIssue,
        val count: Int,
        val localIssue: ConversationAsrIssue? = null,
    ) : ConversationAsrResult {
        fun message(): String {
            if (issue == ConversationAsrIssue.DENIED) return "${issue.label}，${issue.recovery}"
            val local = localIssue?.let { " · ${it.label}" }.orEmpty()
            val hint = when {
                count > 1 && localIssue != null -> localIssue.recovery
                count > 1 || issue == ConversationAsrIssue.TOO_LONG || issue == ConversationAsrIssue.RATE_LIMIT ||
                    issue == ConversationAsrIssue.DAILY_LIMIT || issue == ConversationAsrIssue.BUSY -> issue.recovery
                else -> "请再说一遍"
            }
            return "${issue.label}$local，$hint · 仍在听"
        }
    }
    data object Retired : ConversationAsrResult
    data object Unavailable : ConversationAsrResult
}

private fun httpIssue(status: Int?) = when (status) {
    401, 402, 403 -> ConversationAsrIssue.DENIED
    408, 504 -> ConversationAsrIssue.TIMEOUT
    413 -> ConversationAsrIssue.TOO_LONG
    400, 415, 422 -> ConversationAsrIssue.REJECTED
    429 -> ConversationAsrIssue.RATE_LIMIT
    else -> ConversationAsrIssue.SERVICE
}

private fun recognitionIssue(error: Exception): ConversationAsrIssue = when (error) {
    is ModelServiceDenied, is ModelServiceOfferChanged -> ConversationAsrIssue.DENIED
    is SpeechServiceError -> when (error.sponsoredLimit) {
        SponsoredLimit.DAILY -> ConversationAsrIssue.DAILY_LIMIT
        SponsoredLimit.BUSY -> ConversationAsrIssue.BUSY
        else -> httpIssue(error.status)
    }
    is ModelServiceUnavailable -> httpIssue(error.httpStatus)
    is ModelStatusFailure -> when (error.problem) {
        StatusProblem.RATE_LIMIT -> ConversationAsrIssue.RATE_LIMIT
        StatusProblem.TIMEOUT -> ConversationAsrIssue.TIMEOUT
        StatusProblem.NETWORK -> ConversationAsrIssue.NETWORK
        StatusProblem.SECURE_CONNECTION -> ConversationAsrIssue.SECURE_CONNECTION
        StatusProblem.RESPONSE -> ConversationAsrIssue.RESPONSE
        StatusProblem.SERVER -> ConversationAsrIssue.SERVICE
    }
    is SSLException -> ConversationAsrIssue.SECURE_CONNECTION
    is EOFException, is CharacterCodingException -> ConversationAsrIssue.RESPONSE
    is InterruptedIOException, is TimeoutCancellationException -> ConversationAsrIssue.TIMEOUT
    is IOException -> ConversationAsrIssue.NETWORK
    else -> ConversationAsrIssue.RESPONSE
}

/** One ordered consumer per mic. Each captured clip has at most one upload and one
 * optional local decode. Only the caller can deliver the final text to a chat. */
internal class ConversationAsr(private val clock: () -> Long) {
    private var throttledUntil = 0L
    private var failures = 0
    private var activeUpload: Job? = null

    fun resetFailures() { failures = 0 }

    // Main owns both the ordered consumer and the turn boundary. Cancel only the HTTP
    // child so its slot is free immediately, without restarting the recorder or TTS.
    fun retireTurn() {
        resetFailures()
        activeUpload?.cancel()
    }

    private class PreviewReady : CancellationException()

    // A decode can finish just after sealing the clip. Bound only the first
    // await, never restart the upload or extend its original deadline.
    private suspend fun uploadWithProbe(
        current: () -> Boolean,
        probeMs: Long,
        ready: suspend () -> Boolean,
        upload: suspend () -> String,
    ): String? = supervisorScope {
        val response = async(start = CoroutineStart.UNDISPATCHED) { upload() }
        try {
            withTimeoutOrNull(probeMs) { response.await() }?.let { return@supervisorScope it }
            ensureActive()
            if (response.isCompleted) return@supervisorScope response.await()
            if (!current()) return@supervisorScope null
            val available = try {
                ready()
            } catch (error: Exception) {
                if (error is CancellationException || recognitionIssue(error) == ConversationAsrIssue.DENIED) throw error
                false
            }
            ensureActive()
            if (!current()) return@supervisorScope null
            if (available && !response.isCompleted) response.cancel(PreviewReady())
            // A completion racing the probe, especially a denial, wins. Only
            // our own cancellation means we reached the short relay deadline.
            response.await()
        } catch (_: PreviewReady) {
            ensureActive()
            throw InterruptedIOException()
        } finally {
            response.cancel()
        }
    }

    private suspend fun transcribe(
        current: () -> Boolean,
        timeoutMs: Long,
        confirm: (suspend () -> Boolean)?,
        sponsoredProbeMs: Long?,
        sponsoredReady: (suspend () -> Boolean)?,
        upload: suspend () -> String,
    ) = supervisorScope {
        val call = async(start = CoroutineStart.LAZY) {
            // A pending relay check can overlap speech. Never let a late positive
            // result upload audio from an earlier turn, login or microphone period.
            val available = confirm?.invoke() ?: true
            ensureActive()
            if (!available || !current()) return@async null
            withTimeout(timeoutMs) {
                if (confirm != null && sponsoredProbeMs != null && sponsoredProbeMs in 1 until timeoutMs &&
                    sponsoredReady != null) {
                    uploadWithProbe(current, sponsoredProbeMs, sponsoredReady, upload)?.trim()
                } else upload().trim()
            }
        }
        activeUpload = call
        try {
            call.await()
        } finally {
            activeUpload = null
        }
    }

    fun miss(issue: ConversationAsrIssue, local: ConversationAsrIssue? = null): ConversationAsrResult.Miss {
        failures = (failures + 1).coerceAtMost(2)
        return ConversationAsrResult.Miss(issue, failures, local)
    }

    suspend fun recognize(
        current: () -> Boolean,
        timeoutMs: Long = 9_000L,
        local: (suspend () -> String)? = null,
        onLocal: () -> Unit = {},
        confirm: (suspend () -> Boolean)? = null,
        sponsoredProbeMs: Long? = null,
        // Nonblocking claim of an authorized, nonblank decode of this exact
        // clip. The existing local callback consumes it after checking access.
        sponsoredReady: (suspend () -> Boolean)? = null,
        explicitFallback: HttpFallbackWindow? = null,
        upload: suspend () -> String,
    ): ConversationAsrResult {
        // Only the user's direct HTTP route supplies a window. Unlike DockLiveAsr,
        // chat always attempts its normal upload, even while a preview is eligible.
        val http = explicitFallback?.takeIf { confirm == null }
        var missingAt: Long? = null
        var recovered = false
        try {
            currentCoroutineContext().ensureActive()
            if (!current()) return ConversationAsrResult.Retired
            val issue = if (clock() < throttledUntil) ConversationAsrIssue.RATE_LIMIT else {
                try {
                    val text = transcribe(current, timeoutMs, confirm, sponsoredProbeMs,
                        if (local != null) sponsoredReady else null, upload)
                    currentCoroutineContext().ensureActive()
                    if (!current()) return ConversationAsrResult.Retired
                    when {
                        text == null && local == null -> return ConversationAsrResult.Unavailable
                        text == null -> ConversationAsrIssue.SERVICE
                        text.isBlank() -> ConversationAsrIssue.EMPTY
                        else -> {
                            resetFailures()
                            return ConversationAsrResult.Text(text, local = false)
                        }
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!current()) return ConversationAsrResult.Retired
                    if (error is CancellationException && error !is TimeoutCancellationException) throw error
                    if (http != null && error is SpeechServiceError && error.status == 404) missingAt = clock()
                    val failure = recognitionIssue(error)
                    // The built-in relay owns a session deadline shared with speech
                    // playback. Avoid extending that deadline on every local clip.
                    if (failure == ConversationAsrIssue.RATE_LIMIT && (error as? SpeechServiceError)?.sponsoredLimit == null)
                        throttledUntil = clock() + 5_000L
                    failure
                }
            }
            if (issue == ConversationAsrIssue.DENIED || local == null) return miss(issue)
            if (missingAt == null) http?.clear()
            onLocal()
            val result = recognizeLocal(current, issue, local)
            if (http != null && missingAt != null && result is ConversationAsrResult.Text && result.local) {
                http.recovered404(missingAt)
                recovered = true
            }
            return result
        } finally {
            if (!recovered) http?.clear()
        }
    }

    suspend fun recognizeLocal(
        current: () -> Boolean,
        cloudIssue: ConversationAsrIssue? = null,
        local: suspend () -> String,
    ): ConversationAsrResult {
        currentCoroutineContext().ensureActive()
        if (!current()) return ConversationAsrResult.Retired
        val text = try {
            local().trim()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (!current()) return ConversationAsrResult.Retired
        if (!text.isNullOrEmpty()) {
            resetFailures()
            return ConversationAsrResult.Text(text, local = true)
        }
        val failure = if (text == null) ConversationAsrIssue.LOCAL_ERROR else ConversationAsrIssue.LOCAL_EMPTY
        return if (cloudIssue == null) miss(failure) else miss(cloudIssue, failure)
    }
}
