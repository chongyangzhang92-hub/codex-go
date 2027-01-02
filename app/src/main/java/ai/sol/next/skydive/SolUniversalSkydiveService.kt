/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions of overlay, gesture, IME, and spectrum integration aligned with fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.canvas.DockSkydiveVoice

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.superapp.managedVoice
import ai.sol.next.superapp.transcribeAudio
import ai.sol.next.canvas.MobileVoicePreRoll
import ai.sol.next.bg.CheckTurnReceipt
import ai.sol.next.bg.SkydiveActionPolicy
import ai.sol.next.bg.SkydiveFeedback
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SolShellUiTree
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.voice.SolVoiceTts
import ai.sol.next.voice.SolAsrHotwordCorrector
import android.media.AudioManager
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow
import ai.sol.next.assist.SpokenRecognizer
import ai.sol.next.canvas.DockLiveAsr
import ai.sol.next.canvas.DockVoiceRoute
import ai.sol.next.canvas.LocalDecodeWindow
import ai.sol.next.canvas.MobileVoiceGate
import ai.sol.next.canvas.MobileVoicePolicy
import ai.sol.next.canvas.MobileVoiceRules
import ai.sol.next.canvas.sameVoiceRoute
import ai.sol.next.canvas.sharedTextVoice
import ai.sol.next.skydive.SkydiveVoiceRecoveryPolicy.Overlap
import ai.sol.next.skydive.SkydiveVoiceRecoveryPolicy.VisionRetry
import ai.sol.next.os.SolA11yImeInjector
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolVoiceBars
import ai.sol.next.os.SolVoiceSpectrum
import ai.sol.next.voice.SenseVoiceModelStatus
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolCloudAsrEngine
import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolFreeCloudVoice
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
import ai.sol.next.voice.SpeechFallbackWarmup
import ai.sol.next.voice.SolVoiceAudioRouter
import ai.sol.next.voice.SolVoiceEngineMode
import ai.sol.next.voice.encodePcm16ToWav
import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

data class SolUniversalSkydiveState(
    val active: Boolean = false,
    val voiceMode: Boolean = true,
    val muted: Boolean = false,
    val busy: Boolean = false,
    val modelLabel: String = "",
    val statusText: String = "",
    val lastError: String? = null,
    val voiceLevels: List<Float> = List(SolVoiceSpectrum.BANDS) { 0f },
    val voicePhase: SkydiveVoicePhase = SkydiveVoicePhase.IDLE,
    val headsetActive: Boolean = false,
    val lastUserTranscript: String = "",
    val lastAiReply: String = "",
    val activeSlotId: String? = null,
    val liveFrameStreamActive: Boolean = false,
)

/** Resolve package labels off the UI thread. Recheck ownership on the
 * caller's dispatcher, with no suspension between the last check and launch. */
internal suspend fun <T : Any> launchCurrentVoiceApp(
    current: () -> Boolean, resolve: () -> T?, launch: (T) -> Boolean,
): Boolean {
    currentCoroutineContext().ensureActive()
    if (!current()) return false
    val target = withContext(Dispatchers.IO) { resolve() } ?: return false
    currentCoroutineContext().ensureActive()
    return current() && launch(target)
}

/**
 * Pure JVM policy synchronizing spoken voice feedback strictly with verified action outcomes:
 * - Never claims an action succeeded before execution finishes and passes verification.
 * - Never reads speculative LLM `say` text when the action failed or was rejected by safety/Display-0 guards.
 * - Reports actionable failure causes honestly while keeping retryable `stale_screen`/`no_ui_change` loops quiet.
 */
internal object SkydiveVoiceActionSync {
    fun shouldSpeakBeforeAction(actionType: String): Boolean =
        actionType == "done" || actionType == "need_user"

    fun terminalFailure(diagnostic: String) =
        diagnostic.startsWith("protected") || diagnostic == "already_on_main_display" ||
            diagnostic == "app_not_installed" || diagnostic == "launch_conflict" ||
            diagnostic.contains("submit_unconfirmed")

    fun verifiedOutcomeSpeech(
        action: SolUniversalSkydiveEngine.ActionInstruction,
        decisionSay: String,
        ok: Boolean,
        diagnostic: String,
        userMessage: String = "",
    ): String? {
        if (!ok) {
            val explicit = userMessage.trim()
            if (explicit.isNotEmpty()) return explicit
            return when {
                diagnostic.startsWith("protected") -> "这一步涉及敏感或受保护操作，需要你手动确认。"
                diagnostic == "launch_conflict" -> "该应用或虚拟屏正在使用，已停止打开。"
                diagnostic.contains("submit_unconfirmed") -> "没有确认提交结果，已暂停。请核对屏幕，避免重复提交。"
                diagnostic.startsWith("already_on_main_display") ->
                    if (action.text.isNotBlank()) "「${action.text}」正在主屏前台使用，请先切回 Codex Go 再打开。"
                    else "该应用正在主屏前台使用，请先切回 Codex Go 再打开。"
                diagnostic.startsWith("app_not_installed") ->
                    if (action.text.isNotBlank()) "手机里没有找到「${action.text}」。"
                    else "手机里没有找到这个应用。"
                diagnostic.contains("launch_unconfirmed") ->
                    if (action.text.isNotBlank()) "「${action.text}」加载较慢，虚拟屏还在渲染中，请稍候或再试一次。"
                    else "应用加载较慢，请稍候或再试一次。"
                diagnostic.startsWith("stale_screen") || diagnostic.startsWith("no_ui_change") -> null
                else -> null
            }
        }
        val cleanSay = decisionSay.trim()
        if (cleanSay.isNotEmpty()) return cleanSay
        return when (action.type) {
            "open_app" -> if (action.text.isNotBlank()) "已打开${action.text}" else null
            else -> null
        }
    }
}

/** One ledger per goal, shared by early, final and live-video actions. */
internal class SkydiveVoiceActionHistory {
    private var failed: SolUniversalSkydiveEngine.ActionInstruction? = null
    private var failures = 0

    fun outcome(action: SolUniversalSkydiveEngine.ActionInstruction, ok: Boolean, diagnostic: String, cells: Int): String {
        if (ok) {
            if (action.type != "wait" && action.type != "zoom") {
                failed = null
                failures = 0
            }
            if (action.type == "type_text") return if (action.submit) "type_text -> submitted" else "type_text -> ok"
            return "${action.type}(${action.text.ifBlank { "${action.x},${action.y}" }}) -> ok"
        }
        // After a submit, further model steps must never suggest another click or Enter.
        if (diagnostic.contains("submit_unconfirmed")) return "submit_unconfirmed: stop and verify, do not replay"
        val key = if (action.hasCoords) action.copy(elementId = null) else action
        failures = if (key == failed) failures + 1 else 1
        failed = key
        val visible = if (action.type == "type_text") action.copy(text = "editor") else action
        return SkydiveLiveFrameAnalyzer.formatAntiLoopHint(visible, diagnostic.ifBlank { "failed" }, cells, failures)
    }
}

internal fun skydiveNeedsFrame(treeOnly: Boolean, sparse: Boolean, verifyOcr: Boolean,
                               wantJpeg: Boolean, zoom: Boolean): Boolean =
    !treeOnly && (sparse || verifyOcr || wantJpeg || zoom)

internal object SkydiveVoiceSubmission {
    fun isSubmit(action: SolUniversalSkydiveEngine.ActionInstruction): Boolean =
        action.type == "type_text" && action.submit || action.type == "press_key" &&
            SkydiveInput.key(action.key) in setOf("enter", "search", "send", "go", "done")

    // The OS key acknowledgement only describes delivery. There is no second input path here.
    suspend fun once(current: () -> Boolean, send: suspend () -> Boolean, verify: suspend () -> Boolean): Boolean {
        if (!current()) return false
        send()
        return current() && verify() && current()
    }

    fun confirmed(before: ScreenRead, after: ScreenRead, windowChanged: Boolean): Boolean {
        if (before.displayId <= 0 || before.displayId != after.displayId || before.pkg.isBlank() ||
            before.pkg != after.pkg || before.translatedRoot || after.translatedRoot ||
            before.items.isEmpty() || after.items.isEmpty() || after.items.any { it.isPassword }) return false
        val message = SkydiveFeedback.Message(before.items).update(after.items)
        if (message == SkydiveFeedback.Update.FAILED) return false
        return windowChanged && before.items != after.items || message == SkydiveFeedback.Update.VISIBLE ||
            SkydiveFeedback.controlsChanged(before.items, after.items)
    }
}

internal fun verifiedUniversalTextReadback(actual: String?, expected: String?, isPassword: Boolean): Boolean =
    if (isPassword || actual == null || expected == null) false else {
        fun normalize(value: String) = java.text.Normalizer.normalize(
            value.replace('\u00A0', ' '),
            java.text.Normalizer.Form.NFC,
        )
        val live = normalize(actual)
        val target = normalize(expected)
        live == target || (target == target.trim() && live.trim() == target)
    }

/**
 * Universal Skydive Real-Time Mode Foreground Service.
 *
 * Delivers 100% Joyride / Official Skydive parity — gliding edge-flipping cursor, beside-cursor
 * greeting bubble, click pulse ring, high-contrast rimmed Screen Ink circles/arrows/captions,
 * translucent status pill, Android 13+ direct Accessibility IME typing, instant touch-to-yield,
 * 5-band speech FFT spectrum, and conversational voice replies — powered by **ANY** model
 * (`codex go` built-in free credit, DeepSeek, Claude, Gemini, GPT-4o, Qwen, OpenRouter, Ollama)
 * with **zero ChatGPT Pro account required**.
 */
class SolUniversalSkydiveService : Service() {
    private var dockTicket: String? = null

