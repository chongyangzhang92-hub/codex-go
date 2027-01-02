// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolTrialGatewayClient.TrialState
import ai.sol.next.i18n.solTr
import ai.sol.next.local.DownloadPhase
import ai.sol.next.local.LocalModel
import ai.sol.next.local.LocalModelAccess
import ai.sol.next.local.LocalModelDownloads
import ai.sol.next.local.LocalModelTransfer
import ai.sol.next.local.LocalRemoval
import ai.sol.next.local.ModelDownloadState
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.ui.theme.SolType
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// A custom provider may already have a matching imported ID. It keeps its normal
// editor and sharing actions unless the address is also the reserved local route.
internal fun localModelForProfile(id: String?, baseUrl: String?) =
    LocalModel.entries.firstOrNull { it.profileId == id && it.baseUrl == baseUrl }

internal sealed interface LocalRemovalTarget {
    data class Device(val model: LocalModel) : LocalRemovalTarget
    data object Provider : LocalRemovalTarget
    data object Trial : LocalRemovalTarget
}

// A blank chat slot can still resolve to a saved provider. Follow the same
// priority as SolNextApp.resolvePrimaryRouteSnapshot without starting any calls.
internal fun localRemovalTarget(
    state: SolCcSwitchStore.CcSwitchState, model: LocalModel, trial: TrialState? = null,
): LocalRemovalTarget? {
    if (state.activeChatProfileId != model.profileId) return null
    val next = SolCcSwitchStore.afterRemoval(state, model.profileId)
    val fallback = SolCcSwitchStore.resolveActiveModuleInState(next, "chat", mobileEdition = true)
    if (fallback != null) {
        val device = LocalModel.forEndpoint(fallback.baseUrl) ?: return LocalRemovalTarget.Provider
        return LocalRemovalTarget.Device(device)
    }
    if (trial == null || !trial.signedIn || trial.channelMode != "gateway" || trial.sessionToken.isBlank() ||
        trial.gatewayUrl.isBlank() || trial.shadowReviewPending) return null
    val remaining = trial.remainingYuan.toDoubleOrNull() ?: trial.totalRemainingYuan.toDoubleOrNull() ?: 0.0
    return LocalRemovalTarget.Trial.takeIf { remaining > 0.005 }
}

internal class LocalModelActions(
    val active: LocalModel?,
    val registered: Set<LocalModel>,
    val ready: Set<LocalModel>,
    val importFile: (LocalModel) -> Unit,
    val working: LocalModel?,
    val deleting: Boolean,
    val activate: (LocalModel) -> Unit,
    val remove: (LocalRemoval) -> Unit,
)

// Keep activation and removal scoped to the sheet. Scrolling a row off screen must
// neither cancel a change nor allow a second change from the profile or task list.
@Composable
internal fun rememberLocalModelActions(
    app: SolNextApp, externalChat: Boolean, onToast: (String) -> Unit,
    onActivated: ((String) -> Unit)? = null,
): LocalModelActions {
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf<LocalModel?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val config by app.ccSwitch.state.collectAsState()
    val registered = remember(config.profiles) { config.profiles.mapNotNull { localModelForProfile(it.id, it.baseUrl) }.toSet() }
    val supported = remember(app) { LocalModel.entries.filter { it.compatible(app) } }
    val downloads = LocalModelDownloads.state.collectAsState()
    // Byte counts can change several times a second. Keep them out of the full settings sheet.
    val ready by remember(supported, downloads) {
        derivedStateOf { supported.filter { downloads.value[it]?.phase == DownloadPhase.READY }.toSet() }
    }
    val active = remember(app, config, externalChat, working) {
        if (externalChat) null else LocalModel.entries.firstOrNull { LocalModelAccess.isActive(app, it) }
    }
    LaunchedEffect(app) { LocalModelDownloads.restore(app) }

    var picking by rememberSaveable { mutableStateOf<String?>(null) }
    val pickerFailed = solTr("无法打开文件选择器，请稍后重试。", "Couldn’t open the file picker. Try again.")
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = LocalModel.entries.firstOrNull { it.id == picking }
        picking = null
        if (uri != null && target != null) LocalModelDownloads.importFile(app, target, uri)
    }
    fun importFile(model: LocalModel) {
        if (picking != null || working != null) return
        picking = model.id
        try {
            picker.launch(arrayOf("*/*"))
        } catch (_: RuntimeException) {
            picking = null
            onToast(pickerFailed)
        }
    }

    val activated = solTr("已用于对话", "Now using for chat")
    val removed = solTr("已从手机移除", "Removed from this device")
    val activationFailed = solTr("未能启用，请检查模型文件和可用内存。", "Couldn’t activate. Check the download and available memory.")
    val removalFailed = solTr("未能移除，请稍后再试。", "Couldn’t remove this model. Try again.")
    fun change(model: LocalModel, removal: LocalRemoval? = null) {
        if (working != null) return
        val remove = removal != null
        working = model
        deleting = remove
        scope.launch {
            try {
                val result = if (removal != null) LocalModelAccess.remove(app, removal) else LocalModelAccess.activate(app, model)
                val message = if (result.isSuccess) {
                    if (remove) removed else activated
                } else result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                    ?: if (remove) removalFailed else activationFailed
                val notice = "${model.displayName} · $message"
                if (!remove && result.isSuccess && onActivated != null) onActivated(notice) else onToast(notice)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                onToast(if (remove) removalFailed else activationFailed)
            } finally {
                working = null
            }
        }
    }
    return LocalModelActions(active, registered, ready, ::importFile, working, deleting,
        activate = { change(it) }, remove = { change(it.model, it) })
}

