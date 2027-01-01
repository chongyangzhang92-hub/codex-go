// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellChildPrefetchTest {
    private class Walk {
        val reads = mutableListOf<Int>()
        val rows = mutableListOf<Int>()
        val hints = mutableListOf<String>()

        fun run(
            count: Int = 320,
            strict: Boolean = true,
            canWarm: Boolean = true,
            missing: Int? = null,
            label: (Int) -> CharSequence? = { "Item #$it" },
            search: (String) -> Unit = {},
        ) = ShellChildPrefetch.visit(
            count, strict, canWarm,
            getChild = { index -> reads.add(index); index.takeUnless { it == missing } },
            nativeLabel = label,
            warm = { hints.add(it); search(it) },
            enqueue = { rows.add(it) },
        )
    }

    @Test fun searchOnlySeesOneFixedSeparatorAndEverySiblingIsFetchedInOrder() {
        val walk = Walk()
        // A search can omit overlays, unnamed buttons, distractors and receipt labels.
        assertTrue(walk.run(label = { i -> "成员·$i" }) {
            assertEquals(listOf(0, 1, 2), walk.reads)
        })
        assertEquals(listOf("·"), walk.hints)
        assertEquals((0 until 320).toList(), walk.reads)
        assertEquals(walk.reads, walk.rows)
    }

    @Test fun missingChildStillInvalidatesFreshSnapshotAfterPrefetch() {
        val walk = Walk()
        assertFalse(walk.run(missing = 196))
        assertEquals(listOf(" "), walk.hints)
        assertEquals((0..196).toList(), walk.reads)
        assertEquals((0 until 196).toList(), walk.rows)
    }

    @Test fun partialAndReorderedCacheHitsNeverDisplaceOverlayOrReceipt() {
        data class Row(val id: Int, val text: String?, val checked: Boolean = false)
        val source = List(180) { id ->
            when (id) {
                17 -> Row(id, null) // unlabeled overlay
                43 -> Row(id, "已完成")
                else -> Row(id, "Item $id", checked = id == 118)
            }
        }
        val cache = mutableMapOf<Int, Row>()
        val visited = mutableListOf<Row>()
        assertTrue(ShellChildPrefetch.visit(
            source.size, strict = true, canWarm = true,
            getChild = { cache[it] ?: source[it] },
            nativeLabel = { it.text },
            warm = { separator ->
                source.asReversed().filter { it.text?.contains(separator) == true }
                    .associateByTo(cache) { it.id }
            },
            enqueue = { visited.add(it) },
        ))
        assertEquals(178, cache.size)
        assertEquals(source, visited)
    }

    @Test fun nonStrictWalkNeverWarmsAndPreservesExistingMissingChildBehavior() {
        val walk = Walk()
        assertTrue(walk.run(strict = false, missing = 6, label = { error("No sampling") }))
        assertEquals((0 until 320).filter { it != 6 }, walk.rows)
        assertTrue(walk.hints.isEmpty())
    }

    @Test fun shortOrUnsafeWalkDoesNotEvenReadSampleLabels() {
        for ((count, allowed) in listOf(0 to true, 99 to true, 360 to false)) {
            val walk = Walk()
            assertTrue(walk.run(count = count, canWarm = allowed, label = { error("No sampling") }))
            assertTrue(walk.hints.isEmpty())
            assertEquals((0 until count).toList(), walk.rows)
        }
    }

    @Test fun sensitiveOrAmbiguousSamplesDisableSearch() {
        for (sample in listOf(null, "", "abc123", "abc:123", "x ".repeat(64))) {
            val walk = Walk()
            assertTrue(walk.run(label = { i -> if (i == 2) sample else "row $i" }))
            assertTrue(walk.hints.isEmpty())
            assertEquals(320, walk.rows.size)
        }
    }

    @Test fun unsupportedSearchContinuesWithEveryChildIncludingLast() {
        val walk = Walk()
        assertTrue(walk.run { throw UnsupportedOperationException() })
        assertEquals(listOf(" "), walk.hints)
        assertEquals((0 until 320).toList(), walk.rows)
    }

    @Test(expected = SecurityException::class)
    fun permissionFailureAbortsSnapshot() {
        Walk().run { throw SecurityException() }
    }

    @Test fun onlyNativePassiveLayoutsOrTheFrameworkScrollParentCanWarm() {
        for (name in listOf("android.widget.LinearLayout", "android.widget.GridLayout")) {
            assertTrue(ShellChildPrefetch.isListContainer(name, false))
            assertFalse(ShellChildPrefetch.isListContainer(name, true))
        }
        for (scrollable in listOf(true, false)) {
            assertTrue(ShellChildPrefetch.isListContainer("android.widget.ScrollView", scrollable))
            for (other in listOf("android.webkit.WebView", "android.widget.EditText",
                "androidx.recyclerview.widget.RecyclerView", "custom.ScrollView", "")) {
                assertFalse(ShellChildPrefetch.isListContainer(other, scrollable))
            }
        }
    }

    @Test fun freshStackKeepsNativeOrderEvenWithMixedAndUnnamedSiblings() {
        val stack = ArrayDeque<Int>()
        val hints = mutableListOf<String>()
        assertTrue(ShellChildPrefetch.pushFresh(
            count = 213, getChild = { it },
            nativeLabel = { if (it in 210..212) "成员·$it" else null },
            warm = { hints.add(it) }, push = { stack.add(it) },
        ))
        assertEquals(listOf("·"), hints)
        assertEquals((0..212).toList(), List(213) { stack.removeLast() })
    }

    @Test fun freshStackCannotOmitASiblingOrWarmWithAnAmbiguousSample() {
        val stack = ArrayDeque<Int>()
        assertFalse(ShellChildPrefetch.pushFresh(
            count = 215, getChild = { it.takeUnless { n -> n == 0 } },
            nativeLabel = { if (it == 213) null else "row $it" },
            warm = { error("No hint should have been submitted") }, push = { stack.add(it) },
        ))
        assertEquals(214, stack.size)
    }

    @Test fun separateWalksDoNotReuseOldHintsOrRows() {
        val first = Walk()
        assertTrue(first.run(label = { "a-$it" }))
        val second = Walk()
        assertFalse(second.run(missing = 9, label = { "b_$it" }))
        assertEquals(listOf("-"), first.hints)
        assertEquals(listOf("_"), second.hints)
        assertEquals((0..8).toList(), second.rows)
    }

    @Test fun onlyWarmDistinctSamplesCanDiscardOneWalk() {
        val rows = List(150) { it }
        assertEquals(null, ShellChildPrefetch.markers<Int>(null) { true })
        assertEquals(null, ShellChildPrefetch.markers(rows.take(99)) { true })
        assertEquals(null, ShellChildPrefetch.markers(List(150) { 1 }) { true })
        assertEquals(null, ShellChildPrefetch.markers(rows) { it != 75 })
        val markers = requireNotNull(ShellChildPrefetch.markers(rows) { true })
        assertFalse(markers.lost(96) { error("short tail") })
        assertFalse(markers.lost(127) { error("not on boundary") })
        for (remaining in listOf(0, 75, 149)) assertFalse(markers.lost(128) { it == remaining })
        assertTrue(markers.lost(128) { false })
    }

    @Test fun evictedWalkDoesNotEnqueueTheRestOrReusePartialResults() {
        val rows = List(200) { it }
        val inspected = mutableListOf<Int>()
        var markers: ShellChildPrefetch.Markers<Int>? = null
        val complete = ShellChildPrefetch.pushFresh(
            rows.size, getChild = { index -> index.takeUnless { markers?.lost(index) { false } == true } },
            nativeLabel = { "row $it" }, warm = { markers = ShellChildPrefetch.markers(rows) { true } },
            push = { inspected += it },
        )
        assertFalse(complete)
        assertEquals((199 downTo 193).toList(), inspected)
    }

    @Test fun leadingCacheSamplePreservesExactDepthFirstOrderIncludingUnlabelledRows() {
        for (n in listOf(100, 101, 528, 699)) {
            val stack = ArrayDeque<Int>()
            val reads = mutableListOf<Int>()
            assertTrue(ShellChildPrefetch.pushFresh(
                count = n, leadingPrefetch = true,
                getChild = { reads.add(it); it },
                nativeLabel = { if (it < 3) "Set_$it" else null },
                warm = { assertEquals("_", it); assertEquals(listOf(0, 1, 2), reads) },
                push = { stack.add(it) },
            ))
            assertEquals((0 until n).toList(), reads.sorted())
            assertEquals((0 until n).toList(), List(n) { stack.removeLast() })
        }
    }

    @Test fun missingSampleOrMissingTailAlwaysRejectsTheWholeWalk() {
        for (absent in 0..103) assertFalse(ShellChildPrefetch.pushFresh(
            count = 104, leadingPrefetch = true,
            getChild = { it.takeUnless { i -> i == absent } },
            nativeLabel = { "label $it" }, warm = { assertTrue(absent > 2) },
            push = { assertTrue(it > 2) },
        ))
    }
}
