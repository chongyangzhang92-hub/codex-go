// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Response

internal enum class SponsoredAction(val path: String) { ASR("asr"), TTS("tts") }
internal enum class SponsoredLimit { DAILY, RATE, BUSY }

/** One signed-in voice session. Only deadlines and known status codes survive a response. */
internal class SponsoredSpeechLimits(
    private val elapsed: () -> Long,
    private val wall: () -> Long = System::currentTimeMillis,
) {
    private data class Hold(val status: Int, val reason: SponsoredLimit, val until: Long)
    private val individual = mutableMapOf<SponsoredAction, Hold>()
    private var shared: Hold? = null
    @Volatile private var denied: Int? = null

    fun permitted() = denied == null

    fun checkAuthorization() {
        denied?.let { throw SpeechServiceError(it) }
    }

    @Synchronized fun check(action: SponsoredAction) {
        checkAuthorization()
        val now = elapsed()
        val hold = individual[action]?.takeIf { now < it.until } ?: shared?.takeIf { now < it.until }
        if (hold != null) throw SpeechServiceError(hold.status, hold.reason)
    }

    fun failure(action: SponsoredAction, response: Response): SpeechServiceError {
        val status = response.code
        if (status == 401 || status == 403) denied = status
        if (status != 429 && status != 503) return SpeechServiceError(status)
        val code = errorCode(response)
        val reason = when {
            status == 429 && code == "daily_limit" -> SponsoredLimit.DAILY
            code == "busy" || code == "provider_busy" -> SponsoredLimit.BUSY
            status == 429 -> SponsoredLimit.RATE
            response.header("Retry-After") != null -> SponsoredLimit.BUSY
            else -> return SpeechServiceError(status)
        }
        val now = elapsed()
        val wait = delayMs(response, reason).coerceAtMost(Long.MAX_VALUE - now)
        val hold = Hold(status, reason, now + wait)
        synchronized(this) {
            // The relay meters RPM and concurrency together. Daily units and
            // upstream service availability belong to the requested operation.
            if (reason == SponsoredLimit.DAILY || status == 503 && code == "provider_busy") {
                if (hold.until > (individual[action]?.until ?: 0L)) individual[action] = hold
            } else if (hold.until > (shared?.until ?: 0L)) shared = hold
        }
        return SpeechServiceError(status, reason)
    }

    private fun delayMs(response: Response, reason: SponsoredLimit): Long {
        val raw = response.header("Retry-After")?.trim()
        if (!raw.isNullOrEmpty() && raw.all { it in '0'..'9' }) {
            return TimeUnit.SECONDS.toMillis(raw.toLongOrNull() ?: Long.MAX_VALUE)
        }
        // A server date avoids relying on the handset's timezone or clock skew.
        val now = response.headers.getDate("Date")?.time ?: wall()
        response.headers.getDate("Retry-After")?.let { return (it.time - now).coerceAtLeast(0L) }
        return when {
            reason == SponsoredLimit.DAILY -> 86_400_000L - Math.floorMod(now, 86_400_000L)
            response.code == 429 -> 60_000L
            else -> 5_000L
        }
    }

    private fun errorCode(response: Response): String? {
        val body = response.body ?: return null
        if (body.contentLength() > 1024L || body.contentType()?.subtype != "json") return null
        return try {
            val source = body.source()
            source.timeout().deadline(250, TimeUnit.MILLISECONDS)
            if (source.request(1025L)) return null
            val json = Json.parseToJsonElement(source.readUtf8()) as? JsonObject
            (json?.get("error") as? JsonPrimitive)?.takeIf { it.isString }?.content
        } catch (_: Exception) {
            null
        }
    }
}
