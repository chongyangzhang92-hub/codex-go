// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ManagedMedia
import ai.sol.next.auth.ManagedMediaModel
import ai.sol.next.auth.ModelServiceStatus
import ai.sol.next.auth.SolModelServiceClient
import ai.sol.next.i18n.solTr
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class MediaProblem { CHANGED, VERIFY, SAVE }

private fun mediaPreview(app: SolNextApp, status: ModelServiceStatus?, draft: Map<String, String>) = ManagedMediaPreview(
    ManagedMedia.defaults(status?.mediaModels.orEmpty()), ManagedMedia.manualSlots(app), ManagedMedia.configured(app),
    status?.mediaModels.orEmpty(), draft,
)

/** Media consent is separate from chat. Only the local opt-out action is available offline. */
@Composable
internal fun ManagedMediaCard(
    app: SolNextApp,
    palette: OrbitPalette,
    client: SolModelServiceClient,
    status: ModelServiceStatus?,
    enabled: Boolean,
    onVerified: (ModelServiceStatus) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase by lifecycle.currentStateAsState()
    val profiles by app.ccSwitch.state.collectAsState()
    if (profiles.managedMedia == null && status?.mediaModels.isNullOrEmpty()) return
    val voiceVersion by app.realtimeVoicePrefs.configVersion.collectAsState()
    var revision by remember(client) { mutableIntStateOf(0) }
    var open by remember(client) { mutableStateOf(false) }
    var draft by remember(client, open) { mutableStateOf(emptyMap<String, String>()) }
    val preview = remember(client, status, profiles, voiceVersion, phase, revision, draft) { mediaPreview(app, status, draft) }
    if (preview.options.isEmpty() && !preview.canDisable) return
    var busy by remember(client) { mutableStateOf(false) }
    var problem by remember(client) { mutableStateOf<MediaProblem?>(null) }
    val scope = rememberCoroutineScope()
    val interactive = enabled && !busy && phase == Lifecycle.State.RESUMED
    val title = solTr("媒体模型自动配置", "Automatic media models")
    val labels = preview.options.keys.map { mediaLabel(it) }.joinToString(" · ")
    val summary = when {
        preview.options.isEmpty() -> solTr("管理已授权的配置", "Manage existing access")
        preview.offered.isEmpty() -> solTr("查看目录 · 暂不可用", "View catalog · Unavailable")
        preview.activeCount > 0 -> solTr("已启用 ${preview.activeCount} 项", "${preview.activeCount} active") + " · " + labels
        else -> labels
    }

    Surface(onClick = { open = true; problem = null }, enabled = interactive,
        shape = RoundedCornerShape(14.dp), color = palette.surfaceHigh,
        modifier = Modifier.fillMaxWidth().testTag("managed-media")) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OrbitIcon(OrbitIconKind.LAYERS, palette.blue, 18.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, color = palette.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text(summary, color = palette.ink2, fontSize = 12.sp, lineHeight = 17.sp)
            }
            OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink2, 15.dp)
        }
    }
    if (!open) return
    val canApply = status?.linked == true && status.creditAvailable && preview.needsConsent
    fun applyChange(disable: Boolean) {
        if (!interactive || busy || !client.current()) return
        busy = true
        problem = null
        scope.launch {
            try {
                if (disable) {
                    if (ManagedMedia.clear(app)) open = false else problem = MediaProblem.SAVE
                } else {
                    val verified = client.status()
                    if (!client.current() || lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
                    val fresh = mediaPreview(app, verified, draft)
                    onVerified(verified)
                    when {
                        !verified.linked || !verified.creditAvailable || !preview.sameSelectionAs(fresh) ->
                            problem = MediaProblem.CHANGED
                        ManagedMedia.configure(app, verified, preview.automatic) -> open = false
                        else -> problem = MediaProblem.SAVE
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                problem = if (disable) MediaProblem.SAVE else MediaProblem.VERIFY
            } finally {
                revision++
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) open = false },
        shape = RoundedCornerShape(22.dp), containerColor = palette.sheetBg,
        title = { Text(title, color = palette.ink, fontWeight = FontWeight.SemiBold, fontSize = 19.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                if (preview.options.isNotEmpty()) {
                    Text(solTr("手动配置优先。启用后仅自动配置的项目按下列美元单价计费，其他用途沿用原有服务。",
                        "Manual settings take priority. Automatic services are billed at the USD rates below. Other services stay unchanged."),
                        color = palette.ink2, fontSize = 13.sp, lineHeight = 18.sp)
                    preview.options.forEach { (slot, options) ->
                        MediaOfferRow(palette, preview.offered[slot] ?: options.first(), slot in preview.manual,
                            options, interactive) { id ->
                            draft = draft + (slot to id)
                            problem = null
                        }
                    }
                }
                val note = when {
                    problem == MediaProblem.CHANGED -> solTr("模型、单价或配置已变化，请重新核对。", "Models, rates or settings changed. Review again.")
                    problem == MediaProblem.VERIFY -> solTr("暂时无法核对价格，请重试。", "Could not verify rates. Try again.")
                    problem == MediaProblem.SAVE -> solTr("配置未保存，请刷新后重试。", "Could not save settings. Refresh and try again.")
                    status == null -> solTr("暂时无法获取媒体模型。", "Media offers are unavailable.")
                    preview.offered.isEmpty() -> solTr("暂无可用型号，沿用原有服务。", "No models available. Your current services are unchanged.")
                    !status.linked -> solTr("请先开通内置服务。", "Activate the service first.")
                    !status.creditAvailable -> solTr("暂无可用额度，请查看 Sub2 余额。", "No credit available. Check your Sub2 balance.")
                    preview.activeCount > 0 && !preview.needsConsent -> solTr("已启用自动配置。", "Automatic setup enabled.")
                    else -> null
                }
                if (note != null) Text(note, color = if (problem == null) palette.ink2 else palette.amber,
                    fontSize = 13.sp, lineHeight = 18.sp)
                if (preview.canDisable) {
                    OutlinedButton(onClick = { applyChange(true) }, enabled = interactive,
                        border = BorderStroke(.8.dp, palette.hairline), shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().testTag("managed-media-disable")) {
                        Text(solTr("停用媒体自动配置", "Disable automatic media"), color = palette.ink)
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.blue)
            }
        },
        confirmButton = {
            if (canApply) Button(onClick = { applyChange(false) }, enabled = interactive,
                modifier = Modifier.testTag("managed-media-confirm"),
                colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue)) {
                Text(if (preview.canDisable) solTr("确认更新", "Confirm changes")
                    else solTr("同意启用 ${preview.automatic.size} 项", "Enable ${preview.automatic.size}"))
            } else TextButton(onClick = { open = false }, enabled = !busy) { Text(solTr("关闭", "Close")) }
        },
        dismissButton = {
            if (canApply) TextButton(onClick = { open = false }, enabled = !busy) { Text(solTr("取消", "Cancel")) }
        },
    )
}

@Composable
private fun mediaLabel(slot: String): String = when (slot) {
    "image" -> solTr("生图", "Images")
    "video" -> solTr("视频", "Video")
    "transcription" -> solTr("语音识别", "Transcription")
    "speech" -> solTr("朗读", "Read aloud")
    else -> ""
}

@Composable
private fun mediaRate(model: ManagedMediaModel): String {
    if (!model.available) return solTr("暂不可用", "Unavailable")
    val unit = when (model.unit) {
        "image" -> solTr("张", "image")
        "second" -> solTr("秒", "second")
        "minute" -> solTr("分钟", "minute")
        "character" -> solTr("字符", "character")
        else -> return solTr("暂不可用", "Unavailable")
    }
    return "$${model.priceUsd} / $unit"
}

@Composable
private fun MediaOfferRow(
    palette: OrbitPalette, model: ManagedMediaModel, manual: Boolean,
    options: List<ManagedMediaModel>, enabled: Boolean, onPick: (String) -> Unit,
) {
    val icon = when (model.capability) {
        "image" -> OrbitIconKind.PHOTO
        "video" -> OrbitIconKind.PLAY
        "transcription" -> OrbitIconKind.MIC
        else -> OrbitIconKind.SPEAKER
    }
    Row(Modifier.fillMaxWidth().testTag("managed-media-${model.capability}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = RoundedCornerShape(11.dp), color = palette.blueContainer) {
            Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                OrbitIcon(icon, palette.onBlueContainer, 17.dp)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(mediaLabel(model.capability), color = palette.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (manual) Text(solTr("使用手动配置", "Using manual settings"), color = palette.ink2, fontSize = 12.sp)
            else {
                Text(model.displayName, color = palette.ink2, fontSize = 12.sp, lineHeight = 16.sp)
                Text(mediaRate(model), color = if (model.available) palette.blue else palette.ink3,
                    fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
            }
        }
        if (options.size > 1 || manual) {
            var expanded by remember(model.capability, enabled) { mutableStateOf(false) }
            Box {
                TextButton(onClick = { expanded = true }, enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier.testTag("managed-media-choices-${model.capability}")) {
                    val count = options.size
                    Text(solTr("$count 款", "$count models"), color = palette.blue, fontSize = 13.sp)
                    OrbitIcon(OrbitIconKind.CHEVRON_DOWN, palette.blue, 13.dp)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
                    modifier = Modifier.widthIn(max = 280.dp).heightIn(max = 320.dp)) {
                    options.forEach { option ->
                        val selectable = !manual && option.available && enabled
                        val selected = selectable && model.id == option.id
                        DropdownMenuItem(
                            enabled = selectable, onClick = { expanded = false; onPick(option.id) },
                            modifier = Modifier.testTag("managed-media-model-${model.capability}-${option.id}"),
                            text = {
                                Column {
                                    Text(option.displayName, color = if (selectable) palette.ink else palette.ink2,
                                        fontSize = 14.sp, lineHeight = 19.sp)
                                    Text(mediaRate(option), color = if (selectable) palette.blue else palette.ink2,
                                        fontSize = 12.sp, lineHeight = 17.sp)
                                }
                            },
                            trailingIcon = { if (selected) OrbitIcon(OrbitIconKind.CHECK, palette.blue, 15.dp) },
                        )
                    }
                }
            }
        }
    }
}
