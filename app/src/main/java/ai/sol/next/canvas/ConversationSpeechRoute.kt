// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.calls.CallVoiceProtocol
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolVoiceEngineMode
import ai.sol.next.voice.singleVoiceUpload
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal enum class SpeechPath { REALTIME, TRANSCRIBE, SPONSORED, DEVICE }

internal fun speechPath(localOnly: Boolean, realtime: Boolean, asr: Boolean, sponsored: Boolean) = when {
    localOnly -> SpeechPath.DEVICE
    realtime -> SpeechPath.REALTIME
    asr -> SpeechPath.TRANSCRIBE
    sponsored -> SpeechPath.SPONSORED
    else -> SpeechPath.DEVICE
}

// A single inherited text model defines the chat response, not the audio transport.
internal fun sharedTextVoice(state: SolCcSwitchStore.CcSwitchState, profile: ProviderProfile?): Boolean {
    if (profile == null || profile.voiceModel.isBlank()) return false
    val sole = SolCcSwitchStore.singleAutoUniversalProfile(state) ?: return false
    return sole.id == profile.id && sole.voiceModel.isBlank() &&
        !MobileRealtimeWire.supports(profile) && DockVoiceRoute.from(profile) == null
}

internal fun offerSponsoredSpeech(
    config: SolRealtimeVoiceConfig,
    state: SolCcSwitchStore.CcSwitchState,
    input: ProviderProfile?,
): Boolean = config.engineMode == SolVoiceEngineMode.AUTO && config.useBuiltInFreeCloudVoice &&
    (input?.voiceModel.isNullOrBlank() || sharedTextVoice(state, input))

internal class SpeechServiceError(
    val status: Int,
    val sponsoredLimit: SponsoredLimit? = null,
) : IOException("Speech service HTTP $status")

/** A successful empty string is different from a damaged response. Coercing non-string
 * JSON values to text can turn a null, number or error envelope into a chat command. */
internal fun conversationTranscript(bytes: ByteArray, limit: Int = 12_000): String {
    val result = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        ?: throw IllegalArgumentException()
    require(result["error"] == null || result["error"] == JsonNull)
    val data = result["data"] as? JsonObject
    val nestedError = data?.get("error")
    require(nestedError == null || nestedError == JsonNull)
    val value = (result["text"] ?: data?.get("text")) as? JsonPrimitive
    require(value != null && value.isString && value.content.length <= limit)
    return SolCloudAsrClient.cleanTranscript(value.content)
}

// The first successful chat response increments requestCount on a shared provider.
// Pin the actual speech endpoint and credentials, not usage counters or catalog data.
// Account, microphone permission and voice-policy revisions are checked separately.
internal fun sameVoiceRoute(initial: ProviderProfile?, current: ProviderProfile?): Boolean {
    if (initial === current) return true
    if (initial == null || current == null) return false
    return initial.id == current.id && initial.kind == current.kind &&
        initial.baseUrl == current.baseUrl && initial.apiKey == current.apiKey &&
        initial.protocol == current.protocol && initial.voiceModel == current.voiceModel &&
        initial.builtInRelay == current.builtInRelay && initial.endpoints == current.endpoints &&
        initial.sourceApp == current.sourceApp && initial.sourceProviderId == current.sourceProviderId
}

internal fun explicitConversationVoice(app: SolNextApp): ProviderProfile? {
    return SolCcSwitchStore.conversationVoiceProfile(app.ccSwitch.state.value)?.takeIf { it.voiceModel.isNotBlank() }
}

internal fun configuredSpeechProfile(config: SolRealtimeVoiceConfig, profile: ProviderProfile?): ProviderProfile? {
    if (config.engineMode == SolVoiceEngineMode.LOCAL_ONLY) return null
    if (config.engineMode == SolVoiceEngineMode.CUSTOM_REALTIME_API && config.customRealtimeConfigured &&
        config.protocol == CallVoiceProtocol.OPENAI_REALTIME) {
        return ProviderProfile("voice-realtime", "Realtime", "openai", baseUrl = config.wsEndpoint,
            apiKey = config.apiKey, voiceModel = config.model, protocol = "openai")
    }
    return profile
}

