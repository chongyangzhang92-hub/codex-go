// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** Only counts and fixed notices reach the user interface. A cancelled old
 * generation never writes the overlay of a replacement turn. */
internal class CheckTurnReceipt(private val turn: Long, private val total: Int) {
    private data class State(val verified: Int, val additional: String)
    @Volatile private var snapshot: State? = null

    // The frame monitor may reuse a recent guard observation on the same turn.
    // This is never an input authorization. Actions always query the real window.
    private data class Window(val display: Int, val pkg: String, val signature: String, val at: Long)
    @Volatile private var window: Window? = null

    fun observedWindow(display: Int, pkg: String, signature: String, at: Long) {
        window = if (signature.isBlank()) null else Window(display, pkg, signature, at)
    }

    fun recentWindow(turnId: Long, display: Int, pkg: String, now: Long): String? {
        val sample = window ?: return null
        if (turnId != turn || display != sample.display || pkg != sample.pkg || now < sample.at) return null
        // An empty signature preserves the ring's last observation while a long
        // read is in progress. A different display or completed walk queries anew.
        return if (now - sample.at <= 80L) sample.signature else ""
    }

    fun endWindowObservation() { window = null }

    fun dispatching(count: Int) {
        snapshot = State(count, "最后一次操作结果待核对。")
    }

    fun observed(session: SkydiveCheckSession) {
        snapshot = State(session.verified, session.pendingNotice)
    }

    fun interrupted(current: Long): String? {
        if (current != turn) return null
        val state = snapshot ?: return null
        return "已核对 ${state.verified}/$total 项。${state.additional}"
    }
}

/** A sequence read is bounded by the tree reader. Preserve all of its warnings and hints. */
internal fun ScreenRead.checkScreenText(): String = items.joinToString(" ") { item ->
    if (item.hint.isBlank()) item.label else item.label + " " + item.hint
}

/** An empty accessibility signature is usable only with a shell-attested application window. */
internal fun checkWindowMatches(signature: String, shellId: Int?, applicationType: Int): Boolean {
    if (signature.isEmpty()) return shellId != null && shellId >= 0
    val id = signature.substringBefore('.').toIntOrNull() ?: return false
    return id >= 0 && signature == "$id.$applicationType" && (shellId == null || shellId == id)
}

/**
 * A receipt-driven, single-flight selection on native lists and rearranging grids.
 * There is no coordinate plan. Every forward step comes from a new tree and must
 * either change the same checkbox, or move that item into a verified receipt.
 */
