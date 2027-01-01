// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.os.SolOsAccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.IdentityHashMap

/** Identity is local to one complete, fresh tree. Never key an action by a screen
 * label or a row number, both of which can be reused by other windows. */
internal class NativeCheckTargets(
    private val display: Int,
    private val pkg: String,
    val allowRefetch: Boolean,
) {
    var evicted = false
        private set

    fun discardEvictedWalk() {
        check(allowRefetch)
        evicted = true
        buttons.clear()
    }

    private val service = SolOsAccessibilityService.instance
    private val buttons = IdentityHashMap<UiItem, Button>()

    // Android 13 removed pooled node lifetimes. Older releases use the existing
    // guarded touch path, as do shell, WebView and custom controls.
    fun offer(item: UiItem, node: AccessibilityNodeInfo, window: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || service == null ||
            display <= 0 || window < 0 || pkg.isBlank() || !item.checkable ||
            item.className != "android.widget.CheckBox" || item.isPassword || item.isWebView ||
            item.editable || !item.clickable || !item.enabled || item.scrollable) return
        val button = Button(item, node, window)
        if (button.matches()) buttons[item] = button
    }

    fun take(item: UiItem): Button? = buttons.remove(item).also { buttons.clear() }

    inner class Button(private val item: UiItem, private val node: AccessibilityNodeInfo, private val window: Int) {
        private val permit = CheckNodeAction.Permit()

        fun matches(): Boolean {
            if (node.windowId != window || node.packageName?.toString() != pkg ||
                node.className?.toString() != item.className || !node.isVisibleToUser ||
                !node.isEnabled || !node.isClickable || !node.isCheckable || node.isEditable ||
                node.isScrollable || node.isPassword || SolShellUiTree.isPasswordInputType(node.inputType) ||
                CheckNodeAction.checked(node) != item.checked || node.isSelected != item.selected || node.childCount != 0 ||
                node.text?.toString() != item.label || !node.hintText.isNullOrEmpty() ||
                !node.contentDescription.isNullOrEmpty() ||
                node.viewIdResourceName?.substringAfterLast('/').orEmpty() != item.resId ||
                !CheckNodeAction.standardClick(node.actionList, { it.id }, { it.label })) return false
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            return bounds.left == item.leftPx && bounds.top == item.topPx &&
                bounds.right == item.rightPx && bounds.bottom == item.bottomPx
        }

        /** A node may have been detached or rebound while the model's selection
         * was being checked. A failure here must never fall back to a second input. */
        fun click(owned: () -> Boolean, stillBound: () -> Boolean): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || service == null) return false
            return permit.send(
                refresh = { service === SolOsAccessibilityService.instance && node.refresh() && matches() },
                owned = owned,
                window = {
                    val win = service.windowsOnAllDisplays.get(display)?.singleOrNull()
                    win != null && win.displayId == display && win.id == window &&
                        win.type == AccessibilityWindowInfo.TYPE_APPLICATION
                },
                stillBound = { service === SolOsAccessibilityService.instance && stillBound() },
                dispatch = { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) },
            )
        }
    }
}
