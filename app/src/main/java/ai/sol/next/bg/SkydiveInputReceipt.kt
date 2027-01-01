// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlinx.coroutines.CancellationException

/** One dispatch and independent evidence. A binder acknowledgement or a past animation alone
 * cannot advance a batch. The caller owns the display lease and checks it around every read. */
internal object SkydiveInputReceipt {
    /** UNSUPPORTED means Android was never called. A false or lost reply could be a delivered key. */
    inline fun submitOnce(
        current: () -> Boolean, ime: () -> CliSingleInput, key: () -> Boolean,
    ): CliSingleInput {
        if (!current()) return CliSingleInput.BLOCKED
        val first = try {
            ime()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CliSingleInput.UNCERTAIN
        }
        return if (first == CliSingleInput.UNSUPPORTED) CliSingleInput.send(current, key) else first
    }

    private fun editor(screen: ScreenRead) = screen.items.singleOrNull { it.editable && it.focused }
        ?.takeIf { it.enabled && !it.isPassword && it.role != "ocr" && it.visual == null }

    fun hasDraft(screen: ScreenRead, prior: UiItem?, text: String, clear: Boolean): Boolean {
        val live = editor(screen) ?: return false
        if (prior != null && (!prior.editable || prior.isPassword || prior.resId != live.resId ||
                prior.className != live.className || prior.hint != live.hint)) return false
        val draft = if (clear) text else (prior?.label ?: return false) + text
        val expected = draft.trim().replace('\n', ' ')
        return expected.isNotEmpty() && live.label == expected && live.label != live.hint
    }

    /** Pin the edited field across focus contention, including shell-only windows. */
    fun sameForm(before: ScreenRead, after: ScreenRead, window: String): Boolean {
        if (!SkydiveFeedback.sameMessageSurface(before, after, window)) return false
        val field = editor(before) ?: return false
        val live = editor(after) ?: return false
        return field.copy(id = live.id) == live && after.items.none(SkydiveFeedback::sendControl)
    }

    private fun sameDisplay(before: ScreenRead, after: ScreenRead) =
        before.displayId > 0 && before.displayId == after.displayId && before.pkg.isNotBlank() &&
            after.pkg.isNotBlank() && !before.translatedRoot && !after.translatedRoot &&
            before.width == after.width && before.height == after.height

    /** A changed editor, keyboard, cursor or hint is insufficient evidence of submission.
     * Only report an observed transition. The caller must still check the resulting content. */
    fun formTransition(before: ScreenRead, after: ScreenRead): Boolean {
        if (!sameDisplay(before, after) || before.pkg != after.pkg ||
            before.items.isEmpty() || after.items.isEmpty() || after.items.any { it.isPassword }) return false
        fun controls(screen: ScreenRead) = screen.items.filter {
            !it.editable && !it.isPassword && !it.isWebView && it.role != "ocr" && it.visual == null &&
                !SkydiveFeedback.loadingText(it.label)
        }
        val old = controls(before)
        val live = controls(after)
        if (SkydiveFeedback.controlsChanged(old, live)) return true
        // Ignore an isolated changing label (clock, network status, etc.) in the
        // still-visible form. A destination without buttons needs a new body of text.
        val labels = old.map { it.label }.toSet()
        val added = live.map { it.label }.filter { it.isNotBlank() && it !in labels }.distinct()
        return added.size >= 2 && (before.items.any { it.editable } && after.items.none { it.editable } ||
            labels.any { text -> text.isNotBlank() && live.none { it.label == text } })
    }

    fun keyChanged(
        key: String, accepted: Boolean, before: ScreenRead, after: ScreenRead,
        window: String, liveWindow: String, freshFrame: Boolean,
    ): Boolean {
        if (!accepted || !freshFrame || !sameDisplay(before, after)) return false
        val windowChanged = window.isNotBlank() && liveWindow.isNotBlank() && window != liveWindow ||
            before.shellWindowId != null && after.shellWindowId != null && before.shellWindowId != after.shellWindowId
        if (key in navigation) {
            return windowChanged || before.pkg != after.pkg || formTransition(before, after) ||
                editor(before) != null && editor(after) == null && after.items.isNotEmpty()
        }
        if (key in submits) return formTransition(before, after)
        if (window != liveWindow || !SkydiveFeedback.sameMessageSurface(before, after, window)) return false
        if (key in editing) {
            val old = editor(before) ?: return false
            val live = editor(after) ?: return false
            if (old.resId != live.resId || old.className != live.className || old.hint != live.hint ||
                old.label == live.label) return false
            return when (key) {
                "clear" -> live.label.isEmpty() || live.label == live.hint
                "delete", "backspace" -> live.label.length < old.label.length || live.label == live.hint
                else -> true
            }
        }
        // Clipboard acknowledgement and a blink cannot prove copy or selection.
        if (key !in movement) return false
        fun active(page: ScreenRead): Set<Pair<String, String>> = page.items
            .filter { !it.isPassword && (it.focused || it.selected) }.map { it.resId to it.label }.toSet()
        return active(after).let { it.isNotEmpty() && it != active(before) } || formTransition(before, after)
    }

    fun pinchChanged(
        accepted: Boolean, before: ScreenRead, after: ScreenRead, window: String, liveWindow: String,
        freshFrame: Boolean, settle: SkydiveFrameGrid.SettleResult, beforeGrid: ByteArray?, finalGrid: ByteArray?,
    ): Boolean = accepted && freshFrame && settle.changed && settle.settled && !settle.windowChanged &&
        window == liveWindow && SkydiveFeedback.sameMessageSurface(before, after, window) &&
        finalGrid != null && settle.finalHash != 0L && SkydiveFrameGrid.hashGrid(finalGrid) == settle.finalHash &&
        SkydiveFrameGrid.gridDiff(beforeGrid, finalGrid) >= SkydiveFrameGrid.MIN_CHANGED_CELLS

    val submits = setOf("enter", "return", "search", "send", "go", "done")
    private val navigation = setOf("back", "esc", "escape", "recents", "app_switch")
    private val editing = setOf("clear", "delete", "backspace", "paste")
    private val movement = setOf("tab", "up", "down", "left", "right")
}
