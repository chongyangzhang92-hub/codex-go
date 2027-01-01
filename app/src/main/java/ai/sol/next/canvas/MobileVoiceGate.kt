/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 Freefall contributors
 * Copyright (c) 2026 codex go
 * Android adaptation of src/freefall/audio/vad.py at
 * https://github.com/walidboulanouar/freefall/tree/30085234f8fe4fee8a42e2bc31a25843f294ed7a
 * Full license in assets/licenses/Freefall-MIT.txt.
 */
package ai.sol.next.canvas

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10

/** Audio-thread owned, 240 ms of 16 kHz mono PCM16. Never retain a recorder's scratch array. */
internal class MobileVoicePreRoll {
    private val frames = Array(12) { ByteArray(640) }
    private var next = 0
    private var size = 0

    fun push(frame: ByteArray) {
        require(frame.size == 640)
        frame.copyInto(frames[next])
        next = (next + 1) % frames.size
        if (size < frames.size) size++
    }

    fun seed(gate: MobileVoiceGate, triggerFrames: Int = size) {
        gate.seed(size, triggerFrames) { i -> frames[(next + frames.size - size + i) % frames.size] }
    }

    fun clear() {
        next = 0
        size = 0
    }
}

/**
 * Single utterance, mono 16 kHz signed little-endian PCM. The recorder may reuse
 * its 20 ms input buffer immediately. One instance belongs to one mic turn.
 * This acoustic gate is not an intent, speaker or authorization check.
 */
