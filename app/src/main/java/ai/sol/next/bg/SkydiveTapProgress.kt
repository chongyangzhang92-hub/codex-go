// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import java.lang.ref.WeakReference

/**
 * Negative evidence only. The command lane serializes each conversation. A renewed read
 * ticket cannot make an uncertain input safe to repeat during the same user turn.
 * The display reference is weak so the registry cannot keep a retired slot alive.
 */
internal class SkydiveTapProgress {
    private val feeds = java.util.WeakHashMap<VirtualScreenFeed, Session>()

    @Synchronized fun session(
        feed: VirtualScreenFeed, ticket: Long, owner: MobileScreenOwner? = null,
        turn: String? = null, display: Any? = null,
    ): Session = feeds[feed]?.takeIf { it.matches(ticket, owner, turn, display) }
        ?: Session(ticket, owner, turn, display).also { feeds[feed] = it }

    // Keep only fingerprints of labels, editor contents and requested text.
    internal data class Key(
        val display: Int, val pkg: String, val window: String, val shellWindow: Int?,
        val target: Int, val page: Int,
    )

    internal class Session(
        private val ticket: Long, private val owner: MobileScreenOwner? = null,
        private val turn: String? = null, display: Any? = null,
    ) {
        private val screen = WeakReference(display)
        private val taps = mutableSetOf<Key>()
        private val submissions = mutableMapOf<Key, Long>()
        private var lastSubmission: Key? = null

        fun matches(next: Long, who: MobileScreenOwner?, order: String?, display: Any?): Boolean =
            owner == who && turn == order && screen.get() === display &&
                (ticket == next || owner != null && !turn.isNullOrBlank() && display != null)

        fun blocksTap(key: Key?): Boolean = key != null && (key in taps || taps.size >= MAX_PENDING)

        // Claim before calling Android, including before a possible cancellation or lost reply.
        fun attempting(key: Key?) {
            if (key != null) taps.add(key)
        }

        fun record(key: Key?, result: SkydiveActionOutcome) {
            if (key == null) return
            if (result.changed || result.mode == "stale_screen_hit") taps.remove(key)
        }

        // An unrelated tap, frame, timeout or reported send failure cannot authorize
        // another submission. A new user order gets a new Session.
        fun blocksSend(key: Key, now: Long): Boolean =
            submissions.size >= MAX_PENDING || submissions[key]?.let { now >= it } == true

        fun dispatched(key: Key, now: Long) {
            submissions[key] = now
            lastSubmission = key
        }

        /** Only applies when the final target claim rejected input before sending it. */
        fun notSent(key: Key) {
            submissions.remove(key)
            if (lastSubmission == key) lastSubmission = null
        }

        fun observed(update: SkydiveFeedback.Update) {
            if (update == SkydiveFeedback.Update.VISIBLE) lastSubmission?.let(submissions::remove)
            lastSubmission = null
        }
    }

    companion object {
        private const val MAX_PENDING = 32

        fun tapKey(
            screen: ScreenRead, window: String, hits: List<UiItem>,
            clicks: Int = 1, longPress: Boolean = false, focusOnly: Boolean = false,
        ): Key? {
            if (longPress || clicks != 1 || focusOnly || screen.displayId <= 0 || screen.pkg.isBlank() ||
                screen.hasCanvasSurface || screen.hasWebView) return null
            val item = hits.singleOrNull { it.clickable } ?: return null
            if (!item.enabled || item.editable || item.isPassword || item.scrollable || item.isWebView ||
                item.role == "ocr" || item.visual != null || SkydiveFeedback.sendControl(item)) return null
            // Distinct rows can have the same action and resource ID.
            var ordinal = 0
            for (row in screen.items) {
                if (row.id == item.id) break
                if (row.clickable && row.resId == item.resId && row.label == item.label) ordinal++
            }
            val target = 31 * (31 * item.resId.hashCode() + item.label.ifBlank { item.hint }.hashCode()) + ordinal
            return Key(screen.displayId, screen.pkg, window, screen.shellWindowId, target, pageKey(screen))
        }

        private val clock = Regex("""\d{1,2}[:：][0-5]\d(?:[:：][0-5]\d)?(?:[.]\d{1,3})?""")

        private fun pageKey(screen: ScreenRead): Int {
            // Ignore point ripples, focus, renumbering and position changes. Native content,
            // including a counter or checked state, distinguishes a new step on the same page.
            var page = 1
            for (row in screen.items) {
                if (row.isPassword || row.role == "ocr") continue
                if (!row.clickable && !row.editable && !row.checkable &&
                    (clock.matches(row.label) || SkydiveFeedback.loadingText(row.label))) continue
                page = 31 * page + row.resId.hashCode()
                page = 31 * page + row.label.hashCode()
                page = 31 * page + row.checked.hashCode()
                page = 31 * page + row.selected.hashCode()
            }
            return page
        }

        fun tapEffect(key: Key, after: ScreenRead, window: String): Boolean {
            if (after.displayId != key.display || after.pkg.isBlank() || after.translatedRoot) return false
            if (key.pkg != after.pkg ||
                key.window.isNotEmpty() && window.isNotEmpty() && key.window != window ||
                key.shellWindow != null && after.shellWindowId != null && key.shellWindow != after.shellWindowId) return true
            return after.items.any { !it.isPassword && it.role != "ocr" } && pageKey(after) != key.page
        }

        fun sendKey(screen: ScreenRead, window: String, prior: UiItem? = null, desired: String? = null): Key {
            var draft = 1
            for (item in screen.items) {
                if (item.editable && !item.isPassword) {
                    draft = 31 * draft + item.resId.hashCode()
                    val value = if (desired != null && item === prior) desired.trim().replace('\n', ' ') else item.label
                    draft = 31 * draft + value.hashCode()
                }
            }
            return Key(screen.displayId, screen.pkg, window, screen.shellWindowId, 0, draft)
        }
    }
}
