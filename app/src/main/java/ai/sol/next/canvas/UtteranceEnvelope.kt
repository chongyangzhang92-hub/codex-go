// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/** Ephemeral replay check for a single previous 16 kHz mono utterance. Retains no samples. */
internal class UtteranceEnvelope private constructor(
    private val level: DoubleArray,
    private val change: DoubleArray,
    private val tone: DoubleArray,
    private val pitch: DoubleArray,
    private val phase: ByteArray,
    private val quietPower: Double,
    private val quietPitchPower: Double,
) {
    companion object {
        private const val STEP = 80 // 5 ms
        private const val LAG_BYTES = 11 * 2 // Sub-millisecond spectral check, coprime with the 80-sample step
        private const val TONE_BYTES = 53 * 2 // An independent lag disambiguates equal-energy tones
        // Store a 16-bin phase only for frames with enough energy near 200 Hz.
        private val sinTable = DoubleArray(STEP + STEP / 4) { kotlin.math.sin(2 * kotlin.math.PI * it / STEP) }
        private const val SHIFT = 26 // 130 ms
        private const val WINDOW = 40 // 200 ms
        private const val DRIFT = 4 // At most 20 ms around the global alignment
        private const val WIDTH = 2 * DRIFT + 1
        private const val PENALTY = 0.00035

        /** Accept the recorder's raw PCM16LE or its canonical 44-byte WAV wrapper only. */
        fun from(clip: ByteArray, wav: Boolean): UtteranceEnvelope? {
            val start = if (wav) 44 else 0
            val bytes = clip.size - start
            if (bytes !in 19_200..640_000 || bytes % 2 != 0) return null // 600 ms to 20 s
            val pcm = ByteBuffer.wrap(clip).order(ByteOrder.LITTLE_ENDIAN)
            fun tag(at: Int, value: String) = value.indices.all { clip[at + it].toInt() == value[it].code }
            if (wav != (tag(0, "RIFF") && tag(8, "WAVE"))) return null
            if (wav && (pcm.getInt(4) != clip.size - 8 || !tag(12, "fmt ") || pcm.getInt(16) != 16 ||
                pcm.getShort(20).toInt() != 1 || pcm.getShort(22).toInt() != 1 ||
                pcm.getInt(24) != 16_000 || pcm.getInt(28) != 32_000 || pcm.getShort(32).toInt() != 2 ||
                pcm.getShort(34).toInt() != 16 || !tag(36, "data") || pcm.getInt(40) != bytes)) return null

            val frames = (bytes / 2 + STEP - 1) / STEP
            val level = DoubleArray(frames + 3)
            val change = DoubleArray(level.size)
            val tone = DoubleArray(level.size)
            val pitch = DoubleArray(level.size)
            val phase = ByteArray(level.size) { -1 }
            var voiced = 0
            var quietFrames = 0
            var noise = 0L
            var hissFrames = 0
            var quietPairs = 0
            var quietPitch = 0L
            var wasQuiet = false
            fun smooth(out: DoubleArray, index: Int, energy: Long) {
                val rms = sqrt(energy.toDouble() / STEP)
                out[index] += rms
                out[index + 1] += 2 * rms
                out[index + 2] += 2 * rms
                out[index + 3] += rms
            }
            for (frame in 0 until frames) {
                val offset = start + frame * STEP * 2
                var energy = 0L
                var delta = 0L
                var spectral = 0L
                var periodic = 0L
                var real = 0.0
                var imag = 0.0
                for (i in offset until minOf(offset + STEP * 2, clip.size) step 2) {
                    val sample = pcm.getShort(i).toLong()
                    val d = if (i >= start + LAG_BYTES) sample - pcm.getShort(i - LAG_BYTES) else sample
                    val t = if (i >= start + TONE_BYTES) sample - pcm.getShort(i - TONE_BYTES) else sample
                    energy += sample * sample
                    delta += d * d
                    spectral += t * t
                    // Periodicity at 5 ms is independent of both shorter lags.
                    val p = if (frame > 0) sample - pcm.getShort(i - STEP * 2) else sample
                    periodic += p * p
                    val k = (i - offset) / 2
                    real += sample * sinTable[k + STEP / 4]
                    imag += sample * sinTable[k]
                }
                val quiet = energy < 180L * 180 * STEP
                if (!quiet) voiced++ else {
                    // The lag is one complete frame. Exclude transitions into quiet.
                    if (wasQuiet) {
                        quietPairs++
                        quietPitch += periodic
                    }
                    quietFrames++
                    noise += energy
                    if (energy >= 80L * 80 * STEP) hissFrames++
                }
                if (!quiet && real * real + imag * imag > energy * STEP * 0.05) {
                    phase[frame + 1] = ((kotlin.math.atan2(imag, real) * (8 / kotlin.math.PI) + 16.5).toInt() and 15).toByte()
                }
                wasQuiet = quiet
                smooth(level, frame, energy)
                smooth(change, frame, delta)
                smooth(tone, frame, spectral)
                smooth(pitch, frame, periodic)
            }
            // Filter the four contours once before time alignment.
            for (v in arrayOf(level, change, tone, pitch)) {
                var previous = 0.0
                for (i in v.indices) {
                    val raw = v[i]
                    v[i] = (previous + 30 * raw + v.getOrElse(i + 1) { 0.0 }) / 32
                    previous = raw
                }
            }
            // Reject sparse clicks, DC and stationary noise even if their levels happen to match.
            val power = level.sumOf { it * it }
            if (voiced < 60 || level.sum().let { it * it } >= 0.97 * power * level.size ||
                change.sumOf { it * it } < power * 0.004) return null
            val scale = 1.0 / sqrt(power)
            for (i in level.indices) {
                level[i] *= scale
                change[i] *= scale
                tone[i] *= scale
                pitch[i] *= scale
            }
            // Account for sustained microphone hiss only. A single quiet
            // syllable cannot set the floor. Smoothing weights sum to six.
            val quietPower = if (quietFrames < 8 || hissFrames * 4 < quietFrames * 3) 0.0 else
                noise.toDouble() * 36.0 / (quietFrames * STEP * power)
            val quietPitchPower = if (quietPower == 0.0 || quietPairs < 7) 0.0 else
                quietPitch.toDouble() * 36.0 / (quietPairs * STEP * power)
            return UtteranceEnvelope(level, change, tone, pitch, phase, quietPower, quietPitchPower)
        }
    }

    // Only used for an utterance spanning a reply. Estimate one clock ratio
    // for the entire recording. This cannot stretch or skip individual words.
    // Use the original PCM just once to restore both spectral baselines.
    fun matchesResampled(other: UtteranceEnvelope?, clip: ByteArray, wav: Boolean): Boolean {
        if (other == null || level.size !in 243..1603 || other.level.size !in 243..1603) return false
        val start = if (wav) 44 else 0
        val size = (clip.size - start) / 2
        if ((size + STEP - 1) / STEP + 3 != other.level.size) return false

        fun moments(x: DoubleArray): Pair<Double, Double> {
            // level already has unit squared norm.
            var mean = 0.0
            for (i in x.indices) mean += i * x[i] * x[i]
            var variance = 0.0
            for (i in x.indices) {
                val d = (i - mean) * x[i]
                variance += d * d
            }
            return mean to sqrt(variance)
        }
        val (mean, width) = moments(level)
        val (nextMean, nextWidth) = moments(other.level)
        if (minOf(width, nextWidth) < WINDOW) return false
        var rate = nextWidth / width
        var center = nextMean
        if (rate !in 0.94..1.06) return false

        // Coarse-to-fine fit on 5 ms frames. Unrelated speech usually
        // exceeds the error budget within the first few syllables.
        fun error(r: Double, c: Double, cutoff: Double): Double {
            val scale = sqrt(r)
            var sum = 0.0
            val y = other.level
            for (i in 1 until level.size - 2) {
                val t = (i - mean) * r + c
                val j = t.toInt()
                val v = if (t >= 0 && j < y.lastIndex) y[j] + (y[j + 1] - y[j]) * (t - j) else 0.0
                val d = level[i] - scale * v
                sum += d * d
                if (sum > cutoff) return sum
            }
            return sum
        }
        var best = error(rate, center, 0.12)
        if (best > 0.12) return false
        var step = 1.0
        repeat(7) {
            val baseRate = rate
            val baseCenter = center
            for (a in -1..1) for (b in -1..1) {
                if (a == 0 && b == 0) continue
                val r = baseRate + a * step / width
                val c = baseCenter + b * step
                val score = error(r, c, best)
                if (score < best) {
                    best = score
                    rate = r
                    center = c
                }
            }
            step *= 0.5
        }
        val shift = center - mean * rate
        if (best > 0.019 || abs(rate - 1.0) !in 0.007..0.04 || abs(shift) > SHIFT) return false

        // A smoothed frame i is centered on (i - 1) * STEP. Pad the
        // fractional offset on the left. Never crop either end to fit.
        val phase = (shift - 1 + rate) * STEP
        val stride = STEP * rate
        val padding = (ceil(phase / stride) * stride - phase).coerceAtLeast(0.0)
        val pcm = ByteBuffer.wrap(clip).order(ByteOrder.LITTLE_ENDIAN)
        val count = ceil((size + padding) / rate).toInt()
        val restored = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val t = i * rate - padding
            val j = t.toInt()
            val value = if (t < 0 || j >= size) 0 else {
                val x = pcm.getShort(start + 2 * j).toInt()
                val y = if (j + 1 < size) pcm.getShort(start + 2 * j + 2).toInt() else x
                // Compensate for interpolation loss on recordings already resampled
                // by the capture stack, preserving short fricatives.
                val k = if (t - j < 0.5 || j + 1 == size) j else j + 1
                val sample = if (k == j) x else y
                if (k == 0 || k + 1 >= size) sample else {
                    val left = pcm.getShort(start + (k - 1) * 2).toInt()
                    val right = pcm.getShort(start + (k + 1) * 2).toInt()
                    (sample + (2 * sample - left - right) / 6).coerceIn(-32768, 32767)
                }
            }
            restored.putShort(value.toShort())
        }
        return matches(from(restored.array(), wav = false), resampled = true)
    }

    fun matches(other: UtteranceEnvelope?) = matches(other, resampled = false)

    // Veto a local cluster of phase changes when playback and capture are otherwise
    // aligned. A global phase offset in live microphone audio is not a local edit.
    private fun coherent(other: UtteranceEnvelope, shift: Int, resampled: Boolean): Boolean {
        var samples = 0
        var bad = 0
        var local = 0
        var peak = 0
        val recent = ByteArray(WINDOW)
        for (i in maxOf(0, -shift) until minOf(phase.size, other.phase.size - shift)) {
            val j = i + shift
            val slot = i % recent.size
            local -= recent[slot]
            recent[slot] = 0
            if (phase[i] >= 0 && other.phase[j] >= 0) {
                samples++
                if (((phase[i] - other.phase[j]) and 15) in 2..14) {
                    recent[slot] = 1
                    bad++
                    local++
                    peak = maxOf(peak, local)
                }
            }
        }
        return samples < 60 || peak <= WINDOW / 4 || (!resampled && bad * 16 > samples)
    }

    private fun matches(other: UtteranceEnvelope?, resampled: Boolean): Boolean {
        if (other == null || abs(level.size - other.level.size) > 2 * SHIFT) return false
        var best = -1.0
        var shift = 0
        for (offset in -SHIFT..SHIFT) {
            var dot = 0.0
            for (i in maxOf(0, -offset) until minOf(level.size, other.level.size - offset)) {
                dot += level[i] * other.level[i + offset]
            }
            if (dot > best) {
                best = dot
                shift = offset
            }
        }
        if (best < 0.98) return false
        // Normalizing over a long utterance dilutes the contribution of a
        // single edited word. Keep the same local tolerance per three seconds.
        val commonFrames = minOf(level.size, other.level.size) - 2 * SHIFT // Allow end padding.
        val windowScale = 600.0 / maxOf(600, commonFrames)
        // Matched noise floors should not mask a quiet correction. Compensate
        // mainly for different background amplitudes, not their combined power.
        val noiseDelta = sqrt(quietPower) - sqrt(other.quietPower)
        val hiss = minOf(0.00015 * windowScale,
            (WINDOW / 4) * (noiseDelta * noiseDelta + 0.05 * (quietPower + other.quietPower)))
        // Check every overlapping window, including any unmatched start or end against zero.
        // The difference contour rejects equal loudness with different frequency content.
        fun close(a: DoubleArray, b: DoubleArray, limit: Double): Boolean {
            val first = minOf(0, -shift)
            fun error(i: Int): Double {
                val d = a.getOrElse(i) { 0.0 } - b.getOrElse(i + shift) { 0.0 }
                return d * d
            }
            fun power(i: Int): Double {
                fun paired(u: DoubleArray, v: DoubleArray): Double {
                    val x = u.getOrElse(i) { 0.0 }
                    val y = v.getOrElse(i + shift) { 0.0 }
                    return (x * x + y * y) * 0.5
                }
                return maxOf(paired(level, other.level), paired(a, b))
            }
            var sum = 0.0
            var energy = 0.0
            val localWindow = WINDOW / 4
            val floor = if (a === level) hiss else 2 * hiss
            // A finite difference across the clip boundary also contains
            // the jump from background noise to zero. Keep both ends in
            // the comparison; confine its allowance to unmatched padding.
            val paddingFloor = if (a === level) floor else
                maxOf(floor, minOf(0.0007 * windowScale, 8 * hiss))
            // Check whether periodicity still differs after removing the stationary
            // background energy on each side. Keep the original raw checks as well.
            val testSignal = a === pitch && (quietPitchPower > 0 || other.quietPitchPower > 0)
            fun signalError(i: Int) = pitchSignalError(other, i, i + shift)
            var signal = 0.0
            var local = 0.0
            for (i in first until maxOf(a.size, b.size - shift)) {
                sum += error(i)
                if (i >= first + WINDOW) sum -= error(i - WINDOW)
                if (sum > limit * windowScale) return false
                // A quiet syllable in a pause can hide beside a louder word
                // in the 200 ms window. Give it a shorter relative check.
                if (testSignal) signal += signalError(i) - signalError(i - localWindow)
                local += error(i)
                energy += power(i)
                if (i >= first + localWindow) {
                    local -= error(i - localWindow)
                    energy -= power(i - localWindow)
                }
                if (i >= first + localWindow - 1 && energy < 0.001 * windowScale) {
                    val pad = i < localWindow - 1 || i + shift < localWindow - 1 ||
                        i >= a.size || i + shift >= b.size
                    if (testSignal && !pad && signal > 0.28 * (0.0001 * windowScale + energy)) return false
                    val limitHere = if (pad) paddingFloor else floor
                    if (local > limitHere + 0.28 * (0.0001 * windowScale + energy)) return false
                }
            }
            return true
        }
        if (best >= 0.996 && close(level, other.level, 0.0035) && close(change, other.change, 0.005) &&
            close(tone, other.tone, 0.004) && close(pitch, other.pitch, if (resampled) 0.006 else 0.004)) return coherent(other, shift, resampled)
        return matchesDrift(other, shift, best, windowScale, resampled, hiss)
    }

    private fun pitchSignalError(other: UtteranceEnvelope, i: Int, j: Int): Double {
        if (i !in pitch.indices || j !in other.pitch.indices) return 0.0
        val x = pitch[i]
        val y = other.pitch[j]
        val d = sqrt(maxOf(0.0, x * x - quietPitchPower)) -
            sqrt(maxOf(0.0, y * y - other.quietPitchPower))
        return d * d
    }

    // A recorder may repeat or drop a few milliseconds. A single monotone path
    // must explain all four contours and visit every frame on both sides.
    private fun matchesDrift(
        other: UtteranceEnvelope, shift: Int, similarity: Double, windowScale: Double,
        resampled: Boolean, hiss: Double,
    ): Boolean {
        val first = minOf(0, -shift) - DRIFT
        val rows = maxOf(level.size, other.level.size - shift) + DRIFT - first
        val path = ByteArray(rows * WIDTH)
        val cost = DoubleArray(WIDTH) { if (it == DRIFT) 0.0 else Double.POSITIVE_INFINITY }
        fun square(x: Double) = x * x
        fun DoubleArray.at(i: Int) = getOrElse(i) { 0.0 }
        fun distance(i: Int, j: Int): Double {
            val short = square(change.at(i) - other.change.at(j))
            val long = square(tone.at(i) - other.tone.at(j))
            val periodic = square(pitch.at(i) - other.pitch.at(j))
            val combined = square(level.at(i) - other.level.at(j)) + 0.5 * (short + long)
            // The combined 0.0035 budget must also enforce the fixed-shift
            // limits of 0.005 and 0.004 on each individual frequency contour.
            return maxOf(combined, short * (0.0035 / 0.005),
                maxOf(long * (0.0035 / 0.004), periodic * (0.0035 / (if (resampled) 0.006 else 0.004))))
        }

        for (row in 0 until rows) for (lane in 0 until WIDTH) {
            val offset = lane - DRIFT
            if (row + offset !in 0 until rows || abs(shift + offset) > SHIFT) {
                cost[lane] = Double.POSITIVE_INFINITY
                continue
            }
            // Left already holds this row. Right still holds the previous row.
            var best = cost[lane]
            val at = row * WIDTH + lane
            if (lane > 0 && cost[lane - 1] + PENALTY < best) {
                best = cost[lane - 1] + PENALTY
                path[at] = 1
            }
            if (lane + 1 < WIDTH && cost[lane + 1] + PENALTY < best) {
                best = cost[lane + 1] + PENALTY
                path[at] = -1
            }
            cost[lane] = best + distance(first + row, first + row + shift + offset)
        }
        if (cost[DRIFT] > 0.022) return false

        // Recheck every overlapping window on the chosen path. Quiet syllables
        // also have a relative limit so a changed word cannot hide in a long clip.
        val errors = DoubleArray(WINDOW)
        val powers = DoubleArray(WINDOW)
        var local = 0.0
        var power = 0.0
        var total = 0.0
        var row = rows - 1
        var lane = DRIFT
        var slot = 0
        var slips = 0
        val levelErrors = DoubleArray(WINDOW / 4)
        var shortError = 0.0
        var shortEnergy = 0.0
        val testSignal = quietPitchPower > 0 || other.quietPitchPower > 0
        val signalErrors = if (testSignal) DoubleArray(WINDOW / 4) else null
        val signalPowers = if (testSignal) DoubleArray(WINDOW / 4) else null
        var shortSignal = 0.0
        var shortPower = 0.0
        var pairedFrames = 0
        while (row >= 0) {
            val i = first + row
            val j = i + shift + lane - DRIFT
            val error = distance(i, j)
            val energy = 0.5 * (square(level.at(i)) + square(other.level.at(j)))
            val oldest = (slot + WINDOW - WINDOW / 4) % WINDOW
            val slotShort = slot % levelErrors.size
            val levelError = square(level.at(i) - other.level.at(j))
            shortError += levelError - levelErrors[slotShort]
            levelErrors[slotShort] = levelError
            shortEnergy += energy - powers[oldest]
            if (shortEnergy < 0.001 * windowScale &&
                shortError > hiss + 0.28 * (0.00008 * windowScale + shortEnergy)) return false
            if (signalErrors != null && signalPowers != null) {
                val paired = i in pitch.indices && j in other.pitch.indices
                pairedFrames = if (paired) pairedFrames + 1 else 0
                val signal = pitchSignalError(other, i, j)
                val pitchPower = maxOf(energy, 0.5 * (square(pitch.at(i)) + square(other.pitch.at(j))))
                shortSignal += signal - signalErrors[slotShort]
                shortPower += pitchPower - signalPowers[slotShort]
                signalErrors[slotShort] = signal
                signalPowers[slotShort] = pitchPower
                if (pairedFrames >= WINDOW / 4 && shortPower < 0.001 * windowScale &&
                    shortSignal > 0.28 * (0.0001 * windowScale + shortPower)) return false
            }
            local += error - errors[slot]
            power += energy - powers[slot]
            if (local > 0.0035 * windowScale || local > 0.16 * (0.01 * windowScale + power)) return false
            errors[slot] = error
            powers[slot] = energy
            slot = (slot + 1) % WINDOW
            total += levelError
            val direction = path[row * WIDTH + lane].toInt()
            // Include only a short alignment allowance at the padded edges.
            if (direction != 0 && ++slips > (if (resampled) 6 else 10)) return false
            lane -= direction
            if (direction != 1) row--
        }
        // The aligned level error must beat the original strict cutoff and
        // improve by at least 20% over the fixed shift (squared error = 2 - 2*cos).
        return slips > 0 && total <= minOf(0.0075, 0.8 * (2.0 - 2.0 * similarity)) && coherent(other, shift, resampled)
    }
}
