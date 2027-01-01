// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.icu.text.Transliterator
import java.text.Normalizer

/** An extra test for one pending-state prefix, never a general ASR text replacement. */
internal object SpokenCheckReading {
    // The Android ICU data is local. No microphone callback, UI thread or ASR lock
    // waits on initialization. Do not memoize user utterances or screen labels.
    private val han by lazy { Transliterator.getInstance("Han-Latin") }

    @Synchronized
    fun sameTone(heard: String, visible: String): Boolean {
        if (visible.length !in 3..8 || visible.first() != '待' || heard.length != visible.length ||
            heard.first() == '待' || !heard.regionMatches(1, visible, 1, visible.length - 1)) return false
        return try {
            fun reading(s: String) = Normalizer.normalize(han.transliterate(s), Normalizer.Form.NFC)
            val actual = reading(visible)
            // Require the pending-state pronunciation, including its tone. An
            // unknown, unmarked or differently pronounced result is inconclusive.
            actual.startsWith("dài ") && actual == reading(heard)
        } catch (_: RuntimeException) {
            false
        }
    }
}