    companion object {
        const val ACTION_STOP = "ai.sol.next.skydive.UNIVERSAL_STOP"
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_TASK = "task"
        const val EXTRA_USE_VIRTUAL_SCREEN = "use_virtual_screen"
        private const val EXTRA_RESUME_SLOT = "resume_slot"
        private const val EXTRA_MUTED = "muted"
        private const val CHANNEL_ID = "sol_universal_skydive"
        private const val NOTIFICATION_ID = 4104
        private const val MAX_STEPS_PER_GOAL = 22
        private const val IDLE_SESSION_MS = SkydiveVoiceRecoveryPolicy.IDLE_TIMEOUT_MS

        @Volatile var active: SolUniversalSkydiveService? = null
            private set

        private val _state = MutableStateFlow(SolUniversalSkydiveState())
        val state: StateFlow<SolUniversalSkydiveState> = _state.asStateFlow()

        private val ZERO_LEVELS = List(SolVoiceSpectrum.BANDS) { 0f }
        private val _voiceLevels = MutableStateFlow(ZERO_LEVELS)
        /** Isolated high-frequency spectrum stream collected ONLY by the tiny waveform leaf (0 root recompositions). */
        val voiceLevels: StateFlow<List<Float>> = _voiceLevels.asStateFlow()

        /** Starts Universal Skydive directly on a background Virtual Screen (zero MediaProjection popup, Display 0 stays free). */
        fun startOnVirtualScreen(context: Context, task: String = "", slotId: String? = null, muted: Boolean = false,
                                 dockId: String? = null) {
            val intent = Intent(context, SolUniversalSkydiveService::class.java)
                .putExtra(EXTRA_TASK, task)
                .putExtra(EXTRA_USE_VIRTUAL_SCREEN, true)
                .putExtra(EXTRA_RESUME_SLOT, slotId)
                .putExtra(DockSkydiveVoice.EXTRA, dockId)
                .putExtra(EXTRA_MUTED, muted)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            active?.end()
            runCatching { context.stopService(Intent(context, SolUniversalSkydiveService::class.java)) }
        }

        fun setMuted(muted: Boolean) {
            active?.setMicrophoneMuted(muted)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bgAudioDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            // AudioRecord is read in exact 20 ms blocks. Keep the reader schedulable beside
            // Android's audio path so background load cannot delay voice endpointing.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            r.run()
        }, "SolSkydive-Mic")
    }.asCoroutineDispatcher()
    private val bgAsrDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "SolSkydive-ASR")
    }.asCoroutineDispatcher()
    private val voiceBars = SolVoiceBars()
    @Volatile private var lastSpectrumZero = true
    @Volatile private var lastVoiceLevelEmitMs = 0L
    @Volatile private var lastActionDiagnostic = ""
    @Volatile private var lastActionUserMessage = ""
    @Volatile private var lastSessionActivityMs = 0L
    private val timeoutTask = object : Runnable {
        override fun run() {
            val idleMs = SystemClock.elapsedRealtime() - lastSessionActivityMs
            if (idleMs < IDLE_SESSION_MS || activeGoalJob?.isActive == true || _state.value.busy || playingTts ||
                speechInFlight || pendingAsr.get() > 0 || continuationJob?.isActive == true) {
                main.postDelayed(this, if (idleMs < IDLE_SESSION_MS) IDLE_SESSION_MS - idleMs else 60_000L)
            } else {
                end("实时会话已空闲 10 分钟，自动结束", timedOut = true)
            }
        }
    }

    private lateinit var app: SolNextApp
    private var handoffOwner: String? = null
    private fun currentOwner() = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
    private var ax: SolOsAccessibilityService? = null
    private lateinit var screen: Rect
    private var overlays: SolSkydiveOverlays? = null
    private var gesture: SolSkydiveGesture? = null
    private var virtualScreenMode: Boolean = false
    private var boundSlotId: String? = null
    @Volatile private var boundVd: ai.sol.next.bg.SolVirtualDisplay? = null
    @Volatile private var vision: UniversalSkydiveModelSession? = null
    private val modelSupportsImage get() = vision?.supportsImage == true
    private var activeGoalJob: Job? = null
    private var runningInstruction = ""
    // A cancelled Binder call may still be returning when a replacement utterance arrives.
    private val actionLane = Mutex()
    private var voiceJob: Job? = null
    private var takeoverWatchJob: Job? = null
    private var frameMonitorJob: Job? = null
    @Volatile private var liveFrameQueue: LiveFrameQueue<SkydiveLiveVideoChannel>? = null
    private val liveFrameRing = SkydiveLiveFrameRing()
    @Volatile private var liveVideoChannel: SkydiveLiveVideoChannel? = null
    @Volatile private var lastSettledPrewarmMs = 0L
    @Volatile private var slotHumanTakenOver = false
    private var recognizer: SpokenRecognizer? = null
    private var systemTurn: CompletableDeferred<Pair<String?, Int>>? = null
    private var reader: SolVoiceTts? = null
    private val stitcher = SkydiveUtteranceStitcher()
    private var continuationJob: Job? = null
    private val pendingAsr = AtomicInteger()
    private val speakerChecks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
    @Volatile private var speechInFlight = false
    @Volatile private var headsetActive = false
    @Volatile private var aecAvailable = false
    @Volatile private var routeGeneration = 0L
    @Volatile private var captureGeneration = 0L
    private class VoiceAuthorizationDenied : Exception()
    private val transcription = LiveTranscription()

    private fun invalidateCapture() {
        captureGeneration++
        transcription.interrupt()
        speakerChecks.invalidate()
    }
    private var routeName = ""
    private var activePackage = ""
    private var lastOutcome = ""
    private val traceVoice by lazy { Log.isLoggable("SolVoiceFlow", Log.VERBOSE) }
    // Opt-in aggregate timings only. Never record audio, screen data, or transcripts.
    private inline fun voiceTrace(message: () -> String) {
        if (traceVoice) Log.v("SolVoiceFlow", message())
    }
    private var observationJob: Job? = null
    @Volatile private var rollingObservation: Observation? = null
    private data class Observation(
        val screen: SolSpatialScreenMap.Snapshot, val jpeg: String?, val frame: Long, val window: String,
        val displayId: Int, val capturedMs: Long, val imageRequested: Boolean,
    )
    private var senseVoice: SolSenseVoiceOnDeviceEngine? = null
    private var voiceAudioRouter: SolVoiceAudioRouter? = null
    private var spectrum: SolVoiceSpectrum? = null
    private data class CapturedVoiceClip(
        val pcm: ByteArray,
        val overlap: Overlap,
        val captureEndedMs: Long,
    )

    // Optional MediaProjection frame grabber (for OCR fusion on WebView/games & multimodal JPEG)
    private var mediaProjection: MediaProjection? = null
    private var captureDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureW = 540
    private var captureH = 1200

    private var receiverRegistered = false
    @Volatile private var muted = false
    @Volatile private var playingTts = false
    @Volatile private var lastPlaybackText = ""
    @Volatile private var liveRecorder: AudioRecord? = null
    @Volatile private var micGateEchoUntilMs = 0L
    @Volatile private var echoUntilMs = 0L
    @Volatile private var generation = 0L
    @Volatile private var checkReceipt: CheckTurnReceipt? = null
    @Volatile private var ttsGeneration = 0L
    private var ttsWatchdog: Runnable? = null
    @Volatile private var ownGestureInFlight = false
    private val sessionMemory = ArrayDeque<String>(10)
    private var lastQuestion: SkydiveQuestion.Exchange? = null
    @Volatile private var lastObservedSigs: Set<String> = emptySet()
    @Volatile private var closed = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("屏幕已锁定，Skydive 会话已结束")
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        val task = intent?.getStringExtra(EXTRA_TASK).orEmpty().trim()
        val voiceMode = task.isEmpty()
        val resumeSlot = intent?.getStringExtra(EXTRA_RESUME_SLOT)?.takeIf { it.isNotBlank() }
        val useVirtualScreen = intent?.getBooleanExtra(EXTRA_USE_VIRTUAL_SCREEN, false) == true
        val projectionIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_PROJECTION)
        }

        // Android 12–16 (targetSdk 36) requires calling startForeground() immediately for ANY
        // service started via startForegroundService(), even if validation fails and we stopSelf().
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Universal Skydive Live Mode", NotificationManager.IMPORTANCE_LOW),
        )
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, SolUniversalSkydiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        fun buildNote(title: String): Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle(title)
            .setContentText("点击此通知可立即停止实时操控")
            .setContentIntent(stopPending)
            .setOngoing(true)
            .build()

        val baseType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else 0
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var t = 0
            if (projectionIntent != null) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (voiceMode && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (t == 0) baseType else t
        } else {
            if (projectionIntent != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        }
        val foreground = runCatching {
            if (serviceType != 0) startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"), serviceType)
            else startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"))
        }.onFailure {
            runCatching {
                if (baseType != 0) startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"), baseType)
                else startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"))
            }
        }

        fun abortStart(error: String): Int {
            DockSkydiveVoice.released(this, error)
            _state.value = SolUniversalSkydiveState(active = false, statusText = error, lastError = error)
            main.post { Toast.makeText(applicationContext, error, Toast.LENGTH_LONG).show() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (active != null) {
            return START_NOT_STICKY
        }
        dockTicket = intent?.getStringExtra(DockSkydiveVoice.EXTRA)
        if (!DockSkydiveVoice.attach(this, dockTicket, resumeSlot))
            return abortStart("语音会话已变化，请重新开启")
        if (dockTicket != null && (!voiceMode || !useVirtualScreen || foreground.isFailure))
            return abortStart("系统限制了后台录音，请返回应用后重试")
        val nextApp = application as? SolNextApp
        val access = SolOsAccessibilityService.instance
        if (nextApp == null) {
            return abortStart("应用尚未就绪，请重试")
        }
        if (useVirtualScreen) {
            if (!nextApp.bgHelper.connected.value) {
                return abortStart("请先连接无线调试，即可在虚拟屏开启实时语音")
            }
            virtualScreenMode = true
        } else {
            if (access == null) {
                return abortStart("请先开启 codex go 无障碍服务")
            }
            virtualScreenMode = false
        }
        // Stop Official Skydive if running so overlays never collide.
        SolOfficialSkydiveService.stop(this)

        app = nextApp
        handoffOwner = currentOwner()
        ax = access
        access?.dismissTransientEndPill()

        val boundVision = UniversalSkydiveModelSession(app)
        val modelLabel = boundVision.open()
            ?: return abortStart("请先选择可用的免费额度、托管模型、自备密钥或本地模型")
        vision = boundVision
        manager?.notify(NOTIFICATION_ID, buildNote("codex go · 全模型 Skydive 实时模式 ($modelLabel)"))

        active = this
        closed = false
        muted = dockTicket?.let(DockSkydiveVoice::initialMute)
            ?: (voiceMode && intent?.getBooleanExtra(EXTRA_MUTED, false) == true)
        reader = SolVoiceTts(app, communicationMode = voiceMode).also { it.warmUp() }
        recognizer = SpokenRecognizer(app)
        scope.launch {
            boundVision.observeInvalidation {
                if (closed || active !== this@SolUniversalSkydiveService) return@observeInvalidation
                if (!voiceMode) {
                    end("模型配置已变更，当前任务已停止")
                    return@observeInvalidation
                }
                invalidateCapture()
                interruptInput(fromScreenTouch = false)
                interruptTts()
                continuationJob?.cancel()
                stitcher.reset()
                closeLiveVideoChannel()
                val ready = ensureVision() != null
                if (ready && virtualScreenMode) maybeConnectLiveVideoChannel()
                val label = if (ready) _state.value.modelLabel else "请配置模型"
                val status = if (ready) "已切换至 $label，请重新说出指令" else "请在设置中选择可用模型"
                _state.update { it.copy(modelLabel = label, busy = false, statusText = status,
                    lastUserTranscript = "", lastAiReply = "") }
                manager?.notify(NOTIFICATION_ID, buildNote("codex go · 全模型 Skydive 实时模式 ($label)"))
                resumePhase()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }
        receiverRegistered = true

        try {
            if (virtualScreenMode) {
                _state.value = SolUniversalSkydiveState(
                    active = true,
                    voiceMode = voiceMode,
                    muted = muted,
                    busy = !voiceMode,
                    modelLabel = modelLabel,
                    statusText = if (voiceMode) "正在准备虚拟屏实时语音…" else "正在虚拟屏执行：$task",
                    lastError = null,
                )
                touchSessionActivity()
                scope.launch {
                    val bound = withContext(Dispatchers.IO) {
                        runCatching {
                            if (resumeSlot == null) app.vscreenPool.ensureSkydiveSlot()
                            else app.vscreenPool.existingSkydiveSlot(resumeSlot)
                        }.getOrNull()
                    }
                    if (closed) return@launch
                    if (dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } == false) {
                        end("任务或对话已变化，已结束语音")
                        return@launch
                    }
                    if (bound == null || !app.vscreenPool.ownsSkydiveDisplay(bound.first, bound.second)) {
                        end(if (resumeSlot != null) "原虚拟屏已不可用，已停止接管" else "无法创建虚拟屏，请检查无线调试连接")
                        return@launch
                    }
                    val (slotId, vd) = bound
                    boundSlotId = slotId
                    boundVd = vd
                    slotHumanTakenOver = app.vscreenPool.isSlotHumanTakeover(slotId)
                    _state.update { it.copy(activeSlotId = slotId) }
                    startVirtualTakeoverWatcher(slotId, vd)
                    startLiveFrameMonitor(vd)
                    maybeConnectLiveVideoChannel()
                    app.vscreenPool.ensureSlotVisibleForSkydive(slotId)
                    vd.boostPreview(2_500L)
                    // Launch Virtual Phone Home Launcher when virtual display is blank/standby so the user
                    // and any non-ChatGPT model immediately see a live, clickable desktop of all installed apps!
                    if (resumeSlot == null) withContext(Dispatchers.IO) {
                        val topPkg = vd.topPackage().trim()
                        if (topPkg.isEmpty() || topPkg == "com.android.systemui" ||
                            vd.displayState.value != ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.ACTIVE
                        ) {
                            vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME)
                        }
                    }
                    vd.requestImmediateFrame()
                    screen = Rect(0, 0, vd.width.coerceAtLeast(360), vd.height.coerceAtLeast(640))
                    val (cw, ch) = SolSkydiveVideo.captureSize(screen.width(), screen.height())
                    captureW = cw
                    captureH = ch
                    SolSkydiveWidget.refresh(this@SolUniversalSkydiveService)
                    _state.update {
                        it.copy(
                            statusText = if (voiceMode) "虚拟屏实时语音已就绪（$modelLabel）· 请直接开口" else "正在虚拟屏执行：$task",
                        )
                    }
                    if (voiceMode) {
                        startContinuousVoice()
                    } else {
                        launchGoal(task, endAfterDone = true)
                    }
                }
                return START_NOT_STICKY
            }
            val accessNonNull = checkNotNull(ax)
            screen = readScreenBounds()
            val (cw, ch) = SolSkydiveVideo.captureSize(screen.width(), screen.height())
            captureW = cw
            captureH = ch
            if (projectionIntent != null) {
                startScreenCapture(projectionIntent, cw, ch)
            }
            overlays = SolSkydiveOverlays(accessNonNull, 3_600L, connectingLabel = "正在启动 $modelLabel 实时操控…")
            overlays?.installLiveControls(voiceMode, muted, ::submitLiveText, ::stopCurrentTask,
                ::clearLiveInk, ::setMicrophoneMuted)
            gesture = SolSkydiveGesture(accessNonNull, screen, overlays!!, 10_000L)
            SolSkydiveWidget.refresh(this)
            accessNonNull.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

            _state.value = SolUniversalSkydiveState(
                active = true,
                voiceMode = voiceMode,
                muted = muted,
                busy = !voiceMode,
                modelLabel = modelLabel,
                statusText = if (voiceMode) "已就绪（$modelLabel）· 请直接开口说话" else "正在用 $modelLabel 执行：$task",
                lastError = null,
            )
            touchSessionActivity()

            scope.launch {
                delay(420L)
                if (closed) return@launch
                observe()
                overlays?.connected(
                    voice = voiceMode,
                    greeting = if (voiceMode) "你好，直接说想让我做什么" else "正在执行：$task",
                )
                if (voiceMode) {
                    startContinuousVoice()
                } else {
                    // The main-screen control bar remains available for typed corrections.
                    launchGoal(task, endAfterDone = false)
                }
            }
        } catch (e: Exception) {
            Log.w("SolUniversalSkydive", "Failed to start universal Skydive", e)
            end("无法启动全模型 Skydive，请检查无障碍与麦克风权限")
        }
        return START_NOT_STICKY
    }

    private fun touchSessionActivity() {
        if (dockTicket != null) return
        lastSessionActivityMs = SystemClock.elapsedRealtime()
        val arm = {
            if (!closed) {
                main.removeCallbacks(timeoutTask)
                main.postDelayed(timeoutTask, IDLE_SESSION_MS)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) arm() else main.post { arm() }
    }

    private fun readScreenBounds(): Rect {
        if (virtualScreenMode) {
            val vd = boundVd
            if (vd != null) return Rect(0, 0, vd.width.coerceAtLeast(360), vd.height.coerceAtLeast(640))
        }
        val wm = (ax ?: this).getSystemService(WindowManager::class.java)!!
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect(wm.maximumWindowMetrics.bounds)
        } else {
            val dm = (ax ?: this).resources.displayMetrics
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    private fun startScreenCapture(projectionData: Intent, width: Int, height: Int) {
        val mgr = getSystemService(MediaProjectionManager::class.java) ?: return
        val proj = runCatching { mgr.getMediaProjection(android.app.Activity.RESULT_OK, projectionData) }.getOrNull() ?: return
        mediaProjection = proj
        val thread = HandlerThread("SolUnivSkydive-Cap").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        proj.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post { stopScreenCapture() }
                }
            },
            handler,
        )
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)
        captureDisplay = runCatching {
            proj.createVirtualDisplay(
                "SolUniversalSkydive",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
        }.getOrNull()
    }

    private fun stopScreenCapture() {
        runCatching { captureDisplay?.release() }
        captureDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { captureThread?.quitSafely() }
        captureThread = null
    }

    private fun grabLatestBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val rowPadding = rowStride - pixelStride * image.width
            val full = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888,
            )
            full.copyPixelsFromBuffer(plane.buffer)
            if (rowPadding == 0) {
                full
            } else {
                val cropped = Bitmap.createBitmap(full, 0, 0, image.width, image.height)
                full.recycle()
                cropped
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { image.close() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this || closed || virtualScreenMode) return
        val bounds = readScreenBounds()
        if (bounds != screen) {
            screen.set(bounds)
            val (cw, ch) = SolSkydiveVideo.captureSize(screen.width(), screen.height())
            captureW = cw
            captureH = ch
        }
        val target = resolveSafeWindow()
        val allowed = target != null
        overlays?.targetChanged(allowed)
    }

    /** Observes Virtual Screen manual touch takeover so Universal Skydive yields immediately like Joyride. */
    private fun startVirtualTakeoverWatcher(slotId: String, vd: ai.sol.next.bg.SolVirtualDisplay) {
        takeoverWatchJob?.cancel()
        takeoverWatchJob = scope.launch {
            var prev = app.vscreenPool.isSlotHumanTakeover(slotId)
            slotHumanTakenOver = prev
            app.vscreenPool.snapshot.collect { snap ->
                if (closed) return@collect
                val taken = snap.slots.firstOrNull { it.id == slotId }?.humanTakeover == true
                if (taken != prev) {
                    prev = taken
                    slotHumanTakenOver = taken
                    liveFrameQueue?.clear()
                    rollingObservation = null
                    liveFrameRing.reset()
                    if (taken) {
                        // Cancelling the goal invalidates its generation. Preserve its
                        // last confirmed progress without waiting for another frame.
                        val receipt = checkReceipt?.interrupted(generation)
                        cancelLiveTurn()
                        resumePhase()
                        ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "用户接管中")
                        _state.update {
                            if (receipt == null) it.copy(busy = false, statusText = "你已接管虚拟屏 · 操作完点「交回」或开口继续")
                            else it.copy(busy = false, statusText = "你已接管 · $receipt", lastAiReply = receipt)
                        }
                    } else {
                        // A human may have changed the page and left it motionless.
                        liveVideoChannel?.let { queueCurrentFrame(it) }
                        ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "AI 已恢复控制")
                        _state.update {
                            it.copy(statusText = "已交回控制权 · 请直接开口继续")
                        }
                    }
                }
            }
        }
    }

    // Keep observation, transport and optional spatial prewarming independent.
    // A slow encoder cannot block screen deltas or cause a queue of old images.
    private fun startLiveFrameMonitor(vd: ai.sol.next.bg.SolVirtualDisplay) {
        frameMonitorJob?.cancel()
        liveFrameQueue?.clear()
        val queue = LiveFrameQueue<SkydiveLiveVideoChannel>()
        liveFrameQueue = queue
        liveFrameRing.reset()
        fun available() = !closed && liveFrameQueue === queue && boundVd === vd &&
            vd.aliveCached && !vd.isSecureProtected && !slotHumanTakenOver
        frameMonitorJob = scope.launch(Dispatchers.IO) {
            var warming: Job? = null
            launch {
                while (isActive) {
                    queue.await()
                    var drainWaitMs = 24L
                    while (isActive) {
                        val next = queue.peek() ?: break
                        val channel = next.owner
                        if (!available() || liveVideoChannel !== channel || !channel.isReady) {
                            queue.take(next)
                            continue
                        }
                        val active = _state.value.busy || speechInFlight
                        val now = SystemClock.uptimeMillis()
                        val wait = channel.remainingFrameDelay(now, next.epoch, next.cells, next.major, active)
                        if (wait > 0L) {
                            // A new page can advance the deadline while a smaller change waits.
                            queue.awaitPriorityChange(if (active || next.major) wait else minOf(wait, 60L))
                            continue
                        }
                        if (!queue.take(next)) continue
                        val job = currentCoroutineContext()[Job]
                        var deferred = false
                        channel.maybePushFrame(
                            nowMs = now, frameEpoch = next.epoch, diffCells = next.cells,
                            majorChange = next.major, turnActive = active,
                            eligible = { job?.isActive == true && queue.valid(next) && available() &&
                                liveVideoChannel === channel && vision?.current() == true &&
                                dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } != false &&
                                boundSlotId?.let { app.vscreenPool.ownsSkydiveDisplay(it, vd) } == true },
                            onBackpressure = { deferred = queue.defer(next) },
                        ) {
                            val bmp = vd.latestPreviewBitmapCopy() ?: return@maybePushFrame null
                            try { encodeBudgetedJpegBase64(bmp) }
                            finally { if (!bmp.isRecycled) bmp.recycle() }
                        }
                        if (deferred) {
                            // OkHttp has no drain callback. Back off without blocking input or reading more pixels.
                            delay(drainWaitMs)
                            drainWaitMs = minOf(250L, drainWaitMs * 2)
                        } else drainWaitMs = 24L
                    }
                }
            }
            vd.frameSequence.collect {
                if (!available()) {
                    queue.clear()
                    return@collect
                }
                val nowMs = SystemClock.uptimeMillis()
                val epoch = vd.frameEpoch
                val (_, grid) = vd.captureLumaBaseline()
                val channel = liveVideoChannel
                val pkg = vd.cachedTopPackage()
                val observed = if (channel == null && _state.value.busy)
                    checkReceipt?.recentWindow(generation, vd.displayId, pkg, nowMs) else null
                val transition = liveFrameRing.onFrame(
                    frameEpoch = epoch, uptimeMs = nowMs, grid = grid,
                    packageName = pkg, windowSig = observed ?: quickVirtualWindowSig(vd.displayId),
                )
                if (channel != null && channel.isReady && available()) {
                    val active = _state.value.busy || speechInFlight
                    if (SkydiveLiveVideoProtocol.observesChange(transition.diffCells, transition.majorChange, active) ||
                        queue.pending() || channel.needsHeartbeat(nowMs, active)) {
                        queue.offer(channel, epoch, transition.diffCells, transition.majorChange)
                    }
                }
                val prewarmCooldownMs = if (modelSupportsImage) 650L else 320L
                if ((transition.justSettled || transition.majorChange) && warming?.isActive != true &&
                    available() && !_state.value.busy && !muted && nowMs - lastSettledPrewarmMs >= prewarmCooldownMs
                ) {
                    lastSettledPrewarmMs = nowMs
                    val version = generation
                    warming = launch prewarm@{
                        if (!available() || generation != version || _state.value.busy || muted) return@prewarm
                        val snap = runCatching { observeScreen(lastObservedSigs) }.getOrNull()
                        if (snap != null && isActive && available() && generation == version && !muted &&
                            !_state.value.busy && snap.frame == vd.frameEpoch) rollingObservation = snap
                    }
                }
            }
        }
    }

    private fun closeLiveVideoChannel() {
        liveFrameQueue?.clear()
        runCatching { liveVideoChannel?.close() }
        liveVideoChannel = null
        _state.update { it.copy(liveFrameStreamActive = false) }
    }

    private fun maybeConnectLiveVideoChannel() {
        closeLiveVideoChannel()
        val session = vision ?: return
        val spec = session.liveVideoSpec() ?: return
        val channel = SkydiveLiveVideoChannel(
            backend = spec.backend,
            baseUrl = spec.baseUrl,
            apiKey = spec.apiKey,
            model = spec.model,
            systemPrompt = SolUniversalSkydiveEngine.SYSTEM_PROMPT,
        )
        // Bind before connecting. A model switch or shutdown now closes any in-flight handshake.
        liveVideoChannel = channel
        scope.launch {
            val connected = try {
                withContext(Dispatchers.IO) { channel.connect() }
            } catch (e: CancellationException) {
                channel.close()
                throw e
            } catch (_: Exception) { false }
            if (closed || !connected || liveVideoChannel !== channel || vision !== session || !session.current()) {
                channel.close()
                if (liveVideoChannel === channel) closeLiveVideoChannel()
                return@launch
            }
            _state.update { it.copy(liveFrameStreamActive = true) }
            queueCurrentFrame(channel)
        }
    }

    // Bootstrap, resume and live changes share the same single sender.
    private fun queueCurrentFrame(channel: SkydiveLiveVideoChannel) {
        val queue = liveFrameQueue ?: return
        val vd = boundVd ?: return
        if (closed || slotHumanTakenOver || !vd.aliveCached || vd.isSecureProtected ||
            liveVideoChannel !== channel || !channel.isReady || vision?.current() != true) return
        queue.offer(channel, vd.frameEpoch, 64, true)
    }

    private suspend fun enqueueHandoff(
        goal: String, text: String, snap: SolSpatialScreenMap.Snapshot?, expected: Long,
    ): Boolean = quietInput(expected) {
        if (vision?.current() != true || slotHumanTakenOver) return@quietInput false
        lastActionDiagnostic = ""
        val owner = handoffOwner?.takeIf { it == currentOwner() }
        val queued = owner != null && buildCodexHandoffPayload(goal, text, snap).let { payload ->
            dockTicket?.let { DockSkydiveVoice.enqueue(this, it, payload) }
                ?: CodexVoiceHandoffs.enqueue(owner, payload)
        }
        val summary = when {
            queued -> "内容已排队，等待同步到 Codex 对话框。"
            owner != null && CodexVoiceHandoffs.pending.value.size >= CodexVoiceHandoffs.CAPACITY ->
                "待同步队列已满，这条内容没有加入。请先打开 Codex 对话框。"
            else -> "当前账号无法接收内容，请检查 Codex 登录状态后重试。"
        }
        rememberTurn(goal, summary)
        overlays?.announce(summary)
        _state.update { it.copy(busy = false, statusText = summary) }
        speakSynced(summary)
        queued
    }

    private fun buildCodexHandoffPayload(goal: String, explicitText: String, snap: SolSpatialScreenMap.Snapshot?): String {
        val body = explicitText.trim().ifBlank { goal.trim() }
        val screenBits = snap?.elements
            ?.map { it.text.trim() }
            ?.filter { it.length >= 2 && !it.startsWith("[密码") }
            ?.distinct()
            ?.take(10)
            ?.joinToString(" | ")
            .orEmpty()
        return buildString {
            append(body)
            if (snap != null && (snap.packageName.isNotBlank() || screenBits.isNotBlank())) {
                append("\n\n[来自虚拟屏实时画面")
                if (snap.packageName.isNotBlank()) append(" · ${snap.packageName}")
                append("]")
                if (screenBits.isNotBlank()) append("\n可见关键信息：$screenBits")
            }
        }
    }

    /** Instant touch-to-yield whenever the user touches Display 0, or explicit voice stop on Virtual Screen. */
    fun interruptInput(fromScreenTouch: Boolean = true) {
        if (active !== this || closed) return
        if (fromScreenTouch && (ownGestureInFlight || virtualScreenMode)) return
        generation++
        checkReceipt = null
        if (fromScreenTouch) interruptTts()
        gesture?.cancel()
        if (activeGoalJob?.isActive == true) {
            activeGoalJob?.cancel()
            activeGoalJob = null
            _state.update { it.copy(busy = false, statusText = "已暂停操作 · 随时开口继续指挥") }
            overlays?.announce("已暂停操作，随时说话继续")
        }
        if (fromScreenTouch) resumePhase()
    }

    // Never continue an old command, speech or screen history under a different model/account.
    // Only a fresh utterance may start work on the new route.
    private fun ensureVision(): UniversalSkydiveModelSession? {
        val current = vision ?: return null
        if (current.current()) return current
        stopObserving()
        synchronized(sessionMemory) { sessionMemory.clear() }
        lastQuestion = null
        lastObservedSigs = emptySet()
        lastPlaybackText = ""
        activePackage = ""
        val label = current.open() ?: return null
        _state.update { it.copy(modelLabel = label, lastAiReply = "") }
        return current
    }

    private fun ownsLiveSession() = Looper.myLooper() == Looper.getMainLooper() &&
        active === this && !closed && dockTicket?.let { DockSkydiveVoice.bound(this, it) } != false

    // The recording pipeline can already be transcribing an earlier utterance when
    // the user presses Stop or sends a correction. Retire its capture ID as well
    // as the action and speech generations. The microphone session stays open.
    private fun cancelLiveTurn(keepQuestion: Boolean = false) {
        invalidateCapture()
        speechInFlight = false
        continuationJob?.cancel()
        continuationJob = null
        stitcher.reset()
        stopObserving()
        systemTurn?.complete(null to SpeechRecognizer.ERROR_CLIENT)
        interruptTts(immediateBargeIn = true)
        interruptInput(fromScreenTouch = false)
        runningInstruction = ""
        lastOutcome = ""
        if (!keepQuestion) lastQuestion = null
    }

    fun stopCurrentTask(): Boolean {
        if (!ownsLiveSession()) return false
        val receipt = checkReceipt?.interrupted(generation)
        cancelLiveTurn()
        val message = when {
            receipt != null -> "任务已停止 · $receipt"
            muted || !_state.value.voiceMode -> "任务已停止 · 仍可打字"
            else -> "任务已停止 · 继续听你说"
        }
        _state.update { it.copy(busy = false, statusText = message, lastAiReply = receipt ?: it.lastAiReply) }
        resumePhase()
        touchSessionActivity()
        overlays?.announce(message)
        return true
    }

    fun clearLiveInk(): Boolean {
        if (!ownsLiveSession()) return false
        if (!virtualScreenMode) return overlays?.clearLiveInk() == true
        val vd = boundVd ?: return false
        val slot = boundSlotId ?: return false
        if (!app.vscreenPool.ownsSkydiveDisplay(slot, vd)) return false
        ai.sol.next.bg.SkydiveVirtualHud.clear(vd.displayId)
        return true
    }

    fun submitLiveText(text: String): Boolean {
        val value = text.trim()
        if (value.isBlank() || !ownsLiveSession()) return false
        if (SkydiveLiveControl.isStop(value)) return stopCurrentTask()
        if (slotHumanTakenOver || vision?.current() != true) return false
        if (virtualScreenMode) {
            val vd = boundVd ?: return false
            val slot = boundSlotId ?: return false
            if (vd.isSecureProtected || !vd.aliveCached || !app.vscreenPool.ownsSkydiveDisplay(slot, vd)) return false
        }
        rememberInterruptedGoal()
        cancelLiveTurn(keepQuestion = true)
        touchSessionActivity()
        dispatchTranscript(value, typed = true)
        return true
    }

    private fun rememberInterruptedGoal() {
        if (runningInstruction.isNotBlank() && _state.value.busy && vision?.current() == true) {
            rememberTurn(runningInstruction, "此指令已被用户打断。仅供理解后续指代，按用户新要求执行，不要重复已做的操作。")
        }
    }

    fun setMicrophoneMuted(value: Boolean) {
        if (!ownsLiveSession() || muted == value) return
        muted = value
        overlays?.updateControlsMuted(value)
        invalidateCapture()
        if (value) {
            if (dockTicket != null) {
                routeGeneration++
                stopActiveRecorder()
            }
            stopObserving()
            continuationJob?.cancel()
            stitcher.reset()
            speechInFlight = false
            systemTurn?.complete(null to SpeechRecognizer.ERROR_CLIENT)
            recognizer?.stop()
            lastSpectrumZero = true
            _voiceLevels.value = ZERO_LEVELS
        }
        _state.update {
            it.copy(
                muted = value,
                voicePhase = if (value) SkydiveVoicePhase.IDLE else SkydiveVoicePhase.LISTENING,
                statusText = if (value) "已静音（点击取消静音继续指挥）" else "正在聆听 · 直接说出指令",
            )
        }
    }

    private fun resolveSafeWindow(): Triple<Int, String, SolA11yImeInjector.Binding?>? {
        if (virtualScreenMode) return null
        val access = ax ?: return null
        if (SolOsAccessibilityService.instance !== access) return null
        val kg = access.getSystemService(KeyguardManager::class.java)
        val pm = access.getSystemService(PowerManager::class.java)
        if (kg?.isKeyguardLocked == true || pm?.isInteractive == false) return null
        val all = runCatching { access.windows }.getOrNull().orEmpty()
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focused.displayId != 0) return null
        val root = runCatching { focused.root }.getOrNull()
        try {
            val verifiedBinding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val bound = access.currentImeBinding()
                val ime = access.inputMethod
                val info = ime?.currentInputEditorInfo
                if (bound != null && focused.isActive && ime != null && ime.currentInputStarted &&
                    ime.currentInputConnection != null && info != null &&
                    bound.matches(focused.id, info.packageName, info.inputType)
                ) bound else null
            } else null
            val pkg = root?.packageName?.toString() ?: verifiedBinding?.packageName ?: return null
            if (!SolSkydiveNavigationGuard.isNavigationAllowed(focused.type, pkg, packageName, root)) return null
            return Triple(focused.id, pkg, verifiedBinding?.takeIf { it.packageName == pkg })
        } finally {
            runCatching { root?.recycle() }
        }
    }

    private suspend fun captureSpatialSnapshot(
        previousSigs: Set<String>,
        treeOnly: Boolean = false,
        includeJpeg: Boolean = true,
        zoom: SolUniversalSkydiveEngine.ActionInstruction? = null,
        verifyOcr: Boolean = false,
    ): Pair<SolSpatialScreenMap.Snapshot, String?> {
        val wantJpeg = includeJpeg && modelSupportsImage
        suspend fun fromFrame(
            base: SolSpatialScreenMap.Snapshot, sparse: Boolean, bitmap: Bitmap?,
        ): Pair<SolSpatialScreenMap.Snapshot, String?> {
            val frame = bitmap ?: return base to null
            try {
                val boxes = if (sparse || verifyOcr) SolSpatialScreenMap.extractOcrBoxes(frame) else emptyList()
                val live = if (boxes.isEmpty()) base else SolSpatialScreenMap.buildSnapshot(
                    base.packageName, base.screenWidth, base.screenHeight,
                    SolSpatialScreenMap.fuseOcrBoxes(base.elements, boxes), base.hasWebView,
                    base.keyboardVisible, previousSigs,
                )
                if (zoom == null) return live to if (wantJpeg) encodeBudgetedJpegBase64(frame) else null
                // Use the very same display frame for the full map, crop, OCR and optional image.
                val region = SkydiveActionGuard.zoomRegion(zoom, live) ?: return live to null
                if (frame.width <= 0 || frame.height <= 0) return live to null
                val x = (region.left * frame.width / 1000).coerceIn(0, frame.width - 1)
                val y = (region.top * frame.height / 1000).coerceIn(0, frame.height - 1)
                val w = (((region.right * frame.width + 999) / 1000) - x).coerceIn(1, frame.width - x)
                val h = (((region.bottom * frame.height + 999) / 1000) - y).coerceIn(1, frame.height - y)
                val crop = Bitmap.createBitmap(frame, x, y, w, h)
                try {
                    val detail = region.describe(SolSpatialScreenMap.extractOcrBoxes(crop, roiHighResolution = true))
                    val image = if (wantJpeg) encodeBudgetedJpegBase64(crop) else null
                    return live.copy(promptText = live.promptText + detail, zoomed = true) to image
                } finally {
                    if (crop !== frame) crop.recycle()
                }
            } finally {
                frame.recycle()
            }
        }
        if (virtualScreenMode) {
            val vd = boundVd
            if (vd == null || !vd.aliveCached) {
                return SolSpatialScreenMap.buildSnapshot("", screen.width(), screen.height(), emptyList(), hasWebView = false, keyboardVisible = false) to null
            }
            val vdBounds = Rect(0, 0, vd.inputWidth.coerceAtLeast(1), vd.inputHeight.coerceAtLeast(1))
            val (baseSnap, isSparse) = withContext(Dispatchers.IO) {
                val access = SolOsAccessibilityService.instance
                val root = runCatching { access?.rootOnDisplay(vd.displayId) }.getOrNull()
                try {
                    val pkg = vd.topPackage().ifBlank { root?.packageName?.toString().orEmpty() }
                    val a11ySnap = SolSpatialScreenMap.fromAccessibilityRoot(
                        root = root,
                        packageName = pkg,
                        screenBounds = vdBounds,
                        keyboardVisible = false,
                        ocrBoxes = emptyList(),
                        previousIdsByHash = previousSigs,
                    )
                    // Shell UiAutomation TSV fallback when AccessibilityService isn't enabled on the Virtual Display.
                    val snap = if (a11ySnap.elements.isEmpty()) {
                        val tsv = runCatching {
                            app.bgHelper.currentShell()?.dumpUiTreeTsv(vd.displayId, vdBounds.width(), vdBounds.height()).orEmpty()
                        }.getOrDefault("")
                        if (tsv.isNotBlank()) {
                            SolSpatialScreenMap.fromShellUiTreeTsv(
                                tsv = tsv,
                                packageName = pkg,
                                screenWidth = vdBounds.width(),
                                screenHeight = vdBounds.height(),
                                previousSignatures = previousSigs,
                            )
                        } else a11ySnap
                    } else a11ySnap
                    snap to (snap.sparse || snap.elements.size < 4)
                } finally {
                    runCatching { root?.recycle() }
                }
            }
            if (!skydiveNeedsFrame(treeOnly, isSparse, verifyOcr, wantJpeg, zoom != null)) return baseSnap to null
            return withContext(Dispatchers.Default) {
                if (!vd.aliveCached || vd.isSecureProtected || boundVd !== vd || slotHumanTakenOver ||
                    boundSlotId?.let { app.vscreenPool.ownsSkydiveDisplay(it, vd) } != true) return@withContext baseSnap to null
                fromFrame(baseSnap, isSparse, vd.latestFullBitmapCopy() ?: vd.latestPreviewBitmapCopy())
            }
        }
        val access = ax ?: return SolSpatialScreenMap.buildSnapshot("", screen.width(), screen.height(), emptyList(), hasWebView = false, keyboardVisible = false) to null
        // 1. Collect Accessibility Tree on main thread (safe window ownership).
        val (baseSnap, isSparse) = withContext(Dispatchers.Main.immediate) {
            val all = runCatching { access.windows }.getOrNull().orEmpty()
            val focused = all.firstOrNull { it.isFocused }
            val kbVisible = all.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val root = runCatching { focused?.root }.getOrNull()
            try {
                val pkg = root?.packageName?.toString().orEmpty()
                val snap = SolSpatialScreenMap.fromAccessibilityRoot(
                    root = root,
                    packageName = pkg,
                    screenBounds = screen,
                    keyboardVisible = kbVisible,
                    ocrBoxes = emptyList(),
                    previousIdsByHash = previousSigs,
                )
                snap to snap.sparse
            } finally {
                runCatching { root?.recycle() }
            }
        }

        // 2. Grab optional live screen bitmap when needed (OCR spatial fusion for sparse/WebView/games OR multimodal JPEG).
        if (mediaProjection == null ||
            !skydiveNeedsFrame(treeOnly, isSparse, verifyOcr, wantJpeg, zoom != null)) return baseSnap to null
        return withContext(Dispatchers.Default) {
            fromFrame(baseSnap, isSparse, grabLatestBitmap())
        }
    }

    private fun sameSurface(source: Observation): Boolean {
        if (closed || slotHumanTakenOver) return false
        if (!virtualScreenMode) {
            val window = resolveSafeWindow() ?: return false
            return source.displayId == 0 && source.window == window.first.toString() &&
                source.screen.packageName == window.second && mediaProjection != null
        }
        val vd = boundVd ?: return false
        val slot = boundSlotId ?: return false
        return vd.aliveCached && !vd.isSecureProtected && source.displayId == vd.displayId &&
            app.vscreenPool.ownsSkydiveDisplay(slot, vd) && source.window == quickVirtualWindowSig(vd.displayId)
    }

    private suspend fun observeZoom(
        action: SolUniversalSkydiveEngine.ActionInstruction,
        source: Observation,
        goal: String,
        previous: Set<String>,
    ): Observation? {
        fun allowed(screen: SolSpatialScreenMap.Snapshot) =
            SkydiveActionGuard.allows(action, screen, goal, false, app.settings.currentSensitivePolicy())
        if (!allowed(source.screen) || !sameSurface(source)) return null
        val (live, image) = captureSpatialSnapshot(previous, zoom = action,
            verifyOcr = SkydiveActionGuard.requiresOcr(action, source.screen))
        if (!live.zoomed || !sameSurface(source) || !allowed(live) ||
            !SkydiveActionGuard.targetStillMatches(action, source.screen, live)) return null
        return source.copy(screen = live, jpeg = image, capturedMs = SystemClock.uptimeMillis())
    }

    private data class PendingToolOutputs(
        val channel: SkydiveLiveVideoChannel,
        val calls: List<LiveServerEvent.ToolCall>,
        val epoch: Long,
        val ok: Boolean = false,
        val detail: String = "interrupted: verify before retrying",
    )

    private fun reconnectIfRetired(channel: SkydiveLiveVideoChannel) {
        if (!closed && virtualScreenMode && liveVideoChannel === channel && !channel.isReady &&
            _state.value.liveFrameStreamActive && vision?.current() == true
        ) maybeConnectLiveVideoChannel()
    }

    private fun voiceDestination(goal: String) =
        if (!virtualScreenMode || dockTicket == null) null
        else ai.sol.next.bg.SkydiveReadNavigation.parse(goal)?.takeIf { it.receipt != null }

    /** One final model choice, then verify native windows on this call's display.
     * A takeover, correction or uncertain receipt ends the operation without replay. */
    private suspend fun runVoiceNavigation(
        goal: String, request: ai.sol.next.bg.SkydiveReadNavigation, expected: Long, v: UniversalSkydiveModelSession,
    ): String {
        val paused = "操作已暂停。"
        val receipt = request.receipt ?: return paused
        val vd = boundVd ?: return paused
        val slot = boundSlotId ?: return paused
        val ticket = dockTicket ?: return paused
        val display = vd.displayId
        val job = currentCoroutineContext()[Job] ?: return paused
        fun current() = job.isActive && !closed && expected == generation && !slotHumanTakenOver &&
            display > 0 && vd.displayId == display && boundVd === vd && boundSlotId == slot &&
            virtualScreenMode && !vd.isSecureProtected && overlays?.editingLiveText != true &&
            !speakerChecks.waiting(captureGeneration) && pendingAsr.get() == 0 &&
            dockTicket == ticket && DockSkydiveVoice.bound(this@SolUniversalSkydiveService, ticket) &&
            vision === v && v.current() && app.vscreenPool.ownsSkydiveDisplay(slot, vd)

        phase(SkydiveVoicePhase.THINKING)
        val pkg = withContext(Dispatchers.IO) { app.skydiveCore.resolveNavigationApp(request) }
            ?: return "没有找到唯一匹配的应用，未执行操作。"
        if (!current()) return paused
        val answer = v.decide(SkydiveVoiceNavigation.SYSTEM, SkydiveVoiceNavigation.prompt(goal), jpegBase64 = null)
        currentCoroutineContext().ensureActive()
        if (!current()) return paused
        if (!SkydiveVoiceNavigation.accepts(answer, request)) return "没能确认要打开的位置，未执行操作。"
        return actionLane.withLock {
            if (!current()) return@withLock paused
            val launch = SolUniversalSkydiveEngine.ActionInstruction(type = "open_app", text = request.app)
            val opening = observeScreen(lastObservedSigs, treeOnly = true)
            val epoch = vd.frameEpoch
            val reused = opening.screen.packageName == pkg && withContext(Dispatchers.IO) { vd.topPackage().trim() == pkg }
            if (!current()) return@withLock paused
            if (!executeGuardedLocked(launch, opening, goal, expected, pkg, ::current))
                return@withLock lastActionUserMessage.ifBlank { "未能确认目标应用，已暂停。" }
            if (!current()) return@withLock paused
            val arrived = withContext(Dispatchers.IO) {
                app.skydiveCore.confirmVoiceDestination(slot, vd, display, pkg, request, epoch, reused, ::current)
            }
            voiceTrace { "voice_destination_confirmed=$arrived" }
            if (arrived && current()) receipt else "没有确认到指定页面，已暂停，未重复操作。"
        }
    }

    /** The voice model must select the exact requested app before a scoped run.
     * A user correction, ownership change or stale display invalidates all remaining input. */
    private suspend fun runCheckOrder(
        goal: String, order: ai.sol.next.bg.SkydiveCheckOrder, expected: Long, v: UniversalSkydiveModelSession,
        spoken: Boolean,
    ): String {
        val vd = boundVd ?: return "虚拟屏已断开，未执行选择。"
        val slot = boundSlotId ?: return "虚拟屏已断开，未执行选择。"
        val ownerJob = currentCoroutineContext()[Job]
        fun attached() = ownerJob?.isActive == true && !closed && expected == generation &&
            !slotHumanTakenOver && !vd.isSecureProtected && boundVd === vd && boundSlotId == slot &&
            !speakerChecks.waiting(captureGeneration) && pendingAsr.get() == 0 && vision === v
        fun current() = attached() &&
            dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } != false &&
            v.current() && app.vscreenPool.ownsSkydiveDisplay(slot, vd) && attached()
        phase(SkydiveVoicePhase.THINKING)
        val pkg = withContext(Dispatchers.IO) { app.skydiveCore.resolveCheckApp(order) }
            ?: return "未能唯一确认应用，没有点击。"
        if (!current()) return "操作已暂停。"
        val approval = v.decide(SkydiveVoiceOrder.SYSTEM,
            SkydiveVoiceOrder.prompt(goal, order), jpegBase64 = null)
        currentCoroutineContext().ensureActive()
        if (!SkydiveVoiceOrder.accepts(approval, order)) return "没有核准这批选择，未点击。"
        val started = actionLane.withLock {
            if (!current()) return@withLock "操作已暂停。"
            val launch = SolUniversalSkydiveEngine.ActionInstruction(type = "open_app", text = order.app)
            val opening = observeScreen(lastObservedSigs, treeOnly = true)
            if (!current() || !executeGuardedLocked(launch, opening, goal, expected, pkg, ::current)) {
                voiceTrace {
                    when (lastActionDiagnostic) {
                        "launch_conflict" -> "check_launch=occupied"
                        "already_on_main_display" -> "check_launch=phone"
                        "protected_display", "protected_target" -> "check_launch=protected"
                        else -> "check_launch=unconfirmed"
                    }
                }
                return@withLock lastActionUserMessage.ifBlank { "未能确认目标应用，没有选择任何项目。" }
            }
            if (!current()) return@withLock "操作已暂停。"
            val receipt = CheckTurnReceipt(expected, order.count)
            checkReceipt = receipt
            withContext(Dispatchers.IO) {
                try {
                    ai.sol.next.bg.SkydiveCheckRunner(app, slot, vd, pkg, ::current, ::current, ::attached, receipt)
                        .run(order, spoken = spoken) { count ->
                            if (current()) _state.update { it.copy(statusText = "已核对 $count/${order.count} 项") }
                        }.text
                } finally {
                    receipt.endWindowObservation()
                }
            }
        }
        return started
    }

    /**
     * A question has one final answer. Nothing from this request, including
     * malformed JSON or a streamed click, can enter an input or handoff path.
     */
    private suspend fun answerQuestion(
        question: SkydiveQuestion,
        goal: String,
        previous: SkydiveQuestion.Exchange?,
        v: UniversalSkydiveModelSession,
        expected: Long,
        capture: Long,
        voiceInput: Boolean,
        endAfterDone: Boolean,
    ) {
        val owner = currentCoroutineContext()[Job]
        fun current() = owner?.isActive == true && generation == expected && ownsLiveSession() &&
            (!voiceInput || !muted && captureGeneration == capture) && !slotHumanTakenOver &&
            overlays?.editingLiveText != true && v.current()
        if (!current()) return
        phase(SkydiveVoicePhase.THINKING)
        val screen = question == SkydiveQuestion.SCREEN
        voiceTrace { "question_start screen=$screen" }
        // No screen or action history on general knowledge requests, even if
        // the prior user turn just opened an app on this display.
        val observation = if (screen) cachedObservation(requireImage = true)
            ?: observeScreen(lastObservedSigs) else null
        if (!current()) return
        val result = if (observation == null || sameSurface(observation)) {
            val prompt = question.prompt(goal, previous, observation?.screen?.promptText)
            question.decode(v.decide(question.system, prompt, observation?.jpeg))
        } else null
        if (!current() || speechInFlight || pendingAsr.get() != 0 || stitcher.pending.isNotBlank()) return
        val stale = observation != null && !sameSurface(observation)
        val text = when {
            stale -> "页面已切换，请重新提问。"
            result == null -> "没能取得可靠回答，未操作手机。"
            else -> result.text
        }
        if (!stale && result != null) {
            if (observation != null) {
                if (!virtualScreenMode || boundVd?.frameEpoch == observation.frame) {
                    result.ink?.let { renderInk(SolUniversalSkydiveEngine.groundInk(it, observation.screen)) }
                }
            } else lastQuestion = SkydiveQuestion.Exchange(goal.take(500), text.take(500))
        }
        voiceTrace { "question_answer valid=${!stale && result != null}" }
        _state.update { it.copy(busy = false, statusText = text, lastAiReply = text) }
        overlays?.announce(text)
        speakSynced(text)
        if (endAfterDone) {
            while (playingTts && current()) delay(50L)
            if (current()) end(text, timedOut = true)
        }
    }

    private fun launchGoal(
        goal: String,
        endAfterDone: Boolean,
        initialSnapshot: Observation? = null,
        question: SkydiveQuestion? = SkydiveQuestion.route(goal, lastQuestion),
        voiceInput: Boolean = false,
    ) {
        activeGoalJob?.cancel()
        val startGen = ++generation
        checkReceipt = null
        val capture = captureGeneration
        val previous = lastQuestion
        lastQuestion = null
        activeGoalJob = scope.launch {
            runningInstruction = if (question == null) goal else ""
            _state.update { it.copy(busy = true, statusText = "正在理解：$goal") }
            overlays?.announce("正在思考：${goal.take(24)}")
            val history = mutableListOf<String>()
            var prevSigs = lastObservedSigs
            var lastHash = 0L
            var stuckCount = 0
            var pendingZoom: Observation? = null
            val actions = SkydiveVoiceActionHistory()
            var pendingTools: PendingToolOutputs? = null
            val progress = SkydiveGoalProgress()
            lastOutcome = ""
            fun recordAction(step: Int, action: SolUniversalSkydiveEngine.ActionInstruction, ok: Boolean,
                             source: Observation, origin: String = "") {
                progress.record(action.type, ok)
                lastOutcome = action.type + if (ok) " ok" else " " + lastActionDiagnostic.ifBlank { "failed" }
                val result = actions.outcome(action, ok, lastActionDiagnostic, liveFrameRing.lastObservedDiffCells())
                history += "step $step$origin: $result"
                if (ok) liveFrameRing.recordNote(
                    frameEpoch = boundVd?.frameEpoch ?: source.frame, uptimeMs = SystemClock.uptimeMillis(),
                    packageName = source.screen.packageName, note = lastOutcome,
                )
            }
            fun stopOnFailure(action: SolUniversalSkydiveEngine.ActionInstruction): Boolean {
                if (lastActionDiagnostic == "voice_input_pending") return true
                if (!SkydiveVoiceActionSync.terminalFailure(lastActionDiagnostic)) return false
                val message = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                    action, "", false, lastActionDiagnostic, lastActionUserMessage,
                ) ?: "这一步需要你手动确认。"
                _state.update { it.copy(statusText = message) }
                overlays?.announce(message)
                speakSynced(message)
                rememberTurn(goal, message)
                return true
            }
            try {
                val v = vision ?: return@launch
                if (question != null) {
                    answerQuestion(question, goal, previous, v, startGen, capture, voiceInput, endAfterDone)
                    return@launch
                }
                val checks = if (virtualScreenMode) ai.sol.next.bg.SkydiveCheckOrder.parse(goal) else null
                val destination = if (checks == null) voiceDestination(goal) else null
                if (checks != null || destination != null) {
                    val summary = if (checks != null) runCheckOrder(goal, checks, startGen, v, spoken = voiceInput)
                        else runVoiceNavigation(goal, checkNotNull(destination), startGen, v)
                    if (ownsLiveSession() && generation == startGen && v.current()) {
                        rememberTurn(goal, summary)
                        _state.update { it.copy(statusText = summary, lastAiReply = summary) }
                        overlays?.announce(summary)
                        if (!speechInFlight && pendingAsr.get() == 0) speakSynced(summary)
                    }
                    return@launch
                }
                for (step in 1..MAX_STEPS_PER_GOAL) {
                    ensureActive()
                    if (closed || generation != startGen) return@launch
                    if (!v.current()) return@launch
                    if (!playingTts) phase(SkydiveVoicePhase.THINKING)
                    // System-1 Scene Yield: ONLY wait up to 140ms on a full-page/app jump (SCENE_CHANGE);
                    // NEVER delay normal animations, videos, or live carousels — real-time speed stays #1!
                    val liveVdForSettle = boundVd
                    if (step > 1 && liveVdForSettle != null && liveVdForSettle.aliveCached &&
                        liveFrameRing.isSettlingMajorScene(SystemClock.uptimeMillis(), windowMs = 140L)
                    ) {
                        val settleDeadline = SystemClock.uptimeMillis() + 140L
                        while (SystemClock.uptimeMillis() < settleDeadline && !closed && generation == startGen &&
                            liveFrameRing.isSettlingMajorScene(SystemClock.uptimeMillis(), windowMs = 140L)
                        ) {
                            val seq = liveVdForSettle.frameSequence.value
                            withTimeoutOrNull(45L) {
                                liveVdForSettle.frameSequence.first { it != seq }
                            }
                        }
                    }
                    val zoomed = pendingZoom?.takeIf(::sameSurface)
                    pendingZoom = null
                    val source = zoomed ?: if (step == 1 && initialSnapshot != null &&
                        initialSnapshot.window == quickVirtualWindowSig(initialSnapshot.displayId) &&
                        initialSnapshot.frame == boundVd?.frameEpoch && initialSnapshot.imageRequested == modelSupportsImage
                    ) initialSnapshot else observeScreen(prevSigs)
                    val snap = source.screen
                    val jpegBase64 = if (modelSupportsImage) source.jpeg else null
                    if (closed || generation != startGen) return@launch
                    activePackage = snap.packageName
                    // A missing cache must not disqualify a local command. Retry matching on this fresh tree.
                    if (step == 1 && !endAfterDone) {
                        val reflex = SolUniversalSkydiveEngine.matchScreenAwareReflex(goal, snap)
                        if (reflex != null && SkydiveActionGuard.allows(reflex.action, snap, goal, true, app.settings.currentSensitivePolicy())) {
                            val ok = executeGuarded(reflex.action, source, goal, startGen)
                            recordAction(step, reflex.action, ok, source, " (local)")
                            if (ok) {
                                rememberTurn(goal, reflex.label)
                                _state.update { it.copy(statusText = reflex.label) }
                                speakSynced(reflex.say.ifBlank { "已${reflex.label}" })
                                return@launch
                            }
                            if (stopOnFailure(reflex.action)) return@launch
                            if (lastActionDiagnostic.startsWith("stale_screen")) continue
                        }
                    }
                    if (snap.layoutHash == lastHash && step > 1) stuckCount++ else stuckCount = 0
                    lastHash = snap.layoutHash
                    prevSigs = SolSpatialScreenMap.signaturesOf(snap)
                    lastObservedSigs = prevSigs
                    if (stuckCount >= 4) {
                        val msg = "页面连续未变化，已暂停等待你的进一步指示"
                        overlays?.announce(msg)
                        _state.update { it.copy(statusText = msg) }
                        speakSynced(msg)
                        rememberTurn(goal, msg)
                        return@launch
                    }

                    val temporalBlock = buildString {
                        val streamText = liveFrameRing.formatTemporalPromptBlock(
                            nowMs = SystemClock.uptimeMillis(),
                            currentFrameEpoch = source.frame,
                            currentPackage = snap.packageName,
                        )
                        if (streamText.isNotEmpty()) appendLine(streamText)
                        SkydiveLiveFrameAnalyzer.detectSplashSkipCandidate(snap)?.let { chip ->
                            appendLine("SYSTEM1_HINT: splash skip chip visible: [${chip.id}] \"${chip.text}\" @(${chip.cx},${chip.cy})")
                        }
                    }.trimEnd()
                    fun prompt(image: Boolean) = SolUniversalSkydiveEngine.buildUserPrompt(
                        goal = goal,
                        screen = snap,
                        history = history,
                        stepIndex = step,
                        maxSteps = MAX_STEPS_PER_GOAL,
                        hasImageAttached = image,
                        sessionMemory = synchronized(sessionMemory) { sessionMemory.toList() },
                        liveFrameStream = temporalBlock,
                    )
                    val userPrompt = prompt(jpegBase64 != null)
                    var streamedLabelShown = false
                    var streamedInk: SolUniversalSkydiveEngine.InkInstruction? = null
                    val clauses = SolUniversalSkydiveEngine.StreamingSay()
                    var streamedTurn: SpokenTurn? = null
                    var streamingSpeechUnlocked = false
                    var actionFound = false
                    var streamingHandoff = false
                    var earlyAction: SolUniversalSkydiveEngine.StreamingAction? = null
                    var earlyActionResult: Deferred<Boolean>? = null
                    var lastOffset = 0
                    val onStreamDelta: (CharSequence) -> Unit = delta@{ partial ->
                        if (closed || generation != startGen) return@delta
                        val from = lastOffset
                        lastOffset = partial.length
                        if (streamingSpeechUnlocked) {
                            val turn = streamedTurn ?: SpokenTurn(startGen).also { streamedTurn = it }
                            clauses.push(partial, turn::offer)
                        }
                        if (partial.indexOf('}', from) < 0 && !actionFound) return@delta
                        if (streamedInk == null && partial.indexOf("\"ink\"") >= 0) {
                            SolUniversalSkydiveEngine.extractCompletedStreamingInk(partial)?.let {
                                val ink = SolUniversalSkydiveEngine.groundInk(it, snap)
                                streamedInk = ink
                                main.post {
                                    if (!closed && generation == startGen && v.current()) renderInk(ink)
                                }
                            }
                        }
                        if (!actionFound) {
                            val candidate = SolUniversalSkydiveEngine.extractCompletedStreamingAction(partial) ?: return@delta
                            actionFound = true
                            streamingHandoff = candidate.action.type == "codex_handoff"
                            if (streamingHandoff) return@delta
                            // Stream only terminal replies (`done`/`need_user`),
                            // while mutating screen actions execute in parallel and speak only after verification!
                            if (SkydiveVoiceActionSync.shouldSpeakBeforeAction(candidate.action.type)) {
                                streamingSpeechUnlocked = true
                                val turn = streamedTurn ?: SpokenTurn(startGen).also { streamedTurn = it }
                                clauses.push(partial, turn::offer)
                            } else {
                                val action = SolUniversalSkydiveEngine.groundAction(candidate.action, snap)
                                if (SkydiveActionGuard.allows(action, snap, goal, true, app.settings.currentSensitivePolicy())) {
                                    earlyAction = candidate.copy(action = action)
                                    // Structured child of this goal, canceled by touch, takeover and barge-in.
                                    earlyActionResult = async { v.current() && executeGuarded(action, source, goal, startGen) }
                                }
                            }
                        }
                        if (actionFound && !streamingHandoff && !streamedLabelShown) {
                            val lbl = SolUniversalSkydiveEngine.extractStreamingLabel(partial)
                            if (!lbl.isNullOrBlank()) {
                                streamedLabelShown = true
                                main.post {
                                    if (!closed && generation == startGen && v.current()) {
                                        overlays?.announce(lbl)
                                        if (virtualScreenMode) {
                                            boundVd?.let { vd -> ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, lbl) }
                                        }
                                        _state.update { it.copy(statusText = lbl) }
                                    }
                                }
                            }
                        }
                    }
                    // Track 1 Fast-Path: when a native live-video-frame WebSocket (Gemini Live / Realtime) is ready,
                    // execute directly on the persistent video-frame stream, falling back transparently to Track 2+3 on error.
                    val feedback = pendingTools
                    val liveWs = liveVideoChannel?.takeIf { it.isReady && (feedback == null || it === feedback.channel) }
                    if (liveWs != null) {
                        pendingTools = null
                        val liveTurn = try {
                            if (feedback == null) {
                                liveWs.executeTurn(promptText = prompt(false), timeoutMs = 5_500L)
                            } else {
                                // This result is the next turn. Do not repeat the user message or request a second reply.
                                liveWs.awaitAfterToolResponse(
                                    feedback.calls, feedback.ok,
                                    "${feedback.detail}\nSTEP: $step/$MAX_STEPS_PER_GOAL\nCURRENT_SCREEN:\n${snap.promptText}",
                                    source.frame, timeoutMs = 5_500L,
                                )
                            }
                        } finally {
                            reconnectIfRetired(liveWs)
                        }
                        ensureActive()
                        if (closed || generation != startGen || !v.current()) return@launch
                        if (liveTurn != null) {
                            val toolCall = liveTurn.toolCalls.firstOrNull()
                            if (toolCall != null) {
                                pendingTools = PendingToolOutputs(liveWs, liveTurn.toolCalls, source.frame)
                            }
                            val liveDecision = when {
                                toolCall == null -> SolUniversalSkydiveEngine.parseDecision(liveTurn.text)
                                toolCall.name == SkydiveLiveVideoProtocol.TOOL_NAME ->
                                    SkydiveLiveVideoProtocol.toolCallToDecision(toolCall.argsJson)
                                else -> null
                            }
                            if (liveDecision != null) {
                                val grounded = SolUniversalSkydiveEngine.groundAction(liveDecision.action, snap)
                                when (grounded.type) {
                                    "done" -> {
                                        pendingTools = pendingTools?.copy(ok = true, detail = "done")
                                        val summary = liveDecision.say.ifBlank { liveTurn.text.ifBlank { "已完成" } }
                                        rememberTurn(goal, summary)
                                        _state.update { it.copy(busy = false, statusText = summary) }
                                        speakSynced(summary)
                                        return@launch
                                    }
                                    "need_user" -> {
                                        pendingTools = pendingTools?.copy(ok = true, detail = "paused for user")
                                        val promptMsg = liveDecision.say.ifBlank { "此步骤需要你手动确认" }
                                        rememberTurn(goal, "需用户确认: $promptMsg")
                                        overlays?.announce(promptMsg)
                                        _state.update { it.copy(busy = false, statusText = promptMsg) }
                                        speakSynced(promptMsg)
                                        return@launch
                                    }
                                    "codex_handoff" -> {
                                        val queued = enqueueHandoff(goal, grounded.text, snap, startGen)
                                        pendingTools = pendingTools?.copy(
                                            ok = queued, detail = if (queued) "queued, awaiting delivery" else "not queued",
                                        )
                                        return@launch
                                    }
                                    else -> {
                                        val ok = executeGuarded(grounded, source, goal, startGen)
                                        ensureActive()
                                        if (closed || generation != startGen || !v.current()) return@launch
                                        recordAction(step, grounded, ok, source, " (live_stream)")
                                        pendingTools = pendingTools?.copy(ok = ok, detail = lastOutcome)
                                        if (!ok && stopOnFailure(grounded)) return@launch
                                        val spoken = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                                            action = grounded,
                                            decisionSay = liveDecision.say,
                                            ok = ok,
                                            diagnostic = lastActionDiagnostic,
                                            userMessage = lastActionUserMessage,
                                        )
                                        if (spoken != null) {
                                            _state.update { it.copy(statusText = spoken) }
                                            speakSynced(spoken)
                                        }
                                        continue
                                    }
                                }
                            } else if (toolCall != null) {
                                pendingTools = pendingTools?.copy(detail = "not_executed: invalid tool name or arguments")
                                history += "step $step: invalid tool call, no action executed"
                                continue
                            } else if (liveTurn.text.isNotBlank()) {
                                val cleanReply = liveTurn.text.trim()
                                rememberTurn(goal, cleanReply)
                                _state.update { it.copy(busy = false, statusText = cleanReply) }
                                speakSynced(cleanReply)
                                return@launch
                            }
                        }
                    }

                    val rawReply: String? = try {
                        v.decide(SolUniversalSkydiveEngine.SYSTEM_PROMPT, userPrompt, jpegBase64,
                            onDelta = onStreamDelta, textOnlyUser = { prompt(false) })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (err: Exception) {
                        Log.w("SolUniversalSkydive", "Model decide failed on step=$step (img=${jpegBase64 != null}): ${err.javaClass.simpleName}")
                        val retry = SkydiveVoiceRecoveryPolicy.visionRetry(
                            err, jpegBase64 != null, earlyActionResult != null, v.current(),
                            speechQueued = clauses.emittedChars > 0,
                        )
                        if (retry != VisionRetry.SAME_REQUEST) null else {
                            phase(SkydiveVoicePhase.RECONNECTING, "连接中断，正在重试…")
                            delay(180L)
                            ensureActive()
                            if (closed || generation != startGen || !v.current()) null else try {
                                // The pinned session alone handles image rejection. Never replay streamed actions.
                                v.decide(SolUniversalSkydiveEngine.SYSTEM_PROMPT, userPrompt, jpegBase64,
                                    textOnlyUser = { prompt(false) })
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) { null }
                        }
                    }
                    if (!v.current() || generation != startGen) return@launch
                    // Account for an early action once, even if its JSON envelope was truncated,
                    // contradicted it, or never arrived. A lost submit receipt is terminal.
                    val ran = earlyActionResult?.await()
                    if (ran != null) {
                        ensureActive()
                        if (closed || generation != startGen || !v.current()) return@launch
                        val action = checkNotNull(earlyAction).action
                        recordAction(step, action, ran, source, " (streamed)")
                        if (!ran && stopOnFailure(action)) return@launch
                    }
                    val decision = rawReply?.let { SolUniversalSkydiveEngine.parseDecision(it) }
                    if (rawReply == null || (decision == null && clauses.emittedChars > 0)) {
                        streamedTurn?.finish()
                        if (ran != null) {
                            history += "stream interrupted, re-observe, do not replay"
                            continue
                        }
                        val msg = "模型响应中断，请再说一次"
                        _state.update { it.copy(statusText = msg) }
                        overlays?.announce(msg)
                        speakSynced(msg)
                        rememberTurn(goal, msg)
                        return@launch
                    }

                    if (closed || generation != startGen) return@launch
                    if (decision == null) {
                        streamedTurn?.finish()
                        history += "step $step: parse_error, early action=" + earlyAction?.action?.type + " result=" + ran
                        continue
                    }

                    // Render Skydive label pill & Screen Ink annotations immediately!
                    if (decision.action.type != "codex_handoff" && decision.label.isNotBlank() && !streamedLabelShown) {
                        overlays?.announce(decision.label)
                        if (virtualScreenMode) {
                            boundVd?.let { vd -> ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, decision.label) }
                        }
                        _state.update { it.copy(statusText = decision.label) }
                    }
                    decision.ink?.let {
                        val ink = SolUniversalSkydiveEngine.groundInk(it, snap)
                        if (ink != streamedInk) renderInk(ink)
                    }
                    // IDs belong to the numbered observation sent to the model, never a later tree.
                    val batch = decision.steps.ifEmpty { listOf(decision.action) }.map {
                        SolUniversalSkydiveEngine.groundAction(it, snap)
                    }
                    if (ran != null && earlyAction?.action != batch.first()) {
                        history += "early action " + earlyAction?.action?.type + " result=" + ran + ", plan changed; re-observe"
                        continue
                    }
                    var stepSpoken = false
                    var lastSucceededAct: SolUniversalSkydiveEngine.ActionInstruction? = null
                    for ((bIdx, act) in batch.withIndex()) {
                        ensureActive()
                        if (closed || generation != startGen) return@launch
                        if (!v.current()) return@launch
                        if (bIdx == 0 && ran != null) {
                            if (!ran) {
                                val failMsg = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                                    act, decision.say, ok = false,
                                    diagnostic = lastActionDiagnostic, userMessage = lastActionUserMessage,
                                )
                                if (failMsg != null) {
                                    _state.update { it.copy(statusText = failMsg) }
                                    overlays?.announce(failMsg)
                                    speakSynced(failMsg)
                                    stepSpoken = true
                                }
                                break
                            }
                            lastSucceededAct = act
                            if (SkydiveVoiceSubmission.isSubmit(act)) break
                            continue
                        }
                        when (act.type) {
                            "done" -> {
                                val summary = decision.say.ifBlank { decision.label.ifBlank { "已完成" } }
                                rememberTurn(goal, summary)
                                _state.update { it.copy(busy = false, statusText = summary) }
                                val activeStream = streamedTurn
                                if (streamingSpeechUnlocked && activeStream != null && decision.say.isNotBlank()) {
                                    clauses.finish(decision.say, activeStream::offer)
                                    activeStream.finish()
                                } else {
                                    speakSynced(summary)
                                }
                                if (endAfterDone) {
                                    while (playingTts && !closed && generation == startGen) delay(50L)
                                    end(summary, timedOut = true)
                                }
                                return@launch
                            }
                            "need_user" -> {
                                val prompt = decision.say.ifBlank { "此步骤需要你手动确认" }
                                rememberTurn(goal, "需用户确认: $prompt")
                                overlays?.announce(prompt)
                                _state.update { it.copy(busy = false, statusText = prompt) }
                                val activeStream = streamedTurn
                                if (streamingSpeechUnlocked && activeStream != null && decision.say.isNotBlank()) {
                                    clauses.finish(decision.say, activeStream::offer)
                                    activeStream.finish()
                                } else {
                                    speakSynced(prompt)
                                }
                                return@launch
                            }
                            "codex_handoff" -> {
                                streamedTurn?.finish()
                                enqueueHandoff(goal, act.text, snap, startGen)
                                return@launch
                            }
                            "zoom" -> {
                                pendingZoom = observeZoom(act, source, goal, prevSigs)
                                history += "step $step: zoom -> " + if (pendingZoom != null) "ok" else "unavailable"
                                break
                            }
                            else -> {
                                val fresh = if (bIdx == 0 || act.elementId != null || act.targetLabel.isNotBlank()) source
                                    else observeScreen(prevSigs, treeOnly = !SkydiveActionGuard.requiresOcr(act, snap))
                                if (fresh !== source && act.type != "wait" && (fresh.screen.packageName != source.screen.packageName ||
                                        fresh.window != source.window || act.hasCoords &&
                                        !SkydiveActionGuard.targetStillMatches(act, source.screen, fresh.screen))) {
                                    history += "step $step: stale_screen, replan remaining actions"
                                    break
                                }
                                val ok = executeGuarded(act, fresh, goal, startGen)
                                ensureActive()
                                if (closed || generation != startGen || !v.current()) return@launch
                                recordAction(step, act, ok, fresh)
                                if (!ok) {
                                    if (stopOnFailure(act)) return@launch
                                    val failMsg = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                                        act, decision.say, ok = false,
                                        diagnostic = lastActionDiagnostic, userMessage = lastActionUserMessage,
                                    )
                                    if (failMsg != null) {
                                        _state.update { it.copy(statusText = failMsg) }
                                        overlays?.announce(failMsg)
                                        speakSynced(failMsg)
                                        stepSpoken = true
                                    }
                                    break
                                }
                                lastSucceededAct = act
                                if (SkydiveVoiceSubmission.isSubmit(act)) break
                            }
                        }
                    }
                    if (!stepSpoken && lastSucceededAct != null) {
                        SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                            action = lastSucceededAct!!,
                            decisionSay = decision.say,
                            ok = true,
                            diagnostic = "",
                            userMessage = "",
                        )?.let { speakSynced(it) }
                    }
                    streamedTurn?.finish()
                }
                // All other exits return from launch. Only natural exhaustion gets this message.
                ensureActive()
                if (closed || generation != startGen || !v.current()) return@launch
                val pause = progress.limitMessage(MAX_STEPS_PER_GOAL)
                rememberTurn(goal, pause)
                overlays?.announce(pause)
                _state.update { it.copy(busy = false, statusText = pause) }
                speakSynced(pause)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SolUniversalSkydive", "Goal interrupted: " + e.javaClass.simpleName)
                if (generation == startGen && !closed) {
                    val message = if (question != null) "回答中断，未操作手机。" else "这次操作没完成，请再试一次"
                    _state.update { it.copy(statusText = message) }
                }
            } finally {
                pendingTools?.let { feedback ->
                    feedback.channel.finishTools(feedback.calls, feedback.ok, feedback.detail, feedback.epoch)
                    reconnectIfRetired(feedback.channel)
                }
                if (generation == startGen) {
                    checkReceipt = null
                    activeGoalJob = null
                    _state.update { it.copy(busy = false) }
                    touchSessionActivity()
                    resumePhase()
                }
            }
        }
    }

    private fun renderInk(ink: SolUniversalSkydiveEngine.InkInstruction) {
        if (slotHumanTakenOver || (ink.kind != "clear" && !ink.hasCoords)) return
        if (virtualScreenMode) {
            boundVd?.let { vd ->
                val tint = ai.sol.next.os.SolScreenInkOverlay.parseInkColor(ink.color).toLong() and 0xFFFFFFFFL
                val radius = if (ink.kind == "caption") 0 else ink.radius
                when (ink.kind) {
                    "clear" -> ai.sol.next.bg.SkydiveVirtualHud.clear(vd.displayId)
                    "arrow" -> ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(
                        displayId = vd.displayId,
                        nx1 = ink.x.toFloat(),
                        ny1 = ink.y.toFloat(),
                        nx2 = ink.x2.toFloat(),
                        ny2 = ink.y2.toFloat(),
                        gestureMs = 1_200L,
                        label = ink.text,
                    )
                    else -> ai.sol.next.bg.SkydiveVirtualHud.emitHighlight(
                        displayId = vd.displayId,
                        nx1 = (ink.x - radius).coerceIn(0, 999).toFloat(),
                        ny1 = (ink.y - radius).coerceIn(0, 999).toFloat(),
                        nx2 = (ink.x + radius).coerceIn(0, 999).toFloat(),
                        ny2 = (ink.y + radius).coerceIn(0, 999).toFloat(),
                        label = ink.text,
                        style = if (ink.kind == "caption") "caption" else "circle",
                        colorArgb = tint,
                    )
                }
                vd.boostPreview(1_200L)
            }
        } else {
            val payloads = SolUniversalSkydiveEngine.toOverlayInkPayloads(ink, captureW, captureH)
            for (p in payloads) {
                overlays?.draw(p, captureW, captureH)
            }
        }
    }

    private suspend fun quietInput(expected: Long, input: suspend () -> Boolean): Boolean {
        val capture = captureGeneration
        val result = speakerChecks.withQuietInput(capture, actionLane, current = {
            !closed && generation == expected && (capture == captureGeneration || muted)
        }, input = input)
        if (result != true && generation == expected && !closed &&
            (result == null || lastActionDiagnostic == "voice_input_pending" ||
                (speakerChecks.waiting(captureGeneration) && !SkydiveVoiceActionSync.terminalFailure(lastActionDiagnostic)))) {
            // A proposal that outlived the speech window is no longer fresh.
            // Do not ask the model to retry it or narrate a failure over speech.
            lastActionDiagnostic = "voice_input_pending"
            lastActionUserMessage = ""
            _state.update { it.copy(statusText = "听到新的语音，已暂停这一步") }
        }
        return result == true
    }

    private suspend fun executeGuarded(
        action: SolUniversalSkydiveEngine.ActionInstruction,
        source: Observation,
        goal: String,
        expectedGeneration: Long,
    ): Boolean = quietInput(expectedGeneration) { executeGuardedLocked(action, source, goal, expectedGeneration) }

    private suspend fun executeGuardedLocked(
        action: SolUniversalSkydiveEngine.ActionInstruction,
        source: Observation,
        goal: String,
        expectedGeneration: Long,
        verifiedLaunch: String? = null,
        stillOwned: () -> Boolean = { true },
    ): Boolean {
        currentCoroutineContext().ensureActive()
        lastActionDiagnostic = ""
        lastActionUserMessage = ""
        fun current() = !closed && expectedGeneration == generation && !slotHumanTakenOver &&
            overlays?.editingLiveText != true && vision?.current() == true &&
            dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } != false
        fun reject(message: String): Boolean {
            lastActionDiagnostic = message
            return false
        }
        // Wait before (never after) revalidating the page and target.
        if (SkydiveLiveControl.paced(action.type)) SkydivePace.beforeAction(app)
        if (speakerChecks.waiting(captureGeneration)) return reject("voice_input_pending")
        if (!current()) return false
        val verifyOcr = SkydiveActionGuard.requiresOcr(action, source.screen)
        suspend fun checkTarget() = captureSpatialSnapshot(emptySet(), treeOnly = !verifyOcr,
            includeJpeg = false, verifyOcr = verifyOcr).first
        val vd = boundVd
        val live = if (vd != null) {
            if (!vd.aliveCached || vd.isSecureProtected || vd.displayId != source.displayId) return reject("protected_display")
            val pkg = withContext(Dispatchers.IO) { vd.topPackage().trim() }
            if (!SkydiveActionPolicy.sameScreen(source.screen.packageName, source.window, pkg, quickVirtualWindowSig(vd.displayId))) {
                return reject("stale_screen (window or package changed)")
            }
            if (action.hasCoords || action.type == "type_text" || action.type == "press_key") checkTarget()
            else source.screen
        } else {
            if (virtualScreenMode) return reject("stale_screen (display lost)")
            if (action.type in listOf("back", "home", "recents", "open_app", "spotlight", "wait")) source.screen else {
                val window = resolveSafeWindow() ?: return reject("protected_window")
                if (source.window != window.first.toString()) return reject("stale_screen (window changed)")
                checkTarget()
            }
        }
        if (verifyOcr && !sameSurface(source)) return reject("stale_screen (OCR window changed)")
        var effectiveAction = action
        if (!SkydiveActionGuard.targetStillMatches(action, source.screen, live)) {
            // System-1 Target-Drift Rescue: if a banner/header shifted the exact same non-sensitive element,
            // re-lock its fresh coordinates in <2ms instead of failing stale_screen and burning a cloud turn!
            val rescued = SkydiveLiveFrameAnalyzer.rescueDriftedTarget(action, source.screen, live)
                ?.takeIf { SkydiveActionGuard.allows(it, live, goal, false, app.settings.currentSensitivePolicy()) }
                ?: return reject("stale_screen (target changed)")
            effectiveAction = rescued
        }
        if (!SkydiveActionGuard.allows(effectiveAction, live, goal, false, app.settings.currentSensitivePolicy())) return reject("protected_target")
        if (!current()) return false
        if (speakerChecks.waiting(captureGeneration)) return reject("voice_input_pending")
        if (!playingTts) phase(SkydiveVoicePhase.ACTING)
        val settled = effectiveAction.type in listOf("click", "double_click", "long_press", "scroll", "drag", "open_app", "type_text", "wait") ||
            SkydiveVoiceSubmission.isSubmit(effectiveAction)
        val baseline = if (settled) null else vd?.captureLumaBaseline()
        if (vd == null && effectiveAction.type == "type_text" && effectiveAction.hasCoords) {
            val editor = SkydiveActionGuard.editorForInput(effectiveAction, live) ?: return reject("stale_screen (ambiguous editor)")
            if (!editor.focused) {
                if (!executeAction(effectiveAction.copy(type = "click"))) return reject("no_ui_change (focus rejected)")
                val deadline = SystemClock.uptimeMillis() + 280L
                while (true) {
                    if (!current() || resolveSafeWindow()?.first?.toString() != source.window) return reject("stale_screen (focus changed)")
                    val page = captureSpatialSnapshot(emptySet(), treeOnly = true).first
                    if (!SkydiveActionGuard.allows(effectiveAction, page, goal, false, app.settings.currentSensitivePolicy())) {
                        return reject("protected_target")
                    }
                    if (SkydiveActionGuard.editorForInput(effectiveAction, page)?.focused == true) break
                    if (SystemClock.uptimeMillis() >= deadline) return reject("stale_screen (editor not focused)")
                    delay(35L)
                }
            }
        }
        if (!current()) return false
        val ok = if (verifiedLaunch != null) {
            if (!virtualScreenMode || effectiveAction.type != "open_app" || !stillOwned()) return false
            touchSessionActivity()
            executeActionOnVirtualDisplay(effectiveAction, verifiedLaunch, stillOwned)
        } else executeAction(effectiveAction)
        if (!ok || !current()) return false
        when {
            effectiveAction.type == "wait" -> delay(effectiveAction.waitMs)
            vd != null && baseline != null -> vd.skydiveSettle(baseline.first, baseline.second,
                minWaitMs = 35L, quietWindowMs = 55L, maxWaitMs = 260L)
            vd == null -> {
                delay(60L)
                val deadline = SystemClock.uptimeMillis() + if (effectiveAction.type == "open_app") 680L else 80L
                while (SystemClock.uptimeMillis() < deadline && current() &&
                    captureSpatialSnapshot(emptySet(), treeOnly = true).first.layoutHash == source.screen.layoutHash
                ) delay(25L)
            }
        }
        return true
    }

    /** Bound the binary upload before Base64. Resize once before the expensive encoder on high-DPI displays. */
    private fun encodeBudgetedJpegBase64(bmp: Bitmap): String? {
        val out = ByteArrayOutputStream(64 * 1024)
        var scaled: Bitmap? = null
        try {
            for (edge in intArrayOf(1280, 960, 720)) {
                val scale = minOf(1f, edge.toFloat() / maxOf(bmp.width, bmp.height))
                if (scale == 1f && edge < 1280) continue
                val working = if (scale == 1f) bmp else {
                    scaled?.takeIf { it !== bmp }?.recycle()
                    Bitmap.createScaledBitmap(bmp, (bmp.width * scale).roundToInt().coerceAtLeast(1),
                        (bmp.height * scale).roundToInt().coerceAtLeast(1), true).also { scaled = it }
                }
                for (quality in intArrayOf(78, 64)) {
                    out.reset()
                    if (!working.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                    if (out.size() <= 260_000) return Base64.getEncoder().encodeToString(out.toByteArray())
                }
            }
            return null
        } finally {
            scaled?.takeIf { it !== bmp && !it.isRecycled }?.recycle()
        }
    }

    private fun quickVirtualWindowSig(displayId: Int): String = app.skydiveCore.quickWindowSig(displayId)

    private suspend fun executeAction(act: SolUniversalSkydiveEngine.ActionInstruction): Boolean {
        lastActionUserMessage = ""
        if (overlays?.editingLiveText == true) {
            lastActionDiagnostic = "protected_window"
            return false
        }
        if (speakerChecks.waiting(captureGeneration)) {
            lastActionDiagnostic = "voice_input_pending"
            return false
        }
        lastActionDiagnostic = ""
        touchSessionActivity()
        if (virtualScreenMode) {
            return executeActionOnVirtualDisplay(act)
        }
        val access = ax ?: return false
        val g = gesture ?: return false
        fun normToPicX(nx: Int) = (nx * (captureW - 1) / 1000.0).roundToInt().coerceIn(0, captureW - 1)
        fun normToPicY(ny: Int) = (ny * (captureH - 1) / 1000.0).roundToInt().coerceIn(0, captureH - 1)

        return when (act.type) {
            "back" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "recents" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "spotlight" -> openAppDrawer()
            "wait" -> true
            "open_app" -> launchAppByName(act.text)
            "open_url" -> {
                val url = SkydiveInput.safeUrl(act.text) ?: return false
                if (resolveSafeWindow() == null) return false
                val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching {
                    access.startActivity(intent, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(0).toBundle())
                    true
                }.getOrDefault(false)
            }
            "pinch" -> {
                if (resolveSafeWindow() == null) return false
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject().put("x", normToPicX(act.x)).put("y", normToPicY(act.y))
                    .put("scale", act.scale.toDouble())
                ownGestureInFlight = true
                try {
                    g.apply("pinch", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "click", "double_click", "long_press" -> {
                if (resolveSafeWindow() == null) return false
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject()
                    .put("x", normToPicX(act.x))
                    .put("y", normToPicY(act.y))
                    .put("mouse_button", if (act.type == "long_press") "right" else "left")
                    .put("clicks", if (act.type == "double_click") 2 else 1)
                ownGestureInFlight = true
                try {
                    g.apply("click", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "drag" -> {
                if (resolveSafeWindow() == null) return false
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject()
                    .put("from_x", normToPicX(act.x))
                    .put("from_y", normToPicY(act.y))
                    .put("to_x", normToPicX(act.toX))
                    .put("to_y", normToPicY(act.toY))
                ownGestureInFlight = true
                try {
                    g.apply("drag", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "scroll" -> {
                if (resolveSafeWindow() == null) return false
                val (fx, fy, tx, ty) = SolUniversalSkydiveEngine.scrollPath(act)
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject()
                    .put("from_x", normToPicX(fx))
                    .put("from_y", normToPicY(fy))
                    .put("to_x", normToPicX(tx))
                    .put("to_y", normToPicY(ty))
                ownGestureInFlight = true
                try {
                    g.apply("drag", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "type_text" -> {
                val safe = resolveSafeWindow() ?: return false
                overlays?.dismissGreeting()
                val job = currentCoroutineContext()[Job]
                // Keep the actual node pinned across all attempts. A different editor in the same window
                // must not receive the request, even when its original text happens to be identical.
                val editor = access.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
                try {
                    fun stillSafe() = job?.isActive == true && !closed && vision?.current() == true && editor.refresh() &&
                        editor.windowId == safe.first && editor.packageName?.toString() == safe.second &&
                        SolShellUiTree.focusedEditorKey(0, editor) != null && resolveSafeWindow()?.let {
                            it.first == safe.first && it.second == safe.second
                        } == true
                    fun canWrite() = stillSafe() && !speakerChecks.waiting(captureGeneration)
                    val outcome = SkydiveActionPolicy.verifyText(act.text, act.clear, read = {
                        if (!stillSafe()) null else if (editor.isShowingHintText) "" else editor.text?.toString().orEmpty()
                    }, signals = ai.sol.next.bg.SkydiveReadback.mainWindow(safe.second)) { method, original, expected ->
                        if (!canWrite() || SolShellUiTree.focusedEditorKey(0, editor, original) == null) false else when (method) {
                            SkydiveActionPolicy.Write.SET_TEXT -> editor.performAction(
                                AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, expected)
                                },
                            )
                            SkydiveActionPolicy.Write.PASTE -> access.performClipboardPasteOnDisplay(0, expected, clearFirst = true)
                            SkydiveActionPolicy.Write.IME -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                safe.third?.windowId == safe.first && SolShellUiTree.selectVerifiedDraft(0, editor, original) &&
                                canWrite() && safe.third == access.currentImeBinding() && SolA11yImeInjector.commitTextDirect(
                                    access, safe.third, expected, clearFirst = false, expectedPackage = safe.second,
                                )
                            SkydiveActionPolicy.Write.INJECT -> false
                        }
                    }
                    if (!outcome.changed) lastActionDiagnostic = "no_ui_change (${outcome.mode})"
                    outcome.changed && (!act.submit || (canWrite() && access.performImeAction("enter")))
                } finally {
                    runCatching { editor.recycle() }
                }
            }
            "press_key" -> {
                val safe = resolveSafeWindow() ?: return false
                overlays?.dismissGreeting()
                !speakerChecks.waiting(captureGeneration) &&
                    SkydiveInput.pressDefault(access, act.key, safe.first, safe.second, safe.third, ::openAppDrawer)
            }
            else -> false
        }
    }

    private suspend fun executeActionOnVirtualDisplay(
        act: SolUniversalSkydiveEngine.ActionInstruction, verifiedLaunch: String? = null,
        stillOwned: () -> Boolean = { true },
    ): Boolean =
        withContext(Dispatchers.IO) {
            val vd = boundVd ?: return@withContext false
            val slotId = boundSlotId ?: return@withContext false
            val job = currentCoroutineContext()[Job]
            fun canAct() = job?.isActive == true && stillOwned() && !closed && !slotHumanTakenOver && boundVd === vd &&
                dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } != false &&
                app.vscreenPool.ownsSkydiveDisplay(slotId, vd) && vision?.current() == true
            // Recheck before each new injection, but keep verifying an event
            // already dispatched. In particular never replay an uncertain Enter.
            fun canInput() = canAct() && !speakerChecks.waiting(captureGeneration)
            fun verified(out: ai.sol.next.bg.SkydiveActionOutcome): Boolean {
                if (!out.changed) lastActionDiagnostic = when {
                    out.mode.startsWith("protected_") || out.mode.startsWith("stale_") -> out.mode
                    else -> "no_ui_change (${out.mode})"
                }
                return out.changed
            }
            suspend fun submitOnce(pkg: String, win: String): Boolean {
                // A changed frame can be an editor cursor or a suggestion. Verify a native
                // transition after Enter, even when the input transport loses its reply.
                fun read() = app.skydiveCore.readScreenTree(vd, recordState = false, refreshNodes = true,
                    sequenceRead = true, freshShell = true)
                fun sameEditor() = canAct() && pkg.isNotBlank() && pkg == vd.topPackage().trim() &&
                    win == quickVirtualWindowSig(vd.displayId) && !speakerChecks.waiting(captureGeneration)
                lastActionDiagnostic = "submit_unconfirmed"
                if (!sameEditor()) return false
                val before = read()
                if (before.displayId != vd.displayId || before.pkg != pkg || before.translatedRoot ||
                    before.items.isEmpty() || before.items.any { it.isPassword } ||
                    (act.type == "type_text" && before.items.singleOrNull { it.editable && it.focused } == null) ||
                    !sameEditor()) return false
                val confirmed = SkydiveVoiceSubmission.once(::canAct,
                    send = { SkydiveInput.pressVirtual(vd, "enter", ::sameEditor) },
                    verify = {
                        val deadline = SystemClock.uptimeMillis() + 750L
                        var visible = false
                        while (canAct()) {
                            val seen = vd.frameSequence.value
                            val after = read()
                            val nowWindow = quickVirtualWindowSig(vd.displayId)
                            val changed = win.isNotBlank() && nowWindow.isNotBlank() && nowWindow != win
                            if (SkydiveVoiceSubmission.confirmed(before, after, changed)) {
                                visible = true
                                break
                            }
                            val remaining = deadline - SystemClock.uptimeMillis()
                            if (remaining <= 0 || !canAct()) break
                            SkydiveFeedback.waitForPulse(vd.frameSequence, seen, minOf(85L, remaining), minGap = 30L)
                        }
                        visible
                    })
                if (confirmed) lastActionDiagnostic = ""
                return confirmed
            }
            if (!canInput()) return@withContext false
            vd.boostPreview(if (act.type == "open_app") 5_000L else 1_500L)
            val ok = when (act.type) {
                "wait" -> true
                "back" -> vd.injectKey(android.view.KeyEvent.KEYCODE_BACK)
                "home", "spotlight" -> {
                    vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME) ||
                        (canInput() && vd.injectKey(android.view.KeyEvent.KEYCODE_HOME))
                }
                "recents" -> vd.injectKey(android.view.KeyEvent.KEYCODE_APP_SWITCH)
                "open_app" -> {
                    val pkg = verifiedLaunch ?: ai.sol.next.bg.SkydiveVirtualCore.lookupFastAppAlias(act.text)
                        ?.takeIf { packageManager.getLaunchIntentForPackage(it) != null }
                        ?: resolveLaunchablePackage(act.text)
                    if (pkg == null) {
                        lastActionDiagnostic = "app_not_installed"
                        lastActionUserMessage = "手机里没有找到「${act.text}」"
                        return@withContext false
                    }
                    val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                        ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
                    if (d0Fg.equals(pkg, ignoreCase = true)) {
                        val message = "「${act.text}」正在主屏前台使用，请先切回 Codex Go，再让我在虚拟屏打开。"
                        lastActionDiagnostic = "already_on_main_display"
                        lastActionUserMessage = message
                        _state.update { it.copy(statusText = message) }
                        overlays?.announce(message)
                        return@withContext false
                    }
                    if (!canInput()) return@withContext false
                    val pool = app.vscreenPool
                    val launch = pool.reserveVoiceLaunch(slotId, vd, pkg, act.text, dockTicket != null)
                    if (launch == null) {
                        lastActionDiagnostic = "launch_conflict"
                        return@withContext false
                    }
                    var confirmed = false
                    var applied = false
                    try {
                        if (!canInput()) return@withContext false
                        pool.ensureSlotVisibleForSkydive(slotId)
                        vd.setPreviewVisible(true)
                        vd.boostPreview(5_000L)
                        val alreadyTop = vd.topPackage().equals(pkg, ignoreCase = true)
                        val started = alreadyTop || (canInput() && vd.startApp(pkg))
                        var foreground = false
                        if (started) {
                            // Heavy e-commerce apps (e.g., Taobao) take 4–6.5s on cold start; warm apps still finish <300ms.
                            val deadline = SystemClock.uptimeMillis() + 6_500L
                            while (SystemClock.uptimeMillis() < deadline && canAct()) {
                                val fg = vd.topPackage().ifBlank { SolOsAccessibilityService.foregroundPackageForDisplay(vd.displayId) }
                                if (fg.equals(pkg, ignoreCase = true) &&
                                    vd.displayState.value == ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.ACTIVE
                                ) {
                                    foreground = true
                                    break
                                }
                                vd.requestImmediateFrameAndAwait(90L)
                            }
                            // Cold-start splash guard: let bare splash logo transition to interactive UI (up to 400ms).
                            if (foreground && !alreadyTop && canAct() && app.skydiveCore.readScreenTree(vd, recordState = false).items.size <= 1) {
                                val splashDeadline = SystemClock.uptimeMillis() + 400L
                                while (SystemClock.uptimeMillis() < splashDeadline && canAct()) {
                                    delay(80L)
                                    if (app.skydiveCore.readScreenTree(vd, recordState = false).items.size >= 2) break
                                }
                            }
                        }
                        if (foreground && canAct()) {
                            vd.requestImmediateFrame()
                            confirmed = vd.topPackage().trim().equals(pkg, true) &&
                                vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE && canAct()
                        }
                    } finally {
                        applied = pool.finishVoiceLaunch(slotId, launch, confirmed && job?.isActive == true && !closed)
                    }
                    if (applied && canAct()) {
                        SolSkydiveRecentApps.record(this@SolUniversalSkydiveService, pkg)
                        pool.ensureSlotVisibleForSkydive(slotId)
                        true
                    } else {
                        lastActionDiagnostic = "no_ui_change (launch_unconfirmed)"
                        lastActionUserMessage = "「${act.text}」加载较慢，虚拟屏还在渲染中，请稍候或再试一次。"
                        false
                    }
                }
                "click", "double_click", "long_press" -> {
                    val (nx, ny) = if (act.elementId != null || act.targetLabel.isNotBlank()) {
                        act.x to act.y
                    } else ai.sol.next.bg.SolTapSnap.snapNormalizedOnDisplay(
                        displayId = vd.displayId,
                        nx = act.x.coerceIn(0, 999),
                        ny = act.y.coerceIn(0, 999),
                        inputWidth = vd.inputWidth,
                        inputHeight = vd.inputHeight,
                    )
                    val isLong = act.type == "long_press"
                    val isDouble = act.type == "double_click"
                    verified(app.skydiveCore.performVerifiedTap(
                        vd, nx, ny, longPress = isLong, clicks = if (isDouble) 2 else 1,
                        label = if (isDouble) "双击" else if (isLong) "长按" else "点击", canAct = ::canInput,
                    ))
                }
                "drag" -> {
                    val x1 = act.x.coerceIn(0, 999)
                    val y1 = act.y.coerceIn(0, 999)
                    val x2 = act.toX.coerceIn(0, 999)
                    val y2 = act.toY.coerceIn(0, 999)
                    val dur = ai.sol.next.bg.SolAntiFlingSwipe.computeDurationMs(x1, y1, x2, y2, 280L)
                    ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(vd.displayId, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), dur, "滑动")
                    verified(app.skydiveCore.performVerifiedSwipe(vd, x1, y1, x2, y2, 280L, canAct = ::canInput))
                }
                "open_url" -> {
                    val url = SkydiveInput.safeUrl(act.text) ?: return@withContext false
                    ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "打开链接…")
                    canInput() && vd.startUri(Intent.ACTION_VIEW, url)
                }
                "pinch" -> {
                    val cx = act.x.coerceIn(0, 999)
                    val cy = act.y.coerceIn(0, 999)
                    val scale = act.scale.coerceIn(0.25f, 4.0f)
                    ai.sol.next.bg.SkydiveVirtualHud.emitPinch(vd.displayId, cx.toFloat(), cy.toFloat(), scale, 320L)
                    canInput() && vd.injectPinchNorm(cx, cy, scale, 320L)
                }
                "scroll" -> {
                    val (fx, fy, tx, ty) = SolUniversalSkydiveEngine.scrollPath(act)
                    val standard = !act.hasCoords
                    val span = maxOf(kotlin.math.abs(tx - fx), kotlin.math.abs(ty - fy))
                    val dur = if (standard) ai.sol.next.bg.SolAntiFlingSwipe.scrollDurationMs(span)
                        else ai.sol.next.bg.SolAntiFlingSwipe.computeDurationMs(fx, fy, tx, ty, 280L)
                    val total = if (standard) dur + ai.sol.next.bg.SolAntiFlingSwipe.SCROLL_TAIL_MS else dur
                    ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(vd.displayId, fx.toFloat(), fy.toFloat(), tx.toFloat(), ty.toFloat(), total, "滚动")
                    verified(app.skydiveCore.performVerifiedSwipe(vd, fx, fy, tx, ty, dur,
                        standardScroll = standard, canAct = ::canInput))
                }
                "type_text" -> {
                    val pkg = vd.topPackage().trim()
                    val win = quickVirtualWindowSig(vd.displayId)
                    fun sameEditorScreen() = canAct() && SkydiveActionPolicy.sameScreen(
                        pkg, win, vd.topPackage().trim(), quickVirtualWindowSig(vd.displayId),
                    ) && !speakerChecks.waiting(captureGeneration)
                    if (act.hasCoords) {
                        fun editorAtPoint() = app.skydiveCore.readScreenTree(vd, recordState = false).items
                            .singleOrNull { it.editable && !it.isPassword && act.x in it.nl..it.nr && act.y in it.nt..it.nb }
                        val target = editorAtPoint()
                        if (target == null) {
                            lastActionDiagnostic = "stale_screen (ambiguous editor)"
                            return@withContext false
                        }
                        if (!target.focused) {
                            val focus = app.skydiveCore.performVerifiedTap(vd, act.x, act.y,
                                label = "聚焦输入框", boundTarget = target, focusOnly = true, canAct = ::sameEditorScreen)
                            val focused = app.skydiveCore.readScreenTree(vd, recordState = false).items.singleOrNull {
                                it.focused && SkydiveActionPolicy.matchesTargetEditor(it, target, act.x, act.y)
                            }
                            if (focus.mode.startsWith("protected_") || !sameEditorScreen() || focused == null) {
                                lastActionDiagnostic = if (focus.mode.startsWith("protected_")) focus.mode else "stale_screen (editor not focused)"
                                return@withContext false
                            }
                        }
                    }
                    if (!sameEditorScreen()) return@withContext false
                    ai.sol.next.bg.SkydiveVirtualHud.emitType(vd.displayId,
                        if (act.hasCoords) act.x.toFloat() else -1f, if (act.hasCoords) act.y.toFloat() else -1f, act.text)
                    val typed = verified(app.skydiveCore.performVerifiedText(vd, act.text, act.clear, ::sameEditorScreen))
                    if (!typed || !act.submit) typed else submitOnce(pkg, win)
                }
                "press_key" -> if (SkydiveVoiceSubmission.isSubmit(act))
                    submitOnce(vd.topPackage().trim(), quickVirtualWindowSig(vd.displayId))
                    else SkydiveInput.pressVirtual(vd, act.key, ::canInput)
                else -> false
            }
            runCatching {
                app.bgHelper.runShellCommand("${ai.sol.next.bg.SolBgShellService.INTERNAL_FOCUS_DISPLAY0_IF_SAFE_CMD_PREFIX}${vd.displayId}")
            }
            ok
        }

    private fun resolveLaunchablePackage(query: String): String? {
        SolSkydiveHomeActivity.resolveCachedPackage(query)?.takeIf { it != packageName }?.let { return it }
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return null
        val pm = packageManager
        val apps = runCatching { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0) }.getOrDefault(emptyList())
        val names = apps.mapNotNull { ri ->
            val pkg = ri.activityInfo.packageName.takeIf { it != packageName } ?: return@mapNotNull null
            val label = runCatching { ri.loadLabel(pm).toString().lowercase(Locale.ROOT) }.getOrDefault("")
            pkg to label
        }
        val exact = names.filter { (pkg, label) -> label == q || pkg.equals(q, true) }
        return (if (exact.isNotEmpty() || q.length < 2) exact else names.filter { (_, label) -> label.contains(q) })
            .map { it.first }.distinct().singleOrNull()
    }

    private fun openAppDrawer(): Boolean {
        val access = ax ?: return false
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        val launcherPkg = home?.activityInfo?.packageName
        if (speakerChecks.waiting(captureGeneration)) return false
        if (launcherPkg != null) {
            val ok = runCatching {
                access.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(launcherPkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return !speakerChecks.waiting(captureGeneration) &&
            access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    private suspend fun launchAppByName(query: String): Boolean {
        val access = ax ?: return false
        val session = vision ?: return false
        val expected = generation
        val capture = captureGeneration
        val ticket = dockTicket
        return launchCurrentVoiceApp(
            current = {
                ownsLiveSession() && generation == expected && capture == captureGeneration && dockTicket === ticket &&
                    !virtualScreenMode && boundVd == null && !slotHumanTakenOver && overlays?.editingLiveText != true &&
                    ax === access && SolOsAccessibilityService.instance === access && vision === session && session.current() &&
                    !speakerChecks.waiting(capture) && pendingAsr.get() == 0
            },
            resolve = {
                resolveLaunchablePackage(query)?.let { pkg ->
                    packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            },
            launch = { intent ->
                runCatching {
                    access.startActivity(intent)
                    true
                }.getOrDefault(false)
            },
        )
    }

    // ── Continuous Voice Listening (4-Tier Cascade: Cloud ASR -> Offline SenseVoice -> Verified System ASR -> Auto-Provision SenseVoice) ──

    private fun hasValidatedInternet() = runCatching {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }.getOrDefault(true)

    private fun startContinuousVoice(warmTransport: Boolean = true) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.update { it.copy(statusText = "未授麦克风权限，无法进入实时语音") }
            return
        }
        phase(SkydiveVoicePhase.LISTENING)
        if (voiceAudioRouter == null) {
            voiceAudioRouter = SolVoiceAudioRouter(this) { transient ->
                if (!transient && !closed) {
                    _state.update { it.copy(statusText = "音频焦点被其他通话占用，麦克风正在保持连接") }
                }
            }.also { router ->
                router.onRouteChanged = { route, headset ->
                    if (!closed && routeName != route) {
                        val changed = routeName.isNotBlank()
                        routeName = route
                        headsetActive = headset
                        _state.update { it.copy(headsetActive = headset) }
                        if (headset) { micGateEchoUntilMs = 0; echoUntilMs = 0 }
                        if (changed) {
                            routeGeneration++
                            stopActiveRecorder()
                        }
                    }
                }
                router.acquireFocus(exclusive = false, mayDuck = true)
                router.engageCommunication()
                headsetActive = router.isHeadsetActive()
                _state.update { it.copy(headsetActive = headsetActive) }
            }
        }
        stopActiveRecorder()
        transcription.interrupt()
        voiceJob?.cancel()
        voiceJob = scope.launch {
            // Tier 1: User-configured BYOK Cloud ASR (Voice profile or SolVoiceAsrPrefs; strictly skipped in LOCAL_ONLY mode)
            val policy = MobileVoicePolicy(app)
            val rtVoiceCfg = app.realtimeVoicePrefs.state.value
            val localOnly = rtVoiceCfg.engineMode == SolVoiceEngineMode.LOCAL_ONLY
            if (warmTransport && !localOnly && !muted) launch(Dispatchers.IO) {
                if (!closed && !muted && app.realtimeVoicePrefs.state.value.engineMode != SolVoiceEngineMode.LOCAL_ONLY)
                    runCatching { app.mesh.warmConnections() }
            }
            val selectedProfile = if (localOnly) null else app.ccSwitch.explicitModuleProfile("voice")
            val dockRoute = DockVoiceRoute.from(selectedProfile)?.takeIf { it.recognizes }
            val legacy = if (localOnly || dockRoute != null) null else app.liveVoice.asrPrefs.state.value
            val cloudConfig = if (legacy == null) null else {
                app.realtimeVoicePrefs.getCloudAsrConfig()
                    .takeIf { it.configured && it.provider != SolAsrProvider.SYSTEM_NATIVE && it.provider != SolAsrProvider.SOL_FREE_CLOUD }
                    ?: legacy.takeIf { it.configured && it.provider != SolAsrProvider.SYSTEM_NATIVE && it.provider != SolAsrProvider.SOL_FREE_CLOUD }
            }
            if (dockRoute != null || cloudConfig != null) {
                val owner = currentOwner()
                val changed = java.util.concurrent.atomic.AtomicBoolean(false)
                fun selected() = !closed && active === this@SolUniversalSkydiveService && !changed.get() &&
                    owner == currentOwner() && policy.permitsCloud() &&
                    sameVoiceRoute(selectedProfile, app.ccSwitch.explicitModuleProfile("voice")) &&
                    (legacy == null || legacy == app.liveVoice.asrPrefs.state.value)
                val session = DockLiveAsr(SystemClock::elapsedRealtime)
                val cloudHttp = if (cloudConfig == null) null else SolCloudAsrClient.sharedVoiceHttp.newBuilder()
                    .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build()
                val idle = "实时语音监听中（${cloudConfig?.provider?.labelZh ?: "云端语音"}）· 请直接开口"
                _state.update { it.copy(statusText = idle) }
                val watcher = launch {
                    merge(app.realtimeVoicePrefs.configVersion.map { Unit }, app.ccSwitch.state.map { Unit },
                        app.auth.account.map { Unit }, app.liveVoice.asrPrefs.state.map { Unit }).first { !selected() }
                    if (closed || active !== this@SolUniversalSkydiveService) return@launch
                    changed.set(true)
                    // A newly selected endpoint needs a fresh, intentional microphone period.
                    setMicrophoneMuted(true)
                    stopActiveRecorder()
                }
                val backup = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                val warmup = SpeechFallbackWarmup()
                // The direct endpoint alone owns its 404 hold. A preview cannot extend
                // that hold, decide whether to upload, or bypass the normal local callback.
                val preview = if (dockRoute == null) null else LocalDecodeWindow(
                    CoroutineScope(coroutineContext + bgAsrDispatcher),
                    cacheOnlyWhile = { stamp ->
                        !closed && !muted && !playingTts && backup.isLoaded &&
                            stamp == captureGeneration && session.mayPrepareFallback(stamp)
                    },
                ) { pcm ->
                    val capture = captureGeneration
                    fun permitted() = !muted && !playingTts && capture == captureGeneration &&
                        session.mayPrepareFallback(capture) && selected() && backup.isModelDownloaded &&
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (!permitted()) return@LocalDecodeWindow ""
                    val text = backup.transcribe(
                        pcm16 = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(pcm),
                        languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO, withItn = true,
                    ).text.trim()
                    if (permitted()) text else ""
                }
                fun prepareBackup() {
                    warmup.onSpeech(this, bgAsrDispatcher,
                        eligible = {
                            !muted && !playingTts && selected() &&
                                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        },
                        load = { SpeechFallbackWarmup.loadInstalled(app, backup) },
                        report = { ready -> voiceTrace { "http_local_ready=$ready" } })
                }
                try {
                    runPcmCaptureLoop(idleStatus = idle, shouldExit = changed::get, onSpeech = ::prepareBackup,
                        fallbackPreview = preview) { pcm ->
                        val capture = captureGeneration
                        fun current() = !muted && capture == captureGeneration && selected() &&
                            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        if (!current()) return@runPcmCaptureLoop ""
                        val text = if (dockRoute != null) {
                            dockRoute.transcribeLive(
                                encodePcm16ToWav(pcm), session, capture,
                                localReady = { SolSenseVoiceModelManager.isReady(app) },
                                local = {
                                    val early = preview?.takeBackup(pcm)
                                    when {
                                        !current() -> ""
                                        early != null -> {
                                            voiceTrace { "local_overlap=hit" }
                                            early
                                        }
                                        preview != null -> preview.finalDecode(pcm.size) { transcribeWithInstalledSenseVoice(pcm) }
                                        else -> transcribeWithInstalledSenseVoice(pcm)
                                    }
                                },
                                onDenied = { throw VoiceAuthorizationDenied() },
                                current = ::current,
                            ).orEmpty()
                        } else {
                            // The legacy engine already owns its retry. Keep its typed failure:
                            // a refusal or valid silence must never cause a second interpretation.
                            val result = LiveAsrRequest.execute {
                                if (!current()) return@execute null
                                val engine = SolCloudAsrEngine(client(checkNotNull(cloudHttp)))
                                val samples = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(pcm)
                                engine.transcribeAuto(samples, 16_000, checkNotNull(cloudConfig)).result
                            }
                            when {
                                !current() -> ""
                                result is SolAsrResult.Text -> result.text.trim()
                                result is SolAsrResult.Failure && result.kind == SolAsrResult.Kind.AUTH ->
                                    throw VoiceAuthorizationDenied()
                                result is SolAsrResult.Failure && DockLiveAsr.mayDecodeLegacy(result) ->
                                    transcribeWithInstalledSenseVoice(pcm)
                                else -> ""
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        if (current()) text else ""
                    }
                } finally {
                    watcher.cancel()
                }
                if (changed.get() && !closed && active === this@SolUniversalSkydiveService) {
                    startContinuousVoice(warmTransport = false)
                    if (muted) _state.update { it.copy(statusText = "语音设置已变更，请取消静音后重新说出指令") }
                }
                return@launch
            }

            val managed = if (localOnly) null else app.managedVoice("transcription")
            if (managed != null) {
                val idle = "实时语音监听中（${managed.model.displayName}）· 请直接开口"
                val grant = app.ccSwitch.state.value.managedMedia
                val account = app.auth.account.value
                _state.update { it.copy(statusText = idle, lastError = null) }
                runPcmCaptureLoop(
                    idleStatus = idle,
                    shouldExit = { app.ccSwitch.state.value.managedMedia != grant || app.auth.account.value != account },
                    transcribe = { pcm ->
                        val capture = captureGeneration
                        check(!closed && !muted && managed.isCurrent(app))
                        val text = managed.transcribeAudio(app, encodePcm16ToWav(pcm))
                        text.takeIf { !closed && !muted && capture == captureGeneration && managed.isCurrent(app) }.orEmpty()
                    },
                )
                return@launch
            }

            // Tier 2: Built-in Zero-Config Free Cloud Voice ASR (instant start, 0 API key, 0 MB download;
            // automatically falls back to installed offline SenseVoice on network drop, and exits cleanly
            // to Tier 3/4/5 System SpeechRecognizer when offline without SenseVoice!)
            // Explicit routes (including LAN and loopback) have already been selected above.
            val installed = SolSenseVoiceModelManager.isReady(app)
            if (!localOnly && SkydiveFreeAsr.selected(rtVoiceCfg, SolFreeCloudVoice.isAsrCoolingDown(),
                    offlineReady = installed && !hasValidatedInternet())) {
                val policy = MobileVoicePolicy(app)
                val profile = app.ccSwitch.explicitModuleProfile("voice")
                val owner = currentOwner()
                fun selected() = !closed && policy.transcription == null && policy.permitsCloud() && currentOwner() == owner &&
                    sameVoiceRoute(profile, app.ccSwitch.explicitModuleProfile("voice"))
                val free = SkydiveFreeAsr(SystemClock::elapsedRealtime)
                val lang = rtVoiceCfg.asrLanguage.ifBlank { "auto" }
                val automatic = rtVoiceCfg.engineMode == SolVoiceEngineMode.AUTO && !rtVoiceCfg.hasCloudAsrConfigured
                if (warmTransport && automatic && !muted) launch(Dispatchers.IO) {
                    if (!muted && selected() && hasValidatedInternet() &&
                        !SolFreeCloudVoice.isAsrCoolingDown()) runCatching { SolFreeCloudVoice.warmConnection() }
                }
                val preview = if (automatic && installed) {
                    val engine = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                    launch(bgAsrDispatcher) {
                        val loaded = runCatching { engine.ensureLoaded() }.getOrDefault(false)
                        voiceTrace { "free_asr_local_ready=$loaded" }
                    }
                    val explicit = !profile?.voiceModel.isNullOrBlank() && !sharedTextVoice(app.ccSwitch.state.value, profile)
                    SkydiveFreeAsr.previewLanguage(rtVoiceCfg, installed, explicit)?.let { language ->
                        val languageId = SolSenseVoiceOnDeviceEngine.languageIdForCode(language)
                        LocalDecodeWindow(CoroutineScope(coroutineContext + bgAsrDispatcher)) { pcm ->
                            val capture = captureGeneration
                            fun valid() = !muted && capture == captureGeneration && selected() &&
                                engine.isLoaded && SolSenseVoiceModelManager.isReady(app)
                            if (!valid()) return@LocalDecodeWindow ""
                            val decoded = engine.transcribe(
                                pcm16 = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(pcm),
                                languageId = languageId, withItn = true,
                            )
                            if (valid()) SkydiveFreeAsr.previewText(language, decoded) else ""
                        }
                    }
                } else null
                val idle = if (virtualScreenMode) {
                    "虚拟屏实时语音监听中 · 请直接开口"
                } else {
                    "实时语音监听中 · 请直接开口"
                }
                _state.update { it.copy(statusText = idle, lastError = null) }
                val fellBackToOffline = java.util.concurrent.atomic.AtomicBoolean(false)
                val reconfigure = java.util.concurrent.atomic.AtomicBoolean(false)
                val changed = launch {
                    merge(app.realtimeVoicePrefs.configVersion.map { Unit }, app.ccSwitch.state.map { Unit },
                        app.auth.account.map { Unit }).first { !selected() }
                    reconfigure.set(true)
                    invalidateCapture()
                    stopActiveRecorder()
                }
                try {
                    runPcmCaptureLoop(
                        idleStatus = idle,
                        shouldExit = { fellBackToOffline.get() || reconfigure.get() },
                        fallbackPreview = preview,
                    ) { pcm ->
                        val capture = captureGeneration
                        fun current() = !muted && capture == captureGeneration && selected()
                        // A speculative pass never delays or replaces the initial upload.
                        val prepared = preview?.takeIfReady(pcm)
                        val text = free.recognize(
                            pcmBytes = pcm.size,
                            current = ::current,
                            localReady = { automatic && senseVoice?.isLoaded == true && SolSenseVoiceModelManager.isReady(app) },
                            online = { !SolFreeCloudVoice.isAsrCoolingDown() && hasValidatedInternet() },
                            cloud = {
                                LiveAsrRequest.execute {
                                    SolFreeCloudVoice.transcribeWav(encodePcm16ToWav(pcm), language = lang,
                                        onCall = ::track, isCancelled = { cancelled() || !current() })
                                }
                            },
                            local = {
                                val late = preview?.take(pcm)
                                when {
                                    !current() -> ""
                                    late != null -> if (SolSenseVoiceModelManager.isReady(app)) late else ""
                                    else -> transcribeWithInstalledSenseVoice(pcm)
                                }
                            },
                            prepared = prepared,
                            preparedLater = if (prepared == null && preview != null) {
                                { if (current()) preview.takeIfReady(pcm) else null }
                            } else null,
                        )
                        if (text.isEmpty() && current() && SolFreeCloudVoice.isAsrCoolingDown() &&
                            !SolSenseVoiceModelManager.isReady(app)) {
                            // Keep the existing system/offline provisioning path for cloud-only devices.
                            fellBackToOffline.set(true)
                            stopActiveRecorder()
                        }
                        text
                    }
                } finally {
                    changed.cancel()
                }
                if (!closed && reconfigure.get()) {
                    startContinuousVoice(warmTransport = false)
                    return@launch
                }
                if (closed || !fellBackToOffline.get()) return@launch
                Log.w("SolUniversalSkydive", "Free Cloud ASR cooling down without SenseVoice; cascading to local/system ASR")
            }

            // Tier 3: On-Device Offline SenseVoice (100% offline, works on every China-ROM & global phone)
            if (SolSenseVoiceModelManager.isReady(app)) {
                runSenseVoiceLoop()
                return@launch
            }

            // Tier 4: Verified Android System SpeechRecognizer (ONLY if an enabled RecognitionService exists)
            val sr = recognizer
            if (sr != null && (if (localOnly) sr.localAvailable() else sr.hasUsableSystemService())) {
                val keptRunning = runSystemSpeechLoop(localOnly)
                if (keptRunning || closed) return@launch
            }

            // Tier 5: Zero-Config Self-Healing SenseVoice Auto-Provisioning (offline fallback)
            if (ensureSenseVoiceProvisioned()) {
                runSenseVoiceLoop()
            }
        }
    }

    private fun stopActiveRecorder() {
        // READ_BLOCKING is not reliably canceled by coroutine cancellation alone.
        // Stop it so the old capture loop can reach its finally block and release it.
        runCatching { liveRecorder?.stop() }
    }

    private suspend fun transcribeWithInstalledSenseVoice(pcm: ByteArray): String {
        if (!SolSenseVoiceModelManager.isReady(app)) return ""
        val engine = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
        return withContext(bgAsrDispatcher) {
            runCatching {
                engine.transcribe(
                    pcm16 = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(pcm),
                    languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                    withItn = true,
                ).text.trim()
            }.getOrDefault("")
        }
    }

    private suspend fun ensureSenseVoiceProvisioned(): Boolean {
        if (SolSenseVoiceModelManager.isReady(app)) return true
        val readyMsg = "正在自动配置离线语音引擎（首次下载约 239MB，完成后永久离线可用）…"
        _state.update { it.copy(statusText = readyMsg, lastError = null) }
        overlays?.announce("正在自动配置离线语音引擎…")
        val progressJob = scope.launch {
            SolSenseVoiceModelManager.status.collect { st ->
                if (closed) return@collect
                when (st) {
                    is SenseVoiceModelStatus.DOWNLOADING -> {
                        val pct = (st.progress * 100f).roundToInt().coerceIn(0, 100)
                        val spd = if (st.speedMbps > 0.05f) " · %.1f MB/s".format(Locale.US, st.speedMbps) else ""
                        _state.update {
                            it.copy(statusText = "正在配置离线语音引擎 $pct%（${st.downloadedMb.roundToInt()}/${st.totalMb.roundToInt()} MB$spd）")
                        }
                    }
                    SenseVoiceModelStatus.VERIFYING -> {
                        _state.update { it.copy(statusText = "正在校验离线语音引擎…") }
                    }
                    SenseVoiceModelStatus.READY -> {
                        _state.update { it.copy(statusText = "离线语音引擎已就绪，正在唤醒麦克风…") }
                    }
                    is SenseVoiceModelStatus.ERROR -> {
                        _state.update { it.copy(statusText = "离线语音下载失败：${st.message}", lastError = st.message) }
                    }
                    SenseVoiceModelStatus.NOT_INSTALLED -> Unit
                }
            }
        }
        return try {
            val ok = SolSenseVoiceModelManager.downloadModel(app)
            if (!ok && !closed) {
                val msg = "离线语音引擎下载未完成，请检查网络后重试"
                _state.update { it.copy(statusText = msg, lastError = msg) }
                overlays?.announce(msg)
            }
            ok && !closed && SolSenseVoiceModelManager.isReady(app)
        } finally {
            progressJob.cancel()
        }
    }

    private fun emitBands(bands: DoubleArray) {
        if (closed) return
        val nowMs = SystemClock.uptimeMillis()
        voiceBars.level(bands, nowMs)
        voiceBars.advance(nowMs)
        val isZero = voiceBars.heights.all { it <= 0.005f }
        if (isZero && lastSpectrumZero) return
        if (!isZero && !lastSpectrumZero && (nowMs - lastVoiceLevelEmitMs) < 33L) return
        lastSpectrumZero = isZero
        lastVoiceLevelEmitMs = nowMs
        _voiceLevels.value = if (isZero) ZERO_LEVELS else voiceBars.heights.toList()
    }

    private suspend fun runSenseVoiceLoop() = kotlinx.coroutines.coroutineScope {
        val engine = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
        // The first spoken syllables need not wait for the model to load.
        val warm = async(bgAsrDispatcher) {
            val loaded = try {
                engine.warmUp()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            voiceTrace { "local_warm=$loaded" }
            loaded
        }
        if (closed) return@coroutineScope
        val idle = "离线实时语音监听中（${_state.value.modelLabel}）· 请直接开口"
        _state.update { it.copy(statusText = idle, lastError = null) }
        suspend fun decode(clip: ByteArray): String {
            if (!warm.await()) throw IllegalStateException("Local speech unavailable")
            currentCoroutineContext().ensureActive()
            if (closed || muted) return ""
            return engine.transcribe(
                pcm16 = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(clip),
                languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                withItn = true,
            ).text.trim()
        }
        val preview = LocalDecodeWindow(CoroutineScope(coroutineContext + bgAsrDispatcher)) {
            if (engine.isLoaded) decode(it) else ""
        }
        runPcmCaptureLoop(idleStatus = idle, localPreview = preview) { clip ->
            preview.finalDecode(clip.size) { withContext(bgAsrDispatcher) { decode(clip) } }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runPcmCaptureLoop(
        idleStatus: String,
        shouldExit: () -> Boolean = { false },
        localPreview: LocalDecodeWindow? = null,
        fallbackPreview: LocalDecodeWindow? = null,
        onSpeech: (() -> Unit)? = null,
        transcribe: suspend (ByteArray) -> String,
    ) {
        // Only the strictly local route can dispatch a preview directly. A
        // cloud fallback always goes through its normal authorization path.
        val preview = localPreview ?: fallbackPreview
        // Keep adjacent segments in order even if the previous ASR response is slow.
        // A small bounded queue prevents a stalled provider accumulating unbounded PCM.
        val clips = Channel<CapturedVoiceClip>(capacity = 4, onUndeliveredElement = {
            preview?.drop(it.pcm)
            pendingAsr.decrementAndGet()
            speakerChecks.release(it.overlap)
        })
        val decoder = scope.launch {
            for (clip in clips) {
                try {
                    if (closed || muted || clip.overlap.captureId != captureGeneration) continue
                    if (!playingTts) phase(SkydiveVoicePhase.THINKING, "正在识别你的指令…")
                    val started = SystemClock.elapsedRealtime()
                    voiceTrace { "utterance_ms=${clip.pcm.size / 32}" }
                    val text = withTimeoutOrNull(40_000L) {
                        val early = localPreview?.take(clip.pcm)
                        if (early != null) voiceTrace { "local_overlap=hit" }
                        early ?: transcription.run {
                            if (closed || muted || clip.overlap.captureId != captureGeneration) ""
                            else transcribe(clip.pcm)
                        }
                    }.orEmpty().trim()
                    voiceTrace { "asr_ms=${SystemClock.elapsedRealtime()-started} recognized=${text.isNotEmpty()}" }
                    if (closed || muted || clip.overlap.captureId != captureGeneration) continue
                    if (text.isNotEmpty()) handleVoiceTranscript(text, clip.overlap, clip.overlap.heardPlayback, clip.captureEndedMs)
                    else if (!playingTts && !_state.value.busy) _state.update { it.copy(statusText = idleStatus) }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (failure: Exception) {
                    if (closed || muted || clip.overlap.captureId != captureGeneration || playingTts || _state.value.busy) continue
                    val message = when (failure) {
                        is VoiceAuthorizationDenied -> "语音识别授权失败，请检查语音模型和密钥"
                        is SkydiveFreeAsr.Denied -> "内置语音服务授权失败，请检查语音设置"
                        else -> {
                            Log.w("SolUniversalSkydive", "ASR turn recovered: " + failure.javaClass.simpleName)
                            "语音服务暂时不可用，请稍后再试"
                        }
                    }
                    voiceTrace { "asr_error=" + if (failure is VoiceAuthorizationDenied || failure is SkydiveFreeAsr.Denied) "denied" else "service" }
                    _state.update { it.copy(statusText = message) }
                    overlays?.announce(message)
                } finally {
                    preview?.drop(clip.pcm)
                    val remaining = pendingAsr.decrementAndGet()
                    speakerChecks.release(clip.overlap)
                    if (remaining == 0 && !speechInFlight && stitcher.pending.isEmpty()) stopObserving()
                    if (!_state.value.busy) resumePhase()
                }
            }
        }
        try {
            withContext(bgAudioDispatcher) {
                val rate = 16_000
                val sources = intArrayOf(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC,
                )
                val buf = ByteArray(rate / 25) // 20 ms exact PCM16 chunk (640 bytes)
                val preRoll = MobileVoicePreRoll()
                var gate = MobileVoiceGate(silenceMs = SkydiveUtteranceStitcher.SILENCE_MS)
                fun nextGate() = MobileVoiceGate(SkydiveUtteranceStitcher.SILENCE_MS, gate.currentNoiseDb)
                var captureId = captureGeneration
                var overlap = Overlap(captureId)
                var suppressed = false
                var interruptPending = false
                var previousRoute = routeGeneration
                var bargeInFrames = 0
                var failures = 0
                val lastReadMs = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
                val zeroBands = DoubleArray(SolVoiceSpectrum.BANDS)
                while (!closed && !shouldExit() && currentCoroutineContext().isActive) {
                    if (muted && dockTicket != null) {
                        delay(100)
                        continue
                    }
                    val recorderRoute = routeGeneration
                    val minBuf = runCatching { AudioRecord.getMinBufferSize(
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    ) }.getOrDefault(-1)
                    if (minBuf <= 0) {
                        failures++
                        if (failures >= 3) {
                            phase(SkydiveVoicePhase.RECONNECTING, "麦克风暂不可用，正在重连…")
                        }
                        delay(SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(failures))
                        continue
                    }
                    val bufBytes = maxOf(minBuf * 2, rate / 2)
                    var rec: AudioRecord? = null
                    for (offset in sources.indices) {
                        val source = sources[(failures + offset) % sources.size]
                        val candidate = runCatching {
                            AudioRecord(
                                source,
                                rate,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                bufBytes,
                            )
                        }.getOrNull()
                        val started = candidate != null && runCatching {
                            candidate.state == AudioRecord.STATE_INITIALIZED &&
                                run {
                                    candidate.startRecording()
                                    candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING
                                }
                        }.getOrDefault(false)
                        if (started) {
                            rec = candidate
                            Log.i("SolUniversalSkydive", "AudioRecord started (source=$source, rate=$rate, failures=$failures)")
                            break
                        }
                        runCatching { candidate?.release() }
                    }
                    val activeRec = rec
                    if (activeRec == null) {
                        failures++
                        if (failures >= 3) {
                            val msg = "麦克风暂不可用，正在自动重连…"
                            Log.w("SolUniversalSkydive", "Recorder acquisition failed after $failures cycles")
                            phase(SkydiveVoicePhase.RECONNECTING, msg)
                        }
                        delay(SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(failures))
                        continue
                    }
                    liveRecorder = activeRec
                    lastReadMs.set(SystemClock.elapsedRealtime())
                    val readWatchdog = scope.launch {
                        while (liveRecorder === activeRec && isActive) {
                            delay(1_000L)
                            if (liveRecorder === activeRec && SystemClock.elapsedRealtime() - lastReadMs.get() >= 2_500L) {
                                phase(SkydiveVoicePhase.RECONNECTING, "麦克风正在恢复…")
                                runCatching { activeRec.stop() }
                                break
                            }
                        }
                    }
                    val aec = runCatching { if (AcousticEchoCanceler.isAvailable())
                        AcousticEchoCanceler.create(activeRec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
                    val ns = runCatching { if (NoiseSuppressor.isAvailable())
                        NoiseSuppressor.create(activeRec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
                    aecAvailable = runCatching { aec?.enabled == true }.getOrDefault(false)
                    var recorderFailed = false
                    var zeroReads = 0
                    var signalDetected = false
                    var traceNext = 0L
                    var tracePeak = 0
                    try {
                        while (!closed && !shouldExit() && recorderRoute == routeGeneration && currentCoroutineContext().isActive) {
                            var offset = 0
                            while (offset < buf.size && !closed && !shouldExit() && recorderRoute == routeGeneration) {
                                val n = runCatching {
                                    activeRec.read(buf, offset, buf.size - offset, AudioRecord.READ_BLOCKING)
                                }.getOrDefault(AudioRecord.ERROR_INVALID_OPERATION)
                                when {
                                    n > 0 -> {
                                        zeroReads = 0
                                        offset += n
                                    }
                                    n == 0 -> {
                                        val action = SkydiveVoiceRecoveryPolicy.recorderReadAction(n, ++zeroReads)
                                        if (action == SkydiveVoiceRecoveryPolicy.RecorderReadAction.REOPEN) {
                                            recorderFailed = true
                                            break
                                        }
                                        delay(20L)
                                    }
                                    else -> {
                                        Log.w("SolUniversalSkydive", "AudioRecord read failed ($n); reopening recorder")
                                        recorderFailed = true
                                        break
                                    }
                                }
                            }
                            if (recorderFailed || closed || recorderRoute != routeGeneration) break
                            lastReadMs.set(SystemClock.elapsedRealtime())
                            if (failures > 0 || previousRoute != recorderRoute) {
                                previousRoute = recorderRoute
                                failures = 0
                                _state.update { it.copy(statusText = if (it.busy || muted) it.statusText else idleStatus, lastError = null) }
                                main.post { resumePhase() }
                            }
                            if (captureId != captureGeneration) {
                                captureId = captureGeneration
                                preview?.reset()
                                speakerChecks.release(overlap)
                                overlap = Overlap(captureId)
                                speechInFlight = false
                                gate = nextGate()
                                preRoll.clear()
                                bargeInFrames = 0
                                interruptPending = false
                                suppressed = false
                                continue
                            }
                            if (muted) continue
                            var peakAbs = 0
                            var sumSquares = 0.0
                            var idx = 0
                            while (idx + 1 < buf.size) {
                                val s = ((buf[idx].toInt() and 0xFF) or (buf[idx + 1].toInt() shl 8)).toShort().toInt()
                                val a = if (s < 0) -s else s
                                if (a > peakAbs) peakAbs = a
                                sumSquares += s.toDouble() * s.toDouble()
                                idx += 2
                            }
                            val rms = kotlin.math.sqrt(sumSquares / (buf.size / 2))
                            if (traceVoice && !signalDetected && peakAbs > 120) {
                                signalDetected = true
                                voiceTrace { "microphone_signal=true" }
                            }
                            val nowElapsed = SystemClock.elapsedRealtime()
                            if (traceVoice) {
                                tracePeak = maxOf(tracePeak, peakAbs)
                                if (nowElapsed >= traceNext) {
                                    voiceTrace { "signal=${tracePeak>120} active=${gate.active} playing=$playingTts source=${activeRec.audioSource}" }
                                    traceNext = nowElapsed + 1000L
                                    tracePeak = 0
                                    signalDetected = false
                                }
                            }
                            val guarding = playingTts || nowElapsed < micGateEchoUntilMs
                            if (!guarding) interruptPending = false
                            // A command already in progress owns the mic. Process its
                            // current frame normally, including a possible endpoint.
                            if (guarding && !interruptPending && gate.active) {
                                interruptPending = true
                                if (playingTts && !overlap.heardPlayback) requestBargeIn(captureId, ttsGeneration)
                            }
                            if (guarding && !interruptPending) {
                                preRoll.push(buf)
                                suppressed = true
                                val ambient = 32768.0 * 10.0.pow(gate.currentNoiseDb / 20.0)
                                val headset = headsetActive
                                val aecOn = aecAvailable
                                bargeInFrames = if (SkydiveVoiceRecoveryPolicy.shouldBargeIn(peakAbs, rms, ambient, headset, aecOn)) {
                                    bargeInFrames + 1
                                } else 0
                                if (bargeInFrames >= SkydiveVoiceRecoveryPolicy.bargeInRequiredFrames(headset, aecOn)) {
                                    gate = nextGate()
                                    preRoll.seed(gate, bargeInFrames)
                                    preRoll.clear()
                                    bargeInFrames = 0
                                    suppressed = false
                                    interruptPending = true
                                    // The loudspeaker can trip even an enabled AEC. Keep the
                                    // full pre-roll and decode before cancelling work or TTS.
                                    if (headset) requestBargeIn(captureId, ttsGeneration)
                                }
                                continue
                            }
                            if (suppressed) {
                                if (!gate.active) {
                                    gate = nextGate()
                                    preRoll.seed(gate, bargeInFrames)
                                }
                                suppressed = false
                                preRoll.clear()
                            }
                            bargeInFrames = 0
                            if (peakAbs >= 160 || !lastSpectrumZero) {
                                val analyzer = spectrum?.takeIf { it.sampleRate == rate }
                                    ?: SolVoiceSpectrum(rate).also { spectrum = it }
                                val bands = if (peakAbs < 160) zeroBands else analyzer.add(buf)
                                if (bands != null) emitBands(bands)
                            }
                            val finished = gate.accept(buf)
                            if (gate.active || finished) overlap.observe(audiblePlayback(nowElapsed))
                            if (!speechInFlight && speakerChecks.holdPcm(overlap, gate)) {
                                voiceTrace { "speech_onset=true" }
                                speechInFlight = true
                                if (headsetActive || (!playingTts && nowElapsed >= echoUntilMs)) {
                                    touchSessionActivity()
                                    val onset = captureId
                                    main.post {
                                        if (speechInFlight && onset == captureGeneration) {
                                            onSpeech?.invoke()
                                            onSpeechOnset()
                                        }
                                    }
                                }
                            }
                            if (preview != null && gate.canStartLocalDecode && !playingTts &&
                                !overlap.heardPlayback && !muted && pendingAsr.get() == 0) {
                                preview.consider(gate, localOnly = localPreview != null, generation = captureId)
                            }
                            if (finished) {
                                if (gate.speechDetected) {
                                    voiceTrace { "capture_quiet_ms=${gate.trailingQuietMs}" }
                                    val clip = CapturedVoiceClip(gate.audio(), overlap, nowElapsed)
                                    if (fallbackPreview != null && (playingTts || overlap.heardPlayback ||
                                            muted || captureId != captureGeneration)) fallbackPreview.reset()
                                    else preview?.seal(gate, clip.pcm)
                                    pendingAsr.incrementAndGet()
                                    if (clips.trySend(clip).isFailure) {
                                        preview?.drop(clip.pcm)
                                        pendingAsr.decrementAndGet()
                                        speakerChecks.release(overlap)
                                        if (!closed) _state.update { it.copy(statusText = "语音识别较慢，请稍后重复刚才那句") }
                                    } else if (!overlap.heardPlayback) {
                                        touchSessionActivity()
                                        main.post { if (clip.overlap.captureId == captureGeneration) haptic() }
                                    }
                                } else speakerChecks.release(overlap)
                                preview?.reset()
                                overlap = Overlap(captureId)
                                interruptPending = false
                                speechInFlight = false
                                preRoll.clear()
                                gate = nextGate()
                            }
                        }
                    } finally {
                        preview?.reset()
                        speakerChecks.release(overlap)
                        overlap = Overlap(captureId)
                        speechInFlight = false
                        gate = nextGate()
                        preRoll.clear()
                        bargeInFrames = 0
                        suppressed = false
                        interruptPending = false
                        readWatchdog.cancel()
                        if (liveRecorder === activeRec) liveRecorder = null
                        aecAvailable = false
                        runCatching { activeRec.stop() }
                        runCatching { aec?.release() }
                        runCatching { ns?.release() }
                        runCatching { activeRec.release() }
                    }
                    if (recorderFailed && recorderRoute == routeGeneration && !closed && currentCoroutineContext().isActive) {
                        failures++
                        if (failures >= 3) {
                            phase(SkydiveVoicePhase.RECONNECTING, "麦克风连接不稳定，正在自动重连…")
                        }
                        delay(SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(failures))
                    }
                }
            }
        } finally {
            clips.close()
            clips.cancel()
            decoder.cancel()
        }
    }

    /** Returns true if system recognition ran normally, or false if the OEM service failed immediately and caller should fall back to SenseVoice. */
    private suspend fun runSystemSpeechLoop(localOnly: Boolean): Boolean {
        val sr = recognizer ?: return false
        val offline = sr.localAvailable()
        if ((!offline && localOnly) || !sr.hasUsableSystemService()) return false
        var rapidFatalErrors = 0
        while (!closed && currentCoroutineContext().isActive) {
            if (muted) {
                delay(250L)
                continue
            }
            val turnStartMs = SystemClock.uptimeMillis()
            val turn = CompletableDeferred<Pair<String?, Int>>()
            systemTurn = turn
            val captureId = captureGeneration
            val overlap = Overlap(captureId)
            fun observeSpeech(): String {
                val playback = audiblePlayback(SystemClock.elapsedRealtime())
                overlap.observe(playback)
                return playback
            }
            fun currentTurn() = !turn.isCompleted && !closed && !muted && captureId == captureGeneration
            fun systemOnset() {
                speechInFlight = true
                onSpeechOnset()
            }
            val (text, code) = try {
                sr.start(
                    tag = Locale.getDefault().toLanguageTag(),
                    offline = offline,
                    onPartial = { partial ->
                        if (currentTurn() && partial.isNotBlank() &&
                            speakerChecks.holdPartial(overlap, partial, observeSpeech())) {
                            if (playingTts && !MobileVoiceRules.tentativePartial(partial)) bargeIn()
                            systemOnset()
                            _state.update { it.copy(statusText = "听见：" + partial.take(40)) }
                        }
                    },
                    onResult = { text, code ->
                        // Some OEM engines never issue partials. Hold a meaningful
                        // final through the same dispatch boundary in that case.
                        if (currentTurn() && code == 0 && !text.isNullOrBlank()) {
                            speakerChecks.holdPartial(overlap, text, observeSpeech())
                        }
                        turn.complete(text to code)
                    },
                    onSpeech = {
                        if (currentTurn() && observeSpeech().isEmpty()) systemOnset()
                    },
                    onRms = { rms -> if (currentTurn()) emitBands(SolVoiceSpectrum.bandsFromRmsDb(rms)) },
                )
                val result = withTimeoutOrNull(22_000L) { turn.await() } ?: run {
                    turn.complete(null to SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    sr.stop()
                    null to SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                }
                if (closed) return true
                speechInFlight = false
                if (muted || captureId != captureGeneration) continue
                if (result.second == 0) result.first?.takeIf { it.isNotBlank() }?.let {
                    handleVoiceTranscript(it, overlap)
                }
                result
            } finally {
                turn.cancel()
                systemTurn = null
                speechInFlight = false
                speakerChecks.release(overlap)
                emitBands(DoubleArray(SolVoiceSpectrum.BANDS))
            }
            if (code == 0 && !text.isNullOrBlank()) {
                rapidFatalErrors = 0
                if (stitcher.pending.isEmpty()) stopObserving()
                if (!_state.value.busy) resumePhase()
                delay(60L)
            } else {
                stopObserving()
                resumePhase()
                val elapsed = SystemClock.uptimeMillis() - turnStartMs
                val fatalCode = code == SpeechRecognizer.ERROR_CLIENT ||
                    code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    code == SpeechRecognizer.ERROR_SERVER
                if (fatalCode && elapsed < 1_500L) {
                    if (++rapidFatalErrors >= 2) {
                        Log.w("SolUniversalSkydive", "System SpeechRecognizer unavailable (code=$code), switching to on-device SenseVoice")
                        return false
                    }
                } else {
                    rapidFatalErrors = 0
                }
                delay(420L)
            }
        }
        return true
    }

    private fun onSpeechOnset() {
        if (closed || muted) return
        touchSessionActivity()
        // PCM owns its flag on the audio thread. A late UI post must never
        // mark a finished utterance active and suppress the next onset.
        phase(SkydiveVoicePhase.SPEAKING_USER)
        val vd = boundVd ?: return
        if (observationJob?.isActive == true || slotHumanTakenOver) return
        // Single-shot pre-warm (1 capture per utterance instead of a 140ms infinite loop!):
        // preserves 0ms launch latency for BOTH text and vision models while cutting wasted CPU/GPU heat by ~95%!
        observationJob = scope.launch(Dispatchers.IO) {
            if (closed || muted || slotHumanTakenOver || vd !== boundVd) return@launch
            if (!vd.isSecureProtected && vd.aliveCached) {
                val cached = rollingObservation
                val window = quickVirtualWindowSig(vd.displayId)
                val wantImg = modelSupportsImage
                if (cached == null || cached.frame != vd.frameEpoch || cached.window != window ||
                    cached.imageRequested != wantImg ||
                    SystemClock.uptimeMillis() - cached.capturedMs > 1_200L
                ) {
                    // Text-only providers need OCR on sparse screens too. Dense trees skip pixels automatically.
                    val snapshot = runCatching { observeScreen(lastObservedSigs) }.getOrNull()
                    ensureActive()
                    rollingObservation = snapshot?.takeIf { it.frame == vd.frameEpoch && window == it.window }
                }
            } else {
                rollingObservation = null
            }
        }
    }

    private fun stopObserving() {
        observationJob?.cancel()
        observationJob = null
        rollingObservation = null
    }

    private suspend fun observeScreen(previous: Set<String>, treeOnly: Boolean = false): Observation {
        val vd = boundVd
        val id = vd?.displayId ?: 0
        val window = if (vd != null) quickVirtualWindowSig(id) else (resolveSafeWindow()?.first ?: -1).toString()
        val frame = vd?.frameEpoch ?: 0L
        val started = SystemClock.uptimeMillis()
        val (snapshot, jpeg) = captureSpatialSnapshot(previous, treeOnly)
        return Observation(snapshot, jpeg, frame, window, id, started, imageRequested = !treeOnly && modelSupportsImage)
    }

    private fun cachedObservation(requireImage: Boolean = false): Observation? {
        val cached = rollingObservation ?: return null
        val vd = boundVd ?: return null
        if (!vd.aliveCached || vd.isSecureProtected || slotHumanTakenOver) return null
        return cached.takeIf {
            it.displayId == vd.displayId && it.frame == vd.frameEpoch &&
                (!requireImage || it.imageRequested == modelSupportsImage) &&
                SystemClock.uptimeMillis() - it.capturedMs in 0..1_500L && it.window == quickVirtualWindowSig(vd.displayId)
        }
    }

    private fun audiblePlayback(now: Long): String =
        if (playingTts || now < echoUntilMs) lastPlaybackText else ""

    private fun requestBargeIn(captureId: Long, playbackId: Long) {
        main.post {
            if (captureId == captureGeneration && playingTts && playbackId == ttsGeneration) bargeIn()
        }
    }

    private fun handleVoiceTranscript(
        raw: String,
        overlap: Overlap,
        acknowledge: Boolean = true,
        captureEndedMs: Long? = null,
    ) {
        if (dockTicket?.let { DockSkydiveVoice.bound(this, it) } == false) return
        if (raw.isBlank() || closed || muted) return
        val text = runCatching { SolAsrHotwordCorrector.correct(raw, context = app) }.getOrDefault(raw).trim()
        if (text.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        if (overlap.echo(raw, text, audiblePlayback(now))) return
        if (acknowledge) haptic()
        touchSessionActivity()
        val lower = text.lowercase(Locale.ROOT).trim('。', '！', '？', '.', '!', '?', '，', ',')
        if (SkydiveLiveControl.isStop(text)) {
            stopCurrentTask()
            return
        }
        continuationJob?.cancel()
        continuationJob = null
        _state.update { it.copy(lastUserTranscript = text) }
        when (lower) {
            "结束", "退出", "结束语音", "关闭语音", "停止操控", "退出操控", "stop listening", "end voice", "hang up" -> {
                end("全模型 Skydive 已结束", timedOut = true)
                return
            }
        }
        if (activeGoalJob?.isActive == true && lower.length < 2 && stitcher.pending.isEmpty()) return
        interruptTts(true)
        val control = SkydiveVoiceReflex.match(lower)
        if (control != null) {
            stitcher.reset()
            applyVoiceControl(control)
            return
        }
        // Retire the old proposal before releasing this clip, even when the
        // correction needs a second utterance to complete the sentence.
        if (activeGoalJob?.isActive == true) {
            rememberInterruptedGoal()
            interruptInput(fromScreenTouch = false)
        }
        // The current PCM clip is still counted by pendingAsr until we return.
        // Do not commit the first half if a continuation is already being spoken or decoded.
        val outstanding = if (captureEndedMs == null) 0 else 1
        val committed = stitcher.accept(text, now, captureEndedMs, speechInFlight || pendingAsr.get() > outstanding)
        if (committed != null) {
            dispatchTranscript(committed)
            return
        }
        if (stitcher.pending.isEmpty()) return
        phase(SkydiveVoicePhase.CONTINUING, "我在听，继续说…")
        continuationJob = scope.launch {
            delay(stitcher.remainingMs(SystemClock.elapsedRealtime()))
            while (isActive && !closed && !muted && stitcher.pending.isNotBlank()) {
                val expired = stitcher.expire(SystemClock.elapsedRealtime(), speechInFlight || pendingAsr.get() > 0)
                if (expired != null) {
                    dispatchTranscript(expired)
                    stopObserving()
                    break
                }
                delay(40L)
            }
        }
    }

    private fun applyVoiceControl(control: SkydiveVoiceReflex) {
        val reply = when (control) {
            SkydiveVoiceReflex.GREET -> "我在呢，你说。"
            SkydiveVoiceReflex.REPEAT -> lastPlaybackText.ifBlank { "还没有说过的内容呢。" }
            SkydiveVoiceReflex.FASTER, SkydiveVoiceReflex.SLOWER -> {
                reader?.let { it.speechRateOverride = control.nextRate(it.speechRate) }
                if (control == SkydiveVoiceReflex.FASTER) "好，我说快一点。" else "好，我说慢一点。"
            }
            SkydiveVoiceReflex.LOUDER, SkydiveVoiceReflex.QUIETER -> {
                val up = control == SkydiveVoiceReflex.LOUDER
                val adjusted = runCatching {
                    val mgr = getSystemService(AudioManager::class.java) ?: return@runCatching false
                    if (mgr.mode == AudioManager.MODE_IN_CALL || mgr.isVolumeFixed) return@runCatching false
                    val stream = AudioManager.STREAM_VOICE_CALL
                    val level = mgr.getStreamVolume(stream)
                    val next = (level + if (up) 1 else -1).coerceIn(mgr.getStreamMinVolume(stream), mgr.getStreamMaxVolume(stream))
                    if (next == level) return@runCatching false
                    mgr.setStreamVolume(stream, next, 0)
                    true
                }.getOrDefault(false)
                if (!adjusted) "音量没变。" else if (up) "好，大声一点。" else "好，小声一点。"
            }
            SkydiveVoiceReflex.SPEAKER, SkydiveVoiceReflex.EARPIECE -> {
                val speaker = control == SkydiveVoiceReflex.SPEAKER
                val ok = runCatching { voiceAudioRouter?.setSpeakerphone(speaker) == true }.getOrDefault(false)
                if (!ok) "现在无法切换。" else if (speaker) "已开外放。" else "已切到听筒。"
            }
        }
        _state.update { it.copy(statusText = reply) }
        speakReply(reply)
    }

    private fun dispatchTranscript(text: String, typed: Boolean = false) {
        if (closed || (!typed && muted) || !ownsLiveSession()) return
        voiceTrace { "dispatch_typed=$typed" }
        if (!typed) rememberInterruptedGoal()
        _state.update { it.copy(lastUserTranscript = text, statusText = (if (typed) "收到：" else "听见：") + text.take(40)) }
        if (ensureVision() == null) {
            _state.update { it.copy(statusText = "请在设置中选择可用模型") }
            return
        }
        val question = SkydiveQuestion.route(text, lastQuestion)
        if (question != null) {
            launchGoal(text, endAfterDone = false, question = question, voiceInput = !typed)
            return
        }
        lastQuestion = null
        if (virtualScreenMode && (ai.sol.next.bg.SkydiveCheckOrder.parse(text) != null || voiceDestination(text) != null)) {
            launchGoal(text, endAfterDone = false, question = null, voiceInput = !typed)
            return
        }
        val instant = SolUniversalSkydiveEngine.matchInstantReflex(text) { SolSkydiveHomeActivity.resolveCachedPackage(it) }
        if (instant != null && text.trimEnd('。', '！') !in listOf("下一个", "下一条")) {
            launchInstantReflex(text, instant)
            return
        }
        val observation = cachedObservation(requireImage = false)
        val screenReflex = observation?.let { SolUniversalSkydiveEngine.matchScreenAwareReflex(text, it.screen) }
        if (screenReflex != null) launchInstantReflex(text, screenReflex, observation)
        else if (instant != null) launchInstantReflex(text, instant)
        else launchGoal(text, endAfterDone = false, question = null,
            initialSnapshot = observation?.takeIf { it.imageRequested == modelSupportsImage })
    }

    private fun launchInstantReflex(
        goal: String, decision: SolUniversalSkydiveEngine.StepDecision, source: Observation? = null,
    ) {
        activeGoalJob?.cancel()
        val startGen = ++generation
        activeGoalJob = scope.launch {
            runningInstruction = goal
            phase(SkydiveVoicePhase.ACTING)
            _state.update { it.copy(busy = true, statusText = decision.label.ifBlank { goal }) }
            if (decision.label.isNotBlank()) {
                overlays?.announce(decision.label)
                if (virtualScreenMode) {
                    boundVd?.let { vd -> ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, decision.label) }
                }
            }
            try {
                if (closed || generation != startGen || vision?.current() != true) return@launch
                if (virtualScreenMode && slotHumanTakenOver) {
                    val takeoverMsg = "你已接管虚拟屏，操作完点交回再继续。"
                    _state.update { it.copy(busy = false, statusText = "你已接管虚拟屏 · 操作完点「交回」或开口继续") }
                    speakSynced(takeoverMsg)
                    return@launch
                }
                if (decision.action.type == "codex_handoff") {
                    val snap = source?.screen ?: runCatching { observeScreen(lastObservedSigs, treeOnly = true).screen }.getOrNull()
                    ensureActive()
                    if (closed || generation != startGen || vision?.current() != true) return@launch
                    enqueueHandoff(goal, decision.action.text, snap, startGen)
                    return@launch
                }
                if (decision.action.type == "open_app") {
                    val appName = decision.action.text
                    val precheckError: String? = withContext(Dispatchers.IO) {
                        val pkg = ai.sol.next.bg.SkydiveVirtualCore.lookupFastAppAlias(appName)
                            ?.takeIf { packageManager.getLaunchIntentForPackage(it) != null }
                            ?: resolveLaunchablePackage(appName)
                        if (pkg == null) {
                            "手机里没有找到「$appName」"
                        } else if (virtualScreenMode) {
                            val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                            if (d0Fg.equals(pkg, ignoreCase = true)) {
                                "「$appName」正在主屏前台使用，请先切回 Codex Go，再让我在虚拟屏打开。"
                            } else null
                        } else null
                    }
                    if (closed || generation != startGen) return@launch
                    if (precheckError != null) {
                        lastOutcome = "open_app blocked"
                        rememberTurn(goal, precheckError)
                        _state.update { it.copy(busy = false, statusText = precheckError) }
                        overlays?.announce(precheckError)
                        speakSynced(precheckError)
                        return@launch
                    }
                    if (appName.isNotBlank()) {
                        speakSynced("正在打开$appName")
                    }
                }
                val ok = if (source == null) quietInput(startGen) {
                    if (SkydiveLiveControl.paced(decision.action.type)) SkydivePace.beforeAction(app)
                    ensureActive()
                    if (closed || generation != startGen || vision?.current() != true ||
                        slotHumanTakenOver || overlays?.editingLiveText == true) return@quietInput false
                    executeAction(decision.action)
                }
                    else executeGuarded(decision.action, source, goal, startGen)
                if (closed || generation != startGen) return@launch
                if (!ok && lastActionDiagnostic == "voice_input_pending") return@launch
                if (lastActionDiagnostic.startsWith("stale_screen")) {
                    launchGoal(goal, endAfterDone = false)
                    return@launch
                }
                lastOutcome = decision.action.type + if (ok) " ok" else " " + lastActionDiagnostic
                if (source != null) activePackage = source.screen.packageName
                if (ok) {
                    val verifiedSay = if (decision.action.type == "open_app" && decision.action.text.isNotBlank()) {
                        "已打开${decision.action.text}"
                    } else if (source != null) {
                        decision.say.ifBlank { "已${decision.label}" }
                    } else {
                        decision.say
                    }
                    val summary = if (decision.action.type == "open_app" && decision.action.text.isNotBlank()) {
                        "已打开 ${decision.action.text}"
                    } else {
                        decision.label.ifBlank { "已完成" }
                    }
                    rememberTurn(goal, summary)
                    _state.update { it.copy(busy = false, statusText = summary) }
                    if (verifiedSay.isNotBlank()) speakSynced(verifiedSay)
                } else {
                    val failMsg = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                        action = decision.action,
                        decisionSay = decision.say,
                        ok = false,
                        diagnostic = lastActionDiagnostic,
                        userMessage = lastActionUserMessage,
                    ) ?: "未能执行${decision.label.ifBlank { "该操作" }}"
                    rememberTurn(goal, failMsg)
                    _state.update { it.copy(busy = false, statusText = failMsg) }
                    overlays?.announce(failMsg)
                    speakSynced(failMsg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SolUniversalSkydive", "Local action interrupted: " + e.javaClass.simpleName)
                if (!closed && generation == startGen) _state.update { it.copy(statusText = "这次操作没完成，请再试一次") }
            } finally {
                if (generation == startGen) {
                    activeGoalJob = null
                    _state.update { it.copy(busy = false) }
                    touchSessionActivity()
                    resumePhase()
                }
            }
        }
    }

    private fun rememberTurn(userGoal: String, aiSummary: String) {
        val pkg = activePackage.ifBlank { "?" }
        val entry = "用户 "+ userGoal.trim().take(96) + " · " + pkg + " · " + lastOutcome.take(80) + " · " + aiSummary.trim().take(120)
        synchronized(sessionMemory) {
            while (sessionMemory.size >= 10) sessionMemory.removeFirst()
            sessionMemory.addLast(entry)
        }
    }

    private fun phase(value: SkydiveVoicePhase, hint: String? = null) {
        if (closed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { phase(value, hint) }
            return
        }
        val next = if (muted && value != SkydiveVoicePhase.SPEAKING_AI) SkydiveVoicePhase.IDLE else value
        val old = _state.value.voicePhase
        _state.update { it.copy(voicePhase = next, statusText = if (muted) it.statusText else hint ?: it.statusText) }
        if (old != next && _state.value.voiceMode) {
            overlays?.voicePhase(next, headsetActive)
            if (next == SkydiveVoicePhase.CONTINUING || next == SkydiveVoicePhase.RECONNECTING) {
                boundVd?.let { ai.sol.next.bg.SkydiveVirtualHud.emitStatus(it.displayId, next.zh) }
            }
        }
    }

    private fun resumePhase() {
        phase(when {
            speechInFlight -> SkydiveVoicePhase.SPEAKING_USER
            playingTts -> SkydiveVoicePhase.SPEAKING_AI
            stitcher.pending.isNotEmpty() -> SkydiveVoicePhase.CONTINUING
            _state.value.busy || pendingAsr.get() > 0 -> SkydiveVoicePhase.THINKING
            _state.value.voiceMode && !muted -> SkydiveVoicePhase.LISTENING
            else -> SkydiveVoicePhase.IDLE
        })
    }

    private fun haptic() {
        if (closed || muted) return
        runCatching {
            getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() }
                ?.vibrate(VibrationEffect.createOneShot(14L, 45))
        }
    }

    /** Main-thread playback only. A canceled turn cannot enqueue late network callbacks. */
    private inner class SpokenTurn(private val goalGeneration: Long) {
        private var stream: SolVoiceTts.StreamHandle? = null
        private var utteranceId = -1L
        private val spoken = StringBuilder()
        private var finished = false
        private val queued = java.util.concurrent.ConcurrentLinkedQueue<String>()

        fun offer(clause: String) {
            queued.add(clause)
            main.post { drain() }
        }

        fun drain() {
            if (closed || finished || goalGeneration != generation || vision?.current() != true) return
            val tts = reader ?: return
            while (true) {
                val clause = queued.poll() ?: break
                if (clause.isBlank()) continue
                if (stream != null && utteranceId != ttsGeneration) return
                if (stream == null) {
                    interruptTts()
                    val id = ++ttsGeneration
                    utteranceId = id
                    stream = runCatching { tts.startStreamingSession(skydiveVoice = true, onDrained = { playbackDone(id) }) { playbackDone(id) } }.getOrNull() ?: return
                }
                if (runCatching { stream?.enqueue(clause) }.getOrNull() != true) continue
                spoken.append(clause)
                lastPlaybackText = SolVoiceTts.sanitize(spoken.toString())
                playingTts = true
                _state.update { it.copy(lastAiReply = lastPlaybackText) }
                phase(SkydiveVoicePhase.SPEAKING_AI)
                val id = utteranceId
                ttsWatchdog?.let(main::removeCallbacks)
                val watchdog = Runnable {
                    if (!closed && id == ttsGeneration && playingTts) {
                        Log.w("SolUniversalSkydive", "Releasing stalled speech playback")
                        // A slow model may still be thinking between clauses. Let the next clause reopen.
                        stream = null
                        interruptTts()
                        resumePhase()
                    }
                }
                ttsWatchdog = watchdog
                main.postDelayed(watchdog, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(spoken.length).coerceAtLeast(12_000L))
            }
        }

        fun finish() {
            if (finished) return
            drain()
            finished = true
            if (utteranceId == ttsGeneration) runCatching { stream?.finish() }.onFailure { playbackDone(utteranceId) }
        }
    }

    private fun speakReply(text: String) {
        if (closed || text.isBlank()) return
        SpokenTurn(generation).apply { offer(text); finish() }
    }

    /** Cancels stale prior-step narration cleanly and speaks the verified current action outcome. */
    private fun speakSynced(text: String) {
        if (closed || text.isBlank()) return
        interruptTts()
        speakReply(text)
    }

    private fun playbackDone(id: Long) {
        if (id != ttsGeneration || closed || !playingTts) return
        ttsWatchdog?.let(main::removeCallbacks)
        ttsWatchdog = null
        resetEchoTail(false)
        playingTts = false
        touchSessionActivity()
        resumePhase()
    }

    private fun resetEchoTail(bargeIn: Boolean) {
        val now = SystemClock.elapsedRealtime()
        micGateEchoUntilMs = if (bargeIn) 0L else now + SkydiveVoiceRecoveryPolicy.postTtsMicGateMs(headsetActive, aecAvailable)
        echoUntilMs = now + SkydiveVoiceRecoveryPolicy.postTtsEchoFilterMs(headsetActive)
    }

    private fun interruptTts(immediateBargeIn: Boolean = false) {
        ++ttsGeneration
        ttsWatchdog?.let(main::removeCallbacks)
        ttsWatchdog = null
        if (playingTts) {
            resetEchoTail(immediateBargeIn)
            playingTts = false
            runCatching { reader?.stop() }
        }
    }

    private fun bargeIn() {
        if (closed || muted) return
        interruptTts(immediateBargeIn = true)
        // A candidate may silence playback. Only its verified final can replace the task.
        haptic()
        phase(SkydiveVoicePhase.SPEAKING_USER, "听你说…")
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this || closed) return
        closed = true
        invalidateCapture()
        stopObserving()
        continuationJob?.cancel()
        stitcher.reset()
        active = null
        playingTts = false
        ttsGeneration++
        ttsWatchdog?.let(main::removeCallbacks)
        ttsWatchdog = null
        stopActiveRecorder()
        runCatching { voiceAudioRouter?.release() }
        voiceAudioRouter = null
        lastSpectrumZero = true
        _voiceLevels.value = ZERO_LEVELS
        main.removeCallbacksAndMessages(null)
        activeGoalJob?.cancel()
        voiceJob?.cancel()
        takeoverWatchJob?.cancel()
        frameMonitorJob?.cancel()
        frameMonitorJob = null
        liveFrameQueue?.clear()
        liveFrameQueue = null
        liveFrameRing.reset()
        closeLiveVideoChannel()
        runCatching { SolSenseVoiceModelManager.cancelDownload() }
        scope.cancel()
        runCatching { bgAudioDispatcher.close() }
        // Native model loading and inference may still be unwinding after cancellation.
        // Release behind them on the ASR executor so hang-up never waits for their lock.
        senseVoice?.let { engine ->
            runCatching {
                bgAsrDispatcher.executor.execute { runCatching { engine.close() } }
            }.onFailure {
                app.appScope.launch(Dispatchers.IO) { runCatching { engine.close() } }
            }
            senseVoice = null
        }
        runCatching { bgAsrDispatcher.close() }
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            receiverRegistered = false
        }
        generation++
        gesture?.cancel()
        stopScreenCapture()
        runCatching { recognizer?.close() }
        runCatching { reader?.shutdown() }
        val pillShown = if (timedOut && reason != null) overlays?.showEndPill(reason) == true else false
        if (!pillShown) overlays?.close()
        overlays = null
        SolSkydiveWidget.refresh(this)
        val message = reason ?: "全模型 Skydive 会话已结束"
        DockSkydiveVoice.released(this, reason?.takeUnless { timedOut })
        _state.value = SolUniversalSkydiveState(
            active = false,
            voiceMode = _state.value.voiceMode,
            muted = false,
            busy = false,
            modelLabel = _state.value.modelLabel,
            statusText = message,
            lastError = if (reason != null && !timedOut) reason else null,
            activeSlotId = null,
        )
        if (reason != null && !pillShown) {
            main.post { Toast.makeText(applicationContext, reason, Toast.LENGTH_SHORT).show() }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
