// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.ui.theme.SolType
import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.local.LocalModel
import ai.sol.next.local.LocalModelSpeed
import ai.sol.next.local.LocalChatPrompt
import ai.sol.next.local.LocalInferenceClient
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import android.app.ActivityManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val copyStyle = SolType.Body.copy(fontSize = 14.sp, lineHeight = 21.sp)
private val finePrint = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp)
private val headingStyle = SolType.Body.copy(fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold)

@Composable
internal fun LocalModelIntro(palette: OrbitPalette) {
    Column(Modifier.fillMaxWidth().testTag("local-model-purpose"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(solTr(
            "愿每一句「再教我一遍」，都不必先看余额。",
            "No one should have to check their balance before asking to learn something again.",
        ), style = headingStyle, color = palette.ink)
        Text(solTr(
            "孩子想再问一个为什么，爸妈想把没听懂的地方再听一遍，你也许正想把第一个点子做出来。我们把模型带到手机上，希望每个人都能按自己的节奏，慢慢学，放心问。",
            "A child has one more question. A parent wants to go over a tricky step again. You have an idea you want to try. We brought models to your phone so everyone can learn at their own pace.",
        ), style = copyStyle, color = palette.ink2)
        Text(solTr(
            "本地推理不按 token 收费，模型可随时删除。功能仍在实验阶段，暂时无法发挥 Codex Go 的全部能力。复杂任务建议购买 Codex Go 内置模型服务，或接入自己的模型。",
            "Local inference has no per-token fees. You can delete the model at any time. This experimental feature cannot yet deliver all of Codex Go’s capabilities. For complex tasks, we recommend the paid built-in service or connecting your own model.",
        ), style = copyStyle, color = palette.ink)
    }
}

internal data class LocalCpuResult(val decode: Double, val firstSeconds: Double?)
internal data class LocalCpuReference(
    val device: String, val chip: String, val ramGb: Int?, val e4b: LocalCpuResult?, val e2b: LocalCpuResult?,
    val source: String, val url: String, val variants: List<Int> = emptyList(),
    val secondUrl: String? = null,
) {
    init {
        require((ramGb == null) == variants.isNotEmpty())
        require(variants.all { it > 0 })
    }
    val memoryLabel: String get() = (ramGb?.toString() ?: variants.joinToString(" / ")) + " GB"
}

// Published CPU observations. A null cell means unreported, never extrapolated from RAM or a GPU run.
internal val localCpuReferences = listOf(
    LocalCpuReference("Motorola Signature 27", "Snapdragon 8 Elite Extreme Gen 6", null,
        null, LocalCpuResult(26.9, .94), "Beebom · AI Edge Gallery",
        "https://gadgets.beebom.com/guides/snapdragon-8-elite-extreme-gen-6-benchmark-specs", listOf(12, 16)),
    LocalCpuReference("Galaxy S26 Ultra", "Snapdragon 8 Elite Gen 5", null,
        LocalCpuResult(18.0, 5.3), LocalCpuResult(47.0, 1.8), "Google LiteRT-LM",
        "https://developers.google.com/edge/litert-lm/models/gemma-4", listOf(12, 16)),
    LocalCpuReference("Galaxy S26 Ultra · 1 TB", "Snapdragon 8 Elite Gen 5", 16,
        LocalCpuResult(11.61, 9.387), LocalCpuResult(26.72, 2.969), "Box 2.0 · LiteRT-LM 0.10 · 256 → 256 · ×3",
        "https://github.com/jegly/Box/issues/16#issuecomment-4642699392"),
    LocalCpuReference("Pixel 10 Pro XL", "Tensor G5", 16,
        LocalCpuResult(4.79, 18.29), LocalCpuResult(16.72, 4.81), "Box · 256 → 256",
        "https://github.com/jegly/Box/issues/16#issuecomment-4389684495"),
    LocalCpuReference("Pixel 9 Pro XL", "Tensor G4", 16,
        LocalCpuResult(7.4, 15.89), null, "Box · GrapheneOS", "https://github.com/jegly/Box/issues/16#issuecomment-4419320414"),
    LocalCpuReference("Galaxy S24 Ultra", "Snapdragon 8 Gen 3", 12,
        null, LocalCpuResult(17.0, null), "LiteRT-LM · 1792 · #3012",
        "https://github.com/google-ai-edge/LiteRT-LM/issues/3012#issuecomment-5940521891"),
    LocalCpuReference("Galaxy Z Flip6", "Snapdragon 8 Gen 3", 12, null,
        LocalCpuResult(12.55, 2.115), "Gallery API · short",
        "https://github.com/albertosena/edge-galery-api"),
    LocalCpuReference("Galaxy M55s", "Snapdragon 7 Gen 1", 8, null,
        LocalCpuResult(7.0, 1.272), "NativeLM · CPU × 6 · short",
        "https://github.com/sagar-develop/litertlm-kmp/blob/main/BENCHMARKS.md"),
    LocalCpuReference("POCO F8 Ultra", "Snapdragon 8 Elite Gen 5", null, null,
        LocalCpuResult(28.18, 0.56), "Lexa · 64 → 256", "https://github.com/blyzai/lexa-edge-benchmarks", listOf(12, 16)),
    LocalCpuReference("Galaxy Tab A9+", "Snapdragon 695", 8, null,
        LocalCpuResult(8.35, 1.77), "Lexa · 64 → 256", "https://github.com/blyzai/lexa-edge-benchmarks"),
)

// Secondary results use different model formats and kernels. Do not use
// them for on-device predictions, matching hardware, or the main LiteRT table.
private const val QAI = "https://github.com/qualcomm/ai-hub-models/blob/v0.69.0/src/qai_hub_models/models/"
private const val AILIA = "https://docs.ailia.ai/en/llm/mtp-bench-v1.6.0.html"
internal val otherCpuReferences = listOf(
    LocalCpuReference("Galaxy S26", "Snapdragon 8 Elite Gen 5", 12,
        LocalCpuResult(13.12, null), LocalCpuResult(22.60, null), "Qualcomm GenieX · 4096",
        QAI + "gemma_4_e4b_it/perf.yaml", secondUrl = QAI + "gemma_4_e2b_it/perf.yaml"),
    LocalCpuReference("iQOO 13", "Snapdragon 8 Elite", 16, LocalCpuResult(14.0, null),
        LocalCpuResult(24.2, null), "llama.cpp · KV F16 · 2048 → 64", "https://habr.com/ru/articles/1126068/"),
    LocalCpuReference("Galaxy S25", "Snapdragon 8 Elite", 12,
        LocalCpuResult(11.24, null), LocalCpuResult(20.72, null), "Qualcomm GenieX · 4096",
        QAI + "gemma_4_e4b_it/perf.yaml", secondUrl = QAI + "gemma_4_e2b_it/perf.yaml"),
    LocalCpuReference("AQUOS R11", "Snapdragon 8s Gen 4", 12, LocalCpuResult(9.08, 1.43),
        LocalCpuResult(14.3, .73), "ailia · 1000 token · MTP off", AILIA),
    LocalCpuReference("Galaxy Tab S9 Ultra", "Snapdragon 8 Gen 2", 12, LocalCpuResult(9.2, null),
        LocalCpuResult(16.8, null), "llama.cpp · KV F16 · 2048 → 64", "https://habr.com/ru/articles/1126068/"),
    LocalCpuReference("Zenfone 9", "Snapdragon 8+ Gen 1", null, null, LocalCpuResult(9.19, null),
        "ailia · Q4_K_M · MTP off", "https://docs.ailia.ai/en/llm/benchmark.html", listOf(8, 16)),
)

// Keep the exact phone and workload in details. Show all measured
// decode speeds for equal hardware as a range; never invent missing data.
internal data class LocalChipResult(
    val chip: String, val ramGb: Int?, val label: String, val e4b: String?, val e2b: String?,
)
internal fun decodeRange(samples: List<LocalCpuResult>): String? {
    val values = samples.map { it.decode }.distinct().sorted()
    if (values.isEmpty()) return null
    if (values.size == 1) return localRate(values.first())
    return localRate(values.first()) + "–" + localRate(values.last())
}
internal val mainReferenceRows = localCpuReferences
    .sortedBy { if (it.chip.startsWith("Snapdragon")) 0 else 1 }
    .groupBy { Triple(it.chip, it.ramGb, it.variants) }
    .values.map { devices ->
        val first = devices.first()
        LocalChipResult(first.chip, first.ramGb, first.memoryLabel,
            decodeRange(devices.mapNotNull { it.e4b }), decodeRange(devices.mapNotNull { it.e2b }))
    }

internal fun localRate(number: Double?): String {
    if (number == null || number <= 0 || !number.isFinite()) return "—"
    if (number < 0.01) return "<0.01"
    return String.format(Locale.ROOT, "%.2f", number).trimEnd('0').trimEnd('.')
}

// Marketing RAM and the memory visible to the Android kernel may differ. AVD
// profiles and some ROMs can report the advertised RAM of a different variant.
internal fun reportedRam(advertised: Long, visible: Long, emulator: Boolean): Long {
    if (emulator || advertised <= 0L) return 0L
    if (visible > 0 && advertised !in (visible * 9 / 10)..(visible * 4 / 3)) return 0L
    return advertised
}

internal fun formatLocalRam(advertised: Long, visible: Long): String {
    if (advertised > 0L) {
        val gib = 1L shl 30
        return if (advertised % gib == 0L) (advertised / gib).toString() + " GiB"
        else localRate(advertised / 1_000_000_000.0) + " GB"
    }
    return if (visible > 0L) localRate(visible / 1_073_741_824.0) + " GiB" else "—"
}

internal fun localProcessor(soc: String, device: String, board: String): String {
    val raw = soc.trim().takeUnless { it.isBlank() || it.equals("unknown", true) }
    val fullCode = raw?.uppercase(Locale.ROOT)?.removePrefix("QUALCOMM ")
    val code = fullCode?.substringBefore('-')
    return when {
        code == "SM8475" -> "Snapdragon 8+ Gen 1"
        code == "SM8550" -> "Snapdragon 8 Gen 2"
        code == "SM8750" -> "Snapdragon 8 Elite"
        code == "SM8735" -> "Snapdragon 8s Gen 4"
        code == "SM7450" -> "Snapdragon 7 Gen 1"
        code == "SM8650" -> "Snapdragon 8 Gen 3"
        code == "SM8975" -> "Snapdragon 8 Elite Extreme Gen 6"
        code == "SM8950" -> "Snapdragon 8 Elite Gen 6"
        code == "SM8850" -> "Snapdragon 8 Elite Gen 5"
        fullCode == "SM6375-AC" || code == "SM6370" -> "Snapdragon 6s Gen 3"
        code == "SM6375" -> "Snapdragon 695"
        raw?.startsWith("Snapdragon", true) == true -> raw
        device == "Pixel 10 Pro XL" -> "Tensor G5"
        device == "Pixel 9 Pro XL" -> "Tensor G4"
        device.startsWith("SM-S928") -> "Snapdragon 8 Gen 3"
        device.startsWith("SM-S948") || device == "25102PCBEG" -> "Snapdragon 8 Elite Gen 5"
        else -> raw ?: board.trim().ifBlank { device }
    }
}

@Composable
private fun chipLabel(chip: String, memory: String, variants: Boolean): String =
    processor(chip) + " +\u00a0" + memory.replace(" / ", "/").replace(' ', '\u00a0') + if (variants) "*" else ""

@Composable
private fun processor(name: String): String {
    val prefix = "Snapdragon "
    return if (name.startsWith(prefix)) solTr("骁龙 ", prefix) + name.removePrefix(prefix) else name
}

internal data class LocalHardware(
    val chip: String, val marketed: Long, val visible: Long, val emulator: Boolean,
    val compatible: List<LocalModel>, val cores: Int,
) {
    fun matchingReference(): LocalChipResult? {
        if (emulator || marketed <= 0L || compatible.isEmpty()) return null
        return mainReferenceRows.firstOrNull { row ->
            val gb = row.ramGb
            gb != null && chip.equals(row.chip, ignoreCase = true) &&
                (marketed == gb * 1_000_000_000L || marketed == gb * (1L shl 30))
        }
    }
}

@Composable
private fun deviceHardware(app: SolNextApp): LocalHardware = remember(app) {
    val info = ActivityManager.MemoryInfo()
    val manager = app.getSystemService(ActivityManager::class.java)
    manager?.getMemoryInfo(info)
    val emu = Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"
    val advertised = if (Build.VERSION.SDK_INT >= 34) info.advertisedMem else 0L
    val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""
    val chip = if (emu) Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        else localProcessor(soc, Build.MODEL, Build.HARDWARE)
    val available = LocalModel.entries.filter {
        it.compatible(info.totalMem, manager?.isLowRamDevice != false, Build.SUPPORTED_64_BIT_ABIS.toList())
    }
    LocalHardware(chip, reportedRam(advertised, info.totalMem, emu), info.totalMem,
        emu, available, Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
}

@Composable
private fun hardwareName(hw: LocalHardware): String {
    val label = if (hw.emulator) solTr("模拟器 ", "Emulator ") + hw.chip else processor(hw.chip)
    return label + " + " + formatLocalRam(hw.marketed, hw.visible) +
        if (hw.marketed > 0) solTr(" 运存", " RAM") else solTr("（系统可见）", " (OS-visible)")
}

@Composable
private fun firstText(value: LocalModelSpeed): String? =
    value.firstTextSeconds?.let { solTr("首字等待 ", "First text ") + localRate(it) + solTr(" 秒", " s") }
        ?: value.ttftSeconds?.let { solTr("首 token ", "First token ") + localRate(it) + solTr(" 秒", " s") }

@Composable
private fun DeviceAdvice(hw: LocalHardware, palette: OrbitPalette, samples: Map<LocalModel, LocalModelSpeed>) {
    val pick = hw.compatible.firstOrNull()
    val recent = samples.values.maxByOrNull { it.timestampMillis }
    Column(Modifier.fillMaxWidth().testTag("local-device-advice"), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(hardwareName(hw), style = headingStyle, color = palette.ink, modifier = Modifier.semantics { heading() })
        val advice = when (pick) {
            LocalModel.E4B -> solTr("两款都适配。日常问答优先选 E2B，看图选 E4B。",
                "Both models fit. Try E2B for quick chats or E4B for images.")
            LocalModel.E2B -> solTr("建议用 E2B 做文字问答。当前运存不足以在这里启用 E4B。",
                "Try E2B for text. This device has too little RAM for E4B here.")
            null -> solTr("本机暂不适配，需要 64 位系统和至少 6 GB 运存。", "This requires a compatible 64-bit system with at least 6 GB of RAM.")
        }
        Text(advice, style = copyStyle, color = palette.ink)
        if (pick != null && recent == null) {
            val match = hw.matchingReference()
            if (match != null) {
                val rows = listOfNotNull(
                    match.e4b?.takeIf { LocalModel.E4B in hw.compatible }?.let { "E4B " + it },
                    match.e2b?.takeIf { LocalModel.E2B in hw.compatible }?.let { "E2B " + it },
                )
                if (rows.isNotEmpty()) Text(solTr("同配置公开参考  ", "Published for this chip and RAM  ") +
                    rows.joinToString("  ·  ") + " token/s", style = finePrint, color = palette.ink)
            }
            Text(solTr("第一次本地对话完成后，自动显示首字等待和生成速度。",
                "Your first completed local reply will show time to first text and output speed here."),
                style = finePrint, color = palette.ink2)
        } else if (recent != null) {
            Text(solTr("本机最近一次", "Last on device") + " · " + recent.model.name +
                if (recent.speedCheck) solTr(" · 独立测速", " · Speed check") else "",
                style = finePrint, color = palette.ink2)
            Text(listOfNotNull(firstText(recent), localRate(recent.decodeTokensPerSecond) + " token/s").joinToString("  ·  "),
                style = headingStyle, color = palette.blue)
            if (recent.shortSample) Text(solTr("回复较短，测速结果仅供参考。", "Short reply. Your speed may vary."),
                style = finePrint, color = palette.ink2)
        }
    }
}

@Composable
private fun SpeedRow(palette: OrbitPalette, caption: String, e4b: String, e2b: String, bold: Boolean = false) {
    val style = if (bold) finePrint.copy(fontWeight = FontWeight.SemiBold) else finePrint
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Text(caption, Modifier.weight(2.28f), style = style, color = if (bold) palette.ink else palette.ink2)
        Text(e4b, Modifier.weight(0.8f), textAlign = TextAlign.End, color = palette.ink, style = style)
        Text(e2b, Modifier.weight(1.13f), textAlign = TextAlign.End, color = palette.ink, style = style)
    }
}
@Composable
internal fun LocalSpeedReference(app: SolNextApp, palette: OrbitPalette, ready: Set<LocalModel>, controls: @Composable () -> Unit) {
    var details by rememberSaveable { mutableStateOf(false) }
    var samples by remember(ready) { mutableStateOf(emptyMap<LocalModel, LocalModelSpeed>()) }
    LaunchedEffect(app, details, ready) {
        samples = withContext(Dispatchers.IO) {
            ready.mapNotNull { m -> LocalModelSpeed.read(app, m)?.let { m to it } }.toMap()
        }
    }
    val hw = deviceHardware(app)
    val more = if (ready.isEmpty()) solTr("性能参考与测试说明", "Performance and test details")
        else solTr("本机测速与最近结果", "Check speed and see recent results")
    val sources = solTr("更多骁龙机型与测试来源", "More Snapdragon results and sources")
    Surface(color = palette.surfaceHigh, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().testTag("local-model-speed")
            .clickable(role = Role.Button, onClickLabel = more) { details = true }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DeviceAdvice(hw, palette, samples)
            Text(more + "  ›", style = copyStyle.copy(fontWeight = FontWeight.Medium), color = palette.blue)
        }
    }
    controls()
    Surface(color = palette.surfaceHigh, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().testTag("local-model-benchmarks")
            .clickable(role = Role.Button, onClickLabel = sources) { details = true }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(solTr("公开测试 · LiteRT CPU", "Published · LiteRT CPU") + "  ·  token/s",
                style = copyStyle.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
            SpeedRow(palette, solTr("处理器 + 运存", "Processor + RAM"), "E4B", "E2B", bold = true)
            for (ref in mainReferenceRows) {
                SpeedRow(palette, chipLabel(ref.chip, ref.label, ref.ramGb == null),
                    ref.e4b ?: "—", ref.e2b ?: "—")
            }
            Text(solTr("* 为可选运存，原测试未注明具体版本。— 表示暂无数据。区间来自不同机型，实速以本机为准。",
                "* RAM options, tested variant unspecified. — No data. Ranges span multiple phones. Check your own speed above."),
                color = palette.ink2, style = finePrint)
            Text(sources + "  ›", style = copyStyle.copy(fontWeight = FontWeight.Medium), color = palette.blue)
        }
    }
    if (details) SpeedDetails(app, palette, samples, ready, onResult = { result ->
        samples = samples + (result.model to result)
    }) { details = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedDetails(app: SolNextApp, palette: OrbitPalette, samples: Map<LocalModel, LocalModelSpeed>,
                         ready: Set<LocalModel>, onResult: (LocalModelSpeed) -> Unit, close: () -> Unit) {
    val uri = LocalUriHandler.current
    val cannotOpen = solTr("无法打开来源，请检查浏览器。", "Could not open the source. Check your browser.")
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 20.dp).testTag("local-speed-details"),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(solTr("本机生成速度", "On-device speed"), Modifier.weight(1f).semantics { heading() },
                    style = headingStyle, color = palette.ink)
                TextButton(onClick = close) { Text(solTr("完成", "Done"), color = palette.blue) }
            }
            val hw = deviceHardware(app)
            Text(hardwareName(hw) + " · " + Build.MODEL,
                style = copyStyle, color = palette.ink2)
            if (hw.compatible.isNotEmpty()) {
                Text(hw.compatible.joinToString("  ·  ") {
                    it.name + " " + (it.contextTokens(hw.visible) / 1024).toString() + "K"
                } + solTr(" 上下文  ·  最多 ", " context  ·  up to ") + hw.cores + solTr(" 个 CPU 线程", " CPU threads"),
                    style = finePrint, color = palette.ink2)
            }
            if (samples.isEmpty() && hw.compatible.isNotEmpty()) Text(
                solTr("用本地模型完成一次对话后，这里会显示最近一次有效测量。建议让它写一段稍长的文字。", "Complete a local reply to see the latest valid measurement here. A longer reply gives a better sample."),
                style = copyStyle, color = palette.ink2)
            for (sample in samples.values.sortedByDescending { it.timestampMillis }) LastMeasurement(sample, palette)
            LocalSpeedCheck(app, palette, ready, onResult)
            Text(solTr(
                "生成速度只统计模型输出。首字用时从本机推理进程接到任务算起，可能包含模型加载和看图。工具执行和排队另计。测速仅保存在手机上，不记录对话内容。",
                "Speed measures decoding. Time to first text starts when the on-device worker takes the request and may include loading and image processing. Queue and tool time are separate. Measurements stay on this phone and contain no chat text.",
            ), style = finePrint, color = palette.ink2)
            HorizontalDivider(color = palette.hairline)
            Text(solTr("公开测试 · CPU", "Published CPU tests"), Modifier.semantics { heading() }, style = headingStyle, color = palette.ink)
            Text(solTr(
                "以下是 Google 和社区公布的结果，未在这些真机上运行 Codex Go。不同版本、输入长度、温度和后台负载都会影响结果。点机型查看原文。",
                "These Google and community measurements were made outside Codex Go. Versions, input length, heat and background load all matter. Tap a device for the source.",
            ), style = finePrint, color = palette.ink2)
            val link = solTr("查看原始测试", "Open original test")
            fun open(url: String) {
                try { uri.openUri(url) }
                catch (_: IllegalArgumentException) { Toast.makeText(app, cannotOpen, Toast.LENGTH_SHORT).show() }
            }
            Text(solTr("其他引擎 · 骁龙 CPU · token/s", "Other runtimes · Snapdragon CPU · token/s"),
                style = headingStyle, color = palette.ink)
            Text(solTr("下表使用 llama.cpp 等其他运行方式，供选机参考。Codex Go 使用 LiteRT，实际表现请看本机测速。",
                "These tests used other runtimes such as llama.cpp. Check this phone above for its LiteRT speed."),
                style = finePrint, color = palette.ink2)
            SpeedRow(palette, solTr("处理器 + 运存", "Processor + RAM"), "E4B", "E2B", true)
            for (row in otherCpuReferences) {
                Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = link) { open(row.url) }
                    .padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SpeedRow(palette, chipLabel(row.chip, row.memoryLabel, row.ramGb == null),
                        localRate(row.e4b?.decode), localRate(row.e2b?.decode))
                    Text(row.device + " · " + row.source + " ↗", style = finePrint, color = palette.ink2)
                    row.secondUrl?.let { url ->
                        Text(solTr("查看 E2B 数据", "View E2B result") + " ↗", style = finePrint, color = palette.blue,
                            modifier = Modifier.clickable(role = Role.Button) { open(url) }.padding(vertical = 8.dp))
                    }
                }
            }
            Text(solTr("* 为可选运存，原测试未注明具体版本。", "* RAM options, tested variant unspecified."),
                style = finePrint, color = palette.ink2)
            HorizontalDivider(color = palette.hairline)
            Text(solTr("LiteRT · 机型和来源", "LiteRT · Devices and sources"), style = headingStyle, color = palette.ink)
            for (ref in localCpuReferences) {
                Surface(color = palette.surfaceHigh, shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = link) {
                        open(ref.url)
                    }) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        val ram = ref.memoryLabel + if (ref.ramGb == null) solTr(" 可选", " variants") else ""
                        Text(processor(ref.chip) + " + " + ram, style = headingStyle, color = palette.ink)
                        Text(ref.device + if (ref.ramGb == null)
                            solTr(" · 原测试未注明具体版本", " · Tested RAM variant not specified") else "",
                            style = finePrint, color = palette.ink2)
                        for ((label, result) in listOf("E4B" to ref.e4b, "E2B" to ref.e2b)) {
                            if (result == null) continue
                            val first = result.firstSeconds?.let { solTr("  ·  首 token ", "  ·  First token ") + localRate(it) + " s" }.orEmpty()
                            Text(label + "  ·  " + localRate(result.decode) + " token/s" + first,
                                color = palette.ink, style = copyStyle)
                        }
                        if (ref.device == "Galaxy Z Flip6") {
                            Text(solTr("短提示测得 12.55，长提示测得 7.69 token/s。", "12.55 with a short prompt, 7.69 token/s with a long prompt."),
                                style = finePrint, color = palette.ink2)
                        }
                        Text(ref.source + "  ↗", style = finePrint, color = palette.blue)
                    }
                }
            }
        }
    }
}

