// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.i18n.SolLabels
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Screen-independent artwork for both kinds of floating window and the chat header.
 * No bitmaps, microphone samples or snapshots are retained here. */
internal class SkydiveLiveMark(context: Context) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flower = Path().apply {
        // Smooth six-lobe silhouette, slightly tilted with respect to the arrow.
        for (step in 0..144) {
            val angle = step * PI / 72.0
            val r = 24.25 + 2.05 * cos(6 * (angle - .18)) - .46 * cos(12 * (angle - .18))
            val x = (r * cos(angle)).toFloat()
            val y = (r * sin(angle)).toFloat()
            if (step == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }
    private val tint = LinearGradient(-3f,-25f, 5f,23f,
        intArrayOf(0xff3de4ff.toInt(), 0xff10bcff.toInt(), 0xff2789ff.toInt()),
        floatArrayOf(0f,.52f,1f), Shader.TileMode.CLAMP)
    private val glow = RadialGradient(0f,0f,27f,
        intArrayOf(0xff009bff.toInt(), 0x8024baff.toInt(), 0x0024baff),
        floatArrayOf(0f,.74f,1f),Shader.TileMode.CLAMP)
    private var active = false
    private var working = false
    private var quiet = false
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun render(listening: Boolean, busy: Boolean, muted: Boolean) {
        if (active == listening && working == busy && quiet == muted) return
        active = listening
        working = busy
        quiet = muted
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val motion = isShown && windowVisibility == VISIBLE && (active || working) && !quiet &&
            ValueAnimator.areAnimatorsEnabled()
        val phase = if (motion) (SystemClock.uptimeMillis() % 3600L) * (PI / 1800) else 0.0
        val k = minOf(width, height) / 54f
        val saved = canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(k, k)
        val background = canvas.save()
        if (working && motion) canvas.rotate((phase * 30.0).toFloat())
        else if (motion) canvas.rotate((3.2 * sin(phase)).toFloat())
        val breath = if (motion) .961f + .028f * sin(phase * 2.0).toFloat() else .97f
        brush.shader = if (quiet) null else glow
        brush.color = if (quiet) 0x44768491 else Color.WHITE
        canvas.drawCircle(0f,0f,27f,brush)
        brush.shader = if (quiet) null else tint
        brush.color = if (quiet) 0xffc8d1de.toInt() else Color.WHITE
        brush.alpha = 85
        canvas.drawPath(flower, brush)
        canvas.scale(breath, breath)
        brush.alpha = 252
        canvas.drawPath(flower, brush)
        brush.shader = null
        brush.color = 0x52ffffff
        brush.style = Paint.Style.STROKE
        brush.strokeWidth = .8f
        canvas.drawPath(flower, brush)
        brush.style = Paint.Style.FILL
        canvas.restoreToCount(background)
        brush.color = if (quiet) 0xff475569.toInt() else 0xff09264a.toInt()
        canvas.drawPath(pointer, brush)
        canvas.restoreToCount(saved)
        if (motion) postInvalidateDelayed(32L)
    }

    companion object {
        private val pointer = Path().apply {
            moveTo(-7.4f,-3.9f)
            cubicTo(-8.7f,-7.9f,-6.4f,-9.3f,-2.8f,-8f)
            lineTo(6.45f,-4.75f)
            cubicTo(10.5f,-3.34f,10f,.65f,6.02f,1.7f)
            lineTo(3.4f,2.4f)
            quadTo(2.2f,2.7f,1.65f,4.25f)
            lineTo(.9f,6.4f)
            cubicTo(-.15f,9.9f,-4.05f,9.8f,-4.97f,6.1f)
            close()
        }
        fun drawPointer(canvas: Canvas, paint: Paint) = canvas.drawPath(pointer, paint)
    }
}

internal class SkydiveColors(config: Configuration) {
    private val dark = config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val surface = if (dark) 0xff181d26.toInt() else 0xfffcfdff.toInt()
    val ink = if (dark) 0xfff2f6ff.toInt() else 0xff192e49.toInt()
    val hint = if (dark) 0xffafc0d7.toInt() else 0xff52647c.toInt()
    val border = if (dark) 0xff384557.toInt() else 0xffd0def0.toInt()
    val tint = if (dark) 0xff213957.toInt() else 0xffe6f1ff.toInt()
    val field = if (dark) 0xff222d3d.toInt() else 0xfff0f6ff.toInt()
    val primary = 0xff1262d6.toInt()
    val accent = if (dark) 0xff93c6ff.toInt() else primary
    val ripple = if (dark) 0x4084bdff else 0x221262d6
}

/** The red circle and Lucide glyph belong to the target itself. Its full
 * bounds remain tappable independently of the small artwork and its ripple. */
internal fun skydiveStopButton(context: Context): ImageButton = object : ImageButton(context, null, 0) {
    private val clicks = SkydiveStopClicks(ViewConfiguration.getDoubleTapTimeout().toLong())
    private val press = SkydiveControlPress(ViewConfiguration.get(context).scaledTouchSlop)

    override fun performClick(): Boolean {
        if (!isEnabled || !isShown || !clicks.accept(SystemClock.uptimeMillis())) return false
        return super.performClick()
    }

    // The dock observes DOWN in its own listener before delegating here. Use the same
    // release policy for the dock, Compose host and accessibility window.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                press.begin(event.rawX, event.rawY)
                drawableHotspotChanged(event.x, event.y)
                isPressed = true
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (press.update(event) != null || event.x < 0 || event.y < 0 ||
                    event.x >= width || event.y >= height) cancelPress()
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    isPressed = false
                    if (press.takeTap()) performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> cancelPress()
        }
        return true
    }

    private fun cancelPress() {
        press.cancel()
        isPressed = false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        cancelPress()
        super.onConfigurationChanged(newConfig)
    }

    override fun onDetachedFromWindow() {
        cancelPress()
        super.onDetachedFromWindow()
    }
}.apply {
    fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    val layout = SkydiveControlLayout
    val touch = dp(layout.TOUCH)
    val size = dp(layout.STOP)
    val l = touch - dp(layout.INSET) - dp(layout.STOP_FROM_RIGHT) - size / 2
    val t = dp(layout.PILL_TOP) + dp(layout.PILL_HEIGHT) / 2 - dp(layout.STOP_TOP) - size / 2
    val r = touch - l - size
    val b = touch - t - size
    val circle = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xffd5233e.toInt())
    }
    background = RippleDrawable(ColorStateList.valueOf(0x55ffffff), InsetDrawable(circle, l, t, r, b), null)
    // CENTER_INSIDE uses the vector's intrinsic width, irrespective of its manual bounds.
    // Leave the red ring visible without narrowing the 48 dp touch target.
    val gap = ((size - dp(13)) / 2).coerceAtLeast(0)
    setPadding(l + gap, t + gap, r + gap, b + gap)
    scaleType = ImageView.ScaleType.CENTER_INSIDE
    setImageDrawable(SkyGlyph.SQUARE.drawable(context, Color.WHITE, 14))
    isFocusable = true
    isClickable = true
    translationZ = dp(3).toFloat()
    skyPressMotion()
}

