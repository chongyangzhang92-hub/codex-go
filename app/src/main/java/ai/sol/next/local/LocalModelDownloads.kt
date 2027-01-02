/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import android.content.Context
import android.content.ContentResolver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.CancellationSignal
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object LocalModelDownloads {
    private enum class Action { RESTORE, DOWNLOAD, PAUSE, DELETE }
    private class Work(val model: LocalModel, val token: Long, val action: Action, val uri: Uri?) {
        var job: Job? = null
        var transfer: LocalModelTransfer? = null
        val signal = if (uri != null && action == Action.DOWNLOAD) CancellationSignal() else null
        val deletion = if (action == Action.DELETE) CompletableDeferred<Boolean>() else null

        fun cancel() {
            job?.cancel()
            // Flag the transfer immediately, but a document provider can block
            // during close or binder cancellation. Never wait for it on the UI.
            transfer?.cancel { close -> scope.launch { close() } }
            signal?.let { scope.launch { runCatching { it.cancel() } } }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(LocalModel.entries.associateWith { ModelDownloadState(DownloadPhase.AVAILABLE) })
    val state: StateFlow<Map<LocalModel, ModelDownloadState>> = mutable.asStateFlow()

    // One network transfer at a time avoids double-counting the same free space.
    // Per-model locks also serialize a late stream close with pause, delete and resume.
    private val network = Mutex()
    private val storage = LocalModel.entries.associateWith { Mutex() }
    private val seen = mutableSetOf<LocalModel>()
    private val current = mutableMapOf<LocalModel, Work>()
    private var serial = System.nanoTime()

    fun restore(context: Context) {
        for (model in LocalModel.entries) {
            val work = synchronized(this) {
                if (model in seen) null else replace(model, Action.RESTORE)
            } ?: continue
            submit(context.applicationContext, work)
        }
    }

    fun start(context: Context, model: LocalModel) = begin(context, model, null)

    fun importFile(context: Context, model: LocalModel, uri: Uri) = begin(context, model, uri)

    @Synchronized
    fun isImporting(model: LocalModel): Boolean = current[model]?.let {
        it.action == Action.DOWNLOAD && it.uri != null
    } == true

    @Synchronized
    internal fun transferring(model: LocalModel, token: Long): Boolean {
        val work = current[model] ?: return false
        return work.token == token && work.action == Action.DOWNLOAD &&
            work.transfer != null && status(model).activeTransfer
    }

    private fun begin(context: Context, model: LocalModel, uri: Uri?) {
        val app = context.applicationContext
        val work = synchronized(this) {
            val active = current[model]?.action
            if (active == Action.DOWNLOAD || active == Action.DELETE || status(model).phase == DownloadPhase.READY) return
            replace(model, Action.DOWNLOAD, uri).also {
                publish(it, ModelDownloadState(DownloadPhase.DOWNLOADING,
                    if (uri == null) status(model).bytes else 0L, queued = true))
            }
        }
        try {
            app.startForegroundService(LocalModelDownloadService.intent(app, model, work.token))
                ?: denied(model, work.token)
        } catch (_: RuntimeException) {
            denied(model, work.token)
        }
    }

    fun pause(context: Context, model: LocalModel) = pause(context, model, null)

    internal fun pause(context: Context, model: LocalModel, token: Long?) {
        val work = synchronized(this) {
            val active = current[model] ?: return
            if (token != null && active.token != token) return
            if (active.action != Action.DOWNLOAD && active.action != Action.RESTORE) return
            replace(model, Action.PAUSE, active.uri).also {
                publish(it, ModelDownloadState(DownloadPhase.PAUSED, status(model).bytes))
            }
        }
        submit(context.applicationContext, work)
    }

    fun delete(context: Context, model: LocalModel) {
        remove(context, model)
    }

    suspend fun deleteAndAwait(context: Context, model: LocalModel): Boolean = remove(context, model).await()

    private fun remove(context: Context, model: LocalModel): CompletableDeferred<Boolean> {
        val work = synchronized(this) {
            current[model]?.deletion?.let { return it }
            replace(model, Action.DELETE)
        }
        val deletion = checkNotNull(work.deletion)
        if (!submit(context.applicationContext, work)) deletion.complete(false)
        return deletion
    }

    @Synchronized
    internal fun denied(model: LocalModel, token: Long) {
        val work = current[model]?.takeIf { it.token == token } ?: return
        publish(work, ModelDownloadState(DownloadPhase.ERROR, status(model).bytes, "请在应用前台重新开始下载"))
        current.remove(model)
        work.cancel()
    }

    /** A stale intent, duplicate tap or process restart can never initiate a new download. */
    internal fun claim(context: Context, model: LocalModel, token: Long, finished: () -> Unit): Boolean {
        val work = synchronized(this) {
            current[model]?.takeIf { it.token == token && it.action == Action.DOWNLOAD && it.job == null }
        } ?: return false
        return submit(context.applicationContext, work, finished)
    }

    private fun status(model: LocalModel) = mutable.value.getValue(model)

    private fun replace(model: LocalModel, action: Action, uri: Uri? = null): Work {
        val work = Work(model, ++serial, action, uri)
        seen.add(model)
        current.put(model, work)?.cancel()
        return work
    }

    @Synchronized
    private fun publish(work: Work, value: ModelDownloadState) {
        if (current[work.model] === work) mutable.value = mutable.value + (work.model to value)
    }

    private fun submit(app: Context, work: Work, finished: () -> Unit = {}): Boolean {
        var removed = false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val model = work.model
            var artifact: ModelArtifact? = null
            suspend fun perform() = storage.getValue(model).withLock {
                val transfer = LocalModelTransfer(online = { online(app) })
                synchronized(this@LocalModelDownloads) {
                    if (current[model] !== work) return@withLock
                    work.transfer = transfer
                    if (work.action == Action.DOWNLOAD) publish(work, status(model).copy(queued = false))
                }
                val a = artifact(app, model)
                artifact = a
                val emit: (ModelDownloadState) -> Unit = { publish(work, it) }
                when (work.action) {
                    Action.RESTORE -> emit(transfer.restore(a, emit))
                    Action.DOWNLOAD -> if (work.uri == null) {
                        transfer.download(a, emit)
                    } else {
                        // The temporary read grant stays in the app. Do not persist it or
                        // put provider paths, names or signed links in the notification.
                        require(work.uri.scheme == ContentResolver.SCHEME_CONTENT)
                        val file = app.contentResolver.openAssetFileDescriptor(work.uri, "r", work.signal)
                            ?: throw ModelTransferFailure("无法读取所选文件，请重新选择")
                        file.use {
                            val size = it.length
                            it.createInputStream().use { input -> transfer.importFile(a, input, size, emit) }
                        }
                    }
                    Action.PAUSE -> emit(
                        if (a.installed()) ModelDownloadState(DownloadPhase.READY, a.bytes)
                        else if (work.uri != null && a.progress() == 0L) ModelDownloadState(DownloadPhase.AVAILABLE)
                        else ModelDownloadState(DownloadPhase.PAUSED, a.progress()),
                    )
                    Action.DELETE -> {
                        a.delete()
                        LocalModelSpeed.clear(app, work.model)
                        removed = true
                        emit(ModelDownloadState(DownloadPhase.AVAILABLE))
                    }
                }
            }
            try {
                if (work.action == Action.DOWNLOAD) network.withLock { perform() } else perform()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = when {
                    work.action == Action.DELETE -> "删除模型失败，请重试"
                    e is ModelTransferFailure -> e.message
                    work.uri != null -> "无法读取所选文件，请重新选择"
                    else -> "模型操作失败，请重试"
                }
                publish(work, ModelDownloadState(DownloadPhase.ERROR, artifact?.progress() ?: 0L, message))
            }
        }
        synchronized(this) {
            if (current[work.model] !== work || work.job != null) {
                job.cancel()
                return false
            }
            work.job = job
        }
        job.invokeOnCompletion {
            synchronized(this) {
                if (current[work.model] === work) current.remove(work.model)
            }
            work.deletion?.complete(removed)
            finished()
        }
        job.start()
        return true
    }

    private fun artifact(context: Context, model: LocalModel): ModelArtifact {
        val root = context.noBackupFilesDir.canonicalFile.toPath()
        val a = model.artifact(context)
        for (path in listOf(a.file, a.partial, a.receipt, a.incoming)) {
            require(path.canonicalFile.toPath().startsWith(root) && !Files.isSymbolicLink(path.toPath()))
        }
        return a
    }

    private fun online(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        return try {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        } catch (_: SecurityException) {
            true // A restricted device can still try the authenticated HTTPS connection.
        }
    }
}
