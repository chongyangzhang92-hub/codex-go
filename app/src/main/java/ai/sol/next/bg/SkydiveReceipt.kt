// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead

/**
 * A bound text tap can finish waiting for animation on an exact, observed label
 * replacement. This is only a latency hint. It cannot authorize a tap or replay,
 * and buildActionReply still performs the independent expectation check.
 */
internal class SkydiveReceipt private constructor(
    private val before: ScreenRead,
    private val old: String,
    private val next: String,
) {
    fun observed(after: ScreenRead): Boolean =
        before.displayId == after.displayId && before.pkg == after.pkg &&
            before.width == after.width && before.height == after.height &&
            showsOnly(after, next, old)

    companion object {
        fun prepare(before: ScreenRead, spec: NocaStepExpectation.Spec?): SkydiveReceipt? {
            if (spec == null || spec.changed != true || spec.pkg.isBlank() || spec.pkg != before.pkg ||
                spec.regionChanged != null || spec.focused != null || spec.anyText.isNotEmpty() ||
                spec.text.isBlank() || spec.gone.isBlank() ||
                spec.text.contains(spec.gone, ignoreCase = true) || spec.gone.contains(spec.text, ignoreCase = true) ||
                !showsOnly(before, spec.gone, spec.text)) return null
            return SkydiveReceipt(before, spec.gone, spec.text)
        }

        private fun showsOnly(screen: ScreenRead, wanted: String, absent: String): Boolean {
            if (screen.displayId <= 0 || screen.hasWebView || screen.hasCanvasSurface) return false
            var found = false
            for (item in screen.items) {
                if (item.isWebView || item.role == "ocr" || item.isPassword ||
                    item.label.contains(absent, ignoreCase = true) || item.hint.contains(absent, ignoreCase = true) ||
                    item.hint.contains(wanted, ignoreCase = true)) return false
                if (!item.label.contains(wanted, ignoreCase = true)) continue
                if (found || item.label != wanted || item.role != "txt" || item.editable || item.clickable ||
                    item.checkable || item.scrollable || !item.enabled ||
                    item.leftPx >= item.rightPx || item.topPx >= item.bottomPx) return false
                found = true
            }
            return found
        }
    }
}
