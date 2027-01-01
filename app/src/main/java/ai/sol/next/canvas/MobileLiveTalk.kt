// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.assist.SpokenRecognizer
import ai.sol.next.canvas.MobileRealtimeWire.Event
import ai.sol.next.os.SolVoiceBars
import ai.sol.next.os.SolVoiceSpectrum
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.superapp.transcribeAudio
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolFreeCloudVoice
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
import ai.sol.next.voice.SolVoiceEngineMode
import ai.sol.next.voice.SpeechFallbackWarmup
import ai.sol.next.voice.encodePcm16ToWav
import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.PowerManager
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/** Active voice recognition backend chosen for a virtual-screen voice session. */
internal enum class MobileVoiceBackend {
    REALTIME_WS,
    CLOUD_ASR,
    LOCAL_SENSEVOICE,
    SYSTEM_SPEECH,
}

/** User-started continuous chat and floating Skydive remain bound to their
 * controls, login, target and microphone grant. Other voice tools have a deadline. */
internal class MobileVoiceTimeout(private val started: Long) {
    private var lastHeard = started
    fun activity(now: Long) { lastHeard = now }
    fun expired(now: Long, awaitingReply: Boolean = false, foregroundChat: Boolean = false,
                dockSkydive: Boolean = false): Boolean {
        if (foregroundChat || dockSkydive) return false
        if (awaitingReply) activity(now)
        return now - lastHeard >= 60_000L || now - started >= 600_000L
    }
}

internal inline fun MobileVoiceGate.pinUtterance(
    previous: MobilePlaybackGuard.Capture?,
    capture: () -> MobilePlaybackGuard.Capture,
): MobilePlaybackGuard.Capture? = if (hasCandidate) previous ?: capture() else null

/** The initial utterance and its corrections share a generation until the reply
 * or stop arrives. A transcript from an older generation cannot start a new chat
 * turn, interrupt fresh playback or update the new turn's caption. */
internal class MobileChatUtterances {
    @Volatile var generation = 0L
        private set
    fun finishTurn() { generation++ }
    fun current(stamp: Long?) = stamp == generation

    // Duplicate finals from the same utterance may arrive in quick succession.
    // A new reply boundary makes even the same short utterance a new request.
    private var deliveredAt = 0L
    private var deliveredGeneration = -1L
    private var lastText: String? = null
    private var lastEnvelope: UtteranceEnvelope? = null
    val hasDelivered get() = lastText != null
    fun sameAsLast(text: String) = lastText?.let {
        MobileVoiceRules.normalize(text).filter { c -> c.isLetterOrDigit() } ==
            MobileVoiceRules.normalize(it).filter { c -> c.isLetterOrDigit() }
    } == true
    // The recorder can lose a few frames of an otherwise identical replay.
    // This second check is only for speech already in progress at the reply
    // boundary. A fresh onset can intentionally repeat even the exact words.
    // Preserve signs, amounts, names and punctuation inside the sentence.
    fun repeatedAcrossReply(text: String, continued: Boolean): Boolean {
        if (!continued || deliveredGeneration != generation - 1L) return false
        val previous = lastText ?: return false
        fun phrase(raw: String) = raw.trim().trimEnd('。', '.', '！', '!', '？', '?').trimEnd()
        val value = phrase(text)
        return value.any(Char::isLetterOrDigit) && value == phrase(previous)
    }

    fun crossesLastReply(continued: Boolean) =
        continued && lastEnvelope != null && deliveredGeneration == generation - 1L

    fun replayReference(continued: Boolean): UtteranceEnvelope? =
        lastEnvelope?.takeIf { deliveredGeneration == generation || crossesLastReply(continued) }
    fun accept(text: String, now: Long, envelope: UtteranceEnvelope? = null): Boolean {
        if (deliveredGeneration == generation && now - deliveredAt < 1200 && lastText == text) return false
        lastText = text
        lastEnvelope = envelope
        deliveredAt = now
        deliveredGeneration = generation
        return true
    }

    // MobileRealtimeWire delivers finals in capture order, including empty ones.
    private class Entry(val stamp: Long, val capture: MobilePlaybackGuard.Capture?)
    private val wire = ArrayDeque<Entry>()
    private var open = false
    fun started(onset: Long = generation, capture: MobilePlaybackGuard.Capture? = null) {
        wire.addLast(Entry(onset, capture))
        open = true
    }
    fun ended() {
        if (!open) wire.addLast(Entry(-1L, null)) // No trustworthy onset for this utterance.
        open = false
    }
    fun latest() = wire.lastOrNull()?.stamp
    fun latestCapture() = wire.lastOrNull()?.capture
    fun firstCapture() = wire.firstOrNull()?.capture
    fun completed(): Long? {
        val stamp = wire.removeFirstOrNull()?.stamp
        if (wire.isEmpty()) open = false
        return stamp
    }
}

/** A chat accepts one utterance, then waits for a reply. Only an empty
 * transcription reopens the mic in that turn. Continuous screen control can
 * buffer corrections, but pauses capture before the bounded queue overflows. */
internal class MobileVoiceClips(singleTurn: Boolean, capacity: Int) {
    val audio = Channel<ByteArray>(if (singleTurn) Channel.RENDEZVOUS else capacity)
    private val retry = if (singleTurn) Channel<Unit>(Channel.RENDEZVOUS) else null

    suspend fun submit(bytes: ByteArray, pause: () -> Unit, resume: () -> Unit) {
        if (retry == null && audio.trySend(bytes).isSuccess) return
        pause()
        audio.send(bytes)
        retry?.receive()
        currentCoroutineContext().ensureActive()
        resume()
    }

    suspend fun missed() { retry?.send(Unit) }
}

/** A user-initiated, foreground conversation. Main thread owns all state and delivery.
 * Never reuse a connection, an audio buffer or a callback across sessions. */
