// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import java.util.function.LongSupplier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** Main-thread lifecycle for speculative work only. Manual requests never join this job. */
internal class MobileStartupPolicy(
    private val clockMs: LongSupplier = LongSupplier { System.nanoTime() / 1_000_000L },
) {
    private var warmed = false
    private var refreshPending = false
    private var waiter: Job? = null
    private var waitingForQuiet = false
    private var quietUntil = 0L

    /** The first idle callback can fall between two events of the same gesture.
     * No allocation or rescheduling on the input path. */
    fun onInput() {
        if (waitingForQuiet) quietUntil = clockMs.asLong + QUIET_MS
    }

    fun onStart() { refreshPending = true }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun onResume(
        scope: CoroutineScope,
        awaitIdleAfterDraw: suspend () -> Unit,
        warmup: () -> Unit,
        refreshCalls: () -> Unit,
        workspaceReady: suspend () -> Flow<Boolean> = { flowOf(true) },
    ) {
        if (waiter?.isActive == true || (warmed && !refreshPending)) return
        waiter = scope.launch {
            awaitIdleAfterDraw()
            ensureActive()
            if (refreshPending) {
                refreshCalls()
                refreshPending = false
            }
            if (!warmed) {
                // Do not unpack the desktop, launch CLI probes or scan installed apps
                // on the sign-in screen. Signing out cancels a pending quiet interval.
                // Explicit opens use their own readiness paths, independent of this job.
                val access = try {
                    workspaceReady()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The UI owns store recovery. Skip this warmup and retry on the next resume.
                    return@launch
                }
                access.distinctUntilChanged().transformLatest { ready ->
                    if (ready) {
                        // Preserve the full quiet interval after sign-in and the last touch.
                        // A gesture extending the first timer by 1 ms should only cost 1 ms.
                        waitingForQuiet = true
                        try {
                            quietUntil = clockMs.asLong + QUIET_MS
                            var remaining = QUIET_MS
                            do {
                                val observed = quietUntil
                                delay(remaining)
                                if (quietUntil == observed) break
                                remaining = quietUntil - clockMs.asLong
                            } while (remaining > 0L)
                        } finally {
                            waitingForQuiet = false
                        }
                        emit(Unit)
                    }
                }.first()
                ensureActive()
                warmup()
                warmed = true
            }
        }
    }

    private companion object {
        const val QUIET_MS = 300L
    }

    fun onPause() {
        waiter?.cancel()
        waiter = null
    }
}
