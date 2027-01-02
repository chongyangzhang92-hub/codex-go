// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobilePreviewSchedulingTest {
    @Test fun eachBusyPeriodWakesOnceWithTheLatestBufferIncludingClear() = runTest {
        val frames = MutableStateFlow<Int?>(0)
        val painted = mutableListOf<Int?>()
        val mounted = launch { frames.collectPreviewUpdates { painted.add(it) } }
        runCurrent()
        repeat(50) { burst ->
            repeat(100) { frames.value = (it + 1) % 3 }
            frames.value = if (burst % 2 == 0) null else 0
            runCurrent()
            assertEquals(burst + 2, painted.size)
            assertEquals(frames.value, painted.last())
        }
        frames.value = 2
        mounted.cancelAndJoin()
        assertEquals(51, painted.size)
        assertEquals(0, frames.subscriptionCount.value)
    }

    @Test fun updatesDuringPresentationAndNormalCadenceRemainVisibleOnBothMounts() = runTest {
        val frames = MutableStateFlow(0)
        val a = mutableListOf<Int>()
        val b = mutableListOf<Int>()
        val first = launch {
            frames.collectPreviewUpdates {
                a.add(it)
                if (it == 1) frames.value = 2
            }
        }
        val second = launch { frames.collectPreviewUpdates { b.add(it) } }
        runCurrent()
        frames.value = 1
        runCurrent()
        assertEquals(listOf(0, 1, 2), a)
        assertEquals(2, b.last())
        for (frame in 3..146) {
            frames.value = frame
            runCurrent()
            assertEquals(frame, a.last())
            assertEquals(frame, b.last())
        }
        first.cancelAndJoin()
        frames.value = 147
        runCurrent()
        assertEquals(146, a.last())
        assertEquals(147, b.last())
        second.cancelAndJoin()
        assertEquals(0, frames.subscriptionCount.value)
    }

    @Test fun parentRepaintsCannotForkAnimationAndHidingCancelsTheTick() {
        val queue = mutableListOf<Pair<Runnable, Long>>()
        var posts = 0
        var redraws = 0
        val pulse = DockGlyphPulse(
            post = { task, delay -> posts++; queue.add(task to delay) },
            remove = { task -> queue.removeAll { it.first === task } },
            redraw = { redraws++ },
        )
        repeat(100) { pulse.schedule(76L) }
        assertEquals(1, posts)
        assertEquals(76L, queue.single().second)
        pulse.schedule(34L)
        assertEquals(34L, queue.single().second)
        queue.removeAt(0).first.run()
        assertEquals(1, redraws)
        pulse.schedule(34L)
        pulse.schedule(0L)
        assertTrue(queue.isEmpty())
        pulse.schedule(48L)
        val pending = queue.single().first
        pulse.cancel()
        pending.run()
        assertTrue(queue.isEmpty())
        assertEquals(1, redraws)
    }

    @Test fun aRejectedPostCanBeRetriedAfterAttaching() {
        var posts = 0
        val pulse = DockGlyphPulse({ _, _ -> ++posts > 1 }, {}, {})
        repeat(3) { pulse.schedule(40L) }
        assertEquals(2, posts)
    }
}