private val detail = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp)
private val title = SolType.Body.copy(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
private val available = ModelDownloadState(DownloadPhase.AVAILABLE)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalModelsPanel(app: SolNextApp, palette: OrbitPalette, actions: LocalModelActions) {
    val states by LocalModelDownloads.state.collectAsState()
    var expanded by rememberSaveable { mutableStateOf(true) }
    val models = remember(app) { LocalModel.entries.sortedByDescending { it.recommended(app) } }
    val task = actions.working ?: models.firstOrNull { states[it]?.activeTransfer == true }
        ?: models.firstOrNull { states[it]?.queued == true }
        ?: models.firstOrNull { states[it]?.phase == DownloadPhase.ERROR }
        ?: models.firstOrNull { states[it]?.phase == DownloadPhase.PAUSED }
        ?: actions.active ?: models.firstOrNull { states[it]?.phase == DownloadPhase.READY }
    val supported = remember(app) { models.any { it.compatible(app) } }
    val summary = when {
        task != null -> "${task.displayName} · " + phaseText(task, states[task] ?: available, actions)
        supported -> solTr("下载 Google Gemma 4，在手机上运行", "Download Google Gemma 4 to run on this device")
        else -> solTr("这台设备暂不支持 Gemma 4", "Gemma 4 isn’t supported on this device")
    }
    val toggle = if (expanded) solTr("收起", "Collapse") else solTr("展开", "Expand")
    val expansion = if (expanded) solTr("已展开", "Expanded") else solTr("已收起", "Collapsed")
    Surface(
        color = palette.surface, border = BorderStroke(0.8.dp, palette.hairline),
        shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().testTag("local-models-entry")
                    .semantics { stateDescription = expansion }
                    .clickable(role = Role.Button, onClickLabel = toggle) { expanded = !expanded }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(shape = RoundedCornerShape(13.dp), color = palette.blueContainer) {
                    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                        OrbitIcon(OrbitIconKind.VIRTUAL_PHONE, palette.onBlueContainer, 22.dp)
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(solTr("手机本地部署模型", "On-device models"), color = palette.ink, style = title)
                        Surface(shape = RoundedCornerShape(7.dp), color = palette.amberSoft) {
                            Text(solTr("实验性", "Experimental"), color = palette.ink, style = detail,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp))
                        }
                    }
                    if (!expanded) Text(summary, color = palette.ink2, style = detail)
                }
                OrbitIcon(if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN, palette.ink2, 17.dp)
            }
            if (expanded) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LocalModelIntro(palette)
                LocalSpeedReference(app, palette, actions.ready) {
                    models.forEach { model ->
                        HorizontalDivider(color = palette.hairline)
                        LocalModelRow(app, palette, model, states[model] ?: available, actions)
                    }
                    if (supported) Text(
                        solTr("下载自动择快，支持续传和导入 .litertlm 文件。点「用于对话」切换模型。点输入框旁的模型名，可调思考强度。默认关闭，思考越久，首字等待可能越长。",
                            "Downloads choose a fast route and can resume. You can also import a .litertlm file. Tap “Use for chat” to switch models. Tap the model name by the message box to adjust thinking. It starts off. More thinking can delay the first word."),
                        style = detail, color = palette.ink2,
                    )
                }
            }
        }
    }
}

