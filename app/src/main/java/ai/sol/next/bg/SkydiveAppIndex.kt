// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Called on IO. A prewarm can overlap provisioning, never an input authorization. */
internal class SkydiveAppIndex(
    private val nowMs: () -> Long,
    private val scan: () -> List<Pair<String, String>>,
) {
    private data class Snapshot(val ticket: Long, val started: Long, val apps: List<Pair<String, String>>)

    private val coldRead = Any()
    private var serial = 0L
    @Volatile private var snapshot = Snapshot(0L, 0L, emptyList())

    private fun recent() = snapshot.let { result ->
        result.apps.takeIf { it.isNotEmpty() && nowMs() - result.started in 0L until 60_000L }
    }

    fun load(force: Boolean): List<Pair<String, String>> {
        // A named task must query the live package manager at the point of
        // verification, even if a background scan is running or just finished.
        if (force) return refresh(true)
        return recent() ?: synchronized(coldRead) { recent() ?: refresh(false) }
    }

    private fun refresh(force: Boolean): List<Pair<String, String>> {
        val ticket = synchronized(this) { ++serial }
        val started = nowMs()
        val apps = scan()
        return synchronized(this) {
            // A slow prewarm must never restore older results over a newer
            // query. An empty result also retires a previously populated list.
            if (ticket > snapshot.ticket) snapshot = Snapshot(ticket, started, apps)
            if (force) apps else snapshot.apps
        }
    }
}

/** A silent standby and a simultaneous cold request must not both create a
 * first display. Recheck ownership and the live slot list inside [provision]. */
internal class SkydiveStandby {
    @Synchronized fun <T> provision(block: () -> T): T = block()

    fun prepare(scope: CoroutineScope, index: () -> Unit, display: () -> Unit) {
        scope.launch(Dispatchers.IO) { runCatching(index) }
        scope.launch(Dispatchers.IO) { provision { runCatching(display) } }
    }
}