@Composable
private fun LastMeasurement(value: LocalModelSpeed, palette: OrbitPalette) {
    val t = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value.timestampMillis))
    val start = if (value.coldStart) solTr("冷启动", "Cold start") else solTr("已加载", "Warm")
    val kind = listOfNotNull(
        if (value.speedCheck) solTr("独立测速", "Speed check") else null,
        if (value.hasImage) solTr("图片", "Image") else null,
        if (value.hasTools) solTr("工具", "Tools") else null,
    ).joinToString(" · ").ifBlank { solTr("文字", "Text") }
    val first = value.firstTextSeconds?.let { solTr("首字", "First text") + " " + localRate(it) + " s" }
        ?: value.ttftSeconds?.let { solTr("首 token", "First token") + " " + localRate(it) + " s" }
    Surface(color = palette.blueContainer, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(value.model.displayName + " · " + start + " · " + kind, color = palette.onBlueContainer, style = copyStyle)
            Text(listOfNotNull(localRate(value.decodeTokensPerSecond) + " token/s", first).joinToString("   ·   "),
                color = palette.onBlueContainer, style = headingStyle)
            Text(solTr("输入", "Input") + " " + value.prefillTokens + " · " + solTr("输出", "Output") +
                " " + value.decodeTokens + " token · CPU × " + value.threads,
                color = palette.onBlueContainer, style = finePrint)
            if (value.thoughtLimit > 0) {
                Text(solTr("思考上限 ", "Thinking limit ") + value.thoughtLimit + " token" +
                    if (value.receivedThought) solTr(" · 输出统计含思考", " · Output includes reasoning") else "",
                    style = finePrint, color = palette.onBlueContainer)
            }
            Text(t + if (value.shortSample) solTr(" · 短样本，仅供参考", " · Short sample") else "",
                color = palette.onBlueContainer, style = finePrint)
        }
    }
}

