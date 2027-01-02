/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Started from an explicit user tap. No boot receiver, scheduled retries or sticky restarts. */
class LocalModelDownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val observer = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = linkedMapOf<Long, LocalModel>()
    private val openApp by lazy {
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE)
        }
    }
    private var lastStart = 0
    private var closed = false

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        observer.launch {
            LocalModelDownloads.state.collect { refresh() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val model = LocalModel.entries.firstOrNull { it.name == intent?.getStringExtra(MODEL) }
        val token = intent?.getLongExtra(TOKEN, -1L) ?: -1L
        if (intent?.action == PAUSE) {
            if (model != null) LocalModelDownloads.pause(this, model, token)
            stopIfIdle()
            return START_NOT_STICKY
        }
        try {
            val channel = NotificationChannel(CHANNEL, "Gemma 4", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
            // minSdk 29 supports the typed foreground-service overload.
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: RuntimeException) {
            if (model != null) LocalModelDownloads.denied(model, token)
            stopIfIdle()
            return START_NOT_STICKY
        }
        if (model != null && token !in requests && LocalModelDownloads.claim(this, model, token) {
                main.post {
                    if (!closed) {
                        requests.remove(token)
                        stopIfIdle()
                    }
                }
            }
        ) {
            requests[token] = model
        }
        stopIfIdle()
        return START_NOT_STICKY
    }

    private fun stopIfIdle() {
        if (requests.isEmpty()) {
            if (stopSelfResult(lastStart)) stopForeground(STOP_FOREGROUND_REMOVE)
        } else refresh()
    }

    private fun refresh() {
        if (closed || requests.isEmpty()) return
        // Android 13+ can hide notifications if the user declines permission.
        // The system's foreground task controls and the in-app pause remain usable.
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            if (manager.areNotificationsEnabled()) manager.notify(NOTIFICATION_ID, notification())
        } catch (_: SecurityException) {
            // The user can revoke notification access during a transfer.
        }
    }

    private fun notification(): Notification {
        val zh = resources.configuration.locales[0].language == "zh"
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentTitle(if (zh) "Gemma 4 · 准备模型" else "Gemma 4 · Preparing model")
            .setProgress(100, 0, true)
        openApp?.let { builder.setContentIntent(it) }
        // Dispatchers.IO may acquire the transfer mutex in a different order than
        // startService. A paused or superseded token must not own the notification.
        val first = requests.entries.firstOrNull { LocalModelDownloads.transferring(it.value, it.key) }
            ?: return builder.build()
        val model = first.value
        val state = LocalModelDownloads.state.value.getValue(model)
        val verifying = state.phase == DownloadPhase.VERIFYING
        val importing = LocalModelDownloads.isImporting(model)
        val percent = state.percent(model.bytes)
        val status = when {
            state.waitingForNetwork && zh -> "等待网络，恢复后自动继续 · $percent%"
            state.waitingForNetwork -> "Waiting for network · $percent%"
            state.comparingBytes != null && zh -> "正在比对已有文件 · $percent%"
            state.comparingBytes != null -> "Checking saved data · $percent%"
            verifying && zh -> "正在校验模型"
            verifying -> "Verifying model"
            importing && zh -> "正在导入 · $percent%"
            importing -> "Importing · $percent%"
            zh -> "正在下载 · $percent%"
            else -> "Downloading · $percent%"
        }
        val pause = intent(this, model, first.key).setAction(PAUSE)
        val action = PendingIntent.getService(
            this, first.key.toInt(), pause, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val label = when {
            importing && zh -> "停止导入"
            importing -> "Stop import"
            zh -> "暂停"
            else -> "Pause"
        }
        return builder.setContentTitle(model.displayName)
            .setContentText(status)
            .setProgress(100, percent, verifying)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), label, action).build())
            .build()
    }

    private fun pauseAll() {
        for ((token, model) in requests) LocalModelDownloads.pause(this, model, token)
        requests.clear()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        pauseAll()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        closed = true
        observer.cancel()
        pauseAll()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "codex_go_local_models"
        private const val NOTIFICATION_ID = 49132
        private const val MODEL = "local.model"
        private const val TOKEN = "local.token"
        private const val PAUSE = "ai.sol.next.local.PAUSE"

        fun intent(context: Context, model: LocalModel, token: Long) =
            Intent(context, LocalModelDownloadService::class.java)
                .putExtra(MODEL, model.name)
                .putExtra(TOKEN, token)
    }
}
