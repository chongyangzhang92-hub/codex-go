/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.os

import ai.sol.next.skydive.SkydiveInkGeometry
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.graphics.drawable.shapes.Shape
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Shared translucent rounded bubble drawable for live announcements and ink captions. */
class SolSkydiveBubble(density: Float, text: Paint) : ShapeDrawable(RectShape()) {
    companion object {
        const val TEXT_SIZE = 15f
        const val TEXT_COLOR = 0xff111216.toInt()
        const val BACKGROUND_COLOR = 0xf8fbfbfc.toInt()
        val typeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private val unit = maxOf(density, text.textSize / TEXT_SIZE)
    val side = (10 * unit).roundToInt()
    val lineGap = (text.textSize * 19 / TEXT_SIZE).roundToInt() - text.getFontMetricsInt(null)
    private val vertical = (6 * unit).roundToInt()
    val top = vertical + Math.floorDiv(lineGap, 2)
    val bottom = 2 * vertical + lineGap - top
    var cornerRadius = 0f
        private set
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x18000000
    }

    init {
        paint.color = BACKGROUND_COLOR
        paint.setShadowLayer(5 * density, 0f, 1.5f * density, 0x24000000)
        setPadding(side, top, side, bottom)
    }

    fun fit(lines: Int, height: Int) {
        cornerRadius = minOf((if (lines == 1) 7f else 10f) * unit, height / 3f)
    }

    override fun onDraw(shape: Shape, canvas: Canvas, paint: Paint) {
        canvas.drawRoundRect(0f, 0f, shape.width, shape.height, cornerRadius, cornerRadius, paint)
        outline.alpha = paint.alpha * 24 / 255
        val r = cornerRadius + 0.5f
        canvas.drawRoundRect(-0.5f, -0.5f, shape.width + 0.5f, shape.height + 0.5f, r, r, outline)
    }
}

/** A measured, reusable annotation for the accessibility layer and fitted virtual-screen preview. */
internal class SolInkCaption(
    text: String,
    unit: Float,
    fontPx: Float,
    maxWidth: Int,
    maxHeight: Int,
    maxLines: Int,
    tint: Int = SolSkydiveBubble.TEXT_COLOR,
    animate: Boolean = true,
) {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        // The protocol's default "white" text targets a dark legacy card. Keep explicit
        // colored ink legible on the new light paper without changing freehand stroke colors.
        color = when {
            tint == Color.WHITE -> SolSkydiveBubble.TEXT_COLOR
            Color.luminance(tint) <= 0.17f -> tint
            else -> Color.rgb(Color.red(tint) * 2 / 5, Color.green(tint) * 2 / 5, Color.blue(tint) * 2 / 5)
        }
        typeface = SolSkydiveBubble.typeface
        textSize = fontPx
    }
    private val bubble = SolSkydiveBubble(unit, paint)
    val side = bubble.side
    val topInset = bubble.top
    private val wrap = ceil(Layout.getDesiredWidth(text, paint)).toInt()
        .coerceIn(1, (maxWidth - 2 * side).coerceAtLeast(1))
    private val lineHeight = (paint.getFontMetricsInt(null) + bubble.lineGap).coerceAtLeast(1)
    private val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, wrap)
        .setIncludePad(false)
        .setLineSpacing(bubble.lineGap.toFloat(), 1f)
        .setMaxLines(((maxHeight - bubble.top - bubble.bottom) / lineHeight).coerceIn(1, maxLines))
        .setEllipsize(TextUtils.TruncateAt.END)
        .build()
    val width = wrap + 2 * side
    val height = layout.height + bubble.top + bubble.bottom
    private val rtl = layout.getParagraphDirection(0) < 0
    private val reveal = if (animate) SkydiveInkGeometry.revealMs(text.length, layout.lineCount) else 0L
    val animationMs = if (reveal == 0L) 0L else reveal + SkydiveInkGeometry.DOT_FADE_MS
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SolSkydiveBubble.TEXT_COLOR }

    init {
        bubble.fit(layout.lineCount, height)
    }

    fun draw(canvas: Canvas, left: Float, top: Float, ageMs: Long, alpha: Float = 1f) {
        val visible = if (ageMs >= reveal || reveal == 0L) width else {
            val progress = (ageMs / reveal.toFloat()).coerceIn(0f, 1f)
            2 * side + (wrap * progress).roundToInt()
        }
        val start = if (rtl) width - visible else 0
        val end = start + visible
        val opacity = (alpha * 255).roundToInt().coerceIn(0, 255)
        bubble.alpha = opacity
        paint.alpha = opacity
        dot.alpha = opacity
        val save = canvas.save()
        canvas.translate(left, top)
        bubble.setBounds(start, 0, end, height)
        bubble.draw(canvas)
        val radius = paint.textSize * 0.4f * SkydiveInkGeometry.dotScale(ageMs, reveal)
        if (radius > 0f) canvas.drawCircle(if (rtl) start.toFloat() else end.toFloat(), height / 2f, radius, dot)
        if (visible < width) canvas.clipRect(start + side, 0, end - side, height)
        canvas.translate(side.toFloat(), topInset.toFloat())
        layout.draw(canvas)
        canvas.restoreToCount(save)
    }
}

/**
 * Transparent non-touchable screen annotation layer supporting high-contrast rimmed freehand
 * pen strokes, circles, dots, and floating caption bubbles. Local to the focused window;
 * keeps no bitmap of the underlying application.
 */
