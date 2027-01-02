// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** In main-display pixels. Test the path too, so a drag cannot cross the controls. */
internal data class SkydiveControlBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun intersects(x: Float, y: Float, toX: Float = x, toY: Float = y): Boolean {
        if (!x.isFinite() || !y.isFinite() || !toX.isFinite() || !toY.isFinite()) return true
        var start = 0f
        var end = 1f
        fun inside(a: Float, b: Float, low: Int, high: Int): Boolean {
            if (a == b) return a >= low && a <= high
            val first = (low - a) / (b - a)
            val last = (high - a) / (b - a)
            start = maxOf(start, minOf(first, last))
            end = minOf(end, maxOf(first, last))
            return start <= end
        }
        return inside(x, toX, left, right) && inside(y, toY, top, bottom)
    }
}

/** All dimensions here are dp. The visible stop symbol and its finger target
 * are intentionally different sizes. The target starts beyond the last letter. */
internal object SkydiveControlLayout {
    const val MARK = 54
    const val PILL = 104
    const val PILL_HEIGHT = 36
    const val OVERLAP = 4
    const val STOP = 22
    const val TOUCH = 48
    const val INSET = 12
    const val STOP_FROM_RIGHT = 18
    const val PILL_TOP = MARK - OVERLAP
    const val STOP_TOP = MARK

    fun left(screen: Int, width: Int, center: Float): Int =
        (screen * center - width * .5f).roundToInt().coerceIn(0, (screen - width).coerceAtLeast(0))

    // Keep a docked edge docked after rotating or changing the width of the row.
    fun anchor(screen: Int, width: Int, left: Float): Float = when {
        screen <= width -> .5f
        left <= 0 -> 0f
        left >= screen - width -> 1f
        else -> (left + width * .5f) / screen
    }
}

/** A cancelled or moved press can never become a stop, even after returning to its origin. */
internal class SkydiveControlPress(private val slop: Int) {
    private var x = 0f
    private var y = 0f
    private var down = false
    private var moved = false

    fun begin(rawX: Float, rawY: Float) {
        x = rawX
        y = rawY
        down = rawX.isFinite() && rawY.isFinite()
        moved = false
    }

    fun update(rawX: Float, rawY: Float): Float? {
        val dx = rawX - x
        val dy = rawY - y
        if (!dx.isFinite() || !dy.isFinite()) cancel()
        if (!down) return null
        if (dx * dx + dy * dy > slop.toFloat() * slop) moved = true
        return dx.takeIf { moved }
    }

    fun update(event: MotionEvent): Float? {
        // A batched MOVE can leave the button and return before the next frame.
        for (i in 0 until event.historySize) {
            update(event.rawX - event.x + event.getHistoricalX(i), event.rawY - event.y + event.getHistoricalY(i))
        }
        return update(event.rawX, event.rawY)
    }

    fun cancel() { down = false }
    fun takeTap(): Boolean = (down && !moved).also { cancel() }
}

/** Coalesce the second activation of a double tap, including accessibility clicks. */
internal class SkydiveStopClicks(private val intervalMs: Long) {
    private var nextAllowed = 0L
    fun accept(now: Long): Boolean {
        if (now < nextAllowed) return false
        nextAllowed = now + intervalMs
        return true
    }
}

/** Accept only the release of the same Enter press on an unchanged draft. */
internal class SkydiveDraftEnter {
    private var down: Long? = null
    fun begin(time: Long, allowed: Boolean) { down = time.takeIf { allowed } }
    fun cancel() { down = null }
    fun release(time: Long, allowed: Boolean): Boolean = (down == time && allowed).also { cancel() }
}

internal enum class SkydiveControlStatus(val label: String, val spoken: String, val busy: Boolean = false) {
    STARTING("Starting", "正在连接"),
    READY("Ready", "已就绪"),
    LISTENING("Listening", "正在聆听"),
    MUTED("Muted", "麦克风已静音"),
    THINKING("Thinking", "正在思考", true),
    ACTING("Working", "正在操作", true),
    SPEAKING("Speaking", "正在回答", true),
    RETRYING("Retrying", "正在重连"),
    PAUSED("Paused", "已暂停");

    companion object {
        fun resolve(voice: Boolean, muted: Boolean, busy: Boolean, phase: SkydiveVoicePhase): SkydiveControlStatus = when {
            phase == SkydiveVoicePhase.RECONNECTING -> RETRYING
            phase == SkydiveVoicePhase.SPEAKING_AI -> SPEAKING
            phase == SkydiveVoicePhase.THINKING -> THINKING
            busy || phase == SkydiveVoicePhase.ACTING -> ACTING
            !voice -> READY
            muted -> MUTED
            phase == SkydiveVoicePhase.IDLE -> PAUSED
            else -> LISTENING
        }
    }
}

