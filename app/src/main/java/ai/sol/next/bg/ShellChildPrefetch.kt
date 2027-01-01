// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** A per-walk hint for Android's own node cache. Never retain nodes or query text across reads. */
internal object ShellChildPrefetch {
    // Ordinary sibling prefetch is capped at 50 nodes. Only try a search on much wider lists.
    const val MIN_CHILDREN = 100
    private const val SAMPLE = 3
    private const val SEPARATORS = " -_#·:："

    // Sampling can only invalidate an observation. Every sibling and the target
    // itself are still checked, even when all three markers are present.
    class Markers<T : Any>(private val sample: List<T>) {
        fun lost(index: Int, present: (T) -> Boolean): Boolean =
            index >= MIN_CHILDREN && index % 32 == 0 && sample.none(present)
    }

    fun <T : Any> markers(result: List<T>?, present: (T) -> Boolean): Markers<T>? {
        if (result == null || result.size < MIN_CHILDREN) return null
        val sample = listOf(result.first(), result[result.size / 2], result.last())
        return if (sample.distinct().size == SAMPLE && sample.all(present)) Markers(sample) else null
    }

    // Unless INCLUDE_NOT_IMPORTANT_VIEWS is set, Android can expose the rows as
    // direct children of a vertical ScrollView, omitting the passive inner layout.
    fun isListContainer(className: String, scrollable: Boolean): Boolean = when (className) {
        "android.widget.LinearLayout", "android.widget.GridLayout" -> !scrollable
        "android.widget.ScrollView" -> true
        else -> false
    }

    // A depth-first reader pops the last child pushed. Traverse indices in reverse
    // to retain Android's original order, including unlabelled siblings and overlays.
    inline fun <T : Any> pushFresh(
        count: Int,
        getChild: (Int) -> T?,
        nativeLabel: (T) -> CharSequence?,
        warm: (String) -> Unit,
        push: (T) -> Unit,
        leadingPrefetch: Boolean = false,
    ): Boolean {
        // A hybrid root read normally populates the leading siblings first. Use
        // those for the hint and defer pushing them so DFS still sees 0..last.
        val first = if (leadingPrefetch && count >= MIN_CHILDREN) ArrayList<T>(SAMPLE) else null
        val complete = visit(
            count, strict = true, canWarm = true,
            getChild = { n ->
                getChild(when {
                    first == null -> count - 1 - n
                    n < SAMPLE -> n
                    else -> count - 1 - n + SAMPLE
                })
            },
            nativeLabel = nativeLabel, warm = warm,
            enqueue = { row -> if (first != null && first.size < SAMPLE) first.add(row) else push(row) },
        )
        if (complete && first != null) for (i in first.lastIndex downTo 0) push(first[i])
        return complete
    }

    /**
     * A framework text search can fill the cache for a flat list in one Binder round trip.
     * Query only a fixed separator common to several native labels. Search results have no
     * authority over order, membership, visibility, checked state or the existence of siblings.
     */
    inline fun <T : Any> visit(
        count: Int,
        strict: Boolean,
        canWarm: Boolean,
        getChild: (Int) -> T?,
        nativeLabel: (T) -> CharSequence?,
        warm: (String) -> Unit,
        enqueue: (T) -> Unit,
    ): Boolean {
        var common = if (strict && canWarm && count >= MIN_CHILDREN) SEPARATORS else ""
        for (index in 0 until count) {
            val child = getChild(index)
            if (child == null) {
                if (strict) return false
                continue
            }
            enqueue(child)
            if (index >= SAMPLE || common.isEmpty()) continue
            val label = nativeLabel(child)
            common = if (label != null && label.length in 1..96) common.filter { it in label } else ""
            if (index + 1 == SAMPLE && common.isNotEmpty()) {
                try {
                    warm(common.first().toString())
                } catch (_: UnsupportedOperationException) {
                    // The provider does not support text search. Continue the full walk.
                }
            }
        }
        return true
    }
}
