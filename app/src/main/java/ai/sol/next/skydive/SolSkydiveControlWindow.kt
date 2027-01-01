// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.ceil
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
    const val PILL = 92
    const val PILL_HEIGHT = 32
    const val OVERLAP = 5
    const val STOP = 17
    const val TOUCH = 48
    const val INSET = 18
    const val STOP_FROM_RIGHT = 14
    const val PILL_TOP = MARK - OVERLAP
    const val STOP_TOP = MARK

    fun left(screen: Int, width: Int, center: Float): Int =
        (screen * center - width * .5f).roundToInt().coerceIn(0, (screen - width).coerceAtLeast(0))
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
        if (abs(dx) > slop || abs(dy) > slop) moved = true
        return dx.takeIf { moved }
    }

    fun cancel() { down = false }
    fun takeTap(): Boolean = (down && !moved).also { cancel() }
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
    private var dragging = false
    private var touching = false
    private var sending = false
    private var changing = false
    private var layoutSerial = 0L
    private var closed = false
    val editing get() = mode == Mode.WRITING
    private val ime = context.getSystemService(InputMethodManager::class.java)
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
        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            changing = true
            post { if (!closed) layoutWindow() }
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) touching = true
            val consumed = super.dispatchTouchEvent(event)
            if (!consumed || event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL) touching = false
            return consumed
        }

        override fun onDetachedFromWindow() {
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
    }
    private val capsule = SkydiveStatusCapsule(context)
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(0xf6fafafc.toInt(), 25).apply { setStroke(dp(1), 0x65ffffff) }
        elevation = dp(3).toFloat()
        setPadding(dp(3), 0, dp(3), 0)
        visibility = View.GONE
    }
    private val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val writing = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, dp(2), dp(5))
        visibility = View.GONE
    }
    private val input = object : EditText(context) {
        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && editing) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) show(Mode.EXPANDED)
                return true
            }
            return super.onKeyPreIme(keyCode, event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus && editing && !closed && isFocused) {
                ime?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }.apply {
        setSingleLine()
        hint = "输入新指令"
        setHintTextColor(0xff73737a.toInt())
        setTextColor(0xff141416.toInt())
        textSize = 15f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        background = shape(0x10000000, 22)
        setPadding(dp(15), 0, dp(12), 0)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        isSaveEnabled = false
        filters = arrayOf(InputFilter.LengthFilter(8192))
        setOnEditorActionListener { _, action, event ->
            when {
                event == null && action == EditorInfo.IME_ACTION_SEND -> {
                    sendDraft()
                    true
                }
                event != null && (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) -> {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) sendDraft()
                    true
                }
                else -> false
            }
        }
    }
    private fun button(label: String, action: () -> Unit) = TextView(context).apply {
        text = label
        setTextColor(0xff19191b.toInt())
        gravity = Gravity.CENTER
        includeFontPadding = false
        setSingleLine()
        setHorizontallyScrolling(false)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_DIP)
        isFocusable = true
        background = RippleDrawable(ColorStateList.valueOf(0x1b35353a), null, shape(Color.WHITE))
        setOnClickListener { if (!closed) action() }
    }
    private val textMode = button("文字") { show(if (editing) Mode.EXPANDED else Mode.WRITING) }
    private val mic = button("") { onMute(!muted) }
    private val erase = button("清标记") { if (!clear()) notice("当前没有可清除的标记") }
    private val minimize = button("收起") { show(Mode.MINIMIZED) }.apply {
        contentDescription = "最小化，继续当前任务"
    }
    private val send = button("发送", ::sendDraft).apply {
        setTextColor(Color.WHITE)
        background = RippleDrawable(ColorStateList.valueOf(0x44ffffff), shape(0xff151518.toInt()), null)
        contentDescription = "发送指令"
    }
    private val header = FrameLayout(context).apply {
        // Keep the same spatial order for a physical stop target in every locale.
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        isFocusable = true
        setOnClickListener {
            if (!closed) show(if (mode == Mode.MINIMIZED) Mode.EXPANDED else Mode.MINIMIZED)
        }
        isMotionEventSplittingEnabled = false
        trackPress(moveWindow = true)
    }

    private fun View.trackPress(moveWindow: Boolean) {
        val press = SkydiveControlPress(ViewConfiguration.get(context).scaledTouchSlop)
        var origin = 0f
        fun highlight(pressed: Boolean) {
            if (moveWindow) mark.alpha = if (pressed) .82f else 1f
            else isPressed = pressed
        }
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    press.begin(event.rawX, event.rawY)
                    dragging = false
                    origin = params.x + params.width * .5f
                    highlight(true)
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    press.cancel()
                    dragging = false
                    highlight(false)
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val dx = press.update(event.rawX, event.rawY)
                    if (dx != null) {
                        highlight(false)
                        if (moveWindow) {
                            dragging = true
                            position = ((origin + dx) / screenWidth().coerceAtLeast(1)).coerceIn(0f, 1f)
                            layoutWindow()
                        }
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        highlight(false)
                        dragging = false
                        if (press.takeTap()) view.performClick()
                    }
                }
            }
            true
        }
    }
    private val stopTarget = button("") {
        if (stop()) {
            show(Mode.MINIMIZED)
            notice("本机操作已停止，会话仍在")
        } else notice("当前没有可停止的任务")
    }.apply {
        contentDescription = "停止当前任务，保留会话"
        trackPress(moveWindow = false)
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
        writing.addView(input, LinearLayout.LayoutParams(0, dp(44), 1f))
        writing.addView(send, LinearLayout.LayoutParams(dp(56), dp(44)).apply { marginStart = dp(5) })
        panel.addView(writing, MATCH_PARENT, WRAP_CONTENT)
        root.addView(panel, MATCH_PARENT, WRAP_CONTENT)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refreshSend()
        })
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (!closed && bottom - top != oldBottom - oldTop) onHeight(params.y + bottom - top)
        }
        refreshSend()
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
        if (muted != value || mic.text.isEmpty()) {
            muted = value
            mic.text = if (value) "开麦" else "静音"
            mic.contentDescription = if (value) "取消麦克风静音" else "麦克风静音"
            mic.setTextColor(if (value) 0xff005eb8.toInt() else 0xff19191b.toInt())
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
        val operation = if (mode == Mode.MINIMIZED) "展开" else "收起"
        val description = "Skydive，" + next.spoken + "，点按" + operation + "，可左右拖动"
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
                notice("暂时无法发送，已保留草稿")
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

    private fun show(next: Mode) {
        if (closed || next == mode) return
        if (editing) {
            ime?.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
        }
        mode = next
        panel.visibility = if (next == Mode.MINIMIZED) View.GONE else View.VISIBLE
        textMode.text = if (editing) "取消" else "文字"
        textMode.contentDescription = if (editing) "关闭键盘并保留草稿" else "输入文字指令"
        writing.visibility = if (editing) View.VISIBLE else View.GONE
        params.flags = if (editing) params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            else params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        renderStatus()
        layoutWindow()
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
        if (closed || changing || touching || dragging || editing || !root.isAttachedToWindow ||
            !root.isLaidOut || root.isLayoutRequested || root.width <= 0 || root.height <= 0) return true
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        return SkydiveControlBounds(origin[0], origin[1], origin[0] + root.width, origin[1] + root.height)
            .intersects(x, y, toX, toY)
    }

    override fun close() {
        closed = true
        sessionJob?.cancel()
        if (editing) ime?.hideSoftInputFromWindow(input.windowToken, 0)
        input.text.clear()
        if (root.parent != null) runCatching { wm.removeViewImmediate(root) }
    }
}