@Composable
private fun phaseText(model: LocalModel, state: ModelDownloadState, actions: LocalModelActions): String {
    if (actions.working == model) return if (actions.deleting) solTr("正在移除…", "Removing…") else solTr("正在启用…", "Activating…")
    val percent = state.percent(model.bytes).toString() + "%"
    if (state.queued) return solTr("排队中", "Queued")
    if (state.waitingForNetwork) return solTr("等待网络，恢复后自动继续", "Waiting for network. Will resume automatically.")
    if (state.comparingBytes != null) return solTr("正在比对已有文件", "Checking saved data") + " · " + percent
    return when (state.phase) {
        DownloadPhase.DOWNLOADING -> {
            val label = if (LocalModelDownloads.isImporting(model)) solTr("导入中", "Importing") else solTr("下载中", "Downloading")
            "$label · $percent"
        }
        DownloadPhase.PAUSED -> solTr("已暂停", "Paused") + " · " + percent
        DownloadPhase.VERIFYING -> solTr("正在校验文件…", "Verifying file…")
        DownloadPhase.ERROR -> solTr("需要重试", "Retry needed")
        DownloadPhase.READY -> if (actions.active == model) solTr("当前对话", "Current chat model") else solTr("已下载", "Downloaded")
        DownloadPhase.AVAILABLE -> solTr("可下载", "Available")
    }
}