internal class SkydiveStatusCapsule(context: Context) : View(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
                outline.alpha = .35f
            }
        }
        elevation = dp(2).toFloat()
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private var colors = SkydiveColors(resources.configuration)
    private fun labels() = SkydiveControlStatus.entries.associateWith {
        SolLabels.localized(if (it == SkydiveControlStatus.MUTED) "已静音" else it.spoken, it.label)
    }
    private var captions = labels()
    private var measuredCaptionWidth = measureCaptions()
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        colors = SkydiveColors(newConfig)
        captions = labels()
        measuredCaptionWidth = measureCaptions()
        invalidate()
    }
    var status = SkydiveControlStatus.STARTING
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    fun preferredWidth(): Int = measuredCaptionWidth
    private fun measureCaptions(): Int {
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        return (ceil(captions.values.maxOf { paint.measureText(it) }).toInt() + dp(47))
            .coerceIn(dp(SkydiveControlLayout.PILL), dp(164))
    }
    override fun onDraw(canvas: Canvas) {
        val center = height / 2f
        paint.color = colors.surface
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), center, center, paint)
        val stroke = maxOf(.75f, resources.displayMetrics.density * .55f)
        paint.color = colors.border
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        canvas.drawRoundRect(stroke/2, stroke/2, width - stroke/2, height - stroke/2, center, center, paint)
        paint.style = Paint.Style.FILL
        paint.color = if (status == SkydiveControlStatus.LISTENING || status.busy) colors.accent else colors.ink
        val label = captions.getValue(status)
        val x = width - dp(SkydiveControlLayout.STOP_FROM_RIGHT).toFloat()
        val radius = dp(SkydiveControlLayout.STOP) / 2f
        val textWidth = (x - radius - dp(16)).coerceAtLeast(1f)
        val full = paint.textSize
        val textHeight = paint.descent() - paint.ascent()
        paint.textSize = full * minOf(1f, textWidth / paint.measureText(label).coerceAtLeast(1f),
            (height - dp(4)) / textHeight)
        canvas.drawText(label, maxOf(dp(6).toFloat(), (x - radius - paint.measureText(label)) * .5f),
            center - (paint.ascent() + paint.descent()) / 2f, paint)
        paint.textSize = full
    }

}

