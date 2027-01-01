// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * Respect short HTTP/1 keep-alive windows between voice turns. Decide before
 * creating a call. A stale socket is never a reason to replay a one-shot POST.
 * Each transport owns a separate instance. No path, key or request is cached.
 */
internal class VoiceHttpConnections(
    private val base: OkHttpClient,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Origin(val scheme: String, val host: String, val port: Int)
    private class Lease {
        val pool = ConnectionPool(2, 3, TimeUnit.MINUTES)
        var expiresAt: Long? = null
        lateinit var client: OkHttpClient
    }

    private val entries = LinkedHashMap<Origin, Lease>(8, 0.75f, true)

    fun forUrl(url: HttpUrl): OkHttpClient {
        val origin = Origin(url.scheme, url.host, url.port)
        val old: Lease?
        val next: Lease
        synchronized(entries) {
            val existing = entries[origin]
            if (existing != null && existing.expiresAt?.let { nowMs() >= it } != true) return existing.client
            old = when {
                existing != null -> entries.remove(origin)
                entries.size == 8 -> entries.remove(entries.keys.first())
                else -> null
            }
            next = Lease()
            next.client = base.newBuilder().connectionPool(next.pool).addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                observe(next, response)
                response
            }.build()
            entries[origin] = next
        }
        // Evict outside the monitor. Active streams retain their own lease.
        old?.pool?.evictAll()
        return next.client
    }

    fun evictIdleConnections() {
        val old = synchronized(entries) { entries.values.toList().also { entries.clear() } }
        old.forEach { it.pool.evictAll() }
    }

    private fun observe(lease: Lease, response: Response) {
        if (response.protocol != Protocol.HTTP_1_1 && response.protocol != Protocol.HTTP_1_0) return
        val lifetime = response.headers.values("Keep-Alive").mapNotNull(::reuseMs).minOrNull() ?: return
        // Start at headers. On a long stream this can retire an idle connection
        // early, but a slow reader must not extend the server's actual timeout.
        val deadline = nowMs() + lifetime
        val multiple = lease.pool.connectionCount() > 1
        synchronized(entries) {
            val prior = lease.expiresAt
            // Traffic on another socket must not renew an older idle socket.
            lease.expiresAt = if (multiple && prior != null) minOf(prior, deadline) else deadline
        }
    }

    companion object {
        private val timeout = Regex("""(?:^|[,;])\s*timeout\s*=\s*(\d{1,9})\s*(?=[,;]|$)""", RegexOption.IGNORE_CASE)

        internal fun reuseMs(header: String): Long? {
            val seconds = timeout.findAll(header).mapNotNull { it.groupValues[1].toLongOrNull() }.minOrNull()
                ?: return null
            val ms = seconds.coerceAtMost(180L) * 1000L
            return ms - minOf(1000L, ms / 4)
        }
    }
}