class SolScreenInkOverlay @JvmOverloads constructor(
    context: Context,
    supersededMs: Long = SolInkMarks.DEFAULT_SUPERSEDED_MS,
    private val clock: () -> Long = SystemClock::uptimeMillis,
) : View(context) {

    companion object {
        private const val INK_BLUE = 0xff0088ff.toInt()

        fun parseInkColor(name: String): Int = when (name.trim().lowercase()) {
            "red" -> 0xffff383c.toInt()
            "orange" -> 0xffff8d28.toInt()
            "yellow" -> 0xffffcc00.toInt()
            "green" -> 0xff34c759.toInt()
            "cyan" -> 0xff00c0e8.toInt()
            "blue" -> INK_BLUE
            "purple" -> 0xffcb30e0.toInt()
            "pink" -> 0xffff2d55.toInt()
            "white" -> Color.WHITE
            "black" -> Color.BLACK
            "gray", "grey" -> 0xff8e8e93.toInt()
            "primary" -> 0xff272727.toInt()
            "secondary", "placeholder" -> 0xff808080.toInt()
            "tertiary" -> 0xffbdbdbd.toInt()
            "quaternary", "primaryfill", "separator" -> 0xffe6e6e6.toInt()
            "secondaryfill" -> 0xffebebeb.toInt()
            "tertiaryfill" -> 0xfff3f3f3.toInt()
            "quaternaryfill" -> 0xfff8f8f8.toInt()
            "accent" -> 0xff007aff.toInt()
            "link" -> 0xff0068da.toInt()
            else -> runCatching { Color.parseColor(name) or Color.BLACK }.getOrDefault(INK_BLUE)
        }
    }

    private val marks = SolInkMarks<(Canvas) -> Unit>(supersededMs)
    private val d = resources.displayMetrics.density
    private val safeTop = 44 * d
    private val expiry = Runnable { prune() }
    private var animateUntil = 0L

    fun clear() {
        removeCallbacks(expiry)
        animateUntil = 0L
        if (!marks.clear()) return
        invalidate()
    }

    internal fun prune() {
        val removed = marks.prune(clock())
        scheduleExpiry()
        if (removed) invalidate()
    }

    private fun scheduleExpiry() {
        removeCallbacks(expiry)
        val next = marks.nextExpiry() ?: return
        postDelayed(expiry, (next - clock()).coerceAtLeast(1L))
    }

    fun add(params: JSONObject, pictureWidth: Int, pictureHeight: Int): Boolean {
        if (width <= 0 || height <= safeTop || pictureWidth <= 0 || pictureHeight <= 0) return false
        val points = params.optJSONArray("xy") ?: return false
        if (points.length() !in 2..8192 || points.length() % 2 != 0) return false
        val pixels = FloatArray(points.length()) { index ->
            val horizontal = index % 2 == 0
            val bound = if (horizontal) pictureWidth else pictureHeight
            val position = points.optInt(index, -1)
            if (position !in 0 until bound) return false
            position.toFloat() / bound * (if (horizontal) width else height)
        }
        val size = params.optDouble("size", 4.0).toFloat()
        if (!size.isFinite() || size <= 0f) return false
        val thickness = size.coerceIn(1f, 64f) * width / pictureWidth
        val text = params.optString("text")
        val name = params.optString("color", if (text.isEmpty()) "blue" else "white")
        val color = parseInkColor(name)
        val now = clock()
        if (text.isEmpty()) {
            val stroke = Path().apply {
                moveTo(pixels[0], pixels[1])
                for (i in 2 until pixels.size step 2) lineTo(pixels[i], pixels[i + 1])
            }
            if ((1 until pixels.size step 2).all { pixels[it] + thickness / 2 <= safeTop }) return false
            marks.addStroke(pen(stroke, pixels, color, thickness), now)
        } else {
            if (pixels.size != 2 || text.isBlank() || text.length > 8192) return false
            val margin = (10 * d).roundToInt()
            val availableWidth = width - 2 * margin
            val availableHeight = height - ceil(safeTop).toInt() - margin
            if (availableWidth < 48 * d || availableHeight < 26 * d) return false
            val caption = SolInkCaption(
                text, d, thickness.coerceIn(14 * d, 36 * d),
                availableWidth, availableHeight, maxLines = 8, tint = color,
                animate = ValueAnimator.areAnimatorsEnabled(),
            )
            if (caption.width > availableWidth || caption.height > availableHeight) return false
            val left = (pixels[0].roundToInt() - caption.side).coerceIn(margin, width - margin - caption.width)
            val top = (pixels[1].roundToInt() - caption.topInset)
                .coerceIn(ceil(safeTop).toInt(), height - margin - caption.height)
            val box = SolInkMarks.Box(left, top, left + caption.width, top + caption.height)
            marks.addCaption({ canvas ->
                caption.draw(canvas, left.toFloat(), top.toFloat(), clock() - now)
            }, box, now)
            animateUntil = maxOf(animateUntil, now + caption.animationMs)
        }
        scheduleExpiry()
        invalidate()
        return true
    }

    private fun pen(path: Path, xy: FloatArray, tint: Int, thickness: Float): (Canvas) -> Unit {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
            color = tint
            strokeWidth = thickness
        }
        val rim = Paint(paint).apply {
            color = if (Color.luminance(tint) > 0.55f) 0x99000000.toInt() else 0xcaffffff.toInt()
            strokeWidth += 1.5f * d
        }
        return { canvas ->
            if (xy.size == 2) {
                canvas.drawPoint(xy[0], xy[1], rim)
                canvas.drawPoint(xy[0], xy[1], paint)
            } else {
                canvas.drawPath(path, rim)
                canvas.drawPath(path, paint)
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Stored points are in physical pixels of the old target.
        if (oldw > 0 && oldh > 0) clear()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.clipRect(0f, safeTop, width.toFloat(), height.toFloat())
        marks.forEach { it(canvas) }
        if (clock() < animateUntil) postInvalidateOnAnimation()
    }
}