internal class SkydiveCheckSession(
    private val order: SkydiveCheckOrder,
    private val initial: ScreenRead,
    private val packageName: String,
    private val doubleTapSlopPx: Int = 0,
    private val spokenMatch: ((String, String) -> Boolean)? = null,
) {
    sealed interface Next {
        data class Tap(val item: UiItem) : Next
        data class Scroll(val x: Int, val from: Int, val to: Int) : Next
        data class Refuse(val reason: String) : Next
        data object Done : Next
        data object Wait : Next
    }

    private data class Row(val key: String, val item: UiItem) {
        fun samePlace(other: Row) = item.leftPx == other.item.leftPx && item.topPx == other.item.topPx &&
            item.rightPx == other.item.rightPx && item.bottomPx == other.item.bottomPx &&
            item.className == other.item.className && item.resId == other.item.resId
    }
    private data class Page(
        val rows: Map<String, Row>, val list: UiItem?, val notes: List<String>,
    ) {
        fun sameRows(other: Page) = list?.copy(id = 0) == other.list?.copy(id = 0) &&
            rows.size == other.rows.size && rows.all { (key, row) ->
            val next = other.rows[key]
            next != null && row.item.checked == next.item.checked && row.samePlace(next)
        }

        fun ordered() = rows.values.sortedWith(compareBy({ it.item.topPx }, { it.item.leftPx })).map { it.key }
    }

    private var prefix = key(order.prefix)
    private var spokenGroups: Set<String>? = null
    private val initialHeading = heading(initial)
    // Numeric identities are scoped to the requested group. Another group may use the
    // same number, but punctuation and zero padding must never mint a second target.
    private val targets = mutableMapOf<String, String>()
    private val committed = mutableSetOf<String>()
    private val retired = mutableSetOf<String>()
    private val observed = mutableMapOf<String, Boolean>()
    // An accepted input may already have changed the app when control is taken
    // away. Its outcome is unknown until inspect() confirms the next screen.
    var pending: Next? = null
        private set
    val pendingNotice: String get() = when (pending) {
        is Next.Tap -> "另有 1 次点击已发出，结果待核对。"
        is Next.Scroll -> "最后一次滑动已发出，结果待核对。"
        else -> ""
    }
    private var last: Page? = null
    private var moving: Page? = null
    private var fault: Next.Refuse? = null
    var taps = 0
        private set
    val verified get() = committed.size

    private fun refuse(reason: String) = Next.Refuse(reason).also { fault = it }
    private fun identifier(label: String): String? {
        if (prefix.isEmpty() || !label.startsWith(prefix)) return null
        val rest = label.substring(prefix.length)
        if (rest.isEmpty() || prefix.last().isDigit() && rest.first().isDigit()) return null
        val number = rest.trimStart().let {
            when (it.firstOrNull() ?: return null) {
                '(', '[', '【' -> {
                    if (it.last() != brackets[it.first()]) return null
                    it.drop(1).dropLast(1).trim()
                }
                in separators -> it.drop(1).trimStart()
                else -> it
            }
        }
        return number.takeIf { idNumber.matches(it) }
    }

    /** A same-window replacement can preserve every checkbox. Bind a passive fixed title
     * above the list when present. Progress and receipt rows can legitimately change. */
    private data class Heading(val label: String, val cls: String, val resId: String, val left: Int, val top: Int)
    private fun heading(s: ScreenRead): Heading? {
        val top = s.items.asSequence().filter { it.checkable || it.scrollable }
            .minOfOrNull { it.topPx } ?: s.height
        val labels = s.items.filter { it.role == "txt" && it.className in textViews &&
            !it.clickable && !it.editable && !it.isPassword && !it.scrollable && !it.checkable &&
            it.label.isNotBlank() && it.bottomPx in (it.topPx + 1)..top }
        val firstCounter = labels.filter { fraction.matches(key(it.label)) }.minOfOrNull { it.topPx } ?: top
        val title = labels.asSequence().filter { it.topPx <= firstCounter && !fraction.matches(key(it.label)) }
            .minWithOrNull(compareBy({ it.topPx }, { it.leftPx })) ?: return null
        // A counter gaining a digit can shrink the title's available width.
        return Heading(title.label, title.className, title.resId, title.leftPx, title.topPx)
    }

    private fun read(s: ScreenRead): Page? {
        if (s.displayId <= 0 || s.displayId != initial.displayId || s.pkg != packageName ||
            s.width != initial.width || s.height != initial.height || s.shellWindowId != initial.shellWindowId ||
            s.translatedRoot || s.hasWebView || s.hasCanvasSurface || s.items.any {
                it.isPassword || it.isWebView || it.editable || it.visual != null || it.role == "ocr" ||
                    it.label.length >= 96 || it.hint.length >= 48
            }) return null
        if (initialHeading != null && heading(s) != initialHeading) return null
        val notes = mutableListOf<String>()
        val rows = linkedMapOf<String, Row>()
        var list: UiItem? = null
        for (node in s.items) {
            if (node.scrollable) {
                if (list != null || node.clickable || node.checkable || !node.enabled) return null
                list = node
            }
            val label = key(node.label)
            if (node.checkable) {
                // Both the shell TSV and the accessibility tree retain the full class name.
                if (label.isEmpty() || label.length >= 96 || label in rows || node.role != "toggle" ||
                    node.className !in checkBoxes || node.scrollable) return null
                rows[label] = Row(label, node)
            } else if (label.isNotEmpty() && label.length < 96 && !node.clickable && !node.scrollable &&
                node.role == "txt" && node.className in textViews) {
                notes += label
            }
        }
        return Page(rows, list, notes)
    }

    private fun safeCenter(screen: ScreenRead, node: UiItem): Boolean {
        if (!node.clickable || !node.enabled || node.leftPx < 0 || node.topPx < 0 ||
            node.rightPx > screen.width || node.bottomPx > screen.height || node.rightPx-node.leftPx < 12 ||
            node.bottomPx-node.topPx < 12 || node.nx !in 0..999 || node.ny !in 0..999) return false
        val x = (node.nx * (screen.width-1L) + 499) / 999
        val y = (node.ny * (screen.height-1L) + 499) / 999
        if (abs(2*x-node.leftPx-node.rightPx)>10 || abs(2*y-node.topPx-node.bottomPx)>10) return false
        return screen.items.none { it !== node && (it.clickable || it.checkable) &&
            x >= it.leftPx && x < it.rightPx && y >= it.topPx && y < it.bottomPx }
    }

    private fun scrollStart(page: Page, area: UiItem, screen: ScreenRead): UiItem? =
        page.rows.values.filter {
            it.item.nt > area.nt && it.item.nb < area.nb && it.item.nl >= area.nl &&
                it.item.nr <= area.nr && safeCenter(screen, it.item)
        }.maxByOrNull { it.item.nb }?.item

    private fun forward(page: Page, screen: ScreenRead): Next {
        val area = page.list ?: return refuse("没有更多已验证的可选项")
        if (area.nt !in 0..998 || area.nb !in 1..999 || area.nb-area.nt < 290)
            return refuse("滚动区域不明确")
        val start = scrollStart(page, area, screen) ?: return refuse("没有安全的滚动起点")
        // Only this point has passed the overlap test. A lower point can hit a floating control.
        val from = start.ny
        val to = SkydiveCheckPath.scrollEnd(area, start, page.rows.values.map { it.item })
        if (from-to < 160 || from !in start.nt+1 until start.nb) return refuse("无法确认翻页范围")
        return Next.Scroll(start.nx, from, to)
    }

    private data class Progress(val count: Int, val heading: String, val ending: String)
    private data class Receipt(val progress: Progress, val note: String, val selected: String, val ids: List<String>)
    private var lastReceipt: Receipt? = null

    private fun counter(text: String): Progress? {
        val m = fraction.matchEntire(text) ?: return null
        if (m.groupValues[3].toIntOrNull() != order.count || negative.containsMatchIn(text)) return null
        return Progress(m.groupValues[2].toInt(), m.groupValues[1].trim(), m.groupValues[4].trim())
    }

    private fun Page.progress() = notes.mapNotNull(::counter).singleOrNull()

    // Only a complete, affirmative label or a history whose heading describes the
    // counter can identify a removed item. Arbitrary prose containing its ID cannot.
    private fun Progress.accepts(caption: String): Boolean {
        val title = caption.trimEnd(' ', ':', '#')
        val activity = heading.trimEnd(' ', ':').removePrefix("已")
        return affirmative.matches(title) || activity.isNotEmpty() && heading.startsWith("已") &&
            (title == "已" + activity || title == "最近" + activity || title == "最新" + activity || title == "本次" + activity)
    }

    private fun proof(note: String, selected: String, id: String, progress: Progress): Receipt? {
        if (note == selected) return Receipt(progress, note, selected, listOf(id))
        if (note.endsWith(selected)) {
            val lead = note.removeSuffix(selected)
            if (lead.last() in " :#" && progress.accepts(lead))
                return Receipt(progress, note, selected, listOf(id))
        }
        val (caption, numbers) = history.matchEntire(note)?.destructured ?: return null
        if (!progress.accepts(caption)) return null
        return Receipt(progress, note, selected, idNumber.findAll(numbers).map { it.value }.toList())
    }

    // Speech can lose a homophone in a pending-state label. Bind only on the first
    // read of a native, non-scrolling task board with an independent, exact
    // "completed <verb> 0/N" counter. Never fuzzy-match application names, IDs,
    // amounts, actions, or typed/CLI input. The runner rereads before dispatch.
    private fun bindSpokenGroup(page: Page, screen: ScreenRead): Boolean {
        val sameSound = spokenMatch ?: return true
        if (!order.checked || order.preserveOrder || !hanGroup.matches(prefix)) return true
        val action = prefix.drop(1)
        val pendingName = "待$action"
        val matches = page.rows.keys.filter { it.startsWith(pendingName) }
        if (matches.isEmpty()) return true
        if (prefix == pendingName) {
            // A second, identically pronounced name cannot be disambiguated by ASR.
            return page.rows.keys.none {
                val name = it.substringBefore(' ')
                name != prefix && name.length == prefix.length && name.endsWith(action) &&
                    sameSound(name, prefix)
            }
        }
        if (page.rows.keys.any { identifier(it) != null }) return !sameSound(prefix, pendingName)
        if (page.list != null || screen.sparse || matches.size < 2 ||
            initialHeading?.label?.let(::key) != key(order.app) ||
            page.progress() != Progress(0, "已$action", "") ||
            SkydiveCheckOrder.safePrefix(pendingName) != pendingName) return true
        if (!sameSound(prefix, pendingName)) return true
        val groups = page.rows.keys.map { it.substringBefore(' ') }.toSet()
        if (groups.any { it != pendingName && it.endsWith(action) }) return false
        spokenGroups = groups
        prefix = pendingName
        return true
    }

    // The spoken interpretation is immutable. A new group, a competing counter,
    // an overlay, or a change without a receipt ends the run before another tap.
    private fun boundGroupValid(page: Page, screen: ScreenRead): Boolean {
        val groups = spokenGroups ?: return true
        if (page.list != null || screen.sparse || page.notes.count { fraction.matches(it) } != 1 ||
            page.progress() != Progress(verified, "已" + prefix.drop(1), "")) return false
        return page.rows.all { (k, row) ->
            val group = k.substringBefore(' ')
            val number = k.substringAfter(' ', "")
            group in groups && nativeGroup.matches(group) && idNumber.matches(number) &&
                row.item.enabled && (group != prefix ||
                    number.toIntOrNull()?.let { it in 1..order.count } == true &&
                    row.item.checked == (k in committed))
        }
    }

    private fun receiptStillValid(page: Page): Boolean {
        val saved = lastReceipt ?: return true
        return page.progress() == saved.progress &&
            page.notes.mapNotNull { proof(it, saved.selected, saved.ids.first(), saved.progress) }.singleOrNull() == saved
    }

    private fun movedToReceipt(before: Page, after: Page, selected: String): Boolean {
        if (!order.checked || selected in after.rows || before.rows.any { (k, r) ->
                k != selected && after.rows[k]?.item?.checked != r.item.checked
            }) return false
        val a = before.progress() ?: return false
        val b = after.progress() ?: return false
        if (a.count != verified || b != a.copy(count = verified + 1)) return false
        val id = identifier(selected) ?: return false
        val receipt = after.notes.mapNotNull { proof(it, selected, id, b) }.singleOrNull() ?: return false
        val ids = receipt.ids
        if (ids.firstOrNull() != id || ids.distinct().size != ids.size ||
            before.notes.any { proof(it, selected, id, a)?.ids?.contains(id) == true }) return false
        // A rolling history may drop old items, but cannot introduce another new ID.
        if (ids.drop(1) != lastReceipt?.ids.orEmpty().take(ids.size - 1)) return false
        lastReceipt = receipt
        return true
    }

    private fun confirmTap(hit: Next.Tap, before: Page, now: Page): Next? {
        val name = key(hit.item.label)
        val prior = before.rows[name] ?: return refuse("选项已失效")
        val row = now.rows[name]
        if (before.sameRows(now)) return Next.Wait
        if (row != null) {
            if (!prior.samePlace(row) || row.item.checked != order.checked ||
                before.rows.keys != now.rows.keys || before.rows.any { (k, other) ->
                    k != name && (other.item.checked != now.rows[k]?.item?.checked || !other.samePlace(now.rows.getValue(k)))
                }) return refuse("选择后的状态或位置不一致")
            lastReceipt = null
        } else {
            if (!movedToReceipt(before, now, name)) return refuse("目标消失但缺少匹配的回执")
            retired += name
        }
        if (!committed.add(name)) return refuse("同一项目出现多次")
        observed[name] = order.checked
        taps++
        return null
    }

    // At the end of a list the only remaining target may already be in
    // the tree as a clipped strip. A scroll can expose it without introducing
    // a single new label. Require a real gain in usable area, on this same
    // list, for an uncommitted target. This is not a general "no change" pass.
    private fun exposedTail(before: Page, now: Page, screen: ScreenRead): Boolean {
        if (targets.size != order.count || verified >= order.count) return false
        val area = before.list ?: return false
        if (now.list?.copy(id = area.id) != area) return false
        return targets.values.any { name ->
            if (name in committed) return@any false
            val a = before.rows[name]?.item ?: return@any false
            val b = now.rows[name]?.item ?: return@any false
            a.enabled && a.clickable && a.checked != order.checked &&
                a.bottomPx >= area.bottomPx - 1 && a.topPx < area.bottomPx &&
                b.topPx < a.topPx && b.topPx >= area.topPx && b.bottomPx <= area.bottomPx &&
                b.bottomPx - b.topPx > minOf(a.bottomPx, area.bottomPx) - a.topPx &&
                b.leftPx == a.leftPx && b.rightPx == a.rightPx && safeCenter(screen, b)
        }
    }

    private fun confirmScroll(before: Page, now: Page, screen: ScreenRead): Next? {
        // A rebound or a frame with no progress breaks the two-sample sequence.
        val previous = moving
        moving = null
        if (before.sameRows(now)) return Next.Wait
        val shared = before.rows.keys.intersect(now.rows.keys)
        if (shared.isEmpty() || shared.any { before.rows.getValue(it).item.checked != now.rows.getValue(it).item.checked })
            return refuse("翻页后无法核实列表连续性")
        if (shared.none { now.rows.getValue(it).item.ny < before.rows.getValue(it).item.ny - 5 }) return Next.Wait
        if (now.rows.keys.all { it in observed } && !exposedTail(before, now, screen)) return Next.Wait
        if (before.ordered().takeLast(shared.size) != now.ordered().take(shared.size) ||
            shared.any {
                val a = before.rows.getValue(it).item
                val b = now.rows.getValue(it).item
                a.className != b.className || a.resId != b.resId || b.ny > a.ny || a.nx != b.nx
            }) return refuse("翻页后选项顺序发生变化")
        if (previous?.sameRows(now) != true) {
            moving = now
            return Next.Wait
        }
        return null
    }

    /** Call only on a fresh tree. Returning a proposal does not mark it as sent. */
    fun inspect(screen: ScreenRead, previous: UiItem? = null): Next {
        fault?.let { return it }
        val now = read(screen) ?: return refuse("当前页面或控件不支持安全选择")
        val before = last
        if (before == null && !bindSpokenGroup(now, screen)) return refuse("无法唯一确认说出的分组")
        if (before != null) {
            val result = when (val prior = pending) {
                is Next.Tap -> confirmTap(prior, before, now)
                is Next.Scroll -> confirmScroll(before, now, screen)
                else -> if (before.sameRows(now) && receiptStillValid(now)) null else refuse("列表或回执已有变化")
            }
            if (result != null) return result
            pending = null
        }
        if (!boundGroupValid(now, screen)) return refuse("语音分组与当前页面或进度不一致")
        last = now
        if (now.rows.isEmpty() && verified < order.count) return refuse("未发现可核验的选择框")
        for ((k, row) in now.rows) {
            if (k in retired || (observed[k] != null && observed[k] != row.item.checked))
                return refuse("已核对的选项发生变化")
            observed[k] = row.item.checked
            val id = identifier(k) ?: continue
            val canonical = id.trimStart('0').ifEmpty { "0" }
            if (targets.getOrPut(canonical) { k } != k) return refuse("同一编号对应多个选项")
            if (targets.size > order.count) return refuse("匹配的项目多于指定数量")
            if (row.item.checked == order.checked) committed += k
        }
        if (verified == order.count) return Next.Done
        if (targets.isEmpty()) return refuse("找不到指定分组")
        val candidates = now.rows.values.filter { it.key !in committed && identifier(it.key) != null }
        if (order.preserveOrder) {
            // A replenishing grid has no stable next row. Never jump over an obscured row.
            if (retired.isNotEmpty() || now.list == null && targets.size < order.count)
                return refuse("无法确认其余项目的顺序")
            val column = SkydiveCheckPath.column(candidates.map { it.item })
                ?: return refuse("无法确认多列项目的顺序")
            val first = column.firstOrNull() ?: return forward(now, screen)
            if (!safeCenter(screen, first)) return refuse("有遮挡或无法操作的选项")
            return Next.Tap(first)
        }
        val safe = candidates.filter { safeCenter(screen, it.item) }
        if (doubleTapSlopPx > 0 && safe.size > 1 && safe.size == candidates.size &&
            now.list != null && retired.isEmpty()) {
            val column = SkydiveCheckPath.column(safe.map { it.item })
            if (column != null) {
                val edge = if (verified + safe.size < order.count) scrollStart(now, now.list, screen) else null
                return Next.Tap(SkydiveCheckPath.first(column, previous, edge,
                    screen.width, screen.height, doubleTapSlopPx))
            }
        }
        val target = safe.maxByOrNull {
            val dx = it.item.nx - (previous?.nx ?: 0)
            val dy = it.item.ny - (previous?.ny ?: 0)
            if (previous == null) -it.item.ny else dx*dx + dy*dy
        }
        if (target != null) return Next.Tap(target.item)
        if (candidates.any { it.item.enabled.not() || it.item.topPx < screen.height*3/4 })
            return refuse("有遮挡或无法操作的选项")
        return forward(now, screen)
    }

    fun sent(proposal: Next) {
        check(fault == null && pending == null && (proposal is Next.Tap || proposal is Next.Scroll))
        pending = proposal
    }

    private companion object {
        val checkBoxes = setOf("android.widget.CheckBox", "androidx.appcompat.widget.AppCompatCheckBox",
            "android.support.v7.widget.AppCompatCheckBox", "com.google.android.material.checkbox.MaterialCheckBox")
        val textViews = setOf("android.widget.TextView", "androidx.appcompat.widget.AppCompatTextView",
            "android.support.v7.widget.AppCompatTextView", "com.google.android.material.textview.MaterialTextView")
        val brackets = mapOf('(' to ')', '[' to ']', '【' to '】')
        const val separators = "._-/·#:"
        val idNumber = Regex("[0-9]{1,18}")
        val hanGroup = Regex("[一-鿿]{3,8}")
        val nativeGroup = Regex("[一-鿿]{1,12}")
        val negative = Regex("""未|不|失败|错误|拒绝|异常|撤销|取消|跳过|剩余|待处理|failed|rejected|error|pending|remaining|cancelled|skipped""")
        val affirmative = Regex("""(?:已|最近|最新|本次)(?:完成|处理|选择|勾选|选中|记录)|(?:recent(?:ly)? )?(?:completed|done|processed|selected|checked|archived)""")
        val history = Regex("""([^0-9]+)([0-9]{1,18}(?: *[·•,、|] *[0-9]{1,18})*)""")
        val fraction = Regex("""([^0-9]*)([0-9]{1,6})\s*(?:/|of)\s*([0-9]{1,6})([^0-9]*)""")
        val spaces = Regex("""\s+""")
        fun key(raw: String): String =
            Normalizer.normalize(raw, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT).replace(spaces, " ")
    }
}
