package ai.sol.next.skydive

import android.graphics.Canvas
import android.graphics.Paint

/** Device-space anchors are always the point of the cursor, including during rotation and a press. */
internal object SkydiveInkGeometry {
    // Upper-left tangent of the rounded tip in SkydiveLiveMark.drawPointer's local coordinates.
    const val TIP_X = -7.105f
    const val TIP_Y = -7.788f
    const val CURSOR_UNIT = 1.06f
    const val DOT_FADE_MS = 330L

    fun direction(at: Float, low: Float, high: Float, unit: Float): Float =
        if (high - at < 20f * unit && high - at < at - low) -1f else 1f

    /** Anchor the label above an annotation, flipping below only if needed. */
    fun captionTop(
        anchorTop: Float, anchorBottom: Float, height: Float,
        minTop: Float, maxBottom: Float, gap: Float,
    ): Float {
        val above = anchorTop - height - gap
        val below = anchorBottom + gap
        val preferred = when {
            above >= minTop -> above
            below + height <= maxBottom -> below
            anchorTop - minTop >= maxBottom - anchorBottom -> above
            else -> below
        }
        return preferred.coerceIn(minTop, (maxBottom - height).coerceAtLeast(minTop))
    }

    /** A single line grows from its leading edge. Wrapped text is legible immediately. */
    fun revealMs(length: Int, lines: Int): Long =
        if (lines == 1 && length > 0) (length * 17L).coerceIn(120L, 580L) else 0L

    fun dotScale(ageMs: Long, revealMs: Long): Float =
        if (ageMs < 0L || revealMs <= 0L) 0f
        else 1f - ((ageMs - revealMs) / DOT_FADE_MS.toFloat()).coerceIn(0f, 1f)
}

/** View and Compose previews use the same outline, soft shadow and local hotspot. */
internal class SkydivePointerPainter {
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffffffff.toInt()
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.35f
        setShadowLayer(2.1f, 0f, 1.05f, 0x53000000)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff0b0d12.toInt() }

    fun draw(
        canvas: Canvas, x: Float, y: Float, unit: Float,
        scaleX: Float = 1f, scaleY: Float = 1f, rotation: Float = 0f, opacity: Float = 1f,
    ) {
        val save = canvas.save()
        canvas.translate(x, y)
        if (rotation != 0f) canvas.rotate(rotation)
        canvas.scale(unit * scaleX, unit * scaleY)
        canvas.translate(-SkydiveInkGeometry.TIP_X, -SkydiveInkGeometry.TIP_Y)
        rim.alpha = (opacity * 224f).toInt().coerceIn(0, 224)
        fill.alpha = (opacity * 255f).toInt().coerceIn(0, 255)
        SkydiveLiveMark.drawPointer(canvas, rim)
        SkydiveLiveMark.drawPointer(canvas, fill)
        canvas.restoreToCount(save)
    }
}
