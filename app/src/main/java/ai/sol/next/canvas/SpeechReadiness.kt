// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The status request has no audio or transcript and can overlap microphone
 * startup. With no alternative keep the full status timeout. A failed probe never
 * authorizes the upload of a clip, including clips queued for later turns.
 */
internal class SpeechReadiness(
    scope: CoroutineScope,
    localReady: Boolean = true,
    status: suspend () -> Boolean,
) {
    private val check: Deferred<Boolean> = scope.async {
        withTimeoutOrNull(if (localReady) 550L else 5_000L) { status() } == true
    }

    suspend fun confirmed(): Boolean = check.await()
    fun close() = check.cancel()
}
