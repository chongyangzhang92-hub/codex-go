// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import android.app.ActivityManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

/** No shell input from the renderer, model, account, or downloaded extensions. */
internal enum class DeviceReading(val command: String, val zh: String, val en: String) {
    MEMORY("/system/bin/cat /proc/meminfo", "内存详情", "Memory details"),
    THERMAL("/system/bin/dumpsys thermalservice", "温控服务", "Thermal service"),
    BATTERY("/system/bin/dumpsys battery", "电池状态", "Battery status"),
}
internal object LocalAdmin {
    fun detect() = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su")
        .firstOrNull { File(it).let { file -> file.isFile && file.canExecute() } }

    suspend fun read(action: DeviceReading): String = withContext(Dispatchers.IO) {
        val su = checkNotNull(detect())
        val process = ProcessBuilder(su, "-c", "/system/bin/id -u && " + action.command)
            .redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            val output = async(Dispatchers.IO) {
                process.inputStream.bufferedReader().use { stream ->
                    val text = StringBuilder()
                    val buf = CharArray(1024)
                    while (text.length < 65536) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        text.append(buf, 0, n)
                    }
                    text.toString()
                }
            }
            val started = android.os.SystemClock.elapsedRealtime()
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                ensureActive()
                check(android.os.SystemClock.elapsedRealtime() - started < 20000)
            }
            val data = output.await()
            check(process.exitValue() == 0 && data.substringBefore('\n').trim() == "0")
            data.substringAfter('\n', "").trim().take(6000).also { check(it.isNotEmpty()) }
        } finally {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
        }
    }
}

@Composable
internal fun MobileSystemTools(
    app: SolNextApp, dark: Boolean, onDismiss: () -> Unit,
    onPermissions: () -> Unit, onDraft: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var detected by remember { mutableStateOf<Boolean?>(null) }
    var report by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<DeviceReading?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    val english = solTr("zh", "en") == "en"
    fun t(zh: String, en: String) = if (english) en else zh
    LaunchedEffect(tick) {
        val state = withContext(Dispatchers.IO) {
            val memory = ActivityManager.MemoryInfo()
            app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
            val power = app.getSystemService(PowerManager::class.java)
            val heat = power?.currentThermalStatus ?: -1
            val names = if (english) listOf("Normal","Light","Moderate","Severe","Critical","Emergency","Shutdown")
                else listOf("正常","轻微","中等","严重","临界","紧急","即将关机")
            val reportText = listOf(
                Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE,
                t("可用内存", "Available memory") + "  " + memory.availMem / 1048576 + " MiB",
                t("剩余空间", "Free storage") + "  " + app.filesDir.usableSpace / 1048576 + " MiB",
                t("系统温控", "Thermal status") + "  " + (names.getOrNull(heat) ?: "—"),
                t("省电模式", "Power saver") + "  " + if (power?.isPowerSaveMode == true) t("开启","On") else t("关闭","Off"),
            ).joinToString("\n")
            (LocalAdmin.detect() != null) to reportText
        }
        detected = state.first
        report = state.second
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(t("系统工具", "System tools"), style = MaterialTheme.typography.headlineSmall)
                        TextButton(onClick = onDismiss) { Text(t("完成","Done")) }
                    }
                    Card(Modifier.fillMaxWidth()) {
                        Text(report.ifEmpty { t("正在读取设备状态…", "Reading device status…") },
                            Modifier.padding(18.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                    Row {
                        TextButton(onClick = { tick++; detail = "" }, enabled = !busy) { Text(t("刷新","Refresh")) }
                        TextButton(onClick = onPermissions) { Text(t("权限与无线调试","Permissions & debugging")) }
                    }
                    Text(t("超级用户", "Superuser"), style = MaterialTheme.typography.titleLarge)
                    Text(when (detected) {
                        true -> t("发现 su。每次读取前都会显示命令。可在手机的 Root 管理器中撤销授权。",
                            "Found su. Review each command before use. Revoke access in your root manager.")
                        false -> t("未发现可用的 su。隐藏 Root 的设备可能无法识别。普通诊断仍可使用。",
                            "No accessible su found. Hidden root may go undetected. Standard diagnostics remain available.")
                        else -> t("正在检查…", "Checking…")
                    })
                    if (detected == true) DeviceReading.entries.forEach { item ->
                        OutlinedButton(onClick = { confirm = item }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(t(item.zh, item.en))
                        }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (detail.isNotEmpty()) Text(detail, fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall)
                    Text(t("结果只在本页显示。加入草稿后可编辑，发送后才交给 Codex。", "Results stay here until you add them to a draft. Review before sending."))
                    Button(onClick = { onDraft(listOf(report, detail).filter(String::isNotBlank).joinToString("\n")) },
                        enabled = report.isNotEmpty() && !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(t("加入 Codex 草稿", "Add to Codex draft"))
                    }
                }
            }
            confirm?.let { action ->
                AlertDialog(onDismissRequest = { confirm = null },
                    title = { Text(t("允许本次只读诊断？", "Allow this one read?")) },
                    text = { Text("su -c '/system/bin/id -u && " + action.command + "'") },
                    confirmButton = { TextButton(onClick = {
                        confirm = null
                        busy = true
                        scope.launch {
                            try { detail = LocalAdmin.read(action) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { detail = t("未获授权、命令不可用或已超时。", "Denied, unavailable, or timed out.") }
                            finally { busy = false }
                        }
                    }) { Text(t("允许一次","Allow once")) } },
                    dismissButton = { TextButton(onClick = { confirm = null }) { Text(t("取消","Cancel")) } })
            }
        }
    }
}
