/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import android.content.*
import android.os.*
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okio.*

/** Connect and delete must agree on ownership before either touches the model. */
internal class LocalModelRequests {
    private val active = mutableMapOf<Long, LocalModel>()
    private val removing = mutableSetOf<LocalModel>()

    private var speedToken: Long? = null

    @Synchronized fun start(token: Long, model: LocalModel, speedCheck: Boolean = false): Boolean {
        if (speedCheck && active.isNotEmpty()) return false
        if (model in removing || active.size >= 4 || token in active) return false
        // A real request always supersedes the optional speed check.
        speedToken = if (speedCheck) token else null
        active[token] = model
        return true
    }

    @Synchronized fun checking(token: Long) = speedToken == token
    @Synchronized fun finish(token: Long): Boolean {
        if (speedToken == token) speedToken = null
        return active.remove(token) != null
    }
    @Synchronized fun isEmpty() = active.isEmpty()
    @Synchronized fun inUse(model: LocalModel) = model in active.values
    @Synchronized fun beginRemoval(model: LocalModel) = model !in active.values && removing.add(model)
    @Synchronized fun endRemoval(model: LocalModel) { removing.remove(model) }
}

/** The caller reads directly from a bounded OS pipe, keeping backpressure and cancellation. */
internal object LocalInferenceClient {
    private val requests = LocalModelRequests()
    private val lock = requests
    private val tokens = AtomicLong()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var channel: Channel? = null
    private val release: Runnable = Runnable { releaseIdle() }

    private class Channel(val context: Context) : ServiceConnection {
        val ready = CountDownLatch(1)
        var loaded: LocalModel? = null
        @Volatile var binder: IBinder? = null

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binder = service
            ready.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()

        private fun lost() {
            synchronized(lock) {
                binder = null
                ready.countDown()
                if (channel == this) {
                    channel = null
                    runCatching { context.unbindService(this) }
                }
            }
        }
    }

    private fun connect(ctx: Context, token: Long, model: LocalModel, speedCheck: Boolean): IBinder {
        check(Looper.myLooper() != Looper.getMainLooper())
        val current = synchronized(lock) {
            if (!requests.start(token, model, speedCheck)) throw Busy()
            main.removeCallbacks(release)
            channel ?: Channel(ctx.applicationContext).also {
                val intent = Intent(ctx, LocalInferenceService::class.java)
                if (!it.context.bindService(intent, it, Context.BIND_AUTO_CREATE)) {
                    throw IOException("Local inference unavailable")
                }
                channel = it
            }
        }
        if (!current.ready.await(15, TimeUnit.SECONDS)) throw IOException("Local inference timeout")
        return current.binder?.takeIf { it.isBinderAlive } ?: throw IOException("Model process stopped")
    }

    // The system photo picker temporarily hides the chat. Allow a short return
    // without loading several GB again. The original idle deadline stays in force
    // and real memory pressure releases the model immediately.
    fun backgrounded(): Unit = synchronized(lock) {
        if (channel != null && requests.isEmpty()) main.postDelayed(release, 25_000L)
    }

    fun releaseIdle(): Unit = synchronized(lock) {
        if (!requests.isEmpty()) return@synchronized
        main.removeCallbacks(release)
        val current = channel ?: return@synchronized
        channel = null
        runCatching { current.context.unbindService(current) }
        Unit
    }

    fun inUse(model: LocalModel) = requests.inUse(model)

    fun beginRemoval(model: LocalModel): Boolean = synchronized(lock) {
        if (!requests.beginRemoval(model)) return@synchronized false
        if (channel?.loaded == model) releaseIdle()
        true
    }

    fun endRemoval(model: LocalModel) = requests.endRemoval(model)

    private fun finish(token: Long) = synchronized(lock) {
        if (requests.finish(token) && requests.isEmpty()) {
            main.removeCallbacks(release)
            main.postDelayed(release, 90_000L)
        }
    }

    private fun IBinder.send(code: Int, token: Long, body: Parcel.() -> Unit = {}) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(LocalInferenceService.DESCRIPTOR)
            data.writeLong(token)
            data.body()
            if (!transact(code, data, null, IBinder.FLAG_ONEWAY)) throw IOException("IPC refused")
        } finally {
            data.recycle()
        }
    }

    class Busy : IOException()
    class LowMemory : IOException()
    class InvalidImage : IOException()

    fun open(
        ctx: Context, model: LocalModel, prompt: LocalChatPrompt?, call: Call? = null,
        cancelled: (() -> Boolean)? = null,
    ): BufferedSource {
        prompt?.checkImage(model, prompt.image != null)
        val payload = prompt?.let { Json.encodeToString(it) }
        require(payload == null || payload.length < 64 * 1024)
        val token = tokens.incrementAndGet()
        try {
            val measuring = prompt?.speedCheck == true
            val binder = connect(ctx, token, model, measuring)
            val (read, write) = ParcelFileDescriptor.createPipe()
            val stream = ParcelFileDescriptor.AutoCloseInputStream(read)
            val closed = AtomicBoolean(false)
            val lastRead = AtomicLong(SystemClock.elapsedRealtime())
            val eof = AtomicBoolean(false)
            val watch = object : Runnable, Closeable {
                override fun run() {
                    if (closed.get()) return
                    val interrupted = measuring && (!requests.checking(token) || cancelled?.invoke() == true)
                    if (interrupted || call?.isCanceled() == true || SystemClock.elapsedRealtime() - lastRead.get() > 120_000L) {
                        close()
                    } else main.postDelayed(this, 250)
                }

                override fun close() {
                    if (!closed.compareAndSet(false, true)) return
                    main.removeCallbacks(this)
                    if (!eof.get()) runCatching { binder.send(LocalInferenceService.CANCEL, token) }
                    runCatching { stream.close() }
                    finish(token)
                }
            }
            try {
                write.use { destination ->
                    prompt?.image?.share().use { image ->
                        binder.send(LocalInferenceService.RUN, token) {
                            writeString(model.id)
                            writeString(payload)
                            writeFileDescriptor(destination.fileDescriptor)
                            writeTypedObject(image, 0)
                        }
                    }
                }
                main.postDelayed(watch, 250)
                when (stream.read()) {
                    LocalInferenceService.READY -> synchronized(lock) {
                        channel?.takeIf { it.binder === binder }?.loaded = model
                    }
                    LocalInferenceService.LOW_MEMORY -> throw LowMemory()
                    LocalInferenceService.INVALID_IMAGE -> throw InvalidImage()
                    else -> throw IOException("Model did not start")
                }
                return object : ForwardingSource(stream.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        try {
                            val count = super.read(sink, byteCount)
                            lastRead.set(SystemClock.elapsedRealtime())
                            if (count == -1L) {
                                eof.set(true)
                                watch.close()
                            }
                            return count
                        } catch (e: Throwable) {
                            watch.close()
                            throw e
                        }
                    }
                    override fun close() = watch.close()
                }.buffer()
            } catch (e: Throwable) {
                watch.close()
                throw e
            }
        } catch (e: Throwable) {
            finish(token)
            if (e is IOException) throw e
            throw IOException("Model unavailable", e)
        }
    }
}
