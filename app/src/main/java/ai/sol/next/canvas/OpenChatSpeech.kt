// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * A normal chat answer can arrive while the person is still asking their next
 * question. Only the live recorder may carry that one unsealed utterance across
 * the boundary. Old uploads, queued clips and partial transcripts never qualify.
 */
internal class OpenChatSpeech {
    private var live: MobilePlaybackGuard.Capture? = null
    private var recent: MobilePlaybackGuard.Capture? = null
    private var lastVoice = 0L
    private var frameAt = 0L
    private var voicedFrames = 0
    private var quietFrames = 0
    private class Hold(val onset: MobilePlaybackGuard.Capture, val at: Long, val inPause: Boolean) {
        val done = CompletableDeferred<Boolean>()
        var skip = -1
        var voiced = 0
        var lastFrame = at
    }
    @Volatile private var held: Hold? = null
    private class Recognizing(val hold: Hold, val capture: MobilePlaybackGuard.Capture) {
        val consumed = CompletableDeferred<Unit>()
    }
    private var recognizing: Recognizing? = null

    private fun eligible(onset: MobilePlaybackGuard.Capture?, generation: Long, now: Long) =
        onset != null && onset.generation == generation && !onset.nearPlayback && !onset.continued &&
            held == null && recognizing == null && now - frameAt in 0L..60L

    // A reply can land between words. Require a sustained utterance from
    // this recorder, with both a frame and wall-clock limit on its pause.
    // The pause buys time only. It never counts towards post-answer speech.
    private fun inWordGap(now: Long) =
        voicedFrames >= 10 && quietFrames in 1..11 && now - lastVoice in 0L..220L

    @Synchronized fun deferPrefix(generation: Long, now: Long): Boolean =
        eligible(recent, generation, now) && (now - lastVoice in 0L..60L || inWordGap(now))

    /** Main thread. Hold narration before advancing generation. */
    @Synchronized fun onAnswer(generation: Long, now: Long): Deferred<Boolean>? {
        val onset = live ?: recent?.takeIf { inWordGap(now) } ?: return null
        if (!eligible(onset, generation, now)) return null
        return Hold(onset, now, inPause = live == null).also { held = it }.done
    }

    // Discard the first complete frame after draining AudioRecord. It may
    // include a partial read from before the response. Count no buffered data.
    fun drained() {
        val wait = held ?: return
        synchronized(this) {
            if (held === wait && wait.skip < 0) wait.skip = 1
        }
    }

    @Synchronized fun frame(
        onset: MobilePlaybackGuard.Capture, voiced: Boolean, now: Long, generation: Long,
    ): MobilePlaybackGuard.Capture {
        if (recent !== onset || now - frameAt !in 0L..60L || quietFrames > 11) {
            voicedFrames = 0
            recent = null
        }
        frameAt = now
        live = if (voiced) onset else null
        if (voiced) {
            lastVoice = now
            recent = onset
            voicedFrames++
            quietFrames = 0
        } else quietFrames++
        val wait = held ?: return onset
        if (wait.onset !== onset || now - wait.at !in 0L..360L ||
            (wait.inPause && !voiced && (quietFrames > 11 || now - lastVoice > 220L))) {
            release(false)
            return onset
        }
        if (wait.skip < 0) return onset
        if (wait.skip > 0) { wait.skip--; return onset }
        if (!voiced || now - wait.lastFrame > 60L) wait.voiced = 0
        wait.lastFrame = now
        if (voiced) wait.voiced++
        if (!voiced || wait.voiced < 5 || now - wait.at < 100L ||
            generation != checkNotNull(onset.generation) + 1) return onset
        // The user kept speaking into silence. Keep the original pre-roll and
        // echo references, allow this whole clip once, and yield the speaker.
        val continued = onset.continueIn(generation)
        live = continued
        recognizing = Recognizing(wait, continued)
        release(true)
        return continued
    }

    @Synchronized fun seal() {
        live = null
        recent = null
        voicedFrames = 0
        quietFrames = 0
        release(false)
    }

    /** Retain the unplayed reply until the *same* clip is accepted or discarded.
     * Silence, cancellation and ASR failure are not user requests to skip it. */
    @Synchronized fun recognition(wait: Deferred<Boolean>): Deferred<Unit>? =
        recognizing?.takeIf { it.hold.done === wait }?.consumed

    @Synchronized fun finished(capture: MobilePlaybackGuard.Capture) {
        val item = recognizing ?: return
        if (item.capture !== capture) return
        recognizing = null
        item.consumed.complete(Unit)
    }

    @Synchronized fun clear() {
        seal()
        recognizing?.let { finished(it.capture) }
    }

    private fun release(continued: Boolean) {
        val wait = held ?: return
        held = null
        wait.done.complete(continued)
    }
}
