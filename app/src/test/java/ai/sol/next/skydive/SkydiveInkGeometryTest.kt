package ai.sol.next.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveInkGeometryTest {
    @Test
    fun cursorMirrorsOnlyNearTheFarEdgeOfTheFittedRectangle() {
        assertEquals(1f, SkydiveInkGeometry.direction(180f, 180f, 480f, 2f), 0f)
        assertEquals(1f, SkydiveInkGeometry.direction(440f, 180f, 480f, 2f), 0f)
        assertEquals(-1f, SkydiveInkGeometry.direction(441f, 180f, 480f, 2f), 0f)
        assertEquals(-1f, SkydiveInkGeometry.direction(480f, 180f, 480f, 2f), 0f)
        assertEquals(1f, SkydiveInkGeometry.direction(4f, 3f, 14f, 1f), 0f)
        assertEquals(-1f, SkydiveInkGeometry.direction(13f, 3f, 14f, 1f), 0f)
    }

    @Test
    fun annotationStaysInsideThePreviewAndAvoidsTheTargetWhenSpaceAllows() {
        for (height in listOf(160f, 300f, 690f, 1080f)) {
            val min = 17f
            val max = min + height
            val gap = 6f
            for (h in listOf(28f, 50f, 110f)) {
                for (step in 0..100) {
                    val anchor = min + height * step / 100f
                    val end = minOf(anchor + 16f, max)
                    val top = SkydiveInkGeometry.captionTop(anchor, end, h, min, max, gap)
                    assertTrue(top >= min && top + h <= max + 0.001f)
                    if (anchor - h - gap >= min || end + gap + h <= max) {
                        assertTrue(top + h + gap <= anchor + 0.001f || top >= end + gap - 0.001f)
                    }
                }
            }
        }
    }

    @Test
    fun endDotHasBoundedLifetimeAndWrappedTextIsNeverPartiallyRevealed() {
        val short = SkydiveInkGeometry.revealMs(length = 1, lines = 1)
        val long = SkydiveInkGeometry.revealMs(length = 300, lines = 1)
        assertEquals(120L, short)
        assertEquals(580L, long)
        assertEquals(0L, SkydiveInkGeometry.revealMs(length = 12, lines = 2))
        assertEquals(0f, SkydiveInkGeometry.dotScale(0L, 0L), 0f)
        assertEquals(1f, SkydiveInkGeometry.dotScale(short, short), 0f)
        assertEquals(0.5f, SkydiveInkGeometry.dotScale(short + 165L, short), 0f)
        assertEquals(0f, SkydiveInkGeometry.dotScale(long + 330L, long), 0f)
    }
}
