// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.superapp.managedVoice
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolVoiceEngineMode
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import android.widget.Toast
import ai.sol.next.skydive.SkydiveControlStatus
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID

internal fun mobileChatPath(value: String) =
    value.takeIf { it == "/" || it.matches(Regex("/thread/[A-Za-z0-9_-]{1,160}")) }.orEmpty()

/** One microphone session, one renderer, one chat. Wait for a matching user bubble
 * and final reply before enabling playback. Never retry a possibly submitted turn. */
internal class CodexConversationVoice(
    private val app: SolNextApp,
    private val scope: CoroutineScope,
    private val valid: () -> Boolean,
    private val post: (JSONObject) -> Unit,
    private val languageProvider: () -> SolLanguage,
    private val offerRetry: (String) -> Unit,
) {
    enum class Phase { IDLE, PREPARE, LISTEN, WAIT, READ, DESKTOP }
    var phase by mutableStateOf(Phase.IDLE)
        private set
    val active get() = phase != Phase.IDLE
    var line by mutableStateOf("")
        private set
    private var lineLocalizedPair by mutableStateOf<Pair<String, String>?>(null)
    private var mic: MobileLiveTalk? = null
    private var micId = ""
    var conversationId = ""
        private set
    private var timer: Job? = null
    private var prefixJob: Job? = null
    private var id = ""
    private var path = ""
    private var current = ""
    private var profile = explicitConversationVoice(app)
    private var config = app.realtimeVoicePrefs.state.value
    private var engine: SolSenseVoiceOnDeviceEngine? = null
    private var route = SpeechPath.DEVICE
    private var relay: SponsoredSpeech? = null
    private var lastMeterAt = 0L
    private var reply = SpokenReply()
    private var acceptProgress = false
    private var haltPending = false
    private val correction = VoiceCorrection()
    var keyboardEditing by mutableStateOf(false)
    var reading by mutableStateOf(false)
        private set
    var muted by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set
    private fun trace(event: String) {
        if (android.util.Log.isLoggable("SolVoiceFlow", android.util.Log.VERBOSE))
            android.util.Log.v("SolVoiceFlow", event)
    }
    private fun currentLanguage(): SolLanguage = languageProvider()
    private fun ok() = active && valid() && config == app.realtimeVoicePrefs.state.value && sameVoiceRoute(profile, explicitConversationVoice(app))
    private fun tr(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(currentLanguage(), zh, en)
    private fun setLocalizedLine(zh: String, en: String) {
        lineLocalizedPair = zh to en
        line = tr(zh, en)
    }
    private fun setRawLine(text: String) {
        notice = ""
        lineLocalizedPair = null
        line = text
    }
    fun displayLine(lang: SolLanguage = currentLanguage()): String =
        lineLocalizedPair?.let { (zh, en) -> SolZeroBlindspotLocalizer.tr(lang, zh, en) } ?: line

    private var micGrantPending = false
    fun startDesktop(target: String) {
        if (active || !valid() || target == "/" || mobileChatPath(target).isEmpty()) return
        config = app.realtimeVoicePrefs.state.value
        if (config.engineMode == SolVoiceEngineMode.LOCAL_ONLY) return
        profile = explicitConversationVoice(app)
        current = target
        path = target
        val token = UUID.randomUUID().toString()
        id = token
        phase = Phase.DESKTOP
        setLocalizedLine("正在请求桌面版语音…", "Requesting desktop voice…")
        micGrantPending = true
        timer = scope.launch {
            delay(15_000)
            if (token == id && micGrantPending) return@launch desktopUnavailable()
            delay(585_000)
            if (token == id) stop()
        }
        post(JSONObject().put("type","official-voice-open").put("path",target).put("id",token))
    }

    fun acceptDesktopMic(visiblePath: String): Boolean {
        if (!micGrantPending || phase != Phase.DESKTOP || current != visiblePath || !ok()) return false
        micGrantPending = false
        return true
    }

    fun desktopEvent(event: JSONObject) {
        if (phase != Phase.DESKTOP || event.optString("id") != id) return
        if (event.optString("type") == "official-voice-mic") {
            if (micGrantPending || !ok()) stop()
            else setLocalizedLine("麦克风已开启", "Microphone on")
        } else if (event.optBoolean("unavailable")) desktopUnavailable() else stop()
    }

    private fun desktopUnavailable() = stop(tr("此账号或设备暂时无法启动桌面语音，可使用当前对话语音",
        "Desktop voice unavailable for this account or device. Try voice in this chat."))

    fun start(target: String) {
        if (active || mobileChatPath(target).isEmpty() || !valid()) return
        path = target
        current = target
        profile = explicitConversationVoice(app)
        config = app.realtimeVoicePrefs.state.value
        conversationId = UUID.randomUUID().toString()
        phase = Phase.PREPARE
        val client = SponsoredSpeech(app)
        val input = configuredSpeechProfile(config, profile)
        timer = scope.launch {
            if (config.engineMode == SolVoiceEngineMode.CUSTOM_REALTIME_API &&
                (!config.customRealtimeConfigured || config.protocol != ai.sol.next.calls.CallVoiceProtocol.OPENAI_REALTIME)) {
                stop(tr("请配置 OpenAI 兼容实时语音，或选择本地语音", "Set up an OpenAI-compatible realtime model or use on-device voice."))
                return@launch
            }
            val realtime = MobileRealtimeWire.supports(input)
            val asr = app.managedVoice("transcription") != null || DockVoiceRoute.from(input)?.recognizes == true
            if (!realtime && !asr && !input?.voiceModel.isNullOrBlank() && DockVoiceRoute.from(input) == null &&
                !sharedTextVoice(app.ccSwitch.state.value, input)) {
                stop(tr("当前语音模型不支持实时转写，请更换模型", "Choose a supported realtime or transcription model."))
                return@launch
            }
            val offered = !realtime && !asr && offerSponsoredSpeech(config, app.ccSwitch.state.value, input)
            // A verified offline reader can start immediately when the default relay has no route.
            // An explicit LAN, local, realtime or paid profile never goes through this probe.
            val localReady = if (offered || (!realtime && !asr)) withContext(Dispatchers.IO) {
                SolSenseVoiceModelManager.isReady(app)
            } else false
            val online = !localReady || runCatching {
                val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
                cm.getNetworkCapabilities(cm.activeNetwork)
                    ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            }.getOrDefault(true)
            if (!ok()) return@launch
            // When Android's own offline recognizer is the only alternative
            // it must own capture from the start. In the other cases record
            // locally while checking availability, with uploads gated by it.
            val probeWhileListening = offered && online && (localReady ||
                app.auth.sessionToken().isNotBlank() && !ai.sol.next.assist.SpokenRecognizer(app).localAvailable())
            val sponsored = when {
                !offered || !online -> false
                probeWhileListening -> {
                    client.prepare(scope, localReady)
                    true
                }
                else -> client.available()
            }
            if (!ok()) { stop(); return@launch }
            route = speechPath(config.engineMode == SolVoiceEngineMode.LOCAL_ONLY, realtime, asr, sponsored)
            relay = client.takeIf { route == SpeechPath.SPONSORED }
            if (route == SpeechPath.DEVICE || route == SpeechPath.SPONSORED) {
                val ready = localReady
                if (!ok()) { stop(); return@launch }
                if (ready) engine = SolSenseVoiceOnDeviceEngine(app)
                if (offered && !sponsored && !ready && !ai.sol.next.assist.SpokenRecognizer(app).localAvailable()) {
                    if (app.auth.sessionToken().isBlank()) {
                        stop(tr("请重新登录以使用实时语音", "Sign in again to use voice."))
                    } else {
                        stop()
                        offerRetry(target)
                    }
                    return@launch
                }
            }
            listen()
            if (probeWhileListening && !localReady && relay === client && !client.confirmed() &&
                relay === client && phase == Phase.LISTEN && ok()) {
                // No verified decoder can consume the buffered audio. Never
                // dispatch it later, including after a login or route change.
                stop()
                offerRetry(target)
            }
        }
    }

    fun navigated(target: String) {
        if (!active || current == target) return
        if (phase == Phase.WAIT && current == "/" && path == "/" && mobileChatPath(target).isNotEmpty()) {
            current = target // The first user turn can create a new thread. Require the renderer to bind it.
        } else stop()
    }

    private fun listen() {
        if (!ok()) return stop()
        phase = Phase.LISTEN
        when (route) {
            SpeechPath.SPONSORED -> setLocalizedLine("请直接开口说话", "Speak now")
            SpeechPath.DEVICE -> if (engine != null) setLocalizedLine("SenseVoice · 离线", "SenseVoice · Offline") else setLocalizedLine("系统离线语音", "On-device speech")
            else -> setRawLine(app.managedVoice("transcription")?.model?.displayName
                ?: configuredSpeechProfile(config, profile)?.voiceModel.orEmpty())
        }
        val token = UUID.randomUUID().toString()
        micId = token
        fun listening() = micId == token && ok()
        val talk = MobileLiveTalk(app, profile, phoneApproved = true,
            valid = ::listening, continuousChat = true,
            awaitingReply = { listening() && phase == Phase.WAIT },
            onInfo = {
                if (listening() && phase == Phase.LISTEN && !muted) {
                    setRawLine(it.take(100))
                    if (!it.startsWith("正在听") && !it.startsWith("正在识别") && it != "实时语音已连接")
                        notice = line
                }
            },
            onMissedSpeech = {
                if (listening() && phase == Phase.LISTEN && !muted) {
                    setLocalizedLine("没听清，请再说一遍", "I didn’t catch that. Please speak again.")
                    notice = line
                }
            },
            onPartial = { partial ->
                // MobileLiveTalk filters speaker feedback before this callback.
                if (listening() && !muted) {
                    if (phase == Phase.READ) resume() else if (phase == Phase.WAIT) discardPrefix()
                    setRawLine(partial.take(100))
                }
            },
            onText = { transcript ->
                if (listening() && !muted) submit(transcript)
            },
            onFollowUpSkipped = { duplicate ->
                if (listening() && !muted) notice = if (duplicate)
                    tr("听到了重复的语音，已保留第一次请求", "Repeated audio detected. Kept the first request.")
                else tr("上一轮已结束，补充内容未发送。请说出完整要求",
                    "The turn ended. Your change wasn’t sent. Please say the full request.")
            },
            onEnd = { reason -> if (micId == token) {
                stop(if (reason.isBlank()) "" else tr(reason, "Voice session ended. Check your voice settings."))
            } },
            chatPath = route, chatProfile = configuredSpeechProfile(config, profile),
            sponsored = relay, localEngine = engine,
            onLevels = { bars ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (listening() && bars.isNotEmpty() && now - lastMeterAt >= 80) {
                    lastMeterAt = now
                    val volume = bars.maxOrNull()?.coerceIn(0f,1f)?.toDouble() ?: 0.0
                    post(JSONObject().put("type","chat-level").put("levels",JSONObject()
                        .put("low",bars.first().toDouble()).put("mid",bars[bars.size / 2].toDouble())
                        .put("high",bars.last().toDouble()).put("overall",volume).put("codexScaleLevel",volume)))
                }
            },
        )
        mic = talk
        talk.start()
    }

    fun toggleMute(): Boolean {
        if (!ok() || mic?.setMicrophoneMuted(!muted) != true) return false
        muted = !muted
        notice = ""
        if (phase == Phase.LISTEN) {
            if (muted) setLocalizedLine("麦克风已静音", "Microphone muted")
            else setLocalizedLine("请继续说", "Listening")
        }
        return true
    }
    fun submit(raw: String, typed: Boolean = false): Boolean {
        val transcript = raw.trim()
        if (!ok() || transcript.isBlank() || transcript.length > 6000 ||
            phase !in listOf(Phase.LISTEN, Phase.READ, Phase.WAIT) || haltPending) return false
        if (MobileVoiceRules.isEndVoiceCommand(transcript, currentLanguage())) {
            stop(tr("已结束语音", "Voice session ended"))
            return true
        }
        val halt = MobileVoiceRules.parse(transcript, currentLanguage()) == MobileUtterance.STOP
        if (phase == Phase.READ) resume()
        if (typed) mic?.finishChatTurn()
        setRawLine(transcript)
        if (phase == Phase.WAIT) {
            // Corrections belong only to this live turn. A turn already spoken in
            // part must not be played from the beginning when its reply changes.
            discardPrefix()
            haltPending = halt
            val request = UUID.randomUUID().toString()
            correction.submitted(request)
            post(JSONObject().put("type","chat-voice-steer").put("id",id)
                .put("request",request)
                .put("path",path).put("text",transcript).put("halt",halt))
        } else if (!halt) {
            phase = Phase.WAIT
            val turn = UUID.randomUUID().toString()
            id = turn
            correction.reset()
            reply = SpokenReply()
            // Keep metered TTS as one request and respect the chosen voice profile.
            acceptProgress = app.managedVoice("speech") == null &&
                (config.engineMode == SolVoiceEngineMode.LOCAL_ONLY || DockVoiceRoute.from(profile)?.recognizes != false)
            timer?.cancel()
            timer = scope.launch {
                delay(185_000)
                if (turn == id && phase == Phase.WAIT) failed()
            }
            trace("chat_submit typed=$typed")
            val message = JSONObject().put("type","chat-voice-send").put("id",turn)
                .put("path",path).put("text",transcript)
            if (android.util.Log.isLoggable("SolVoiceFlow", android.util.Log.VERBOSE)) message.put("timing", true)
            post(message)
        } else setLocalizedLine("已停止朗读，正在听", "Listening")
        return true
    }

    private fun stopWaitingForPrefix() {
        prefixJob?.cancel()
        prefixJob = null
    }

    /** Do not claim an unplayed first clause while the user is speaking.
     * If the provider pauses mid-stream, resume without needing another event. */
    private fun playProgress() {
        val talk = mic ?: return
        val queue = reply
        if (prefixJob?.isActive == true) return
        if (queue.hasSpoken || !talk.deferFirstPrefix()) return playReady()
        val token = id
        prefixJob = scope.launch {
            do {
                delay(40L)
                if (token != id || queue !== reply || mic !== talk || phase != Phase.WAIT ||
                    !acceptProgress || haltPending || path != current || !ok()) return@launch
            } while (talk.deferFirstPrefix())
            prefixJob = null
            playReady()
        }
    }

    private fun discardPrefix() {
        stopWaitingForPrefix()
        acceptProgress = false
        if (reading || reply.hasSpoken) {
            reply.cancel()
            mic?.interrupt()
            reading = false
        }
    }

    fun stopTask() {
        when (phase) {
            Phase.READ -> {
                resume()
                mic?.finishChatTurn()
            }
            Phase.WAIT -> submit("停止", typed = true)
            else -> stop()
        }
    }

    fun receive(event: JSONObject, visiblePath: String) {
        if (phase != Phase.WAIT || event.optString("id") != id) return
        val target = mobileChatPath(event.optString("path"))
        if (event.optString("type") == "chat-voice-progress") {
            if (acceptProgress && !haltPending && target.isNotEmpty() && target == visiblePath &&
                path == current && target == path && ok()) {
                val prefix = (event.opt("text") as? String)?.trimStart() ?: return
                if (prefix.length in 1..3500 && reply.update(prefix, final = false)) playProgress()
                else if (reply.stopped) discardPrefix()
            }
            return
        }
        if (target.isEmpty() || target != visiblePath || !ok()) return stop()
        if (event.optString("type") == "chat-voice-bound") {
            if (path != "/" || target == "/" || target != current) return stop()
            path = target
            return
        }
        if (target != path || target != current) return stop()
        if (event.optString("type") == "chat-voice-steered") {
            val request = event.optString("request")
            if (!correction.acknowledge(request, event.optBoolean("accepted") && !event.optBoolean("halt"))) return
            if (!event.optBoolean("accepted")) return failed()
            if (event.optBoolean("halt")) {
                haltPending = false
                discardPrefix()
                mic?.finishChatTurn()
                timer?.cancel()
                id = ""
                phase = Phase.LISTEN
                setLocalizedLine("已请求停止，请核对操作进度", "Stop requested. Check progress in chat.")
            } else setLocalizedLine("已补充 · 可以继续说", "Updated · Still listening")
            return
        }
        if (event.optString("type") != "chat-voice-result") return
        event.optJSONObject("timing")?.let { timing ->
            trace("chat_renderer " + listOf("click", "clicked", "started", "answer", "ended", "visible", "settled", "confirmed").joinToString(" ") {
                "$it=${timing.optInt(it, -1).coerceIn(-1,180000)}"
            })
        }
        timer?.cancel()
        val text = (event.opt("text") as? String)?.trim()?.take(3500).orEmpty()
        if (text.isEmpty()) return failed()
        val talk = mic ?: return stop()
        stopWaitingForPrefix()
        val ongoing = talk.finishChatTurn(allowLiveSpeech = !muted && !haltPending &&
            !reply.hasSpoken && !reply.stopped && !correction.hasRequest)
        phase = Phase.READ
        setRawLine(text)
        if (haltPending) reply.cancel()
        else if (correction.canRestart(event.optString("steerRequest"))) reply = SpokenReply()
        else if (correction.requiresMatch) reply.cancel()
        haltPending = false
        reply.update(text, final = true)
        if (ongoing == null) return playReady()
        val original = reply
        scope.launch {
            talk.awaitSpeech(ongoing)
            if (phase == Phase.READ && original === reply && mic === talk) playReady()
        }
    }

    private fun playReady() {
        if (!ok()) return stop()
        val queue = reply
        if (queue.playing) return
        val piece = queue.poll()
        if (piece == null) {
            reading = false
            if (phase == Phase.READ) {
                resume()
                if (queue.unsuccessful) {
                    setLocalizedLine("朗读已停止，完整回复保留在对话里", "Playback stopped. See the full reply in chat.")
                    notice = line
                }
            }
            return
        }
        val token = id
        val talk = mic ?: return stop()
        reading = true
        trace("chat_read final=${queue.finished}")
        talk.speak(piece) { success ->
            if (token == id && reply === queue && queue.playing &&
                (phase == Phase.WAIT || phase == Phase.READ)) {
                queue.completed(success)
                playReady()
            }
        }
    }

    fun resume() {
        if (phase != Phase.READ) return
        id = ""
        phase = Phase.LISTEN
        reply.cancel()
        reading = false
        mic?.interrupt()
        setLocalizedLine("请继续说", "Listening")
    }

    private fun failed() {
        ai.sol.next.kernel.MobileDiagnostics.record(app, app.auth.account.value?.uid, "voice_error")
        // A missing result is a turn failure, not a revoked microphone grant.
        // Retire the generation so late ASR or a late renderer result cannot
        // submit anything into the next turn. Never replay an uncertain send.
        if (phase != Phase.WAIT || current != path || mic == null || !ok()) return stop()
        timer?.cancel()
        timer = null
        haltPending = false
        discardPrefix()
        mic?.finishChatTurn()
        id = ""
        phase = Phase.LISTEN
        setLocalizedLine("请核对对话和草稿，未重发。正在听", "Check the chat and draft. Nothing resent. Listening.")
    }
    fun stop(reason: String = "") {
        stopWaitingForPrefix()
        if (phase == Phase.DESKTOP) post(JSONObject().put("type","official-voice-close").put("id",id))
        micGrantPending = false
        reply.cancel()
        correction.reset()
        haltPending = false
        keyboardEditing = false
        muted = false
        reading = false
        acceptProgress = false
        notice = ""
        id = ""
        phase = Phase.IDLE
        timer?.cancel()
        val previousMic = mic
        previousMic?.close()
        micId = ""
        conversationId = ""
        relay?.close()
        relay = null
        engine?.let { old ->
            app.appScope.launch(Dispatchers.IO) {
                previousMic?.awaitRelease()
                runCatching { old.close() }
            }
        }
        engine = null
        timer = null
        mic = null
        path = ""
        current = ""
        lineLocalizedPair = null
        line = ""
        if (reason.isNotBlank()) Toast.makeText(app, reason, Toast.LENGTH_SHORT).show()
    }
}

// Keep callback types and Compose slots stable across PREPARE -> LISTEN.
// Optional bound method references can otherwise share a slot with a plain
// lambda after a skipped composition on a slow microphone start.
private class ConversationActions(voice: CodexConversationVoice) {
    val stop: () -> Unit = { voice.stopTask() }
    val end: () -> Unit = { voice.stop() }
    val mute: () -> Boolean = { voice.toggleMute() }
    val send: (String) -> Boolean = { voice.submit(it, typed = true) }
    val editing: (Boolean) -> Unit = { voice.keyboardEditing = it }
}

@Composable
internal fun ConversationVoiceBar(voice: CodexConversationVoice, dark: Boolean) {
    val preparing = voice.phase == CodexConversationVoice.Phase.PREPARE
    val desktop = voice.phase == CodexConversationVoice.Phase.DESKTOP
    val live = !preparing && !desktop && voice.active
    val shownLine = voice.displayLine(LocalSolLanguage.current)
    val state = when {
        preparing -> SkydiveControlStatus.STARTING
        voice.reading -> SkydiveControlStatus.SPEAKING
        voice.phase == CodexConversationVoice.Phase.WAIT -> SkydiveControlStatus.ACTING
        voice.muted -> SkydiveControlStatus.MUTED
        else -> SkydiveControlStatus.LISTENING
    }
    val actions = remember(voice) { ConversationActions(voice) }
    key(voice.conversationId) {
        LiveVoiceControls(
            status = state,
            dark = dark,
            muted = voice.muted,
            caption = if (desktop) solTr("Codex 桌面语音", "Codex desktop voice") else shownLine,
            notice = voice.notice,
            onStop = actions.stop,
            onEnd = actions.end,
            onMute = if (live) actions.mute else null,
            onSend = if (live) actions.send else null,
            onEditing = actions.editing,
        )
    }
}