internal class MobileLiveTalk(
    private val app:SolNextApp,
    private val profile:ProviderProfile?,
    private val phoneApproved:Boolean,
    private val valid:()->Boolean,
    private val onInfo:(String)->Unit,
    private val onText:(String)->Unit,
    private val onEnd:(String)->Unit,
    private val onAnswer:(String)->Unit = {},
    private val onBeginning:()->Unit = {},
    private val onLevels:(List<Float>)->Unit = {},
    private val chatPath: SpeechPath? = null,
    private val chatProfile: ProviderProfile? = null,
    private val sponsored: SponsoredSpeech? = null,
    private val localEngine: SolSenseVoiceOnDeviceEngine? = null,
    private val onMissedSpeech: () -> Unit = {},
    private val continuousChat: Boolean = false,
    private val onPartial: ((String) -> Unit)? = null,
    private val awaitingReply: () -> Boolean = { false },
    private val dockTask: Boolean = false,
    private val onFollowUpSkipped: (duplicate: Boolean) -> Unit = {},
) {
    companion object {
        private var active:MobileLiveTalk? = null
        fun busy() = active != null
        fun usesPhone(p:ProviderProfile?) = !MobileRealtimeWire.supports(p) && DockVoiceRoute.from(p)?.recognizes != true

        /** Pure backend selection prioritizing explicit user config, then offline SenseVoice, then system ASR. */
        internal fun selectBackend(
            hasRealtime: Boolean,
            hasCloudAsr: Boolean,
            hasSenseVoice: Boolean,
            hasSystemSpeech: Boolean,
            phoneApproved: Boolean,
            localOnly: Boolean = false,
            hasOnDeviceSpeech: Boolean = false,
        ): MobileVoiceBackend? = when {
            localOnly && hasSenseVoice -> MobileVoiceBackend.LOCAL_SENSEVOICE
            localOnly && hasOnDeviceSpeech -> MobileVoiceBackend.SYSTEM_SPEECH
            localOnly -> null
            hasRealtime -> MobileVoiceBackend.REALTIME_WS
            hasCloudAsr -> MobileVoiceBackend.CLOUD_ASR
            phoneApproved && hasSenseVoice -> MobileVoiceBackend.LOCAL_SENSEVOICE
            phoneApproved && hasSystemSpeech -> MobileVoiceBackend.SYSTEM_SPEECH
            else -> null
        }

        internal fun resolveBackend(
            app: SolNextApp,
            profile: ProviderProfile?,
            phoneApproved: Boolean = usesPhone(profile),
        ): MobileVoiceBackend? {
            val localOnly = app.realtimeVoicePrefs.state.value.engineMode == SolVoiceEngineMode.LOCAL_ONLY
            val recognizer = SpokenRecognizer(app)
            val hasRealtime = !localOnly && profile != null && MobileRealtimeWire.supports(profile)
            val hasCloudAsr = !localOnly && DockVoiceRoute.from(profile)?.recognizes == true
            val hasSenseVoice = SolSenseVoiceModelManager.isReady(app)
            val hasSystemSpeech = !localOnly && recognizer.hasUsableSystemService()
            return selectBackend(hasRealtime, hasCloudAsr, hasSenseVoice, hasSystemSpeech, phoneApproved,
                localOnly, localOnly && recognizer.localAvailable())
        }

        internal fun pcm16LeToShortArray(pcm: ByteArray, offset: Int = 0): ShortArray {
            require(offset in 0..pcm.size)
            val count = (pcm.size - offset) / 2
            val out = ShortArray(count)
            for (i in 0 until count) {
                val lo = pcm[offset + i * 2].toInt() and 0xFF
                val hi = pcm[offset + i * 2 + 1].toInt() shl 8
                out[i] = (lo or hi).toShort()
            }
            return out
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val policy = MobileVoicePolicy(app)
    private val recognizer = SpokenRecognizer(app)
    private val speaker = MobileDockVoice(app, sponsored = if (policy.localOnly) null else sponsored, onlyDevice = policy.localOnly, offlineReader = chatPath != null)
    private val voiceBars = SolVoiceBars()
    private var senseVoice: SolSenseVoiceOnDeviceEngine? = null
    private var wire:MobileRealtimeWire?=null
    private var mic:DockMic?=null
    private val account=app.auth.account.value?.let { it.uid to it.loggedInAtMs }
    private val power=app.getSystemService(PowerManager::class.java)
    private val keys=app.getSystemService(KeyguardManager::class.java)
    private val playback = MobilePlaybackGuard()
    private val playing get() = playback.playing
    private lateinit var timeout: MobileVoiceTimeout
    private val chat = if (continuousChat && chatPath != null) MobileChatUtterances() else null
    private val chatAsr = ConversationAsr(::now)
    private val fallbackWarmup = SpeechFallbackWarmup()
    private val chatCapture = ConversationCapture()
    private var canPauseCapture = false
    private val wireTurns = chat ?: MobileChatUtterances()
    private fun captureOnset() = playback.capture(chat?.generation, now())
    private val openSpeech = OpenChatSpeech()

    fun finishChatTurn(allowLiveSpeech: Boolean = false): Deferred<Boolean>? {
        val waiting = if (allowLiveSpeech && !playing && chat != null) {
            openSpeech.onAnswer(chat.generation, now())
        } else {
            openSpeech.clear()
            null
        }
        chat?.finishTurn()
        chatAsr.retireTurn()
        return waiting
    }

    fun deferFirstPrefix(): Boolean = chat?.let { openSpeech.deferPrefix(it.generation, now()) } == true

    suspend fun awaitSpeech(waiting: Deferred<Boolean>) {
        val continued = withTimeoutOrNull(450L) { waiting.await() }
        if (continued == null) openSpeech.clear()
        traceChat { "continued_speech=${continued == true}" }
        // The same recorder and ASR timeouts still apply. Only accepted text can
        // move the conversation on. Every decoder exit releases the old answer.
        if (continued == true) openSpeech.recognition(waiting)?.await()
    }
    /** Main thread. The foreground mic owner remains bound while sampling is paused.
     * A streaming socket or system recognizer cannot retract audio already submitted. */
    fun setMicrophoneMuted(muted: Boolean): Boolean {
        if (!canPauseCapture || chat == null || !usable() || mic == null || activeMic !== mic) return false
        if (chatCapture.period.value.muted != muted) {
            if (muted) openSpeech.clear()
            chatCapture.setMuted(muted)
            chatAsr.resetFailures()
            if (muted) onLevels(List(SolVoiceSpectrum.BANDS) { 0f })
            traceChat { "mic_muted=$muted" }
        }
        return true
    }
    private inline fun traceChat(event: () -> String) {
        if (chat != null && Log.isLoggable("SolVoiceFlow", Log.VERBOSE)) Log.v("SolVoiceFlow", event())
    }
    private var silentTurns=0
    private var watchdog:Job?=null
    private val ready = CompletableDeferred<Unit>()
    @Volatile private var closed=false
    val streaming get() = wire != null && ready.isCompleted && !closed
    private fun now()=SystemClock.elapsedRealtime()
    private fun activeLanguage() = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
    private fun usable() = !closed && active===this && account!=null && policy.current() && valid() &&
        app.auth.account.value?.let { it.uid to it.loggedInAtMs }==account &&
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED &&
        power?.isInteractive==true && keys?.isKeyguardLocked==false &&
        sameVoiceRoute(profile, if (chatPath != null) explicitConversationVoice(app) else app.ccSwitch.explicitModuleProfile("voice"))

    fun start() {
        if (closed) return
        if (active!=null || activeMic!=null || (!dockTask && DockSkydiveVoice.reserved()) ||
            ai.sol.next.skydive.SolOfficialSkydiveService.state.value.canStop ||
            ai.sol.next.skydive.SolUniversalSkydiveService.state.value.active)
            return finish("麦克风正在使用，请先结束另一段语音")
        active=this
        if (!usable()) return finish("当前屏幕、语音配置或权限已变化")
        if (continuousChat) speaker.warmReader()
        timeout = MobileVoiceTimeout(now())
        scope.launch {
            policy.awaitChange()
            finish(MobileDockVoice.SETTINGS_CHANGED)
        }
        scope.launch {
            app.auth.account.first { it?.uid != account?.first || it?.loggedInAtMs != account?.second }
            finish("")
        }
        scope.launch {
            while (isActive) {
                delay(250)
                if (!usable()) return@launch finish("已结束语音")
                if (timeout.expired(now(), playing || awaitingReply(), foregroundChat = chat != null, dockSkydive = dockTask))
                    return@launch finish("本次语音已结束，任务保留")
            }
        }
        val rtVoice = app.realtimeVoicePrefs.state.value
        val localOnly = policy.localOnly
        val inputProfile = if (chatPath == null) profile else chatProfile
        val route = if (localOnly) null else DockVoiceRoute.from(inputProfile)?.takeIf { it.recognizes }
        val localSenseVoice = SolSenseVoiceModelManager.isReady(app)
        val freeCloud = chatPath == null && !localOnly && rtVoice.useBuiltInFreeCloudVoice && !SolFreeCloudVoice.isAsrCoolingDown()
        when {
            localOnly && localSenseVoice -> scope.launch { record(null, null, useSenseVoice = true) }
            localOnly -> phoneTurn()
            policy.transcription != null -> scope.launch { record(null, null) }
            inputProfile!=null && MobileRealtimeWire.supports(inputProfile) -> {
                onInfo("正在连接实时语音…")
                val socket=MobileRealtimeWire(transcriptionOnly = chatPath != null) { e ->
                    val captured = if (e === Event.Started) captureOnset() else null
                    scope.launch { handle(e, captured) }
                }
                wire=socket
                if (!policy.permitsCloud()) return finish(MobileDockVoice.SETTINGS_CHANGED)
                if (!socket.connect(inputProfile)) return finish("实时语音连接失败，请检查语音模型")
                scope.launch {
                    if (withTimeoutOrNull(10_000L) { ready.await() }==null)
                        return@launch finish("实时语音连接超时")
                    record(null, socket, useSenseVoice = false)
                }
            }
            route!=null -> scope.launch { record(route, null, useSenseVoice = false) }
            sponsored != null && (chatPath == null || chatPath == SpeechPath.SPONSORED) -> scope.launch { record(null, null) }
            phoneApproved && freeCloud -> {
                scope.launch(Dispatchers.IO) { if (policy.permitsCloud()) runCatching { SolFreeCloudVoice.warmConnection() } }
                scope.launch { record(null, null, useSenseVoice = false, useFreeCloud = true) }
            }
            localSenseVoice -> scope.launch { record(null, null, useSenseVoice = true) }
            phoneApproved -> phoneTurn()
            recognizer.localAvailable() -> phoneTurn()
            else -> finish("请先选择手机语音或配置语音模型")
        }
    }

    private fun emitBands(bands: DoubleArray) {
        if (closed) return
        val nowMs = SystemClock.uptimeMillis()
        voiceBars.level(bands, nowMs)
        voiceBars.advance(nowMs)
        onLevels(voiceBars.heights.toList())
    }

    private fun handle(e:Event, captured: MobilePlaybackGuard.Capture?) {
        if (!usable()) return finish("")
        when(e) {
            Event.Ready -> ready.complete(Unit)
            Event.Started -> {
                wireTurns.started(captured?.generation ?: -1L, captured)
                if (chat == null || chat.current(captured?.generation)) beginning()
            }
            Event.Ended -> { wireTurns.ended(); recognizing(wireTurns.latestCapture()) }
            is Event.Partial -> if (chat == null || chat.current(wireTurns.latest()))
                partial(e.text, wireTurns.latestCapture())
            is Event.Final -> {
                val onset = wireTurns.firstCapture()
                val stamp = wireTurns.completed()
                if (chat == null || chat.current(stamp)) deliver(e.text, onset)
            }
            is Event.Answer -> if (chatPath == null && e.text.isNotBlank()) onAnswer(e.text.take(600))
            Event.Failure -> finish("实时语音已断开，任务保留")
        }
    }

    fun frame(jpeg:ByteArray) = usable() && streaming && wire?.frame(jpeg)==true
    fun describe() = usable() && streaming && wire?.describe()==true

    private fun beginning() {
        if (!usable()) return
        // Pin a task's screen at acoustic onset. Only recognized speech
        // may interrupt narration or switch a conversation out of READ.
        if (!playing) timeout.activity(now())
        onBeginning()
    }
    private fun mayReport(onset: MobilePlaybackGuard.Capture?) = usable() && !playing &&
        (chat == null || chat.current(onset?.generation) && playback.mayShowAsrNotice(onset, now(), awaitingReply()))
    private fun recognizing(onset: MobilePlaybackGuard.Capture?) {
        if (!mayReport(onset)) return
        timeout.activity(now())
        onInfo(if (chatPath != null && !continuousChat && wire == null) "正在识别，已暂停收音…" else "正在识别…")
    }
    private fun partial(text:String, onset: MobilePlaybackGuard.Capture?) {
        if (!usable() || text.isBlank()) return
        if (playback.ignore(text, true, onset, now())) return
        timeout.activity(now())
        if (chat == null && playing) interrupt()
        val snippet = text.take(100)
        if (onPartial != null) onPartial.invoke(snippet) else onInfo(snippet)
    }
    private fun deliver(raw: String, onset: MobilePlaybackGuard.Capture?, envelope: UtteranceEnvelope? = null) {
        if (!usable()) return finish("")
        val text=raw.trim()
        val time=now()
        if (playback.ignore(text, false, onset, time)) {
            traceChat { "playback_guard=rejected" }
            return
        }
        if (text.isEmpty()) {
            timeout.activity(time)
            if (chat != null) {
                if (mayReport(onset)) onInfo(chatAsr.miss(ConversationAsrIssue.EMPTY).message())
            } else {
                if (chatPath == null) onInfo("没听清，请再说一遍")
                onMissedSpeech()
            }
            return
        }
        if (chat != null && text.length > 6000) {
            if (mayReport(onset)) onInfo(chatAsr.miss(ConversationAsrIssue.TOO_LONG).message())
            traceChat { "transcript_too_long" }
            return
        }
        // A correction for a turn that has already ended must never become a
        // new request. Let the user know instead of submitting a stale edit.
        if (onset?.continued == true && !MobileVoiceRules.isEndVoiceCommand(text, activeLanguage())) {
            if (wireTurns.repeatedAcrossReply(text, continued = true)) {
                traceChat { "duplicate_ignored=transcript" }
                onFollowUpSkipped(true)
                return
            }
            if (playback.correctsPrevious(text) || wireTurns.sameAsLast(text)) {
                traceChat { "continued_speech=ambiguous" }
                onFollowUpSkipped(false)
                return
            }
        }
        if (!wireTurns.accept(text, time, envelope)) {
            traceChat { "duplicate_ignored" }
            return
        }
        traceChat { "playback_guard=accepted" }
        // The main chat owns its reply queue. It stops narration when accepting
        // a correction. Interrupting here can orphan the queue's completion callback.
        if (chat == null) interrupt()
        silentTurns=0
        chatAsr.resetFailures()
        timeout.activity(time)
        if (MobileVoiceRules.isEndVoiceCommand(text, activeLanguage())) return finish("已结束语音")
        onText(text)
    }

    private fun phoneTurn() {
        if (!usable()) return finish("")
        val offline=recognizer.localAvailable()
        if (!offline && policy.localOnly) return finish(MobileDockVoice.DOWNLOAD_ASR)
        if (!offline && chatPath != null) return finish("请在语音面板下载离线 SenseVoice，或配置实时语音模型")
        if (!offline && recognizer.resolveEnabledSystemService() == null)
            return finish("本机未装系统语音服务，可在面板一键下载离线 SenseVoice（免官方账号/免谷歌服务）或配置语音模型")
        val lang = activeLanguage()
        if (silentTurns==0 && !wireTurns.hasDelivered) onInfo(MobileVoiceRules.endVoicePromptHint(lang, offlineSenseVoice = false))
        watchdog=scope.launch {
            delay(22_000)
            recognizer.stop()
            delay(2_000)
            finish("系统语音未响应，已释放麦克风")
        }
        if (!policy.current()) return finish(MobileDockVoice.SETTINGS_CHANGED)
        val speechLang = lang.speechLocaleTag
        var onset = captureOnset()
        var heardSpeech = false
        recognizer.start(speechLang,offline,{ text ->
            if (chat == null || chat.current(onset.generation)) partial(text, onset)
        },{ text, code ->
            watchdog?.cancel()
            emitBands(DoubleArray(SolVoiceSpectrum.BANDS))
            if (usable()) {
                when {
                    code==0 && !text.isNullOrBlank() -> if (chat == null || chat.current(onset.generation)) deliver(text, onset)
                    chat != null && code in setOf(0, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT) -> {
                        silentTurns = 1
                        if (heardSpeech && code != SpeechRecognizer.ERROR_SPEECH_TIMEOUT && mayReport(onset))
                            onInfo(chatAsr.miss(ConversationAsrIssue.LOCAL_EMPTY).message())
                    }
                    (playing || awaitingReply()) &&
                        code in setOf(0, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT) -> silentTurns=1
                    code in setOf(0, SpeechRecognizer.ERROR_NO_MATCH,SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                        ++silentTurns<4 -> onInfo("正在听 · 点麦克风结束")
                    else -> return@start finish(when(code) {
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            if (policy.localOnly) MobileDockVoice.DOWNLOAD_ASR else "手机语音连接失败，请检查网络"
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "系统语音忙，请稍后再试"
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有听到指令，语音已结束"
                        else -> "系统语音不可用，可下载离线 SenseVoice 语音包或检查语音服务"
                    })
                }
                scope.launch { delay(if (silentTurns>0) 500L else 150L); phoneTurn() }
            } else finish("")
        },{ onset = captureOnset(); heardSpeech = true; beginning() }) { rmsDb ->
            emitBands(SolVoiceSpectrum.bandsFromRmsDb(rmsDb))
        }
    }

    private fun conversationEngine() = localEngine ?: senseVoice ?:
        SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }

    private suspend fun recordConversation(
        upload: (suspend (ByteArray) -> String)?,
        relay: SponsoredSpeech?,
        authorized: () -> Boolean,
        timeoutMs: Long,
        directHttp: Boolean,
    ) {
        val turns = checkNotNull(chat)
        canPauseCapture = true
        try {
            chatCapture.period.collectLatest { period ->
                if (period.muted) return@collectLatest
                // Cancelling a period stops AudioRecord, cancels the HTTP call and drops
                // the queue. The model turn, playback and microphone service are independent.
                coroutineScope {
                    val clips = MobileVoiceClips(singleTurn = false, capacity = if (upload == null) 2 else 1)
                    val stamps = ConcurrentLinkedQueue<MobilePlaybackGuard.Capture>()
                    val backup = if (upload != null && relay == null && phoneApproved) conversationEngine() else null
                    // A new recording period (including unmute) must earn its own 404 window.
                    val http = if (backup != null && directHttp) HttpFallbackWindow(::now) else null
                    // Never start a network operation, even a speculative one, from a pause.
                    val offline = when {
                        upload == null -> conversationEngine()
                        relay != null && phoneApproved && !app.realtimeVoicePrefs.state.value.hasCloudAsrConfigured -> localEngine
                        http != null -> backup
                        else -> null
                    }
                    val preview = if (offline == null) null else LocalDecodeWindow(
                        CoroutineScope(coroutineContext + Dispatchers.Default),
                        cacheOnlyWhile = http?.let { window ->
                            { stamp: Long -> window.active() && !closed && chatCapture.current(period) &&
                                turns.current(stamp) && offline.isLoaded }
                        },
                    ) { pcm ->
                        val generation = turns.generation
                        suspend fun permitted() = withContext(Dispatchers.Main.immediate) {
                            http != null && http.active() && !playing && turns.current(generation) &&
                                chatCapture.current(period) && usable() && authorized()
                        }
                        if (closed || !chatCapture.current(period) || !policy.current() || !offline.isLoaded ||
                            relay?.permitsLocalRead() == false) return@LocalDecodeWindow ""
                        if (http != null && (!permitted() || !offline.isModelDownloaded)) return@LocalDecodeWindow ""
                        val text = offline.transcribe(pcm16LeToShortArray(pcm)).text
                        if (http == null || permitted()) text else ""
                    }
                    fun prepareBackup() {
                        val engine = backup ?: return
                        fallbackWarmup.onSpeech(this, Dispatchers.Default,
                            eligible = { usable() && authorized() && !playing },
                            load = { SpeechFallbackWarmup.loadInstalled(app, engine) },
                            report = { ready -> traceChat { "http_local_ready=$ready" } })
                    }
                    val recorder = launch(Dispatchers.IO) {
                        try {
                            capture(null, clips, stamps, rawPcm = upload == null, period = period,
                                preview = preview, onSpeech = ::prepareBackup)
                        } finally { clips.audio.close() }
                    }
                    try {
                        val queued = clips.audio.iterator()
                        while (true) {
                            // Disk checks overlap recording. The decoder verifies the actual
                            // files again before use, even after a very long listening period.
                            val fallbackReady = if (upload != null && phoneApproved) async(Dispatchers.IO) {
                                SolSenseVoiceModelManager.isReady(app)
                            } else null
                            if (!queued.hasNext()) break
                            val clip = queued.next()
                            val onset = stamps.poll() ?: continue
                            try {
                                fun current() = chatCapture.current(period) && turns.current(onset.generation) &&
                                    usable() && authorized()
                                if (!current()) { preview?.drop(clip); continue }
                                timeout.activity(now())
                                if (!hasConversationSamples(clip, wav = upload != null)) {
                                    preview?.drop(clip)
                                    if (mayReport(onset)) onInfo(chatAsr.miss(ConversationAsrIssue.SILENCE).message())
                                    continue
                                }
                                // Detect the same microphone clip before starting a second upload.
                                // A new onset after a reply may repeat the question intentionally.
                                val previous = turns.replayReference(onset.continued)
                                val crossesReply = turns.crossesLastReply(onset.continued)
                                val (envelope, repeatReason) = withContext(Dispatchers.Default) {
                                    val wav = upload != null
                                    val next = UtteranceEnvelope.from(clip, wav)
                                    next to when {
                                        previous == null -> null
                                        previous.matches(next) -> "waveform"
                                        crossesReply && previous.matchesResampled(next, clip, wav) -> "resampled"
                                        else -> null
                                    }
                                }
                                if (!current()) { preview?.drop(clip); continue }
                                if (repeatReason != null && previous === turns.replayReference(onset.continued)) {
                                    preview?.drop(clip)
                                    traceChat { "duplicate_ignored=$repeatReason" }
                                    onFollowUpSkipped(true)
                                    continue
                                }
                                val started = now()
                                val ready = fallbackReady?.await() == true
                                if (!current()) { preview?.drop(clip); continue }
                                var cached = if (ready && relay != null) preview?.takeIfReady(clip) else null
                                val probe = if (ready && cached == null && relay != null && preview != null) {
                                    val check: suspend () -> Boolean = {
                                        if (current() && relay.permitsLocalRead()) cached = preview.takeIfReady(clip)
                                        !cached.isNullOrBlank() && current() && relay.permitsLocalRead()
                                    }
                                    check
                                } else null
                                suspend fun local(): String {
                                    if (!current() || relay?.permitsLocalRead() == false) return ""
                                    val early = if (http != null) preview?.takeBackup(clip) else cached ?: preview?.take(clip)
                                    if (!current()) return ""
                                    if (early != null) {
                                        traceChat { "local_overlap=hit" }
                                        return early
                                    }
                                    val engine = conversationEngine()
                                    check(engine.isLoaded || engine.warmUp())
                                    if (!current()) return ""
                                    suspend fun recognize() = withContext(Dispatchers.Default) {
                                        ensureActive()
                                        if (closed || !chatCapture.current(period) || !turns.current(onset.generation) ||
                                            !policy.current()) return@withContext ""
                                        // The HTTP clip comes from encodePcm16ToWav. Feed its exact
                                        // original PCM to the local engine without recording again.
                                        engine.transcribe(pcm16LeToShortArray(clip, if (upload == null) 0 else 44)).text
                                    }
                                    val pcmSize = if (upload == null) clip.size else clip.size - 44
                                    return preview?.finalDecode(pcmSize, ::recognize) ?: recognize()
                                }
                                val result = if (upload == null) {
                                    chatAsr.recognizeLocal(::current, local = ::local)
                                } else try {
                                    chatAsr.recognize(
                                        current = ::current,
                                        confirm = relay?.let { { it.confirmAsr(ready) } },
                                        timeoutMs = conversationAsrBudget(timeoutMs, clip.size, ready, cached != null),
                                        sponsoredProbeMs = probe?.let { conversationAsrBudget(timeoutMs, clip.size, true, true) },
                                        sponsoredReady = probe,
                                        explicitFallback = http,
                                        local = if (ready) ::local else null,
                                        onLocal = {
                                            traceChat { "local_fallback" }
                                            if (cached == null && current() && mayReport(onset)) onInfo("正在本地识别…")
                                        },
                                    ) { upload(clip) }
                                } finally {
                                    // A successful upload, denial, cancellation or route change
                                    // releases the period's one slot without waiting for ONNX.
                                    preview?.drop(clip)
                                }
                                traceChat {
                                    val outcome = when (result) {
                                        is ConversationAsrResult.Text -> if (result.local) "local" else "cloud"
                                        is ConversationAsrResult.Miss -> result.issue.name
                                        ConversationAsrResult.Unavailable -> "unavailable"
                                        ConversationAsrResult.Retired -> "retired"
                                    }
                                    "asr_ms=${now() - started} result=$outcome"
                                }
                                if (!current()) continue
                                when (result) {
                                    is ConversationAsrResult.Text -> {
                                        if (!result.local || relay?.permitsLocalRead() != false) {
                                            deliver(result.text, onset, envelope)
                                        }
                                    }
                                    ConversationAsrResult.Unavailable -> {
                                        finish("语音识别暂不可用，请检查语音设置")
                                        break
                                    }
                                    is ConversationAsrResult.Miss -> {
                                        if (result.issue == ConversationAsrIssue.DENIED) {
                                            finish(result.message())
                                            break
                                        }
                                        if (mayReport(onset)) onInfo(result.message())
                                    }
                                    ConversationAsrResult.Retired -> Unit
                                }
                            } finally {
                                if (onset.continued) openSpeech.finished(onset)
                            }
                        }
                    } finally { recorder.cancel() }
                }
            }
        } finally { canPauseCapture = false }
    }

    private suspend fun record(route:DockVoiceRoute?, socket:MobileRealtimeWire?, useSenseVoice:Boolean = false, useFreeCloud:Boolean = false) {
        if (!usable() || activeMic!=null) return finish("麦克风不可用")
        val useSponsor = !useSenseVoice && policy.permitsCloud() && sponsored != null &&
            (chatPath == null || chatPath == SpeechPath.SPONSORED)
        val token=DockMic(true) { finish("已结束语音") }
        activeMic=token
        mic=token
        var fallbackToPhone = false
        try {
            if (chat != null && route != null && policy.permitsCloud() && policy.transcription == null) {
                // Initialize OkHttp and the TLS provider off the UI thread while the mic
                // starts. No DNS, credentials or speculative requests to a custom endpoint.
                scope.launch(Dispatchers.IO) {
                    try { SolCloudAsrClient.sharedVoiceHttp }
                    catch (_: Exception) { traceChat { "http_init_failed" } }
                }
            }
            if (chat != null && (useSenseVoice ||
                useSponsor && localEngine != null && phoneApproved && route == null &&
                    policy.transcription == null && !app.realtimeVoicePrefs.state.value.hasCloudAsrConfigured)) {
                // Overlap the first model load with microphone startup and the first utterance.
                val engine = conversationEngine()
                scope.launch {
                    try { engine.warmUp() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { traceChat { "local_preload_failed" } }
                }
            }
            val intent=Intent(app,MobileDockVoiceService::class.java).putExtra(MIC_ID,token.id)
            if (app.startForegroundService(intent)==null ||
                withTimeoutOrNull(4_000L){ token.ready.await() }!=true || !usable())
                return finish("录音服务不可用，请返回应用并检查麦克风权限")
            onInfo(
                when {
                    socket != null -> "实时语音已连接"
                    useSponsor -> "正在听 · 请直接开口"
                    useFreeCloud -> "正在听 · 请直接开口"
                    useSenseVoice -> "正在听 · 离线 SenseVoice（免官方账号）"
                    else -> "正在听 · 说完即识别"
                },
            )
            if (chat != null && socket == null && !useFreeCloud) {
                val selection = policy.transcription
                val relay = sponsored?.takeIf { useSponsor && selection == null && route == null }
                val upload: (suspend (ByteArray) -> String)? = when {
                    useSenseVoice -> null
                    selection != null -> { wav -> selection.transcribeAudio(app, wav) }
                    route != null -> { wav -> route.transcribeClip(wav, conversation = true) }
                    relay != null -> { wav -> relay.transcribe(wav) }
                    else -> return finish("语音识别暂不可用，请检查语音设置")
                }
                return recordConversation(
                    upload,
                    relay = relay,
                    authorized = { upload == null || policy.permitsCloud() && selection?.isCurrent(app) != false },
                    timeoutMs = if (selection != null) 18_000L else if (route != null) 9_000L else 12_000L,
                    directHttp = selection == null && route != null,
                )
            }
            coroutineScope {
                // Do not lose the beginning of a correction during an HTTP transcription.
                // Never build an unbounded queue of old commands on a slow link.
                val clips = MobileVoiceClips(chatPath != null && !continuousChat, if (useSenseVoice || useFreeCloud) 2 else 1)
                // One producer, one ordered consumer. The bounded clip channel also
                // bounds the number of generation stamps, even during slow ASR.
                val stamps = ConcurrentLinkedQueue<MobilePlaybackGuard.Capture>()
                fun deliverClip(text: String) {
                    val onset = stamps.poll() ?: return
                    if (chat == null || chat.current(onset.generation)) deliver(text, onset)
                }
                val captureJob = launch(Dispatchers.IO) {
                    try {
                        capture(socket, clips, stamps, rawPcm = useSenseVoice || useFreeCloud)
                    } finally {
                        clips.audio.close()
                    }
                }
                val managed = policy.transcription
                if (managed != null) launch {
                    // A paid clip is never replayed by the free relay or the transient-retry policy.
                    for (clip in clips.audio) {
                        if (!usable() || !policy.permitsCloud() || !managed.isCurrent(app)) return@launch finish("")
                        timeout.activity(now())
                        val text = withTimeoutOrNull(18_000L) { managed.transcribeAudio(app, clip) }
                            ?: return@launch finish("语音识别超时，未自动重发")
                        if (!usable() || !managed.isCurrent(app)) return@launch finish("")
                        deliverClip(text)
                        if (text.isBlank()) clips.missed()
                    }
                } else if (route!=null) launch {
                    for (clip in clips.audio) {
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        timeout.activity(now())
                        val text = withTimeoutOrNull(9_000L) { route.transcribeClip(clip) }
                            ?: return@launch finish("语音模型未返回文字，任务保留")
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        deliverClip(text)
                        if (text.isBlank()) clips.missed()
                    }
                } else if (useSponsor && sponsored != null) launch {
                    for (clip in clips.audio) {
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        timeout.activity(now())
                        val text = try {
                            sponsored.transcribe(clip)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (error: Exception) {
                            if (!usable() || !policy.permitsCloud()) return@launch finish("")
                            if (error is SpeechServiceError && error.status in setOf(401, 403))
                                return@launch finish("登录已过期，请重新登录后使用语音")
                            if (SolSenseVoiceModelManager.isReady(app)) {
                                null // Transcribe the recorded clip locally below.
                            } else if (recognizer.localAvailable()) {
                                // The recognizer owns its microphone. It cannot consume this recorded clip.
                                onInfo("已切换到离线语音，请重新说一遍")
                                fallbackToPhone = true
                                captureJob.cancel()
                                break
                            } else return@launch finish(when ((error as? SpeechServiceError)?.status) {
                                429 -> "语音服务繁忙，请稍后重试或切换本地语音"
                                413, 422 -> "录音过长或无法识别，请缩短后重试"
                                else -> "语音连接中断，请检查网络后重试或切换本地语音"
                            })
                        }
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        val transcript = if (text != null) text
                        else if (SolSenseVoiceModelManager.isReady(app)) {
                            val engine = localEngine ?: senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                            withContext(Dispatchers.Default) {
                                engine.transcribe(pcm16LeToShortArray(clip.copyOfRange(44,clip.size))).text.trim()
                            }
                        } else ""
                        deliverClip(transcript)
                        if (transcript.isBlank()) clips.missed()
                    }
                } else if (useFreeCloud) launch {
                    for (clip in clips.audio) {
                        if (!usable()) return@launch finish("")
                        timeout.activity(now())
                        val lang = app.realtimeVoicePrefs.state.value.asrLanguage.ifBlank { "auto" }
                        val cloudOut = withContext(Dispatchers.IO) {
                            if (!policy.permitsCloud()) return@withContext null
                            runCatching { SolFreeCloudVoice.transcribePcm16(clip, language = lang) }.getOrNull()
                        }
                        if (!usable()) return@launch finish("")
                        var text = (cloudOut as? SolAsrResult.Text)?.text?.trim().orEmpty()
                        val isEmptySpeech = cloudOut is SolAsrResult.Failure && cloudOut.kind == SolAsrResult.Kind.EMPTY
                        if (text.isEmpty() && !isEmptySpeech && SolSenseVoiceModelManager.isReady(app)) {
                            val engine = localEngine ?: senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                            text = withContext(Dispatchers.Default) {
                                runCatching {
                                    engine.transcribe(
                                        pcm16 = pcm16LeToShortArray(clip),
                                        languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                                        withItn = true,
                                    ).text.trim()
                                }.getOrDefault("")
                            }
                        }
                        if (!usable()) return@launch finish("")
                        if (text.isNotEmpty()) {
                            deliverClip(text)
                        } else if (!isEmptySpeech && SolFreeCloudVoice.isAsrCoolingDown() && !SolSenseVoiceModelManager.isReady(app)) {
                            fallbackToPhone = true
                            captureJob.cancel()
                            break
                        } else {
                            stamps.poll()
                            if (!playing) onInfo(MobileVoiceRules.endVoicePromptHint(activeLanguage(), offlineSenseVoice = false))
                        }
                    }
                } else if (useSenseVoice) launch {
                    val engine = localEngine ?: senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                    if (!runCatching { engine.warmUp() }.getOrDefault(false)) {
                        currentCoroutineContext().ensureActive()
                        return@launch finish(MobileDockVoice.DOWNLOAD_ASR)
                    }
                    for (clip in clips.audio) {
                        if (!usable()) return@launch finish("")
                        timeout.activity(now())
                        val result = withContext(Dispatchers.Default) {
                            runCatching {
                                engine.transcribe(
                                    pcm16 = pcm16LeToShortArray(clip),
                                    languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                                    withItn = true,
                                )
                            }.getOrNull()
                        }
                        if (!usable()) return@launch finish("")
                        if (result == null) return@launch finish(MobileDockVoice.DOWNLOAD_ASR)
                        val text = result.text.trim()
                        if (text.isNotEmpty() || chatPath != null) {
                            deliverClip(text)
                            if (text.isEmpty()) clips.missed()
                        } else {
                            stamps.poll()
                            if (!playing) onInfo(MobileVoiceRules.endVoicePromptHint(activeLanguage(), offlineSenseVoice = true))
                        }
                    }
                }
                captureJob.join()
            }
        } catch(e:CancellationException) { throw e }
          catch(_:Exception) { finish("语音输入已中断，请检查网络、模型或麦克风") }
        finally { token.close() }
        if (fallbackToPhone && usable() && (phoneApproved || recognizer.localAvailable())) {
            onInfo(if (chatPath != null || !phoneApproved) "已切换到离线语音，请重新说一遍" else "网络暂不可用，已自动切换系统语音识别…")
            phoneTurn()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(socket:MobileRealtimeWire?, clips:MobileVoiceClips,
                                stamps: ConcurrentLinkedQueue<MobilePlaybackGuard.Capture>, rawPcm:Boolean = false,
                                period: ConversationCapture.Period? = null, preview: LocalDecodeWindow? = null,
                                onSpeech: (() -> Unit)? = null) {
        fun recording() = !closed && (period == null || chatCapture.current(period))
        fun nextGate() = if (chat != null) MobileVoiceGate.liveChat { !playing } else MobileVoiceGate()
        if (!recording()) return
        val rate=if(socket==null) 16000 else 24000
        val size=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        check(size>0)
        val recorder=AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,rate,AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,maxOf(size,rate/2))
        val echo=runCatching { AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled=true } }.getOrNull()
        val noise=runCatching { NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled=true } }.getOrNull()
        try {
            currentCoroutineContext().ensureActive()
            if (!recording()) return
            recorder.startRecording()
            check(recorder.recordingState==AudioRecord.RECORDSTATE_RECORDING)
            traceChat { "capture=started" }
            val bytes=ByteArray(rate/25) // 20 ms, PCM16
            var gate=nextGate()
            val analyzer = SolVoiceSpectrum(rate)
            var onset: MobilePlaybackGuard.Capture? = null
            var offset=0
            var checked=0L
            var lastRead=now()
            while (recording()) {
                currentCoroutineContext().ensureActive()
                if (now()-checked>=200) {
                    checked=now()
                    check(power?.isInteractive==true && keys?.isKeyguardLocked==false &&
                        recorder.activeRecordingConfiguration?.isClientSilenced!=true)
                }
                val n=recorder.read(bytes,offset,bytes.size-offset,AudioRecord.READ_NON_BLOCKING)
                check(n>=0 && now()-lastRead<2_000)
                offset+=n
                if (offset < bytes.size) {
                    if (period != null && n == 0) openSpeech.drained()
                    delay(9)
                    continue
                }
                lastRead=now()
                offset=0
                if (!recording()) break
                analyzer.add(bytes)?.let { bands ->
                    scope.launch { if (recording()) emitBands(bands) }
                }
                if (socket!=null) {
                    if (!policy.permitsCloud()) break
                    check(socket.audio(bytes))
                    continue
                }
                val hadVoice = gate.active
                val generation = chat?.generation
                val done = gate.accept(bytes)
                // Pin identity on the first candidate frame, never on frame five.
                // If the previous response ended in that gap, these words belong
                // to its old turn. Wait for a fresh utterance, not its trailing half.
                onset = gate.pinUtterance(onset) { playback.capture(generation, now()) }
                if (!hadVoice && gate.active) {
                    val captured = checkNotNull(onset)
                    if (chat != null && captured.nearPlayback) {
                        gate.trackFollowUp { playback.outsidePlayback(captured, now()) }
                    }
                    traceChat { "speech_onset" }
                    scope.launch {
                        if (recording() && (chat == null || chat.current(captured.generation))) {
                            if (!captured.nearPlayback) onSpeech?.invoke()
                            beginning()
                        }
                    }
                }
                if (period != null && chat != null) {
                    if (done) openSpeech.seal()
                    else if (gate.active && onset != null) {
                        onset = openSpeech.frame(onset, gate.voicing, now(), chat.generation)
                    }
                }
                if (preview != null && gate.canStartLocalDecode && onset != null &&
                    chat?.current(onset.generation) == true &&
                    (if (preview.cacheOnly) playback.canPrimeBackup(onset, now()) else playback.canPrimeLocal(now()))) {
                    preview.consider(gate, localOnly = rawPcm, generation = onset.generation ?: -1L)
                }
                if (done) {
                    if (recording() && gate.speechDetected && (chat == null || chat.current(onset?.generation))) {
                        val captured = onset ?: playback.capture(-1L, now())
                        scope.launch { if (recording()) recognizing(captured) }
                        val pcm = gate.audio()
                        traceChat { "utterance_ms=${pcm.size / 32} quiet_ms=${gate.trailingQuietMs}" }
                        val payload = if (rawPcm) pcm else encodePcm16ToWav(pcm)
                        preview?.seal(gate, payload, wav = !rawPcm)
                        stamps.add(captured)
                        clips.submit(payload, pause = {
                            recorder.stop()
                            if (chatPath == null || continuousChat) scope.launch {
                                if (recording() && mayReport(captured)) onInfo("正在识别前面的指令，已暂停收音…")
                            }
                        }, resume = {
                            if (recording()) {
                                recorder.startRecording()
                                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                                lastRead = now()
                                checked = 0L
                                if (chatPath == null || continuousChat) scope.launch {
                                    if (recording() && mayReport(captured)) onInfo("正在听")
                                }
                            }
                        })
                    }
                    preview?.reset()
                    onset = null
                    gate=nextGate()
                }
            }
        } finally {
            if (period != null) openSpeech.clear()
            preview?.reset()
            runCatching { recorder.stop() }
            runCatching { echo?.release() }
            runCatching { noise?.release() }
            recorder.release()
            traceChat { "capture=released" }
        }
    }

    fun speak(text:String, complete: ((Boolean) -> Unit)? = null) {
        if (!usable() || text.isBlank()) {
            traceChat { "playback=rejected" }
            complete?.invoke(false)
            return
        }
        interrupt()
        val message = text.take(if (continuousChat) 3500 else 300)
        val token = playback.start(message, now())
        traceChat { "playback=accepted" }
        speaker.speak(message) done@{ ok ->
            if (!playback.complete(token, now(), successful = ok)) return@done
            traceChat { "playback_completed=$ok" }
            if (!ok && policy.localOnly && usable()) onInfo(MobileDockVoice.DOWNLOAD_TTS)
            if (usable()) complete?.invoke(ok)
        }
    }

    fun interrupt() {
        if (playback.interrupt(now())) speaker.close()
    }

    suspend fun awaitRelease() = scope.coroutineContext.job.join()

    fun close() {
        if (closed) return
        closed=true
        if (active===this) active=null
        scope.cancel()
        recognizer.close()
        speaker.close()
        speaker.releaseReader()
        wire?.close()
        mic?.close()
        // A cancelled native decode may still hold the shared inference lock.
        // Let it unwind before releasing our engine without blocking the UI.
        senseVoice?.let { old ->
            app.appScope.launch(Dispatchers.IO) {
                scope.coroutineContext.job.join()
                runCatching { old.close() }
            }
        }
        senseVoice = null
        runCatching { onLevels(List(SolVoiceSpectrum.BANDS) { 0f }) }
    }
    private fun finish(reason:String) {
        if (closed) return
        close()
        onEnd(reason)
    }
}
