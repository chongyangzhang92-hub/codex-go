// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SkydiveCheckSession.Next
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.ToolResult
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.skydive.SkydivePace
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Log
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Bind the launch evidence to the same native reads used for the first tap.
 * A shell-only display has no accessibility signature, so pin its window ID too.
 * Empty, mixed, translated and stale layouts cannot borrow an earlier sample. */
internal class CheckOpening(display: Int, pkg: String, private val window: String) {
    private val geometry = SkydiveVirtualCore.LaunchGeometry(display, pkg, initiallySettled = false)
    private var shellId: Int? = null

    fun observe(read: ScreenRead, now: Long, pixels: ByteArray?): Boolean {
        if (read.items.none { it.checkable } ||
            !checkWindowMatches(window, read.shellWindowId, AccessibilityWindowInfo.TYPE_APPLICATION)) {
            geometry.restart()
            return false
        }
        if (read.shellWindowId != shellId) geometry.restart()
        shellId = read.shellWindowId
        return geometry.observe(read, window, now, pixels = pixels)
    }
}

/** Chat and voice supply distinct, non-transferable input leases. Neither route
 * can fall back to a different display or replay a gesture on a missing ACK. */
internal class SkydiveCheckRunner(
    private val app: SolNextApp, private val slot: String, private val vd: SolVirtualDisplay,
    private val pkg: String, private val owns: () -> Boolean,
    private val beginStep: () -> Boolean,
    private val bound: () -> Boolean = owns,
    private val turnReceipt: CheckTurnReceipt? = null,
) {
    private val core = app.skydiveCore
    private val id = vd.displayId
    private val width = vd.inputWidth
    private val height = vd.inputHeight
    private val started = SystemClock.uptimeMillis()
    private fun now() = SystemClock.uptimeMillis()
    private fun fresh(targets: NativeCheckTargets? = null) = core.readScreenTree(
        vd, recordState = false, refreshNodes = true, sequenceRead = true, nativeChecks = targets,
    )
    private fun safe(screen: ScreenRead, action: String) = SolSensitiveGuard.evaluateAction(
        toolName = "ui_click", actionText = action, currentPackage = pkg,
        screenText = screen.checkScreenText(),
        policy = app.settings.currentSensitivePolicy(),
    ) == null

    suspend fun run(order: SkydiveCheckOrder, spoken: Boolean = false, report: (Int) -> Unit = {}): ToolResult {
        val context = currentCoroutineContext()
        val deadline = started + 240_000L
        val verbose = Log.isLoggable("SolCheckList", Log.VERBOSE)
        val window = core.quickWindowSig(id)
        val pool = app.vscreenPool
        val control = pool.snapshot.value.slots.firstOrNull { it.id == slot }?.controlEpoch
        var progress: SkydiveCheckSession? = null
        var swipes = 0
        var nearUntil = 0L
        var lastTouch: UiItem? = null
        var lastTap: UiItem? = null
        var readyAt = started
        fun attached() = context.isActive && now() < deadline && id > 0 && vd.displayId == id &&
            vd.inputWidth == width && vd.inputHeight == height && !vd.isSecureProtected &&
            vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE &&
            control != null && pool.snapshot.value.slots.any { it.id == slot && it.controlEpoch == control } &&
            pool.ownsSkydiveDisplay(slot, vd)
        fun active(): Boolean {
            if (!attached() || !owns() || window != core.quickWindowSig(id) || vd.topPackage().trim() != pkg)
                return false
            turnReceipt?.observedWindow(id, pkg, window, now())
            return true
        }
        fun stop(reason: String): ToolResult {
            val count = progress?.verified ?: 0
            val pending = progress?.pendingNotice.orEmpty()
            if (verbose) Log.v("SolCheckList", "paused verified=$count swipes=$swipes ms=${now()-started}")
            return ToolResult(false, "已核对 $count/${order.count} 项。$pending$reason，未自动重试。")
        }
        if (!active() || !vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE))
            return stop("当前应用或触控环境无法核实")
        val surface = app.getSystemService(DisplayManager::class.java)?.getDisplay(id)
        val slop = ViewConfiguration.get(surface?.let(app::createDisplayContext) ?: app).scaledDoubleTapSlop + 4
        fun near(nx: Int, ny: Int): Boolean {
            val other = lastTouch ?: return false
            val dx = (nx-other.nx)*(width-1.0)/999.0
            val dy = (ny-other.ny)*(height-1.0)/999.0
            return dx*dx + dy*dy <= slop.toDouble()*slop
        }
        val gate = CheckOpening(id, pkg, window)
        val until = started + 1800L
        var first: ScreenRead
        while (true) {
            if (!active()) return stop("无法确认页面归属")
            val seen = vd.frameSequence.value
            first = fresh()
            val stamp = now()
            if (stamp >= until) return stop("尚未取得稳定的可选列表")
            if (gate.observe(first, stamp, vd.captureLumaBaseline().second)) break
            SkydiveFeedback.awaitNextFrame(vd.frameSequence, until - stamp, seen)
        }
        if (!active()) return stop("页面或控制权已变化")
        val session = SkydiveCheckSession(order, first, pkg, doubleTapSlopPx = slop,
            spokenMatch = if (spoken) SpokenCheckReading::sameTone else null)
        progress = session
        val opening = session.inspect(first)
        if (opening is Next.Refuse) return stop(opening.reason)
        // The next read is made with input focus and compared with this
        // geometry again by the session. No gesture is queued during launch.
        var epoch = 0L
        var receiptDeadline = 0L
        var nextReport = started
        // Trace the work outside the input lock as well. Timings are opt-in
        // and contain no screen contents, identities, coordinates or speech.
        var lastCycle = if (verbose) now() else 0L
        var retriedTree = false
        while (active()) {
            val acquiredAt = if (verbose) now() else 0L
            val prior = session.pending
            if (prior != null) {
                if (now() >= receiptDeadline) return stop("暂未收到页面回执")
                if (vd.frameEpoch <= epoch) vd.requestImmediateFrameAndAwait(32)
                if (vd.frameEpoch <= epoch) { delay(6L); continue }
            }
            var wait = 0L
            val measuring = verbose
            val entered = if (measuring) now() else 0L
            var releasingAt = entered
            var sent = false
            val result = vd.withSkydiveInputFocus {
                if (!active()) return@withSkydiveInputFocus stop("页面或控制权已变化")
                val startRead = if (measuring) now() else 0L
                val targets = NativeCheckTargets(id, pkg, allowRefetch = !retriedTree && prior != null)
                val screen = fresh(targets)
                // A cache flush can split a post-input walk. Discard it, keeping the
                // pending receipt and the original deadline. Never reissue the gesture.
                if (targets.evicted) {
                    retriedTree = true
                    if (verbose) Log.v("SolTreeProbe", "refetch")
                    return@withSkydiveInputFocus null
                }
                val readAt = if (measuring) now() else 0L
                if (screen.items.isEmpty() && screen.shellWindowId == null && prior != null) {
                    wait = 10L
                    return@withSkydiveInputFocus null
                }
                if (!active()) return@withSkydiveInputFocus stop("控制权已变化")
                val step = session.inspect(screen, lastTap)
                if (step == Next.Wait) {
                    wait = if (prior is Next.Scroll) 17L else 8L
                    return@withSkydiveInputFocus null
                }
                turnReceipt?.observed(session)
                val count = session.verified
                if (count > 0 && now() >= nextReport) {
                    report(count)
                    nextReport = now()+400L
                }
                if (step is Next.Refuse) return@withSkydiveInputFocus stop(step.reason)
                if (step == Next.Done) {
                    if (session.inspect(fresh()) != Next.Done || !active())
                        return@withSkydiveInputFocus stop("最终页面需要重新核对")
                    if (verbose) Log.v("SolCheckList", "verified=$count taps=${session.taps} swipes=$swipes ms=${now()-started}")
                    val operation = if (order.checked) "勾选" else "取消勾选"
                    return@withSkydiveInputFocus ToolResult(true,
                        "已逐项核对 $count 项，本次$operation ${session.taps} 项。")
                }
                val native = (step as? Next.Tap)?.let { targets.take(it.item) }
                val nearby = when (step) {
                    is Next.Tap -> native == null && near(step.item.nx, step.item.ny)
                    is Next.Scroll -> near(step.x, step.from)
                    else -> return@withSkydiveInputFocus stop("步骤无法核实")
                }
                wait = maxOf(readyAt, if (nearby) nearUntil else 0L) - now()
                if (wait > 0L) return@withSkydiveInputFocus null
                val label = (step as? Next.Tap)?.item?.label ?: order.prefix
                if (!safe(screen, label) || !active() || !beginStep()) return@withSkydiveInputFocus stop("操作已暂停")
                epoch = vd.frameEpoch
                val dispatchAt = if (measuring) now() else 0L
                if (step is Next.Scroll && ++swipes > 240)
                    return@withSkydiveInputFocus stop("未能找到其余项目")
                turnReceipt?.dispatching(count)
                val receipt = when (step) {
                    is Next.Tap -> with(step.item) {
                        if (native != null) vd.clickNativeCheck(nx, ny, width, height, native, ::active) { attached() && bound() }
                        else vd.cliTapInside(nx, ny, true, width, height,
                            SolTapSnap.Box(leftPx, topPx, rightPx, bottomPx), ::active, stillOwned = ::active)
                    }
                    is Next.Scroll -> {
                        vd.selectionGesture(intArrayOf(step.x, step.from, step.x, step.to),
                            width, height, 0L, ::active)
                    }
                    else -> return@withSkydiveInputFocus stop("没有可信目标")
                }
                if (measuring) {
                    sent = true
                    releasingAt = now()
                    Log.v("SolCheckList", "n=$count begin=${startRead-entered} read=${readAt-startRead} " +
                        "verify=${dispatchAt-readAt} input=${releasingAt-dispatchAt} nodes=${screen.items.size} " +
                        "shell=${screen.shellWindowId!=null} native=${native!=null}")
                }
                if (receipt != CliSingleInput.ACCEPTED) return@withSkydiveInputFocus stop("触控结果待核对")
                session.sent(step)
                retriedTree = false
                turnReceipt?.observed(session)
                receiptDeadline = now()+1500L
                readyAt = now()+SkydivePace.read(app).delayMs
                if (step is Next.Tap) {
                    lastTap = step.item
                    if (native == null) {
                        lastTouch = step.item
                        nearUntil = now()+ViewConfiguration.getDoubleTapTimeout()+4L
                    }
                }
                if (step is Next.Scroll) wait = 18L
                null
            }
            if (result != null) return result
            if (verbose) {
                val end = now()
                Log.v("SolCheckList", "cycle=${session.verified} sent=$sent gap=${acquiredAt-lastCycle} frame=${entered-acquiredAt} " +
                    "body=${releasingAt-entered} exit=${end-releasingAt} pause=${wait.coerceAtLeast(0L)}")
                lastCycle = end
            }
            if (wait > 0) delay(wait)
        }
        return stop("页面变化或操作已中断")
    }
}