/** The drawing layer remains non-touchable. Only this small, private window receives user input. */
internal class SolSkydiveControlWindow(
    private val context: Context,
    private val wm: WindowManager,
    private val voice: Boolean,
    initiallyMuted: Boolean,
    private val submit: (String) -> Boolean,
    private val stop: () -> Boolean,
    private val clear: () -> Boolean,
    private val onMute: (Boolean) -> Unit,
    private val onHeight: (Int) -> Unit = {},
) : AutoCloseable {
    private enum class Mode { EXPANDED, WRITING, MINIMIZED }
    private var mode = Mode.MINIMIZED
    private var muted = initiallyMuted
    private var phase = SkydiveVoicePhase.IDLE
    private var busy = false
    private var starting = true
    private var renderedMute: Boolean? = null
    private var sessionJob: Job? = null
    private var position = 0.5f
    private val headerPress = SkydiveControlPress(ViewConfiguration.get(context).scaledTouchSlop)
    private var touching = false
    private var sending = false
    private val enter = SkydiveDraftEnter()
    private var removeBackHandler: (() -> Unit)? = null
    private var pendingMove = false
    private var changing = false
    private var layoutSerial = 0L
    private var closed = false
    val editing get() = mode == Mode.WRITING
    private val ime = context.getSystemService(InputMethodManager::class.java)
    private var colors = SkydiveColors(context.resources.configuration)
    private fun tr(zh: String, en: String) = ai.sol.next.i18n.SolLabels.localized(zh, en)
    private fun dp(n: Int) = (context.resources.displayMetrics.density * n).roundToInt()
    private fun shape(color: Int, radius: Int = 22) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private val params = WindowManager.LayoutParams(
        WRAP_CONTENT, WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        y = dp(10)
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        title = "Skydive"
    }
    private val root = object : LinearLayout(context) {
        private var cancelled = false
        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            if (touching && !cancelled) {
                val now = android.os.SystemClock.uptimeMillis()
                val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            }
            touching = false
            enter.cancel()
            cancelPendingInputEvents()
            changing = true
            colors = SkydiveColors(newConfig)
            post {
                if (!closed) {
                    styleControls()
                    renderStatus()
                    layoutWindow()
                }
            }
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                touching = true
                cancelled = false
            } else if (!touching || cancelled) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                    touching = false
                return true
            }
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                // Also cancel native row buttons, which would otherwise accept the last finger up.
                val cancel = MotionEvent.obtain(event)
                try {
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                } finally { cancel.recycle() }
                cancelled = true
                return true
            }
            val consumed = super.dispatchTouchEvent(event)
            if (!consumed || event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL) touching = false
            return consumed
        }

        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            if (editing && (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE)) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) show(Mode.EXPANDED)
                return true
            }
            return super.dispatchKeyEventPreIme(event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            updateBackHandler()
        }

        override fun onDetachedFromWindow() {
            clearBackHandler()
            sessionJob?.cancel()
            super.onDetachedFromWindow()
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        isMotionEventSplittingEnabled = false
        setPadding(0, 0, 0, dp(4))
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }
    private val mark = SkydiveLiveMark(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        translationZ = dp(3).toFloat()
        skyPressMotion()
    }
    private val capsule = SkydiveStatusCapsule(context)
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        elevation = dp(4).toFloat()
        setPadding(dp(6), dp(4), dp(6), dp(4))
        isMotionEventSplittingEnabled = false
        visibility = View.GONE
    }
    private val row = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        isMotionEventSplittingEnabled = false
    }
    private val writing = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), dp(2), dp(2), dp(4))
        isMotionEventSplittingEnabled = false
        visibility = View.GONE
    }
    private val input = object : EditText(context) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!hasWindowFocus) enter.cancel()
            if (hasWindowFocus && editing && !closed && isFocused) {
                ime?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }.apply {
        setSingleLine()
        textSize = 16f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(15), 0, dp(12), 0)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        isSaveEnabled = false
        filters = arrayOf(InputFilter.LengthFilter(8192))
        fun composing() = BaseInputConnection.getComposingSpanStart(text) >= 0
        setOnKeyListener { _, code, event ->
            if (code != KeyEvent.KEYCODE_ENTER && code != KeyEvent.KEYCODE_NUMPAD_ENTER)
                return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                enter.begin(event.downTime, event.hasNoModifiers() && !composing() && isFocused)
            }
            if (event.action == KeyEvent.ACTION_UP) {
                val allowed = !event.isCanceled && event.hasNoModifiers() && isFocused && !composing()
                if (enter.release(event.downTime, allowed)) sendDraft()
            }
            true
        }
        setOnEditorActionListener { _, action, event ->
            if (event != null || action != EditorInfo.IME_ACTION_SEND) return@setOnEditorActionListener false
            enter.cancel()
            if (isFocused && !composing()) sendDraft()
            true
        }
    }
    private fun button(action: () -> Unit) = ImageButton(context, null, 0).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        isFocusable = true
        setOnClickListener { if (!closed) action() }
        skyPressMotion()
    }
    private val textMode = button { show(if (editing) Mode.EXPANDED else Mode.WRITING) }
    private val mic = button { onMute(!muted) }
    private val erase = button {
        if (!clear()) notice(tr("当前没有可清除的标记", "No marks to clear"))
    }
    private val minimize = button { show(Mode.MINIMIZED) }
    private val send = button(::sendDraft)

    private fun ImageButton.icon(glyph: SkyGlyph, label: String, active: Boolean = false) {
        contentDescription = label
        tooltipText = label
        val ink = if (active) colors.accent else colors.ink
        setImageDrawable(glyph.drawable(context, ink, 21))
        val fill = if (active) colors.tint else Color.TRANSPARENT
        val ripple = RippleDrawable(ColorStateList.valueOf(colors.ripple), shape(fill, 18), shape(Color.WHITE, 18))
        background = InsetDrawable(ripple, dp(4))
        setPadding(0, 0, 0, 0)
    }

    private fun styleKeyboard() {
        if (editing) textMode.icon(SkyGlyph.X, tr("关闭键盘并保留草稿", "Close keyboard and keep draft"), true)
        else if (input.text.isNotBlank()) textMode.icon(SkyGlyph.KEYBOARD, tr("继续编辑草稿", "Resume draft"), true)
        else textMode.icon(SkyGlyph.KEYBOARD, tr("输入文字指令", "Type a command"))
    }

    private fun styleMic() {
        if (!voice) return
        if (muted) mic.icon(SkyGlyph.MIC_OFF, tr("取消麦克风静音", "Unmute microphone"), true)
        else mic.icon(SkyGlyph.MIC, tr("麦克风静音", "Mute microphone"))
    }

    private fun styleControls() {
        panel.background = shape(colors.surface, 27).apply { setStroke(dp(1), this@SolSkydiveControlWindow.colors.border) }
        styleKeyboard()
        styleMic()
        erase.icon(SkyGlyph.ERASER, tr("清除屏幕标记", "Clear screen marks"))
        minimize.icon(SkyGlyph.CHEVRON_UP, tr("收起，继续当前任务", "Minimize and continue task"))
        stopTarget.contentDescription = tr("停止当前任务，保留会话", "Stop task and keep session")
        input.hint = tr("输入新指令", "Type a command")
        input.setHintTextColor(colors.hint)
        input.setTextColor(colors.ink)
        input.highlightColor = 0x553c96ff
        input.textCursorDrawable?.mutate()?.setTint(colors.accent)
        input.background = shape(colors.field, 24).apply { setStroke(dp(1), this@SolSkydiveControlWindow.colors.border) }
        input.setPadding(dp(15), 0, dp(12), 0)
        send.contentDescription = tr("发送指令", "Send command")
        send.tooltipText = send.contentDescription
        send.setImageDrawable(SkyGlyph.SEND.drawable(context, Color.WHITE, 20))
        send.background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(0x44ffffff), shape(colors.primary, 24), null), dp(2),
        )
        send.setPadding(0, 0, 0, 0)
        refreshSend()
    }
    private val header = FrameLayout(context).apply {
        // Keep the same spatial order for a physical stop target in every locale.
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        isFocusable = true
        setOnClickListener {
            if (!closed) show(if (mode == Mode.MINIMIZED) Mode.EXPANDED else Mode.MINIMIZED)
        }
        isMotionEventSplittingEnabled = false
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (params.x > 0) info.addAction(AccessibilityAction.ACTION_SCROLL_LEFT)
                if (params.x + params.width < screenWidth()) info.addAction(AccessibilityAction.ACTION_SCROLL_RIGHT)
            }
            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val direction = when (action) {
                    AccessibilityAction.ACTION_SCROLL_LEFT.id -> -1
                    AccessibilityAction.ACTION_SCROLL_RIGHT.id -> 1
                    else -> return super.performAccessibilityAction(host, action, args)
                }
                return nudge(direction)
            }
        }
        trackHeader()
    }

    private fun nudge(direction: Int): Boolean {
        if (closed || touching) return false
        val old = params.x
        position = SkydiveControlLayout.anchor(screenWidth(), params.width, old + direction * dp(48).toFloat())
        moveWindow()
        return params.x != old
    }

    private fun View.trackHeader() {
        var origin = 0
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    headerPress.begin(event.rawX, event.rawY)
                    origin = params.x
                    mark.isPressed = true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    headerPress.cancel()
                    mark.isPressed = false
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    headerPress.update(event)?.let { dx ->
                        mark.isPressed = false
                        position = SkydiveControlLayout.anchor(screenWidth(), params.width, origin + dx)
                        if (!pendingMove) {
                            pendingMove = true
                            view.postOnAnimation {
                                pendingMove = false
                                if (!closed) moveWindow()
                            }
                        }
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        mark.isPressed = false
                        if (headerPress.takeTap()) view.performClick()
                    }
                }
            }
            true
        }
    }
    private val stopTarget = skydiveStopButton(context).apply {
        setOnClickListener {
            if (closed) return@setOnClickListener
            if (stop()) {
                show(Mode.MINIMIZED)
                notice(tr("本机操作已停止，会话仍在", "Task stopped. Session still active."))
            } else notice(tr("当前没有可停止的任务", "No task to stop"))
        }
    }

    init {
        val touch = dp(SkydiveControlLayout.TOUCH)
        fun headerItem(child: View, w: Int, h: Int, top: Int, horizontal: Int) {
            header.addView(child, FrameLayout.LayoutParams(w, h, Gravity.TOP or horizontal).apply {
                topMargin = dp(top)
            })
        }
        headerItem(capsule, dp(SkydiveControlLayout.PILL), dp(SkydiveControlLayout.PILL_HEIGHT),
            SkydiveControlLayout.PILL_TOP, Gravity.CENTER_HORIZONTAL)
        headerItem(mark, dp(SkydiveControlLayout.MARK), dp(SkydiveControlLayout.MARK), 0, Gravity.CENTER_HORIZONTAL)
        headerItem(stopTarget, touch, touch, SkydiveControlLayout.STOP_TOP, Gravity.RIGHT)
        root.addView(header, LinearLayout.LayoutParams(WRAP_CONTENT, dp(SkydiveControlLayout.STOP_TOP) + touch))
        row.addView(textMode, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        if (voice) row.addView(mic, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        row.addView(erase, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        row.addView(minimize, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        panel.addView(row, MATCH_PARENT, touch)
        writing.addView(input, LinearLayout.LayoutParams(0, touch, 1f))
        writing.addView(send, LinearLayout.LayoutParams(dp(56), touch).apply { marginStart = dp(5) })
        panel.addView(writing, MATCH_PARENT, WRAP_CONTENT)
        root.addView(panel, MATCH_PARENT, WRAP_CONTENT)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                enter.cancel()
                refreshSend()
            }
        })
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (!closed && bottom - top != oldBottom - oldTop) onHeight(params.y + bottom - top)
        }
        styleControls()
        updateMuted(initiallyMuted)
        layoutWindow()
        wm.addView(root, params)
        observeSession()
    }

    private fun observeSession() {
        // Capture the actual service once. Never display the transcript or borrow
        // another account's state when the service is replaced.
        val official = SolOfficialSkydiveService.active
        val universal = SolUniversalSkydiveService.active
        sessionJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            if (official != null && SolOfficialSkydiveService.state.value.activeSlotId == null) {
                SolOfficialSkydiveService.state.collect { state ->
                    if (closed || SolOfficialSkydiveService.active !== official || state.activeSlotId != null) return@collect
                    starting = state.connecting
                    phase = if (state.connected) SkydiveVoicePhase.LISTENING else SkydiveVoicePhase.IDLE
                    updateMuted(state.muted)
                }
            } else if (universal != null) {
                SolUniversalSkydiveService.state.collect { state ->
                    if (closed || SolUniversalSkydiveService.active !== universal || state.activeSlotId != null ||
                        !state.active) return@collect
                    starting = false
                    phase = state.voicePhase
                    busy = state.busy
                    updateMuted(state.muted)
                }
            }
        }
    }

    fun updateMuted(value: Boolean) {
        if (closed) return
        if (muted != value) {
            muted = value
            styleMic()
        }
        renderStatus()
    }

    private fun renderStatus() {
        val next = if (starting) SkydiveControlStatus.STARTING
            else SkydiveControlStatus.resolve(voice, muted, busy, phase)
        if (next != capsule.status || renderedMute != muted) {
            capsule.status = next
            renderedMute = muted
            mark.render(next == SkydiveControlStatus.LISTENING, next.busy, voice && muted)
        }
        val collapsed = mode == Mode.MINIMIZED
        val description = tr(
            "Skydive，" + next.spoken + (if (collapsed) "，点按展开" else "，点按收起") + "，可左右拖动",
            "Skydive, " + next.label + (if (collapsed) ", tap to expand" else ", tap to collapse") +
                ", drag left or right",
        )
        if (header.contentDescription != description) header.contentDescription = description
    }

    private fun refreshSend() {
        send.isEnabled = !sending && input.text.isNotBlank()
        send.alpha = if (send.isEnabled) 1f else .35f
    }

    private fun sendDraft() {
        if (closed || !editing || sending) return
        val text = input.text.toString()
        if (text.isBlank()) return
        sending = true
        refreshSend()
        try {
            if (!submit(text)) {
                notice(tr("暂时无法发送，已保留草稿", "Couldn’t send. Draft kept."))
                return
            }
            input.text.clear()
            show(Mode.MINIMIZED)
        } finally {
            sending = false
            refreshSend()
        }
    }

    private fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    private fun clearBackHandler() {
        removeBackHandler?.invoke()
        removeBackHandler = null
    }

    private fun updateBackHandler() {
        if (closed || !editing || !root.isAttachedToWindow || !root.hasWindowFocus()) {
            clearBackHandler()
        } else if (Build.VERSION.SDK_INT >= 33 && removeBackHandler == null) {
            val dispatcher = root.findOnBackInvokedDispatcher() ?: return
            val callback = android.window.OnBackInvokedCallback {
                if (editing && root.hasWindowFocus()) show(Mode.EXPANDED)
            }
            dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
            removeBackHandler = { dispatcher.unregisterOnBackInvokedCallback(callback) }
        }
    }

    private fun show(next: Mode) {
        if (closed || next == mode) return
        if (editing) {
            enter.cancel()
            ime?.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
        }
        mode = next
        panel.visibility = if (next == Mode.MINIMIZED) View.GONE else View.VISIBLE
        styleKeyboard()
        writing.visibility = if (editing) View.VISIBLE else View.GONE
        params.flags = if (editing) params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            else params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        renderStatus()
        layoutWindow()
        updateBackHandler()
        if (editing) input.post {
            if (!closed && editing && input.requestFocus() && input.hasWindowFocus()) {
                ime?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun screenWidth() = context.resources.displayMetrics.widthPixels

    private fun layoutWindow() {
        val width = screenWidth().coerceAtLeast(1)
        val available = (width - dp(8)).coerceAtLeast(1)
        val inset = dp(SkydiveControlLayout.INSET)
        val head = minOf(capsule.preferredWidth() + inset * 2, available)
        if (header.layoutParams.width != head) {
            header.layoutParams = header.layoutParams.apply { this.width = head }
            capsule.layoutParams = capsule.layoutParams.apply { this.width = (head - inset * 2).coerceAtLeast(1) }
        }
        val desired = when (mode) {
            Mode.MINIMIZED -> head
            Mode.EXPANDED -> maxOf(head, dp(if (voice) 242 else 184))
            Mode.WRITING -> maxOf(head, dp(332))
        }
        params.width = minOf(desired, available)
        params.x = SkydiveControlLayout.left(width, params.width, position)
        applyWindowLayout()
    }

    private fun moveWindow() {
        val x = SkydiveControlLayout.left(screenWidth(), params.width, position)
        if (params.x == x) return
        params.x = x
        applyWindowLayout()
    }

    private fun applyWindowLayout() {
        if (root.parent == null) return
        changing = true
        val serial = ++layoutSerial
        wm.updateViewLayout(root, params)
        root.postOnAnimation {
            root.postOnAnimation { if (layoutSerial == serial) changing = false }
        }
    }

    // Never cache bounds across minimizing, moving, or configuration changes.
    fun blocked(x: Float, y: Float, toX: Float, toY: Float): Boolean {
        if (closed || changing || touching || pendingMove || editing || !root.isAttachedToWindow ||
            !root.isLaidOut || root.isLayoutRequested || root.width <= 0 || root.height <= 0) return true
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        return SkydiveControlBounds(origin[0], origin[1], origin[0] + root.width, origin[1] + root.height)
            .intersects(x, y, toX, toY)
    }

    override fun close() {
        closed = true
        clearBackHandler()
        sessionJob?.cancel()
        if (editing) ime?.hideSoftInputFromWindow(input.windowToken, 0)
        input.text.clear()
        if (root.parent != null) runCatching { wm.removeViewImmediate(root) }
    }
}
