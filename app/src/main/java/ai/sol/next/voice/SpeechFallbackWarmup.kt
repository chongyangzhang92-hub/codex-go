// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.voice

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Prepare an installed backup on the first real speech onset of an HTTP call.
 * The recorder still belongs to the selected provider. This job has no audio,
 * network or transcript callback, and never decides whether fallback is allowed.
 */
internal class SpeechFallbackWarmup {
    // Speech callbacks, changes of account and session shutdown are serialized on Main.
    private var started = false

    fun onSpeech(
        owner: CoroutineScope,
        worker: CoroutineDispatcher,
        eligible: () -> Boolean,
        load: () -> Boolean,
        report: (Boolean) -> Unit,
    ) {
        if (started || !owner.isActive || !eligible()) return
        started = true
        owner.launch(worker) {
            val loaded = try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Optional work. An actual fallback still gets the normal load attempt.
                false
            }
            if (isActive) report(loaded)
        }
    }

    companion object {
        // Leave the OS low-memory reserve intact, with room for the mapped weights,
        // graph initialization and the next inference. Never evict a running model.
        internal fun hasRoom(lowRam: Boolean, lowMemory: Boolean, available: Long, threshold: Long) =
            !lowRam && !lowMemory && threshold >= 0 && available >= threshold &&
                available - threshold >= 3L * SolSenseVoiceModelManager.MODEL_EXPECTED_BYTES

        /** Run on the engine owner's worker, so close() cannot race a detached load. */
        fun loadInstalled(context: Context, engine: SolSenseVoiceOnDeviceEngine): Boolean {
            if (!engine.isModelDownloaded) return false
            if (!engine.isLoaded) {
                val manager = context.getSystemService(ActivityManager::class.java) ?: return false
                val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
                if (!hasRoom(manager.isLowRamDevice, info.lowMemory, info.availMem, info.threshold)) return false
            }
            return engine.ensureLoaded()
        }
    }
}
