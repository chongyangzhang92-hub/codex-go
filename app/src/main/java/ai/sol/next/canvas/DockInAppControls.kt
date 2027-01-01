// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.i18n.solTr
import ai.sol.next.skydive.SkydiveControlStatus
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Android can hide all application overlays while a protection-sensitive page is open.
// This is a hint for presenting our own app UI, never permission to read or change that page.
private fun hidesOverlays(pkg: String) = pkg == "com.android.settings" ||
    pkg == "com.android.permissioncontroller" || pkg == "com.google.android.permissioncontroller"

internal fun SlotView.mayHideDock(foreground: String = "") = displayId > 0 && backendMode == "shell_vd" &&
    (isSecureProtected || hidesOverlays(appPkg) || hidesOverlays(foreground))

// Tied to one explicit open in the current conversation. Never expose account
// data, a service ticket or a display handle to composition.
internal class DockVoiceLaunch(private val revision: Long) {
    fun current(now: Long?) = now == revision
}

internal fun DockState.mayLaunchFromApp() =
    canStartSkydive && !grid && monitor == null && !options && !liveVoice.active

internal enum class DockInAppAction { MUTE, STOP, END, PREVIEW, DISMISS, START }

internal data class DockInAppPanel(
    val session: DockVoiceSession? = null,
    val muted: Boolean = false,
    val screen: DockScreen? = null,
    // A new sidebar gesture issues a fresh identity. Never borrow a monitor's target.
    val launcher: DockVoiceLaunch? = null,
    val phase: SkydiveControlStatus = SkydiveControlStatus.READY,
) {
    fun matches(current: DockInAppPanel) =
        session === current.session && (session != null || launcher === current.launcher)

    fun accepts(voice: DockSkydiveState, action: DockInAppAction): Boolean {
        if (session == null) return !voice.active &&
            (action == DockInAppAction.PREVIEW || action == DockInAppAction.DISMISS ||
                action == DockInAppAction.START && launcher != null && screen == null && voice.session == null)
        if (!voice.active || session !== voice.session) return false
        return when (action) {
            DockInAppAction.MUTE -> muted == voice.muted
            DockInAppAction.STOP, DockInAppAction.PREVIEW ->
                screen != null && voice.target?.sameTarget(screen) == true
            DockInAppAction.END, DockInAppAction.DISMISS -> true
            DockInAppAction.START -> false
        }
    }
}

/** One explicit choice per call. Unrelated displays never activate call controls automatically. */
internal class DockInAppPolicy {
    private var requested: DockVoiceSession? = null
    private var dismissed: DockVoiceSession? = null
    private var guide = false
    private var launcher: DockVoiceLaunch? = null
    private var explicitGuide = false

    fun request(voice: DockSkydiveState, launch: DockVoiceLaunch? = null, offerGuide: Boolean = false) {
        requested = voice.session.takeIf { voice.active }
        dismissed = null
        guide = !voice.active
        launcher = launch.takeIf { guide }
        explicitGuide = guide && offerGuide
    }

    fun dismiss(panel: DockInAppPanel) {
        requested = null
        dismissed = panel.session
        clearGuide()
    }

    fun reset() {
        requested = null
        dismissed = null
        clearGuide()
    }

    private fun clearGuide() {
        guide = false
        launcher = null
        explicitGuide = false
    }

    fun resolve(voice: DockSkydiveState, slots: List<SlotView>): DockInAppPanel? {
        if (!voice.active) {
            requested = null
            dismissed = null
            if (guide && (explicitGuide || slots.any { it.mayHideDock() })) {
                return DockInAppPanel(launcher = launcher)
            }
            clearGuide()
            return null
        }
        clearGuide()
        val session = voice.session ?: return null
        if (dismissed === session) return null
        val selected = voice.target
        val owned = selected?.let { target -> slots.singleOrNull { target.owns(it) && it.taskActive == session.worker } }
        if (requested !== session && owned?.mayHideDock() != true) return null
        return DockInAppPanel(session, voice.muted, selected.takeIf { owned != null },
            phase = DockState(liveVoice = voice).liveStatus())
    }
}

/** Hosted inside the resumed app's existing composition, with no extra Android window. */
@Composable
internal fun BoxScope.DockInAppControls(dock: MobileTaskWindow, dark: Boolean) {
    val host = remember(dock) { Any() }
    DisposableEffect(dock, host) {
        dock.attachInApp(host)
        onDispose { dock.detachInApp(host) }
    }
    val state by dock.inApp.collectAsState()
    val panel = state ?: return
    val colors = rememberOrbitPalette(dark)
    val live = panel.session != null
    val padding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
    fun act(action: DockInAppAction) = dock.inAppAction(host, panel, action)
    key(panel.session, panel.launcher) {
        Surface(
            color = colors.surface,
            shadowElevation = 5.dp,
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().displayCutoutPadding()
                .padding(start = 12.dp, end = 12.dp, top = 52.dp, bottom = 8.dp)
                .widthIn(max = 408.dp).fillMaxWidth(),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(9.dp).background(if (panel.muted) colors.ink3 else colors.blue, CircleShape))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (!live) solTr("系统页面可能隐藏悬浮窗", "Android may hide overlays here")
                        else if (panel.muted) solTr("Skydive · 已静音", "Skydive · Muted")
                        else "Skydive · " + solTr(panel.phase.spoken, panel.phase.label),
                        modifier = Modifier.weight(1f), color = colors.ink, fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    TextButton(
                        onClick = { act(DockInAppAction.PREVIEW) }, contentPadding = padding,
                        enabled = !live || panel.screen != null, modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(solTr("虚拟屏", "Screens"), color = if (!live || panel.screen != null) colors.blue else colors.ink3)
                    }
                    TextButton(
                        onClick = { act(DockInAppAction.DISMISS) }, contentPadding = padding,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(solTr("收起", "Hide"), color = colors.ink2) }
                }
                if (!live && panel.launcher != null) {
                    TextButton(
                        onClick = { act(DockInAppAction.START) }, contentPadding = padding,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text(solTr("开始 Skydive 实时语音", "Start Skydive voice"), color = colors.blue) }
                }
                if (live) Row(Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = { act(DockInAppAction.MUTE) }, contentPadding = padding,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text(if (panel.muted) solTr("取消静音", "Unmute") else solTr("静音", "Mute"), color = colors.blue)
                    }
                    TextButton(
                        onClick = { act(DockInAppAction.STOP) }, contentPadding = padding,
                        enabled = panel.screen != null, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text(solTr("停止任务", "Stop task"), color = if (panel.screen == null) colors.ink3 else colors.ink)
                    }
                    TextButton(
                        onClick = { act(DockInAppAction.END) }, contentPadding = padding,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text(solTr("结束会话", "End call"), color = colors.red) }
                }
            }
        }
    }
}