internal class MobileVoiceGate(
    private val silenceMs: Int = SILENCE_MS,
    initialNoiseDb: Double = -60.0,
    private val minDb: Double = MIN_DB,
    private val marginDb: Double = MARGIN_DB,
    private val maxVariationRatio: Double = MAX_VARIATION_RATIO,
) {
    companion object {
        /** Opt-in only for continuous 16 kHz chat. The predicate runs on the capture
         * thread and can veto early completion for any part of the utterance. */
        fun liveChat(initialNoiseDb: Double = -60.0, allowEarlyEnd: () -> Boolean = { true }): MobileVoiceGate =
            MobileVoiceGate(initialNoiseDb = initialNoiseDb).apply { chatTail = ChatTail(allowEarlyEnd) }

        private const val FRAME_BYTES = 640
        private const val FRAME_MS = 20
        private const val START_MS = 90
        // The original 30 ms capture first crosses 500 ms at 510 ms. On
        // 20 ms chunks wait one more chunk at exactly 500 ms: trailing.wav
        // resumes on that frame. Otherwise the last clause would be lost.
        private const val SILENCE_MS = 500 + FRAME_MS
        private const val STEADY_MS = 750
        private const val QUIET_DB = -55.0
        private const val PRE_SPIKE_FRAMES = 100 / FRAME_MS
        private const val POST_SPIKE_FRAMES = 200 / FRAME_MS
        private val MAINS_50 = 2.0 * cos(2 * PI * 50 / 16_000)
        private val MAINS_60 = 2.0 * cos(2 * PI * 60 / 16_000)
        private const val MAX_FRAMES = 20_000 / FRAME_MS
        private const val PRE_FRAMES = 10 // Includes the frames that opened the gate.
        private const val TAIL_FRAMES = 100 / FRAME_MS
        private const val STEADY_RANGE_DB = 6.0
        private const val PEAK_DROP_DB = 10.0
        private const val MIN_DB = -45.0
        private const val MARGIN_DB = 12.0
        private const val MAX_VARIATION_RATIO = 0.10
        private const val FULL_SCALE = 32768.0 * 32768.0 * (FRAME_BYTES / 2)
        private const val QUIET_ENERGY = FULL_SCALE * 0.00000316228 // -55 dBFS
    }

    /**
     * A falling syllable followed by sustained deep quiet can finish before the
     * usual pause. A level cutoff (including muted input), a soft voice near the
     * threshold or an isolated click is ambiguous. Keep the full window there.
     * This never opens the gate or changes how much audio is retained.
     */
    private class ChatTail(val allowed: () -> Boolean) {
        private var run = 0
        private var longestPause = 0
        private var olderDb = -120.0
        private var previousDb = -120.0
        private var released = false
        private var overlapped = false
        private var cleanVoiced = 0
        var followUp: (() -> Boolean)? = null
        var preview: PauseHint? = null

        fun reset() {
            overlapped = false
            cleanVoiced = 0
            followUp = null
            preview = null
            run = 0
            longestPause = 0
            released = false
        }

        fun markOverlap() {
            overlapped = true
            cleanVoiced = 0
            run = 0
            released = false
        }

        fun frame(voiced: Boolean, db: Double, pause: Int) {
            // A failed candidate must not disable fast release on later
            // utterances. Once open, a new output always cancels eligibility.
            if (voiced && pause > 0) {
                longestPause = maxOf(longestPause, pause)
                run = 0
            }
            if (!allowed() || (overlapped && followUp?.invoke() != true)) {
                markOverlap()
                return
            }
            if (!voiced) return
            // At least 100 ms of uninterrupted voice, with a full 12 dB margin
            // above the minimum before the level falls by at least 5 dB.
            run++
            // Don't credit an isolated click between two quiet stretches.
            if (overlapped && run >= 2) cleanVoiced += if (run == 2) 2 else 1
            released = run * FRAME_MS >= START_MS && olderDb >= MIN_DB + MARGIN_DB &&
                previousDb <= olderDb + 1.5 && previousDb - db >= 3.0 && olderDb - db >= 5.0
            olderDb = previousDb
            previousDb = db
        }

        // Repeated clause breaks should not exhaust both local previews before
        // the last clause. After a long pause, let the next one exceed it by
        // two frames. Always leave at least 200 ms before the normal endpoint.
        val previewAfter: Int get() = if (longestPause >= 12) minOf(16, longestPause + 2) else 8

        fun ready(voiceFrames: Int, silent: Int, quiet: Int): Boolean {
            // Allow the first 40 ms of the release to decay below -55 dBFS.
            // Later audible material, long speech or a long internal gap needs
            // the normal deadline. Short fragments get more time to continue.
            if (!released || quiet < silent - 2 || voiceFrames * FRAME_MS > 4_000) return false
            // A short, fully released first word can be followed by another
            // clause after 500 ms. Preserve the whole pause in that case.
            if (voiceFrames * FRAME_MS < 1_000) return false
            // A spoken follow-up must supply its own full second of voiced
            // frames past the echo window. Gaps and playback never count.
            if (overlapped && cleanVoiced * FRAME_MS < 1_000) return false
            return silent * FRAME_MS >= maxOf(360, longestPause * FRAME_MS + 140)
        }
    }

    private var chatTail: ChatTail? = null

    /** Preserve the pinned onset. This can only qualify the end of a long
     * follow-up, never open the mic, alter the clip or clear an echo check. */
    fun trackFollowUp(clear: () -> Boolean) {
        if (!active) return
        chatTail?.apply {
            followUp = clear
            markOverlap()
        }
    }

    // Only the decoder changes complete. Once the user resumes, the retained
    // length grows and any hint from the old pause is ineligible. No audio or
    // transcript crosses threads here. The full 520 ms deadline is unchanged.
    internal class PauseHint(val bytes: Int, @Volatile var complete: Boolean)

    internal fun checkLocalPause(waitForLocal: Boolean): PauseHint? {
        val tail = chatTail ?: return null
        return PauseHint(retainedPcmBytes, !waitForLocal).also { tail.preview = it }
    }

    fun keepFullTail() {
        chatTail = null
    }

    var speechDetected = false
        private set
    val active: Boolean get() = speechDetected && !finished
    internal val voicing: Boolean get() = active && silent == 0 && spikeCredit == 0
    // The first voiced frame precedes a confirmed onset by at least 80 ms.
    // A failed candidate returns to zero and must not own the next phrase.
    internal val hasCandidate: Boolean get() = onset > 0

    // A seeded candidate keeps the entire pre-roll until the 5th voiced frame opens it.
    private val pre = ByteArray((12 + 4) * FRAME_BYTES)
    private var preCapacity = PRE_FRAMES
    private var preNext = 0
    private var preSize = 0
    private var interruptCandidate = false
    private var noiseDb = initialNoiseDb.takeIf { it.isFinite() }?.coerceIn(-120.0, 0.0) ?: -60.0
    val currentNoiseDb: Double get() = noiseDb
    private var peakDb = -120.0
    private var onset = 0
    private var coherent = 0
    private var silent = 0
    /** Recorded quiet frames, not a wall clock or an estimate of ASR time. */
    internal val trailingQuietMs get() = silent * FRAME_MS
    // Keep explicit dictation, stitched realtime and barge-in windows unchanged.
    private var naturalTail = silenceMs == SILENCE_MS && minDb == MIN_DB &&
        marginDb == MARGIN_DB && maxVariationRatio == MAX_VARIATION_RATIO
    private var deepQuiet = 0
    private var spikeCredit = 0
    private var steady = 0
    private var steadyLow = 0.0
    private var steadyHigh = 0.0
    private var steadyStart = 0
    private var frames = 0
    private var finished = false
    private var pcm: ByteArray? = null

    fun seedPreRoll(frames: List<ByteArray>) {
        val count = frames.size.coerceAtMost(12)
        seed(count, count) { frames[frames.size - count + it] }
    }

    internal fun seed(count: Int, triggerFrames: Int, at: (Int) -> ByteArray) {
        require(count in 0..12 && triggerFrames in 0..count)
        check(!finished && frames == 0 && preSize == 0)
        preCapacity = maxOf(PRE_FRAMES, count + 4)
        naturalTail = false
        keepFullTail()
        interruptCandidate = triggerFrames in 1..4
        // Playback preceding the interrupt is audio context only. Do not use it to
        // calibrate ambient noise or to start a candidate on the assistant's voice.
        for (i in 0 until count) {
            val frame = at(i)
            require(frame.size == FRAME_BYTES)
            if (i < count - triggerFrames) buffer(frame) else accept(frame)
        }
    }

    private fun buffer(frame: ByteArray) {
        frame.copyInto(pre, preNext * FRAME_BYTES)
        preNext = (preNext + 1) % preCapacity
        preSize = minOf(preCapacity, preSize + 1)
    }

    /** Returns true on the first end boundary. A completed gate stays closed. */
    fun accept(frame: ByteArray): Boolean {
        if (finished || frame.isEmpty()) return finished
        require(frame.size == FRAME_BYTES)
        var energy = 0L
        var variation = 0L
        var previous = 0
        var i = 0
        while (i < FRAME_BYTES) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            energy += sample.toLong() * sample
            if (i != 0 && !speechDetected) {
                val delta = sample - previous
                variation += delta.toLong() * delta
            }
            previous = sample
            i += 2
        }
        val db = if (energy == 0L) -120.0 else 10.0 * log10(energy / FULL_SCALE)
        // A confirmed interruption has already passed the route-specific energy check.
        // Reapplying the full 12 dB onset margin would reject a soft headset speaker.
        val voiced = db > maxOf(minDb, noiseDb + if (interruptCandidate) 4.0 else marginDb)
        if (voiced || frames > 0) chatTail?.frame(voiced, db, silent)
        // Extra Android guard: the upstream energy detector alone can open on
        // a fan already running at start. Require two non-DC, smooth voiced
        // frames before exposing any PCM. A leading sibilant stays buffered.
        if (!speechDetected && voiced && variation > energy * 0.00075 && variation < energy * maxVariationRatio) {
            coherent++
        }
        if (frames == 0) {
            buffer(frame)
            if (!voiced) {
                noiseDb = 0.95 * noiseDb + 0.05 * db
                resetCandidate()
                return false
            }
            peakDb = maxOf(peakDb, db)
            onset++
            if (onset * FRAME_MS < START_MS) return false
            val dest = pcm ?: ByteArray(MAX_FRAMES * FRAME_BYTES).also { pcm = it }
            // Once per candidate, put the circular pre-roll back in time order.
            val split = if (preSize == preCapacity) preNext * FRAME_BYTES else 0
            val end = preSize * FRAME_BYTES
            pre.copyInto(dest, 0, split, end)
            if (split > 0) pre.copyInto(dest, end - split, 0, split)
            frames = preSize
            speechDetected = coherent >= 2
            return false
        }
        frame.copyInto(checkNotNull(pcm), frames * FRAME_BYTES)
        frames++
        if (voiced) {
            // A single ADC spike in deep silence shouldn't restart the full pause.
            // Leave it in the PCM and cancel the credit on any speech-like return.
            spikeCredit = if (naturalTail && speechDetected && spikeCredit == 0 &&
                deepQuiet >= PRE_SPIKE_FRAMES && isolatedSpike(frame, energy)) deepQuiet + 1 else 0
            deepQuiet = 0
            peakDb = maxOf(peakDb, db)
            silent = 0
            trackSteady(db)
        } else {
            silent++
            if (db <= QUIET_DB) deepQuiet++ else {
                deepQuiet = 0
                spikeCredit = 0
            }
        }
        if (!speechDetected) {
            if (coherent >= 2) speechDetected = true
            else if (silent * FRAME_MS >= silenceMs || (frames - preSize + onset) * FRAME_MS >= STEADY_MS) {
                // A steady fan can start above the cold-start threshold. Learn only from a
                // sustained rejected candidate, never from an isolated chime or a voiced turn.
                if (coherent == 0 && silent == 0) {
                    noiseDb = maxOf(noiseDb, db.coerceAtMost(-30.0))
                }
                resetCandidate()
                preSize = 0
                preNext = 0
                return false
            }
        }
        val escaped = steady * FRAME_MS >= STEADY_MS || (steady * FRAME_MS == SILENCE_MS &&
            naturalTail && speechDetected && frames - steadyStart == steady && steadyHigh <= -31.0 &&
            steadyHigh <= peakDb - 15.0 && steadyHigh - steadyLow <= 1.5 && mainsHum())
        val pause = silent + if (deepQuiet >= POST_SPIKE_FRAMES) spikeCredit else 0
        val earlyEnd = speechDetected && silent > 0 && spikeCredit == 0 &&
            chatTail?.ready(frames - preSize + onset - silent, silent, deepQuiet) == true &&
            chatTail?.preview?.let { it.bytes == retainedPcmBytes && it.complete } != false
        if (escaped || earlyEnd || pause * FRAME_MS >= silenceMs || frames >= MAX_FRAMES) {
            if (!speechDetected) {
                resetCandidate()
                return false
            }
            val lastVoice = if (escaped) steadyStart else frames - silent
            if (escaped) noiseDb = maxOf(noiseDb, steadyLow.coerceAtMost(-30.0))
            frames = minOf(frames, lastVoice + TAIL_FRAMES)
            finished = true
        }
        return finished
    }

    // audio() retains 100 ms of quiet. Start one local, side-effect-free pass only
    // after those bytes have settled. This does not release the utterance early.
    internal val mayDecodeLocally: Boolean
        get() = canStartLocalDecode && silent == (chatTail?.previewAfter ?: 8)

    // Give a draining local recognizer or an expiring echo window up to six
    // more frames to become ready. A new voiced frame resets this interval.
    internal val canStartLocalDecode: Boolean
        get() = active && spikeCredit == 0 && frames in 16..400 &&
            silent - (chatTail?.previewAfter ?: 8) in 0..6

    internal val retainedPcmBytes: Int
        get() = when {
            !speechDetected -> 0
            finished -> frames * FRAME_BYTES
            else -> (frames - (silent - TAIL_FRAMES).coerceAtLeast(0)) * FRAME_BYTES
        }

    /** Independent copy for automatic end or an explicit stop while speaking. */
    fun audio(): ByteArray {
        if (!speechDetected) return ByteArray(0)
        return checkNotNull(pcm).copyOf(retainedPcmBytes)
    }

    private fun resetCandidate() {
        chatTail?.reset()
        interruptCandidate = false
        onset = 0
        coherent = 0
        peakDb = -120.0
        steady = 0
        silent = 0
        deepQuiet = 0
        spikeCredit = 0
        frames = 0
    }

    /** Only an uninterrupted, near-pure mains tone may use the normal silence
     * deadline. Check two Goertzel bins over exactly 500 ms (25 or 30 cycles).
     * A low pitch or stable volume alone cannot identify noise. No per-frame FFT. */
    private fun mainsHum(): Boolean {
        val data = checkNotNull(pcm)
        val end = frames * FRAME_BYTES
        val samples = 8_000
        var energy = 0L
        var a = 0.0
        var b = 0.0
        var c = 0.0
        var d = 0.0
        for (i in end - samples * 2 until end step 2) {
            val x = (data[i].toInt() and 255) or (data[i + 1].toInt() shl 8)
            energy += x.toLong() * x
            val next50 = x + MAINS_50 * a - b
            val next60 = x + MAINS_60 * c - d
            b = a
            a = next50
            d = c
            c = next60
        }
        val power50 = a * a + b * b - MAINS_50 * a * b
        val power60 = c * c + d * d - MAINS_60 * c * d
        return energy > 0 && 2.0 * maxOf(power50, power60) >= 0.995 * samples * energy
    }

    /** One sample holds at least 90% of the entire 20 ms frame's energy,
     * and removing that sample leaves less than -55 dBFS. */
    private fun isolatedSpike(frame: ByteArray, energy: Long): Boolean {
        if (energy * 9 > 10L * 32768 * 32768) return false
        for (i in frame.indices step 2) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            val power = sample.toLong() * sample
            if (power * 10 >= energy * 9) return energy - power < QUIET_ENERGY
        }
        return false
    }

    /** Only above-threshold chunks count. Silence neither adds to nor resets this run. */
    private fun trackSteady(db: Double) {
        if (db > peakDb - PEAK_DROP_DB) {
            steady = 0
            return
        }
        val low = minOf(steadyLow, db)
        val high = maxOf(steadyHigh, db)
        if (steady > 0 && high - low <= STEADY_RANGE_DB) {
            steadyLow = low
            steadyHigh = high
            steady++
        } else {
            steadyLow = db
            steadyHigh = db
            steadyStart = frames - 1
            steady = 1
        }
    }
}
