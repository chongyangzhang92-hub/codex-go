// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SlotPreviewPolicy
import ai.sol.next.bg.SolMultiVirtualScreenPool
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.i18n.SolLabels
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class DockMonitorAction { WATCH, BACK, TAKE, STOP, GUIDE }

/** Only a user-selected screen is previewed. Never follow reuse of a slot or display ID. */
internal fun DockScreen.sameTarget(other:DockScreen) =
    key == other.key && display == other.display && generation == other.generation &&
        revision == other.revision && manual == other.manual

internal fun DockState.currentMonitor(): DockScreen? {
    val selected = (if (liveVoice.active) liveVoice.target else monitor) ?: return null
    if (!showScreenPicker || !grid || sharing || working) return null
    return screens.firstOrNull(selected::sameTarget)
}

internal fun DockScreen.canRender(slot:SlotView?) =
    slot != null && matches(slot) && revision == slot.controlEpoch && manual == slot.humanTakeover &&
        slot.contentReady && !slot.isSecureProtected && !shielded

/** Read-only display. The in-app virtual phone is the only surface that may forward touch. */
internal class DockLiveView(context:Context): View(context) {
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = resources.displayMetrics.density * 11f
        textAlign = Paint.Align.CENTER
    }
    private val dest = RectF()
    private var job:Job? = null
    private var target:DockScreen? = null
    private var paintFrame:((Canvas)->Boolean)? = null

    fun clear() {
        job?.cancel()
        job = null
        target = null
        paintFrame = null
        invalidate()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    fun watch(scope:CoroutineScope, pool:SolMultiVirtualScreenPool, selected:DockScreen, allowed:()->Boolean) {
        val old = target
        if (old != null && old.sameTarget(selected) && old.shielded == selected.shielded && job?.isActive == true) return
        clear()
        target = selected
        if (selected.shielded) return
        fun current() = pool.snapshot.value.slots.firstOrNull(selected::matches)
        val source = pool.pipSource(current() ?: return) ?: return
        // The wall collector requests frames for this screen only. It never replaces the
        // foreground PiP's focus, GPU surface or demand. Never keep a frame across draws.
        val demand = pool.slotLiveFramesFlow(selected.key) ?: return
        paintFrame = { canvas ->
            val slot = current()
            val bitmap = source.frames.value
            if (slot == null || !selected.canRender(slot) || !allowed() ||
                !SlotPreviewPolicy.ready(source.content.value) || source.directActive.value ||
                bitmap == null || bitmap.isRecycled ||
                !SlotPreviewPolicy.matches(bitmap.width, bitmap.height, slot.frameWidth, slot.frameHeight)) false
            else {
                val scale = minOf(width.toFloat()/bitmap.width, height.toFloat()/bitmap.height)
                val left = (width-bitmap.width*scale)/2
                val top = (height-bitmap.height*scale)/2
                dest.set(left, top, width-left, height-top)
                canvas.drawBitmap(bitmap, null, dest, image)
                true
            }
        }
        job = scope.launch {
            launch { source.content.collect { invalidate() } }
            launch { source.directActive.collect { invalidate() } }
            demand.collectPreviewUpdates { postInvalidateOnAnimation() }
        }
    }

    override fun onDraw(canvas:Canvas) {
        canvas.drawColor(0xff141922.toInt())
        if (paintFrame?.invoke(canvas) != true) {
            val text = SolLabels.show(if (target?.shielded == true) "系统保护" else "暂无画面")
            canvas.drawText(text,width*.5f,height*.5f-(label.ascent()+label.descent())*.5f,label)
        }
    }
}

internal fun DockState.currentTracked(): DockScreen? {
    val previous=tracked ?: return null
    if (open || needsStop || !previous.active) return null
    return screens.firstOrNull { it.active && previous.sameTarget(it) }
}

internal fun DockScreen.canStop(slot:SlotView):Boolean =
    active && matches(slot) && revision==slot.controlEpoch && manual==slot.humanTakeover &&
        slot.taskActive && (slot.status=="running" || slot.humanTakeover)
