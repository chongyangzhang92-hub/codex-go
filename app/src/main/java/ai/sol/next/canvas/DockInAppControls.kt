// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.i18n.solTr
import ai.sol.next.skydive.SkyGlyph
import ai.sol.next.skydive.SkydiveControlStatus
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
    val canPreview = !live || panel.screen != null
    val muted = live && panel.muted
    val status = when {
        !live -> solTr("系统页面可能隐藏悬浮窗", "Android may hide overlays here")
        muted -> solTr("Skydive · 已静音", "Skydive · Muted")
        else -> "Skydive · " + solTr(panel.phase.spoken, panel.phase.label)
    }
    fun act(action: DockInAppAction) = dock.inAppAction(host, panel, action)
    key(panel.session, panel.launcher) {
        Surface(
            color = colors.surface,
            shadowElevation = 5.dp,
            border = BorderStroke(1.dp, colors.hairline),
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().displayCutoutPadding()
                .padding(start = 12.dp, end = 12.dp, top = 52.dp, bottom = 8.dp)
                .widthIn(max = 408.dp).fillMaxWidth(),
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        color = if (muted) colors.surfaceHigh else colors.blueContainer,
                        shape = CircleShape,
                    ) {
                        val glyph = when {
                            !live -> SkyGlyph.MONITOR
                            muted -> SkyGlyph.MIC_OFF
                            else -> SkyGlyph.AUDIO_LINES
                        }
                        Icon(
                            painterResource(glyph.resId), contentDescription = null,
                            tint = if (muted) colors.ink2 else colors.onBlueContainer,
                            modifier = Modifier.padding(8.dp).size(18.dp),
                        )
                    }
                    Text(
                        status, color = colors.ink, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    IconButton(onClick = { act(DockInAppAction.PREVIEW) }, enabled = canPreview) {
                        Icon(
                            painterResource(SkyGlyph.SMARTPHONE.resId), solTr("虚拟屏", "Screens"),
                            tint = if (canPreview) colors.blue else colors.ink3, modifier = Modifier.size(21.dp),
                        )
                    }
                    IconButton(onClick = { act(DockInAppAction.DISMISS) }) {
                        Icon(
                            painterResource(SkyGlyph.CHEVRON_UP.resId), solTr("收起", "Hide"),
                            tint = colors.ink2, modifier = Modifier.size(21.dp),
                        )
                    }
                }
                if (!live && panel.launcher != null) {
                    Button(
                        onClick = { act(DockInAppAction.START) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.blue, contentColor = colors.onBlue),
                        shape = RoundedCornerShape(15.dp),
                    ) {
                        Icon(painterResource(SkyGlyph.MIC.resId), null, Modifier.size(19.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(solTr("开始 Skydive 实时语音", "Start Skydive voice"), textAlign = TextAlign.Center)
                    }
                }
                if (live) BoxWithConstraints(Modifier.fillMaxWidth()) {
                    // A vertical list leaves room for enlarged text without shrinking touch targets.
                    val stacked = maxWidth < 256.dp * LocalDensity.current.fontScale
                    val actions: @Composable (Modifier) -> Unit = { item ->
                        CallAction(
                            if (muted) SkyGlyph.MIC_OFF else SkyGlyph.MIC,
                            if (muted) solTr("取消静音", "Unmute") else solTr("静音", "Mute"),
                            colors.blueContainer, colors.onBlueContainer, item, stacked,
                        ) { act(DockInAppAction.MUTE) }
                        CallAction(
                            SkyGlyph.SQUARE, solTr("停止任务", "Stop task"),
                            colors.surfaceHigh, colors.ink, item, stacked, enabled = panel.screen != null,
                        ) { act(DockInAppAction.STOP) }
                        CallAction(
                            SkyGlyph.PHONE_OFF, solTr("结束会话", "End call"),
                            colors.redSoft, colors.red, item, stacked,
                        ) { act(DockInAppAction.END) }
                    }
                    if (stacked) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { actions(Modifier.fillMaxWidth()) }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { actions(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallAction(
    glyph: SkyGlyph,
    label: String,
    background: Color,
    ink: Color,
    modifier: Modifier,
    stacked: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(6.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = background, contentColor = ink,
            disabledContainerColor = background.copy(alpha = .45f), disabledContentColor = ink.copy(alpha = .45f),
        ),
    ) {
        if (stacked) {
            Icon(painterResource(glyph.resId), null, Modifier.size(19.dp))
            Spacer(Modifier.width(10.dp))
            Text(label, textAlign = TextAlign.Center)
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(painterResource(glyph.resId), null, Modifier.size(19.dp))
                Text(label, fontSize = 13.sp, lineHeight = 17.sp, textAlign = TextAlign.Center)
            }
        }
    }
}
