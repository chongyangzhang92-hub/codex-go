// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/** Android 16 can expose a mixed state for an aggregate checkbox. Neither
 * direction of a binary toggle is justified by that state. */
internal object CheckNodeAction {
    fun binary(state: Int): Boolean? = when (state) {
        AccessibilityNodeInfo.CHECKED_STATE_TRUE -> true
        AccessibilityNodeInfo.CHECKED_STATE_FALSE -> false
        else -> null
    }

    @Suppress("DEPRECATION")
    fun checked(node: AccessibilityNodeInfo): Boolean? =
        if (Build.VERSION.SDK_INT >= 36 && node.isCheckable) binary(node.getChecked()) else node.isChecked

    /** The ordinary platform action carries no custom label. A different
     * command announced for the same numeric ID is not a checkbox action. */
    inline fun <T> standardClick(actions: List<T>, id: (T) -> Int, label: (T) -> CharSequence?): Boolean {
        val click = actions.singleOrNull { id(it) == AccessibilityNodeInfo.ACTION_CLICK } ?: return false
        return label(click).isNullOrEmpty()
    }

    /** One attempt belongs to the current tree. Even a failed dispatch can
     * have had an effect, so the permit is consumed before executing it. */
    class Permit {
        private val used = java.util.concurrent.atomic.AtomicBoolean()

        fun send(refresh: () -> Boolean, owned: () -> Boolean, window: () -> Boolean,
                 stillBound: () -> Boolean, dispatch: () -> Boolean): Boolean {
            if (!used.compareAndSet(false, true)) return false
            return refresh() && owned() && window() && stillBound() && dispatch()
        }
    }
}
