// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Share a process-scoped store initialization between the IO observer and the UI.
 * Cache only completion. All account and model values still come from live flows.
 */
internal class MobileStartupRead(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    initialize: () -> Unit,
) {
    // Suspend competing Activity/Compose readers before dispatch. Only the owner
    // needs an IO worker. The lazy value still records success even if its caller
    // is cancelled while the synchronous store constructor finishes.
    private val loading = Mutex()
    private val read = lazy(initialize)
    val ready: Boolean get() = read.isInitialized()

    suspend fun awaitReady() {
        if (ready) return
        loading.withLock {
            if (!ready) withContext(dispatcher) { read.value }
        }
    }
}
