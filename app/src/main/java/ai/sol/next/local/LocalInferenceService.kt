/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import android.app.Service
import android.content.Intent
import android.os.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * A private process isolates native allocations and driver failures from the app.
 * Only verified weights selected by enum are opened. No file path comes from IPC.
 */
class LocalInferenceService : Service() {
    private val engine by lazy { GemmaEngine(applicationContext) }
    private val worker = Executors.newSingleThreadExecutor()
    private val active = ConcurrentHashMap<Long, GemmaEngine.Ticket>()
    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (Binder.getCallingUid() != Process.myUid()) throw SecurityException()
            if (code !in listOf(RUN, CANCEL)) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            val token = data.readLong()
            if (code == CANCEL) {
                active[token]?.cancel()
                return true
            }
            val id = data.readString()
            val model = LocalModel.entries.single { it.id == id }
            val content = data.readString()
            val output = data.readFileDescriptor() ?: return false
            val image = try { data.readTypedObject(SharedMemory.CREATOR) } catch (e: Throwable) {
                output.close()
                throw e
            }
            val ticket = GemmaEngine.Ticket()
            if (active.size >= 4 || active.putIfAbsent(token, ticket) != null) {
                image?.close()
                output.close()
                return false
            }
            try {
                worker.execute {
                    try {
                        serve(model, ticket, content, output, image)
                    } finally {
                        active.remove(token)
                    }
                }
            } catch (e: RuntimeException) {
                active.remove(token)
                image?.close()
                output.close()
                throw e
            }
            return true
        }
    }

    private fun serve(
        model: LocalModel,
        ticket: GemmaEngine.Ticket,
        content: String?,
        descriptor: ParcelFileDescriptor,
        image: SharedMemory?,
    ) {
        // Include image processing and engine loading in time to first visible text.
        val startedNanos = System.nanoTime()
        val sample = ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { out ->
            var started = false
            try {
                val (prompt, picture) = image.use { memory ->
                    ticket.checkOpen()
                    val request = content?.let { Json.decodeFromString<LocalChatPrompt>(it) }
                    require(memory == null || request != null)
                    request?.checkImage(model, memory != null)
                    val bytes = if (memory == null) null else try {
                        LocalUserImage.normalize(memory)
                    } catch (_: Exception) {
                        out.write(INVALID_IMAGE)
                        return
                    }
                    request to bytes
                }
                ticket.checkOpen()
                val coldStart = engine.prepare(model, vision = picture != null)
                ticket.checkOpen()
                out.write(READY)
                started = true
                if (prompt != null) {
                    val sample = engine.generate(prompt, ticket, picture, startedNanos, coldStart) { s ->
                        if (!prompt.speedCheck) out.write(s.toByteArray(Charsets.UTF_8))
                    }
                    if (prompt.speedCheck) {
                        ticket.checkOpen()
                        val check = requireNotNull(sample).also { require(it.speedCheck && !it.shortSample) }
                        out.write(Json.encodeToString(check).toByteArray(Charsets.UTF_8))
                        check.save(applicationContext)
                        null
                    } else sample
                } else null
            } catch (e: Throwable) {
                // End the pipe without a completion marker on an interrupted generation.
                // Never log prompts, files, tool arguments or native error strings.
                if (!started) runCatching {
                    out.write(if (e is GemmaEngine.InsufficientMemory) LOW_MEMORY else FAILED)
                }
                if (e !is java.io.IOException) {
                    android.util.Log.w("LocalInference", "Inference failed: " + e.javaClass.simpleName)
                }
                null
            }
        }
        sample?.save(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = endpoint

    override fun onDestroy() {
        active.values.forEach { it.cancel() }
        worker.execute { runCatching { engine.close() } }
        worker.shutdown()
        super.onDestroy()
    }

    internal companion object {
        const val DESCRIPTOR = "ai.sol.next.local.Inference"
        const val RUN = IBinder.FIRST_CALL_TRANSACTION
        const val CANCEL = RUN + 1
        const val READY = 1
        const val LOW_MEMORY = 2
        const val FAILED = 3
        const val INVALID_IMAGE = 4
    }
}
