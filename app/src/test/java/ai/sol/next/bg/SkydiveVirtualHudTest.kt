package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SkydiveVirtualHudTest {
    @Test
    fun annotationOnlyInvalidatesItsDisplayOverlay() {
        val firstDisplay = nextDisplayId.incrementAndGet()
        val secondDisplay = nextDisplayId.incrementAndGet()
        val firstVersion = SkydiveVirtualHud.versionFor(firstDisplay)
        val secondVersion = SkydiveVirtualHud.versionFor(secondDisplay)
        val secondBefore = secondVersion.value

        try {
            SkydiveVirtualHud.emitStatusAt(firstDisplay, "正在点按", 2_800L, now = 10_000L)

            assertNotEquals(0L, firstVersion.value)
            assertEquals("An unrelated virtual screen must not restart its HUD animation", secondBefore, secondVersion.value)
        } finally {
            SkydiveVirtualHud.clear(firstDisplay)
            SkydiveVirtualHud.clear(secondDisplay)
        }
    }

    @Test
    fun focusOnlyTypingNeverEchoesTextOrPulsesAtAStalePointer() {
        val id = nextDisplayId.incrementAndGet()
        try {
            SkydiveVirtualHud.emitTypeAt(id, -1f, -1f, "private text", now = 100L)
            val state = requireNotNull(SkydiveVirtualHud.stateOrNull(id))
            assertEquals("输入文字", state.statusPill)
            assertTrue(state.events.isEmpty())
            assertEquals(0L, state.cursorActiveUntil)
            SkydiveVirtualHud.emitTypeAt(id, 240f, 790f, "different text", now = 200L)
            assertEquals("输入文字", state.statusPill)
            val event = state.events.single()
            assertEquals("输入文字", event.label)
            assertEquals(240f, event.nx1, 0f)
            assertEquals(790f, event.ny1, 0f)
            SkydiveVirtualHud.emitTypeAt(id, 999f, Float.NaN, "hidden", now = 300L)
            assertEquals(event, state.events.single())
            assertEquals(240f, state.cursorX, 0f)
        } finally {
            SkydiveVirtualHud.clear(id)
        }
    }

    @Test
    fun captionsAreNotTapsAndExpireByDisplayGeneration() {
        val id = nextDisplayId.incrementAndGet()
        val version = SkydiveVirtualHud.versionFor(id)
        try {
            SkydiveVirtualHud.emitCaptionAt(id, Float.NaN, 2f, "ignore", 3_000L, 0L, 0L)
            assertNull(SkydiveVirtualHud.stateOrNull(id))
            SkydiveVirtualHud.emitCaptionAt(id, 3f, 999f, "标注", 5_000L, 0L, 10L)
            val state = requireNotNull(SkydiveVirtualHud.stateOrNull(id))
            val mark = state.events.single()
            assertEquals(SkydiveVirtualHud.Kind.CAPTION, mark.kind)
            assertEquals("标注", mark.label)
            assertEquals("", state.statusPill)
            assertEquals(0L, state.cursorActiveUntil)
            assertFalse(mark.expired(5_009L))
            val label = "a".repeat(119) + "🌏"
            SkydiveVirtualHud.emitCaptionAt(id, 5f, 6f, label, 3_000L, 0L, 100L)
            assertEquals("a".repeat(119), state.events.last().label)
            assertFalse(mark.expired(1_499L))
            assertTrue(mark.expired(1_500L))
            assertFalse(SkydiveVirtualHud.hasActiveAnimations(id, 3_100L))
            val before = version.value
            SkydiveVirtualHud.clear(id)
            assertNotEquals(before, version.value)
            assertNull(SkydiveVirtualHud.stateOrNull(id))
            assertFalse(SkydiveVirtualHud.hasActiveAnimations(id, 10L))
            SkydiveVirtualHud.emitStatusAt(id, "new", 1000L, 3_101L)
            assertTrue(requireNotNull(SkydiveVirtualHud.stateOrNull(id)).events.isEmpty())
        } finally {
            SkydiveVirtualHud.clear(id)
        }
    }

    @Test
    fun movementContinuesFromTheDrawnPositionAndPressAlwaysHitsTheExactPoint() {
        val state = SkydiveVirtualHud.DisplayState()
        fun move(x: Float, y: Float, time: Long, press: Boolean = false) =
            SkydiveVirtualHud.moveCursor(state, x, y, time, 1_000L, travelMs = 200L, isPress = press)
        move(100f, 200f, 10L)
        assertEquals(100f, state.fromX, 0f)
        assertEquals(200f, state.fromY, 0f)
        move(900f, 600f, 20L)
        assertEquals(0.875f, SkydiveVirtualHud.movement(120L, 20L, 200L), 0f)
        move(300f, 400f, 120L)
        assertEquals(800f, state.fromX, 0f)
        assertEquals(550f, state.fromY, 0f)
        move(300f, 400f, 125L, true)
        assertEquals(300f, state.fromX, 0f)
        assertEquals(400f, state.fromY, 0f)
        assertEquals(0L, state.moveDurationMs)
        assertEquals(125L, state.lastPressMs)
        move(999f, 1f, 1_126L)
        assertEquals(999f, state.fromX, 0f)
        assertEquals(1f, state.fromY, 0f)
        assertTrue(state.lastPressMs < 0L)
    }

    @Test
    fun portraitPreviewAndLetterboxedInputShareTheSameCenter() {
        val fitted = SkydiveVirtualHud.computeFittedInputRect(360f, 800f, 1080, 1920, 1920, 1080)
        assertArrayEquals(floatArrayOf(0f, 298.75f, 360f, 202.5f), fitted, 0.001f)
        val rotated = SkydiveVirtualHud.computeFittedInputRect(800f, 360f, 1920, 1080, 1080, 1920)
        assertArrayEquals(floatArrayOf(298.75f, 0f, 202.5f, 360f), rotated, 0.001f)
    }

    companion object {
        private val nextDisplayId = AtomicInteger(20_000)
    }
}