@Composable
private fun LocalSpeedCheck(
    app: SolNextApp, palette: OrbitPalette, ready: Set<LocalModel>, onResult: (LocalModelSpeed) -> Unit,
) {
    if (ready.isEmpty()) return
    var running by remember { mutableStateOf<LocalModel?>(null) }
    var message by remember { mutableStateOf("") }
    val generic = solTr("本次测速未完成，请稍后再试。", "Speed check interrupted. Try again later.")
    val low = solTr("可用运存不足，请先关闭其他应用。", "Close other apps to free memory first.")
    val busy = solTr("请等待当前回复完成。", "Wait for the current reply to finish.")
    val complete = solTr("测速完成", "Measured")
    val stopped = solTr("已停止测速。", "Speed check stopped.")
    val model = running
    if (model != null) LaunchedEffect(model) {
        try {
            val measured = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                check(model.artifact(app).installed())
                LocalInferenceClient.open(app, model, LocalChatPrompt.speedCheck(), cancelled = { !job.isActive }).use {
                    val bytes = it.readByteArray()
                    requireNotNull(LocalModelSpeed.decode(bytes, model)).also { result ->
                        check(result.speedCheck && !result.shortSample)
                    }
                }
            }
            if (running != model) return@LaunchedEffect
            onResult(measured)
            message = complete + " · " + model.name + "  " + localRate(measured.decodeTokensPerSecond) + " token/s"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (running == model) message = when (e) {
                is LocalInferenceClient.LowMemory -> low
                is LocalInferenceClient.Busy -> busy
                else -> generic
            }
        } finally {
            if (currentCoroutineContext().isActive && running == model) running = null
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(solTr("也可用固定短文单独测速。最多生成 64 个 token，关闭思考，不读聊天记录，不切换当前模型。",
            "You can test with a fixed prompt, up to 64 tokens and thinking off. No chat history is read or active model changed."),
            style = finePrint, color = palette.ink2)
        if (running == null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (m in ready) OutlinedButton(onClick = { message = ""; running = m },
                    modifier = Modifier.weight(1f).testTag("local-speed-run-" + m.name)) {
                    Text(solTr("测一下 ", "Test ") + m.name, color = palette.ink)
                }
            }
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.blue, trackColor = palette.hairline)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(solTr("正在本机测速…", "Testing locally…"), Modifier.weight(1f), style = copyStyle, color = palette.ink)
                TextButton(onClick = { running = null; message = stopped }) { Text(solTr("停止", "Stop"), color = palette.blue) }
            }
        }
        if (message.isNotEmpty()) Text(message, color = palette.ink, style = copyStyle,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
