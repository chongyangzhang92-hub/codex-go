// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import android.content.Context
import kotlinx.coroutines.delay

/** Additional time before an Android action. Reading and model inference are never delayed. */
internal enum class SkydivePace(val delayMs: Long) {
    FAST(0L),
    BALANCED(110L),
    DELIBERATE(300L);

    companion object {
        private const val PREFS = "skydive_interaction"
        private const val PACE = "action_pace"

        internal fun decode(name: String?): SkydivePace = entries.firstOrNull { it.name == name } ?: FAST

        fun read(context: Context): SkydivePace =
            decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PACE, null))

        fun write(context: Context, pace: SkydivePace) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PACE, pace.name).apply()
        }

        suspend fun beforeAction(context: Context) {
            val ms = read(context).delayMs
            if (ms > 0L) delay(ms)
        }

        // Drag segments share one gesture. Never insert pauses while holding a finger,
        // when moving a guide pointer, when reading, or while cancelling a gesture.
        internal fun shouldPace(method: String, phase: String): Boolean = when (method) {
            "click", "type_text", "press_key", "back", "home", "recents", "spotlight", "pinch" -> true
            "drag" -> phase.isEmpty() || phase == "down"
            else -> false
        }
    }
}
