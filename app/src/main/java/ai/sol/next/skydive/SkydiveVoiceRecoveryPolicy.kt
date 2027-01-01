/*
 * Copyright (c) 2026 codex go (codex go) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.canvas.MobileVoiceGate
import ai.sol.next.canvas.MobileVoiceRules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal object SkydiveVoiceRecoveryPolicy {
    enum class VisionRetry { STOP, SAME_REQUEST, WITHOUT_IMAGE }

    fun visionRetry(
        error: Exception, hasImage: Boolean, dispatched: Boolean, current: Boolean, speechQueued: Boolean = false,
    ): VisionRetry {
        // An accepted clause can already be audible. A second model reply can
        // repeat it or continue with a different answer after the first prefix.
        if (!current || dispatched || speechQueued || error !is ModelServiceUnavailable) return VisionRetry.STOP
        return when {
            error.transientStream -> VisionRetry.SAME_REQUEST
            hasImage && error.rejectedPayload -> VisionRetry.WITHOUT_IMAGE
            else -> VisionRetry.STOP
        }
    }

    const val IDLE_TIMEOUT_MS = 10 * 60_000L
    const val ZERO_READ_RETRY_LIMIT = 3

    enum class RecorderReadAction { ACCEPT, RETRY, REOPEN }

    fun recorderReadAction(readResult: Int, consecutiveZeroReads: Int): RecorderReadAction = when {
        readResult > 0 -> RecorderReadAction.ACCEPT
        readResult == 0 && consecutiveZeroReads < ZERO_READ_RETRY_LIMIT -> RecorderReadAction.RETRY
        else -> RecorderReadAction.REOPEN
    }

    fun recorderRetryDelayMs(failures: Int): Long {
        val exponent = (failures - 1).coerceIn(0, 4)
        return (150L shl exponent).coerceAtMost(2_400L)
    }

    fun ttsWatchdogDelayMs(characters: Int): Long =
        (characters.coerceAtLeast(0) * 260L + 1_500L).coerceAtLeast(2_800L).coerceAtMost(90_000L)

    fun shouldBargeIn(peakAbs: Int, rms: Double): Boolean =
        peakAbs >= 5_200 || (peakAbs >= 2_600 && rms >= 1_200.0)

    fun bargeInRequiredFrames(headsetActive: Boolean, aecAvailable: Boolean): Int = when {
        headsetActive -> 2
        aecAvailable -> 3
        else -> 4
    }

    fun shouldBargeIn(
        peakAbs: Int, rms: Double, ambientRms: Double, headsetActive: Boolean, aecAvailable: Boolean,
    ): Boolean {
        // Require both sustained energy and a peak. A single digital click is not speech.
        val floor = ambientRms.coerceAtLeast(0.0)
        return when {
            headsetActive -> peakAbs >= 520 && rms >= maxOf(190.0, floor * 1.8)
            aecAvailable -> peakAbs >= 1_350 && rms >= maxOf(490.0, floor * 2.45)
            else -> peakAbs >= 2_600 && rms >= maxOf(1_100.0, floor * 3.2)
        }
    }

    fun postTtsMicGateMs(headsetActive: Boolean, aecAvailable: Boolean): Long = when {
        headsetActive -> 0L
        aecAvailable -> 220L
        else -> 420L
    }

    fun postTtsEchoFilterMs(headsetActive: Boolean): Long = if (headsetActive) 0L else 1_800L

    // ASR may finish well after the acoustic tail or during the next narration.
    // Keep two immutable string references per bounded clip, never audio or a log.
    class Overlap(val captureId: Long) {
        private var first = ""
        private var last = ""
        val heardPlayback: Boolean get() = first.isNotEmpty()

        fun observe(playback: String) {
            if (playback.isEmpty()) return
            if (first.isEmpty()) first = playback
            last = playback
        }

        fun echo(raw: String, corrected: String, current: String): Boolean {
            fun matches(text: String) = text.isNotEmpty() && (MobileVoiceRules.echo(raw, text) ||
                (raw != corrected && MobileVoiceRules.echo(corrected, text)))
            return matches(first) || (last !== first && matches(last)) ||
                (current !== first && current !== last && matches(current))
        }
    }

    // A confirmed speech candidate pauses new input until its transcript is
    // resolved. Keep the microphone and page observation independent of input.
    class SpeakerChecks {
        companion object {
            // Bound the age of a proposed action, not the ASR request. Repeated
            // noise cannot extend the deadline or authorize a stale proposal.
            const val INPUT_PAUSE_MS = 3_500L
        }

        private val pending = mutableSetOf<Overlap>()
        private val revision = MutableStateFlow(0L)
        @Synchronized fun hold(clip: Overlap) { pending.add(clip) }

        // The gate requires a sustained onset with coherent frames. Neither
        // a peak, a pending pre-roll nor the playback energy check is enough.
        fun holdPcm(clip: Overlap, gate: MobileVoiceGate): Boolean {
            if (!gate.active) return false
            hold(clip)
            return true
        }

        // Android can emit onBeginningOfSpeech and RMS callbacks on background
        // noise. Only an intelligible non-echo partial is reason to defer input.
        fun holdPartial(clip: Overlap, text: String, playback: String): Boolean {
            if (MobileVoiceRules.tentativePartial(text) && !SkydiveLiveControl.isStop(text)) return false
            if (clip.echo(text, text, playback)) return false
            hold(clip)
            return true
        }

        fun release(clip: Overlap) {
            if (synchronized(this) { pending.remove(clip) }) revision.update { it + 1 }
        }
        fun invalidate() {
            synchronized(this) { pending.clear() }
            revision.update { it + 1 }
        }
        @Synchronized fun waiting(captureId: Long) = pending.any { it.captureId == captureId }

        // Read the revision before checking pending so a release between
        // the check and the subscription cannot be missed.
        suspend fun awaitQuiet(captureId: Long, current: () -> Boolean): Boolean {
            if (!waiting(captureId)) return current()
            return withTimeoutOrNull(INPUT_PAUSE_MS) {
                while (true) {
                    val seen = revision.value
                    if (!current()) return@withTimeoutOrNull false
                    if (!waiting(captureId)) break
                    revision.first { it != seen }
                }
                current()
            } == true
        }

        // Never occupy the input lane while waiting for a recognizer. If new
        // speech began while the lane was queued, do not run the old proposal.
        suspend fun withQuietInput(
            captureId: Long, lane: Mutex, current: () -> Boolean, input: suspend () -> Boolean,
        ): Boolean? {
            if (!awaitQuiet(captureId, current)) return null
            return lane.withLock {
                if (!current() || waiting(captureId)) null else input()
            }
        }
    }
}
