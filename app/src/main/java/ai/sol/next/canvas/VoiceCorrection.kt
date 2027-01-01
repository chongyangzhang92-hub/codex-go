// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

/** A late acknowledgement must never revive a superseded or interrupted reply. */
internal class VoiceCorrection {
    private var latest = ""
    private var accepted = ""
    private var legacy = false

    val hasRequest get() = latest.isNotEmpty()
    val requiresMatch get() = hasRequest && !legacy

    fun submitted(request: String) {
        latest = request
        accepted = ""
        legacy = false
    }

    fun acknowledge(request: String, speak: Boolean): Boolean {
        if (latest.isEmpty() || accepted.isNotEmpty()) return false
        // Source-only and earlier renderers have no request ID. They may
        // finish a normal, unspoken reply, never resurrect cancelled audio.
        if (request.isEmpty()) {
            legacy = true
            return true
        }
        if (request != latest || legacy) return false
        if (speak) accepted = request
        return true
    }

    fun canRestart(request: String) =
        request.isNotEmpty() && accepted == request && latest == request

    fun reset() = submitted("")
}
