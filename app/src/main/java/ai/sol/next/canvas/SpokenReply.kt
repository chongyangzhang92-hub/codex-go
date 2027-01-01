// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

/**
 * A reply is append-only while the renderer has a positively identified final_answer.
 * Commit an utterance when starting the player, not at completion. A renderer rewrite,
 * a late callback or a failed player must never cause the same words to play twice.
 */
internal class SpokenReply {
    private var started = ""
    private var available = ""
    val hasSpoken get() = started.isNotEmpty()
    var playing = false
        private set
    var finished = false
        private set
    var stopped = false
        private set
    var unsuccessful = false
        private set

    fun update(value: String, final: Boolean): Boolean {
        if (finished || stopped || value.length > 3500 || value.isBlank()) return false
        if (final) finished = true
        // Only the trusted current turn can supply progress. Reject a nonmonotonic
        // prefix, including an edit affecting already audible words.
        if (!value.startsWith(started) || !final && !value.startsWith(available)) {
            cancel(failed = true)
            return false
        }
        available = value
        return true
    }

    fun poll(): String? {
        if (stopped || playing || available.length <= started.length) return null
        val diff = available.substring(started.length).trim()
        if (diff.isEmpty() || !finished && diff.length < 6) return null
        started = available
        playing = true
        return diff
    }
    fun completed(ok: Boolean) {
        if (stopped || !playing) return
        playing = false
        if (!ok) cancel(failed = true)
    }
    fun cancel(failed: Boolean = false) {
        playing = false
        stopped = true
        unsuccessful = unsuccessful || failed
        available = ""
        started = ""
    }
}
