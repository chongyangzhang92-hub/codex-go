// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.View
import android.widget.FrameLayout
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
    var status = SkydiveControlStatus.STARTING
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    fun preferredWidth(): Int {
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, resources.displayMetrics)
        return maxOf(dp(SkydiveControlLayout.PILL),
            ceil(SkydiveControlStatus.entries.maxOf { paint.measureText(it.label) }).toInt() + dp(39))
    }
    override fun onDraw(canvas: Canvas) {
        val center = height / 2f
        paint.color = 0xdafcfbfd.toInt()
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), center, center, paint)
        val stroke = maxOf(.75f, resources.displayMetrics.density * .55f)
        paint.color = 0x21181a22
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        canvas.drawRoundRect(stroke/2, stroke/2, width - stroke/2, height - stroke/2, center, center, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xff17171a.toInt()
        val x = width - dp(SkydiveControlLayout.STOP_FROM_RIGHT).toFloat()
        val radius = dp(SkydiveControlLayout.STOP) / 2f
        val textWidth = (x - radius - dp(16)).coerceAtLeast(1f)
        val full = paint.textSize
        val textHeight = paint.descent() - paint.ascent()
        paint.textSize = full * minOf(1f, textWidth / paint.measureText(status.label),
            (height - dp(4)) / textHeight)
        canvas.drawText(status.label, maxOf(dp(6).toFloat(), (x - radius - paint.measureText(status.label)) * .5f), center - (paint.ascent() + paint.descent()) / 2f, paint)
        paint.textSize = full
        canvas.drawCircle(x, center, radius, paint)
        val side = dp(7) / 2f
        val corner = side * .37f
        paint.color = Color.WHITE
        canvas.drawRoundRect(x - side, center - side, x + side, center + side, corner, corner, paint)
    }

}

/** Keep the 17 dp stop glyph visually aligned while leaving a 48 dp touch target. */
internal class SkydiveLiveHead(context: Context): FrameLayout(context) {
    private val dimensions = SkydiveControlLayout
    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private val mark = SkydiveLiveMark(context)
    private val pill = SkydiveStatusCapsule(context)
    val stop = View(context).apply { isClickable = true; isFocusable = true }
    init {
        clipChildren = false
        isMotionEventSplittingEnabled = false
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
    /** The composable owns placement. Touch cancellation can never trigger a click. */
    fun gestures(move: (dx: Float, released: Boolean) -> Unit) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        fun View.track(slide: Boolean) {
            val press = SkydiveControlPress(slop)
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> press.begin(event.rawX, event.rawY)
                    MotionEvent.ACTION_MOVE -> press.update(event.rawX, event.rawY)?.let { if (slide) move(it, false) }
                    MotionEvent.ACTION_UP -> {
                        val dx = press.update(event.rawX, event.rawY)
                        if (press.takeTap()) view.performClick()
                        else if (slide) move(dx ?: 0f, true)
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                        press.cancel()
                        if (slide) move(0f,true)
                    }
                }
                true
            }
        }
        track(true)
        stop.track(false)
    }
    fun display(status: SkydiveControlStatus, muted: Boolean) {
        pill.status = status
        mark.render(status == SkydiveControlStatus.LISTENING, status.busy, muted)
    }
}