@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LocalModelRow(
    app: SolNextApp, palette: OrbitPalette, model: LocalModel, state: ModelDownloadState, actions: LocalModelActions,
) {
    val compatible = remember(app, model) { model.compatible(app) }
    val recommended = remember(app, model) { model.recommended(app) }
    val size = remember(app, model) { Formatter.formatFileSize(app, model.bytes) }
    val variant = if (model.acceptsPhoto) solTr("文字与单图", "Text + one image") else solTr("轻量文字版", "Text only")
    val memory = solTr("至少 ${model.minRamGb} GB 运存", "${model.minRamGb} GB RAM minimum")
    val active = actions.active == model
    val phase = state.phase
    val status = phaseText(model, state, actions)
    val pending = actions.working == model
    val installed = model in actions.registered
    val enabled = actions.working == null
    val config = app.ccSwitch.state.collectAsState().value
    val trial = if (active) app.trialGateway.state.collectAsState().value else null
    val removal = remember(model, config, active, trial) { LocalRemoval(model, config, active, trial) }
    val replacement = remember(removal) { if (active) localRemovalTarget(config, model, trial) else null }
    var confirming by remember(removal, phase, installed) { mutableStateOf(false) }
    val row = remember(model) { BringIntoViewRequester() }
    LaunchedEffect(confirming) { if (confirming) row.bringIntoView() }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(row).testTag("local-model-${model.name}"),
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(model.displayName, style = title, color = palette.ink, modifier = Modifier.semantics { heading() })
            val badge = when {
                !compatible -> solTr("设备不支持", "Not compatible")
                phase == DownloadPhase.READY && !pending -> status
                recommended -> solTr("适合本机", "Recommended")
                else -> null
            }
            if (badge != null) Surface(shape = RoundedCornerShape(8.dp), color = palette.blueContainer,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(badge, style = detail.copy(fontWeight = FontWeight.Medium), color = palette.onBlueContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
            }
        }
        Text("$variant · $size · $memory", style = detail, color = palette.ink2)
        when {
            pending || phase == DownloadPhase.VERIFYING -> {
                Text(status, color = palette.ink, style = detail, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.blue, trackColor = palette.border)
            }
            phase == DownloadPhase.DOWNLOADING || phase == DownloadPhase.PAUSED ||
                (phase == DownloadPhase.ERROR && state.bytes > 0L) -> {
                val bytes = state.bytes.coerceIn(0, model.bytes)
                Text("$status · ${Formatter.formatFileSize(app, bytes)} / $size", color = palette.ink, style = detail)
                LinearProgressIndicator(progress = { state.fraction(model.bytes) }, modifier = Modifier.fillMaxWidth(),
                    color = palette.blue, trackColor = palette.border)
                state.routeLine(LocalModelDownloads.isImporting(model))?.let { line ->
                    Text(line, color = palette.ink2, style = detail,
                        modifier = Modifier.testTag("local-model-source-${model.name}"))
                }
            }
        }
        if (!pending && phase == DownloadPhase.ERROR) {
            Text(downloadError(state.error), color = palette.red, style = detail,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (pending) return@Column
        if (confirming) {
            val name = model.displayName
            val question = when {
                replacement == LocalRemovalTarget.Provider -> solTr(
                    "删除 $name 后，对话将改用已保存的外部配置。下次发送消息时，消息和相关对话内容可能通过网络发送。",
                    "Deleting $name switches chat to a saved provider. Your next message and relevant chat history may be sent online.",
                )
                replacement == LocalRemovalTarget.Trial -> solTr(
                    "删除 $name 后，对话将改用试用网关。下次发送消息时，消息和相关对话内容可能通过网络发送。",
                    "Deleting $name switches chat to the trial gateway. Your next message and relevant chat history may be sent online.",
                )
                replacement is LocalRemovalTarget.Device -> solTr(
                    "删除 $name 后，将保留历史对话，改用本机的 ${replacement.model.displayName}。",
                    "Deleting $name keeps your history and switches chat to ${replacement.model.displayName} on this device.",
                )
                active -> solTr("$name 正在用于对话。确认删除模型文件和关联配置？", "$name is your chat model. Delete its files and profile?")
                phase == DownloadPhase.PAUSED && !installed -> solTr("删除 $name 已下载的部分文件？", "Delete the partial download for $name?")
                installed -> solTr("删除 $name 的文件和关联配置？其他模型会保留。", "Delete $name and its profile? Other models will stay.")
                else -> solTr("从手机删除 $name 的文件？", "Delete the $name files from this device?")
            }
            if (config.activeAgentProfileId == model.profileId && !active) {
                Text(solTr("该模型也用于智能体，删除后智能体将重新匹配模型，可能使用在线服务。",
                    "Agents use this model. After deletion, they may switch to an online service."),
                    style = detail, color = palette.ink)
            }
            Text(question, style = detail, color = palette.ink, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (confirming) {
                ModelAction(model, "cancel", solTr("取消", "Cancel"), palette, true, secondary = true) { confirming = false }
                val label = if (replacement != null) solTr("确认删除并切换", "Delete and switch") else solTr("确认删除", "Delete")
                ModelAction(model, "confirm", label, palette, enabled, destructive = true) {
                    confirming = false
                    actions.remove(removal)
                }
            } else {
                when {
                    phase == DownloadPhase.DOWNLOADING || phase == DownloadPhase.VERIFYING -> {
                        val stop = if (LocalModelDownloads.isImporting(model)) solTr("停止导入", "Stop import") else solTr("暂停", "Pause")
                        ModelAction(model, "pause", stop, palette, true, secondary = true) {
                            LocalModelDownloads.pause(app, model)
                        }
                    }
                    compatible && phase == DownloadPhase.READY && !active ->
                        ModelAction(model, "activate", solTr("用于对话", "Use for chat"), palette, enabled) { actions.activate(model) }
                    compatible && phase != DownloadPhase.READY -> {
                        val label = when {
                            state.error == LocalModelTransfer.PREFIX_CONFLICT -> solTr("换源重试", "Try another source")
                            phase == DownloadPhase.PAUSED || state.bytes > 0L -> solTr("继续下载", "Resume download")
                            phase == DownloadPhase.ERROR && state.error !in importErrors -> solTr("重试下载", "Retry download")
                            else -> solTr("下载模型", "Download model")
                        }
                        ModelAction(model, "download", label, palette, enabled) { LocalModelDownloads.start(app, model) }
                        ModelAction(model, "import", solTr("导入文件", "Import file"), palette, enabled, secondary = true) {
                            actions.importFile(model)
                        }
                    }
                }
                if (phase == DownloadPhase.READY || phase == DownloadPhase.PAUSED ||
                    phase == DownloadPhase.ERROR && (installed || state.bytes > 0 || state.error !in importErrors) ||
                    phase == DownloadPhase.AVAILABLE && installed) {
                    ModelAction(model, "remove", solTr("删除", "Remove"), palette, enabled, secondary = true) { confirming = true }
                }
            }
        }
    }
}

@Composable
private fun ModelAction(
    model: LocalModel, tag: String, label: String, palette: OrbitPalette, enabled: Boolean,
    secondary: Boolean = false, destructive: Boolean = false, onClick: () -> Unit,
) {
    val background = when {
        !enabled || secondary -> palette.surfaceHigh
        destructive -> palette.redSoft
        else -> palette.blue
    }
    val foreground = when {
        !enabled -> palette.ink3
        destructive -> palette.red
        secondary -> palette.ink
        else -> palette.onBlue
    }
    Button(
        onClick = onClick, enabled = enabled, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.heightIn(min = 48.dp).testTag("local-model-${model.name}-$tag"),
        colors = ButtonDefaults.buttonColors(background, foreground, background, foreground),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(label, style = detail.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
            modifier = Modifier.clearAndSetSemantics { contentDescription = "$label ${model.displayName}" })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalModelProfile(palette: OrbitPalette, model: LocalModel, actions: LocalModelActions) {
    val states by LocalModelDownloads.state.collectAsState()
    val state = states[model] ?: available
    val active = actions.active == model
    Surface(color = palette.surface, shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.8.dp, if (active) palette.blue else palette.hairline)) {
        FlowRow(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column {
                Text(model.displayName, style = title, color = palette.ink)
                Text(solTr("手机本地模型 · 实验性", "On-device · Experimental") + " · " + phaseText(model, state, actions),
                    style = detail, color = palette.ink2)
            }
            if (!active && model in actions.ready) {
                ModelAction(model, "select", solTr("用于对话", "Use for chat"), palette, actions.working == null) {
                    actions.activate(model)
                }
            }
        }
    }
}

private val importErrors = mapOf(
    "无法读取所选文件，请重新选择" to "Couldn’t read the file. Choose it again.",
    "请选择此模型对应的原版权重文件" to "Choose the original .litertlm file for this model.",
    "所选文件校验失败，请确认模型和文件版本" to "File verification failed. Check the model and file version.",
)

@Composable
private fun downloadError(error: String?): String {
    if (error != null) importErrors[error]?.let { return solTr(error, it) }
    val english = when (error) {
        LocalModelTransfer.PREFIX_CONFLICT -> "Saved data differs from the source. Retry with another source or remove the partial download and start again."
        "模型文件已损坏，请重新下载", "模型校验失败，请重新下载" -> "File verification failed. Download the model again."
        "手机存储空间不足，请清理空间后继续" -> "Free up storage on this device, then resume."
        "当前网络不可用或需要登录，请联网后继续" -> "Connect to the internet, then resume."
        "当前下载地址不可用，请稍后重试", "下载地址跳转过多，请稍后再试", "服务器返回的模型文件不符，请稍后重试" ->
            "Model unavailable. Try again later."
        "下载中断或链接已失效，请检查网络后继续" -> "Download interrupted. Check your connection, then retry."
        "无法写入模型文件，请检查手机存储空间" -> "Couldn’t save the file. Check device storage."
        "下载地址未获信任，请检查应用版本" -> "Download blocked. Check for an app update."
        "请在应用前台重新开始下载" -> "Keep the app open and retry the download."
        "删除模型失败，请重试" -> "Couldn’t delete this model. Try again."
        else -> return solTr("模型操作失败，请重试", "Couldn’t complete the model operation. Try again.")
    }
    return solTr(error, english)
}

internal fun canAssignLocalModel(model: LocalModel?, actions: LocalModelActions?, task: String): Boolean =
    model == null || (actions != null && model in actions.ready && (task == "chat" || task == "agent"))