/** Keep a 48 dp stop target in the in-app and floating variants. */
internal class SkydiveLiveHead(context: Context): FrameLayout(context) {
    private val dimensions = SkydiveControlLayout
    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private val mark = SkydiveLiveMark(context)
    private val pill = SkydiveStatusCapsule(context)
    val stop: View = skydiveStopButton(context)
    private val press = SkydiveControlPress(ViewConfiguration.get(context).scaledTouchSlop)
    private var endDrag: (() -> Unit)? = null
    init {
        clipChildren = false
        isMotionEventSplittingEnabled = false
        mark.skyPressMotion()
        mark.translationZ = dp(3).toFloat()
        val markSize = dp(dimensions.MARK)
        val touch = dp(dimensions.TOUCH)
        val width = pill.preferredWidth()
        minimumWidth = width + dp(dimensions.INSET) * 2
        addView(pill,LayoutParams(width, dp(dimensions.PILL_HEIGHT),Gravity.CENTER_HORIZONTAL or Gravity.TOP)
            .apply { topMargin = dp(dimensions.PILL_TOP) })
        addView(mark,LayoutParams(markSize,markSize,Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        addView(stop,LayoutParams(touch,touch,Gravity.RIGHT or Gravity.TOP)
            .apply { topMargin = dp(dimensions.STOP_TOP) })
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    override fun dispatchConfigurationChanged(newConfig: Configuration) {
        cancelDrag()
        super.dispatchConfigurationChanged(newConfig)
        val width = pill.preferredWidth()
        minimumWidth = width + dp(dimensions.INSET) * 2
        if (pill.layoutParams.width != width) pill.layoutParams = pill.layoutParams.apply { this.width = width }
    }

    private fun cancelDrag() {
        press.cancel()
        mark.isPressed = false
        endDrag?.invoke()
        endDrag = null
    }

    /** The composable owns placement. Touch cancellation can never trigger a click. */
    fun gestures(move: (dx: Float, released: Boolean) -> Unit) {
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    press.begin(event.rawX, event.rawY)
                    mark.isPressed = true
                    endDrag = { move(0f, true) }
                }
                MotionEvent.ACTION_MOVE -> press.update(event)?.let {
                    mark.isPressed = false
                    move(it, false)
                }
                MotionEvent.ACTION_UP -> {
                    mark.isPressed = false
                    val dx = press.update(event)
                    if (press.takeTap()) view.performClick()
                    else if (endDrag != null) move(dx ?: 0f, true)
                    endDrag = null
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancelDrag()
            }
            true
        }
    }
    fun display(status: SkydiveControlStatus, muted: Boolean) {
        pill.status = status
        mark.render(status == SkydiveControlStatus.LISTENING, status.busy, muted)
    }
}
