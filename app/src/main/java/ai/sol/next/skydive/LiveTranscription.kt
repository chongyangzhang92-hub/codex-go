// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import okhttp3.Call
import okhttp3.OkHttpClient

/** Only the in-flight utterance belongs to this slot. Cancelling it must not
 * cancel the session, its recorder or the consumer of the next utterance. */
internal class LiveTranscription {
    private val current = AtomicReference<Job?>()

    suspend fun <T> run(block: suspend () -> T): T = coroutineScope {
        val child = coroutineContext.job
        current.getAndSet(child)?.cancel()
        try {
            child.ensureActive()
            block()
        } finally {
            current.compareAndSet(child, null)
        }
    }

    fun interrupt() { current.getAndSet(null)?.cancel() }
}

/** Bridge existing synchronous ASR clients without queuing another upload.
 * The awaiter can cancel a blocked socket, including cancellation racing a
 * new Call made by the existing provider's retry/format negotiation. */
internal class LiveAsrRequest private constructor(private val owner: Job) {
    private val activeCall = AtomicReference<Call?>()
    fun cancelled() = !owner.isActive
    fun track(call: Call) {
        activeCall.set(call)
        if (cancelled()) call.cancel()
    }
    fun client(base: OkHttpClient): OkHttpClient = base.newBuilder().addInterceptor { chain ->
        track(chain.call())
        owner.ensureActive()
        chain.proceed(chain.request())
    }.build()

    companion object {
        suspend fun <T> execute(work: LiveAsrRequest.() -> T): T = coroutineScope {
            val request = LiveAsrRequest(coroutineContext.job)
            val worker = async(Dispatchers.IO) {
                ensureActive()
                try {
                    request.work()
                } catch (e: java.io.IOException) {
                    // A synchronous socket can throw "Canceled" while await is
                    // unwinding. Retain cancellation as the cause in that race.
                    ensureActive()
                    throw e
                }
            }
            try {
                worker.await()
            } finally {
                if (request.cancelled()) request.activeCall.getAndSet(null)?.cancel()
            }
        }
    }
}
