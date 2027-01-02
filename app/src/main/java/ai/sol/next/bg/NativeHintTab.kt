// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.os.SolOsAccessibilityService
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Local to one read of an explicit page request. Never exposes a general
 * multi-window tree or uses touch dispatch through another window. */
internal class NativeHintTab(
    private val display: Int, private val pkg: String, private val width: Int, private val height: Int,
    private val request: SkydiveReadNavigation, private val signature: String,
    private val original: Proof? = null, private val after: Boolean = false,
) {
    data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
        fun contains(x: Box) = x.l >= l && x.t >= t && x.r <= r && x.b <= b && x.l < x.r && x.t < x.b
    }

    data class Surface(val id: Int, val layer: Int, val focused: Boolean, val active: Boolean, val box: Box)
    data class Label(val name: String, val text: String, val box: Box)
    data class Hint(val window: Surface, val body: Label, val close: Label)
    data class Proof(val main: Surface, val hint: Hint?) {
        fun valid(width: Int, height: Int, signature: String, original: Proof?, after: Boolean): Boolean {
            if (width <= 0 || height <= 0 || main.id < 0 || !main.focused || main.box != Box(0, 0, width, height)) return false
            if (original != null && main != original.main) return false
            // A hint may disappear by itself after navigation, never before dispatch.
            val overlay = hint ?: return after && original?.hint != null && signature == "${main.id}.1"
            val window = overlay.window
            if (original != null && original != this || window.id < 0 || window.id == main.id ||
                window.layer <= main.layer || window.focused || window.active ||
                signature != "${window.id}.1|${main.id}.1" || !main.box.contains(window.box) ||
                window.box.b - window.box.t > height / 4 ||
                window.box.r - window.box.l >= width) return false
            val body = overlay.body
            val close = overlay.close
            // A lower teaching hint still requires a separate, complete proof of
            // the native strip and the unoccluded part of each tab before use.
            if (window.box.b > height / 3 && (window.box.t < height / 2 || window.box.b < height * 3 / 4 ||
                    decision.containsMatchIn(java.text.Normalizer.normalize(body.text, java.text.Normalizer.Form.NFKC))))
                return false
            return window.box.contains(body.box) && window.box.contains(close.box) && body.box.b <= close.box.t &&
                body.name in setOf("body", "message", "hint", "description") && body.text.length in 2..240 &&
                body.text.isNotBlank() && !body.text.any(Char::isISOControl) && !sensitive.containsMatchIn(body.text) &&
                close.name in setOf("dismiss", "close", "dismiss_button", "close_button") &&
                close.text.lowercase() in setOf("dismiss", "close", "关闭", "關閉", "收起", "关闭提示")
        }

        /** The hint's border can extend over the very top of the strip. Its
         * body and close control cannot. Require the lower 85% of every tab
         * across its entire width, even if the hint only spans one corner. */
        fun clear(tab: UiItem): Boolean {
            val overlay = hint ?: return true
            val edge = overlay.window.box.b
            if (edge <= main.box.b / 3) return edge <= tab.topPx
            val height = tab.bottomPx - tab.topPx
            if (height < 6 || tab.bottomPx != main.box.b || tab.topPx < main.box.b * 3 / 4 ||
                overlay.body.box.b > tab.topPx || overlay.close.box.b > tab.topPx) return false
            val overlap = (edge - tab.topPx).coerceAtLeast(0)
            return overlap * 100L <= height * 15L && edge < tab.topPx + height / 2
        }
    }

    private val service = SolOsAccessibilityService.instance
    private val permit = CheckNodeAction.Permit()
    private var button: Pair<UiItem, AccessibilityNodeInfo>? = null
    var proof: Proof? = null
        private set

    private fun Rect.box() = Box(left, top, right, bottom)
    private fun AccessibilityNodeInfo.bounds() = Rect().also(::getBoundsInScreen).box()
    private fun AccessibilityNodeInfo.clean(id: Int) =
        windowId == id && packageName?.toString() == pkg && isVisibleToUser && isEnabled &&
            !isPassword && !SolShellUiTree.isPasswordInputType(inputType) && !isEditable &&
            !isScrollable && !isCheckable && CheckNodeAction.checked(this) == false && !isSelected &&
            !isLongClickable && hintText.isNullOrEmpty()

    private fun AccessibilityNodeInfo.standard(click: Boolean) =
        isClickable == click && actionList.none { !it.label.isNullOrEmpty() } &&
            if (click) CheckNodeAction.standardClick(actionList, { it.id }, { it.label })
            else actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK }

    private fun AccessibilityNodeInfo.informational(): Boolean {
        if (isDismissable || isContextClickable || !paneTitle.isNullOrEmpty() || !stateDescription.isNullOrEmpty()) return false
        val rich = text as? Spanned
        if (rich != null && rich.getSpans(0, rich.length, ClickableSpan::class.java).isNotEmpty()) return false
        // No custom commands, dialog actions, links or editable text. Standard
        // accessibility focus and text traversal do not activate the control.
        return actionList.all { it.id in noticeActions }
    }

    private fun inspect(windows: List<AccessibilityWindowInfo>): Proof? = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || service == null ||
            service !== SolOsAccessibilityService.instance || display <= 0 || pkg.isBlank() ||
            request.launchOnly || request.receipt == null || windows.size !in 1..2 ||
            windows.any { it.displayId != display || it.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                it.id < 0 || it.isInPictureInPictureMode }) return null
        fun surface(win: AccessibilityWindowInfo): Surface {
            val region = Region().also(win::getRegionInScreen)
            require(region.isRect && !region.isEmpty)
            return Surface(win.id, win.layer, win.isFocused, win.isActive, region.bounds.box())
        }
        val primary = windows.singleOrNull { it.isFocused } ?: return null
        val main = surface(primary)
        val root = primary.getRoot(0) ?: return null
        if (!root.refresh() || !root.clean(main.id) || root.bounds() != main.box) return null
        val tip = windows.singleOrNull { it.id != main.id }
        val hint = if (tip == null && windows.size == 1) null else {
            if (tip == null || tip.isAccessibilityFocused) return null
            val window = surface(tip)
            fun read(node: AccessibilityNodeInfo?, cls: String, size: Int, click: Boolean): AccessibilityNodeInfo {
                require(node != null && node.refresh() && node.clean(window.id) &&
                    node.className?.toString() == cls && node.childCount == size && !node.isFocused &&
                    !node.isAccessibilityFocused && node.contentDescription.isNullOrEmpty() && node.standard(click))
                if (window.box.b > height / 3) require(node.informational())
                if (size > 0) require(node.text.isNullOrEmpty() && node.bounds() == window.box)
                return node
            }
            // Only a passive body and an explicit dismiss affordance. Nothing
            // from this window is ever offered as a target or sent to the model.
            val frame = read(tip.getRoot(0), "android.widget.FrameLayout", 1, false)
            val group = read(frame.getChild(0), "android.view.ViewGroup", 2, true)
            fun label(index: Int): Label {
                val node = read(group.getChild(index), "android.widget.TextView", 0, index == 1)
                val id = node.viewIdResourceName.orEmpty()
                require(id.startsWith("$pkg:id/"))
                return Label(id.substringAfter('/'), node.text?.toString().orEmpty(), node.bounds())
            }
            Hint(window, label(0), label(1))
        }
        Proof(main, hint).takeIf { it.valid(width, height, signature, original, after) }
    }.getOrNull()

    fun select(windows: List<AccessibilityWindowInfo>): Int? {
        proof = inspect(windows)
        return proof?.main?.id
    }

    fun offer(item: UiItem, node: AccessibilityNodeInfo) {
        if (item.clickable && request.matchesPageLabel(item.label)) button = item to node
    }

    fun click(target: UiItem, owned: () -> Boolean): CliSingleInput {
        val bound = proof ?: return CliSingleInput.BLOCKED
        val node = button?.takeIf { it.first == target }?.second ?: return CliSingleInput.BLOCKED
        button = null
        if (service == null || original != bound || after || bound.hint == null ||
            !bound.clear(target)) return CliSingleInput.BLOCKED
        fun current() = service === SolOsAccessibilityService.instance && owned()
        fun matches() = node.refresh() && node.clean(bound.main.id) && node.standard(true) &&
            node.className?.toString() == target.className && node.childCount == 0 &&
            node.viewIdResourceName == "$pkg:id/${target.resId}" && node.text.isNullOrEmpty() &&
            node.contentDescription?.toString() == target.label &&
            node.bounds() == Box(target.leftPx, target.topPx, target.rightPx, target.bottomPx)
        var attempted = false
        val result = CliSingleInput.send(::current) {
            permit.send(
                refresh = ::matches,
                owned = ::current,
                window = { inspect(service.windowsOnAllDisplays.get(display).orEmpty()) == bound },
                // Reading the other window involves IPC. A tab may have been
                // rebound during that time even if the same window still owns it.
                stillBound = { matches() && current() },
                dispatch = { attempted = true; node.performAction(AccessibilityNodeInfo.ACTION_CLICK) },
            )
        }
        return if (attempted) result else CliSingleInput.BLOCKED
    }

    companion object {
        private val noticeActions = setOf(
            AccessibilityNodeInfo.ACTION_CLICK, AccessibilityNodeInfo.ACTION_FOCUS, AccessibilityNodeInfo.ACTION_CLEAR_FOCUS,
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS,
            AccessibilityNodeInfo.ACTION_SELECT, AccessibilityNodeInfo.ACTION_CLEAR_SELECTION,
            AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY, AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY,
            AccessibilityNodeInfo.ACTION_SET_SELECTION, android.R.id.accessibilityActionShowOnScreen,
        )
        private val decision = Regex(
            """[?@:/\\]|[\p{Cf}\p{Zl}\p{Zp}]|[\p{L}\d]\.[\p{L}]|同意|拒绝|拒絕|取消|稍后|稍後|授权|授權|选择|選擇|""" +
                """继续|繼續|允許|确定|確定|接受|是否|条款|條款|登录|登入|隐私|隱私|付款|购买|購買|确认|確認|下一步|""" +
                """\b(?:yes|no|ok|agree|accept|reject|decline|cancel|choose|select|approve|permit|next|continue|""" +
                """consent|terms|privacy|authorize|confirm|save|subscribe|permission|password|purchase|pay|allow|""" +
                """grant|login|sign in|submit|install|enable|update|delete|remove|disagree)\b""", RegexOption.IGNORE_CASE)
        private val sensitive = Regex(
            """(?:https?://|www\.|权限|授权|同意|允许|许可|登录|密码|支付|购买|继续|确认|删除|""" +
                """\b(?:allow|grant|consent|accept|agree|permission|purchase|payment|pay|password|sign in|login|""" +
                """continue|confirm|delete|remove|install|enable|authorize)\b)""", RegexOption.IGNORE_CASE)
    }
}
