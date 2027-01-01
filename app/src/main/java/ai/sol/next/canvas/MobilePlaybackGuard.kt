// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

/**
 * The mic stays open during narration. An energy threshold cannot tell a person
 * from our own speaker. Pin the reference at speech onset, before ASR/network
 * delays, and also check the current output if playback changed mid-utterance.
 * Main owns transitions. The capture thread only reads immutable snapshots.
 */
internal class MobilePlaybackGuard {
    private companion object {
        // A longer gap can already be a separate utterance at the 520 ms VAD boundary.
        const val MAX_JOIN_GAP_MS = 500L
        val separators = Regex("""[\p{P}\p{Z}\s]""")
        // Only a clip spanning a completed answer needs these extra checks.
        val continuedReference = Regex(
            """^(?:(?:请|麻烦)?(?:把|将)?(?:上一句|刚才那|上一个|前一个|补充一下|等一下|撤回)|(?:change|replace|undo|edit) (?:my |the )?(?:last|previous)\b|(?:好|好的|对|是的|行|确定|确认|可以|ok|okay|yes|sure)$)""",
        )
        val correction = Regex(
            """^(?:(?:请|先|请先|麻烦)?(?:停下|停止|暂停|不要|别|不许|取消|不是|改成|改为|更正)|(?:please\s+)?(?:stop|pause|wait|cancel|don't|dont|do\s+not|instead|correction)\b)""",
        )
    }

    // Keep the long textual echo reference even after acoustic playback has
    // settled. A natural follow-up should not have to outlast that reference
    // to benefit from local decoding. Neither deadline authorizes delivery.
    private class Output(
        val text: String, val until: Long, val tailUntil: Long = Long.MAX_VALUE, val completedAt: Long? = null,
    )
    private class State(
        val token: Long, val playing: Boolean, val current: Output?, val previous: Output?,
        val adjacent: Boolean = false,
    )
    @Volatile private var state = State(0, false, null, null)
    val playing get() = state.playing

    class Capture(
        val generation: Long?,
        internal val text: String?,
        internal val previous: String?,
        internal val nearPlayback: Boolean,
        internal val token: Long = -1,
        internal val adjacent: Boolean = false,
        internal val continued: Boolean = false,
    ) {
        fun continueIn(next: Long) = Capture(next, text, previous, nearPlayback, token, adjacent, continued = true)
    }

    fun correctsPrevious(text: String): Boolean {
        val normalized = MobileVoiceRules.normalize(text)
        if (correction.containsMatchIn(normalized) || MobileVoiceRules.replacesLast(text) ||
            continuedReference.containsMatchIn(normalized)) return true
        return when (MobileVoiceRules.parse(text)) {
            MobileUtterance.STOP, MobileUtterance.PAUSE, MobileUtterance.RESUME, MobileUtterance.REJECT -> true
            else -> false
        }
    }

    fun start(text: String, now: Long): Long {
        val old = state
        val previous = old.current?.takeIf { now < it.until }
        val adjacent = previous?.completedAt?.let { now - it in 0L..MAX_JOIN_GAP_MS } == true
        state = State(old.token + 1, true, Output(text, Long.MAX_VALUE), previous, adjacent)
        return state.token
    }

    fun complete(token: Long, now: Long, successful: Boolean = true): Boolean {
        val old = state
        if (!old.playing || old.token != token) return false
        // A timeout or synthesis error may follow audible speech. Keep the
        // interrupted reference, without treating it as a natural sentence end.
        if (!successful) return interrupt(now)
        state = State(token, false, Output(checkNotNull(old.current).text, now + 3_000, now + 850, now),
            old.previous, old.adjacent)
        return true
    }

    // Invalidate first. Closing a reader can synchronously invoke its completion.
    fun interrupt(now: Long): Boolean {
        val old = state
        if (!old.playing) return false
        state = State(old.token, false, Output(checkNotNull(old.current).text, now + 4_000, now + 1_200), old.previous)
        return true
    }

    private fun State.audibleAt(now: Long): Boolean =
        playing || current?.let { now < it.tailUntil } == true || previous?.let { now < it.tailUntil } == true

    // Pinned playback references remain valid for text/echo checks even after
    // the speaker has gone quiet and we can start a private on-device pass.
    fun canPrimeLocal(now: Long): Boolean = !state.audibleAt(now)

    // A fast reply often starts in the speaker tail. Allow a private backup
    // decode once that same narration has ended naturally. The original capture
    // (including both echo references) remains the only input to delivery checks.
    fun canPrimeBackup(capture: Capture, now: Long): Boolean =
        if (capture.nearPlayback) outsidePlayback(capture, now) else canPrimeLocal(now)

    // Only a naturally completed output can be followed by a clean suffix.
    // Cancellation, a new narration or a lingering older output veto it.
    fun outsidePlayback(capture: Capture, now: Long): Boolean {
        val snapshot = state
        return capture.nearPlayback && snapshot.token == capture.token &&
            snapshot.current?.completedAt != null && !snapshot.audibleAt(now)
    }

    fun capture(generation: Long?, now: Long): Capture {
        val snapshot = state
        return Capture(generation, snapshot.current?.takeIf { now < it.until }?.text,
            snapshot.previous?.takeIf { now < it.until }?.text,
            snapshot.audibleAt(now),
            snapshot.token,
            snapshot.adjacent && snapshot.previous?.let { now < it.tailUntil } == true)
    }

    /** Only an exact suffix followed by an exact prefix counts. Reusing the fuzzy echo check
     * on joined text would suppress unrelated words and short user corrections. */
    private fun crossesBoundary(text: String, first: String?, second: String?): Boolean {
        if (first == null || second == null) return false
        val normalized = MobileVoiceRules.normalize(text)
        val heard = normalized.replace(separators, "")
        if (heard.length < 4) return false
        // Limit each side so a match must use at least two characters from the other side.
        val left = MobileVoiceRules.normalize(first).replace(separators, "").takeLast(heard.length - 2)
        val right = MobileVoiceRules.normalize(second).replace(separators, "").take(heard.length - 2)
        if (!(left + right).contains(heard)) return false
        if (correction.containsMatchIn(normalized) || MobileVoiceRules.replacesLast(text) ||
            MobileVoiceRules.dockExit(text) != null) return false
        return when (MobileVoiceRules.parse(text)) {
            MobileUtterance.STOP, MobileUtterance.PAUSE, MobileUtterance.END -> false
            else -> true
        }
    }

    fun ignore(text: String, partial: Boolean, onset: Capture?, now: Long): Boolean {
        val snapshot = state
        val current = snapshot.current?.takeIf { now < it.until }?.text
        val previous = snapshot.previous?.takeIf { now < it.until }?.text
        if (current == null && previous == null && onset?.text == null && onset?.previous == null) return false
        if (text.isBlank()) return true
        // A single unstable syllable cannot stop the speaker. A final short
        // command such as “停” is still evaluated immediately.
        if (partial && MobileVoiceRules.tentativePartial(text)) return true
        fun matches(reference: String?) = reference != null && MobileVoiceRules.echo(text, reference)
        if (matches(current) || matches(previous) ||
            (onset?.text !== current && onset?.text !== previous && matches(onset?.text)) ||
            (onset?.previous !== current && onset?.previous !== previous && matches(onset?.previous))) return true
        if (onset == null || !onset.nearPlayback) return false
        // Onset can land just after the split, or in the first piece before its successor exists.
        if (onset.adjacent && crossesBoundary(text, onset.previous, onset.text)) return true
        return snapshot.adjacent && onset.token + 1 == snapshot.token && onset.text === previous &&
            crossesBoundary(text, previous, current)
    }
}