/** Speech only. No provider key in the APK. An unavailable relay must not receive audio or chat text. */
internal class SponsoredSpeech(private val app: SolNextApp) {
    private val owner = app.auth.account.value?.let { it.uid to it.loggedInAtMs }
    private val base = SolAccountAuthManager.DEFAULT_AUTH_BASE_URL.removeSuffix("/auth") + "/voice/"
    private val limits = SponsoredSpeechLimits(android.os.SystemClock::elapsedRealtime)
    @Volatile private var closed = false
    private fun owned() = !closed && owner != null && app.auth.account.value?.let { it.uid to it.loggedInAtMs } == owner

    @Volatile private var readiness: SpeechReadiness? = null

    fun prepare(scope: kotlinx.coroutines.CoroutineScope, localReady: Boolean) {
        check(readiness == null)
        readiness = SpeechReadiness(scope, localReady, ::available)
    }

    suspend fun confirmed(): Boolean = (readiness?.confirmed() != false) && owned()
    suspend fun confirmAsr(localReady: Boolean): Boolean {
        if (!confirmed()) return false
        // Account denial wins over both a network change and an active cooldown.
        limits.check(SponsoredAction.ASR)
        if (!localReady) return true
        val network = runCatching {
            app.getSystemService(android.net.ConnectivityManager::class.java)
                .activeNetwork != null
        }.getOrDefault(true)
        return network && owned()
    }

    fun permitsLocalRead() = owned() && limits.permitted()
    fun close() { closed = true; readiness?.close() }

    suspend fun available(): Boolean {
        if (!owned() || app.auth.sessionToken().isBlank()) return false
        return try {
            val result = fetch(Request.Builder().url(base + "status").build(), 4096, "application/json")
            JSONObject(result.decodeToString()).optBoolean("available") && owned()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }

    private suspend fun post(
        action: SponsoredAction, limit: Int, type: String, body: () -> RequestBody,
    ): ByteArray {
        if (!confirmed()) throw IOException("Speech service unavailable")
        // Fail before encoding or enqueuing. The caller may use its approved
        // on-device engine for this clip and never requeues the upload.
        limits.check(action)
        val account = checkNotNull(app.auth.account.value)
        check(owned() && account.sessionToken.isNotBlank())
        val request = Request.Builder().url(base + action.path)
            .header("Authorization", "Bearer " + account.sessionToken).post(body()).build().singleVoiceUpload()
        val data = try {
            fetch(request, limit, type, action)
        } catch (error: Exception) {
            // ASR and speech synthesis may overlap. A denial on the other
            // request supersedes a transient failure before local recovery.
            if (error !is CancellationException) limits.checkAuthorization()
            throw error
        }
        check(owned())
        limits.checkAuthorization()
        return data
    }

    suspend fun transcribe(wav: ByteArray): String {
        val data = post(SponsoredAction.ASR, 64 * 1024, "application/json") {
            wav.toRequestBody("audio/wav".toMediaType())
        }
        return conversationTranscript(data, limit = 6000)
    }

    suspend fun read(text: String): ByteArray {
        val wav = post(SponsoredAction.TTS, 16 * 1024 * 1024, "audio/wav") {
            JSONObject().put("text", text).toString().toRequestBody("application/json".toMediaType())
        }
        check(wav.size > 44 && wav.decodeToString(0,4) == "RIFF" && wav.decodeToString(8,12) == "WAVE")
        return wav
    }

    private suspend fun fetch(request: Request, limit: Int, type: String, action: SponsoredAction? = null) =
        suspendCancellableCoroutine<ByteArray> { continuation ->
            val call = connections.forUrl(request.url).newCall(request)
            if (request.method == "GET") call.timeout().timeout(5000, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }
                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) {
                                if (action != null) throw limits.failure(action, it)
                                throw SpeechServiceError(it.code)
                            }
                            require(it.header("Content-Type").orEmpty().substringBefore(';') == type)
                            val source = checkNotNull(it.body).source()
                            require(!source.request(limit.toLong() + 1))
                            source.readByteArray()
                        }
                    })
                }
            })
        }

    companion object {
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(32, TimeUnit.SECONDS).build()
        private val connections = VoiceHttpConnections(http)
    }
}
