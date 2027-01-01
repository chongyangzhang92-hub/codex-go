// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.voice.encodePcm16ToWav
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class UtteranceEnvelopeTest {
    private fun envelope(pcm: ByteArray) = requireNotNull(UtteranceEnvelope.from(pcm, false))

    private fun wave(gain: Double = 1.0, pitch: Double = 1.0): ByteArray {
        val data = ByteBuffer.allocate(96_000).order(ByteOrder.LITTLE_ENDIAN)
        repeat(48_000) { sample ->
            val step = sample / 80
            val syllable = sin(PI * step / 47)
            val changed = step in 282 until 322
            val scale = 10_000 * (0.12 + 0.88 * syllable * syllable) * (if (changed) gain else 1.0)
            val phase = 2 * PI * sample / 80 * (if (changed) pitch else 1.0)
            data.putShort((scale * sin(phase)).toInt().toShort())
        }
        return data.array()
    }

    private fun replay(source: ByteArray, shift: Int): ByteArray {
        val input = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN)
        val output = ByteBuffer.allocate(source.size + 2 * (shift + 721)).order(ByteOrder.LITTLE_ENDIAN)
        val noise = Random(shift.toLong())
        repeat(output.capacity() / 2) { i ->
            val value = if (i - shift in 0 until source.size / 2) input.short * 0.42 else 0.0
            output.putShort((value + noise.nextGaussian() * 120).toInt().toShort())
        }
        return output.array()
    }

    private fun sampled(source: ByteArray, speed: Double, lead: Int, gain: Double): ByteArray {
        val data = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN)
        val samples = ((source.size / 2 - 1) / speed).toInt()
        val result = ByteBuffer.allocate(2 * (lead + samples + 143)).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { i ->
            val t = i * speed
            val j = t.toInt()
            val a = data.getShort(2 * j).toInt()
            val b = data.getShort(2 * j + 2).toInt()
            result.putShort(2 * (i + lead), (gain * (a + (b - a) * (t - j))).toInt().toShort())
        }
        return result.array()
    }

    private fun UtteranceEnvelope.resampled(pcm: ByteArray, wav: Boolean = false): Boolean {
        val clip = if (wav) encodePcm16ToWav(pcm) else pcm
        return matchesResampled(UtteranceEnvelope.from(clip, wav), clip, wav)
    }

    @Test fun globallyChangedSampleClockMustExplainBothEndsAndEverySyllable() {
        val source = wave()
        val a = envelope(source)
        for (speed in listOf(0.966, 0.981, 1.012, 1.028, 1.036)) {
            val copy = sampled(source, speed, 391, 0.68)
            assertTrue("rate $speed", a.resampled(copy))
            assertTrue("wav $speed", a.resampled(copy, wav = true))
            for (edited in listOf(wave(pitch = 1.3), wave(gain = 0.72),
                source.copyOfRange(0, 3_200) + source, source + source.copyOfRange(0, 3_200))) {
                assertFalse("edit $speed", a.resampled(sampled(edited, speed, 391, 0.68)))
            }
        }
        assertFalse(a.resampled(source))
        assertFalse(a.resampled(sampled(source, 1.09, 0, 0.98)))
        assertFalse(a.resampled(ByteArray(source.size)))
        assertFalse(a.resampled(source.copyOf(1_350)))
        val short = source.copyOf(32_000)
        assertFalse(envelope(short).resampled(sampled(short, 1.03, 0, 0.86)))
    }

    /** Repeat or drop complete PCM samples inside the utterance, keeping both ends intact. */
    private fun drift(source: ByteArray, ms: Int, fraction: Double = 0.5): ByteArray {
        val at = (source.size / 2 * fraction).toInt() * 2
        val delta = ms * 32
        return ByteArray(source.size + delta).also {
            source.copyInto(it, 0, 0, at)
            source.copyInto(it, at, at - delta)
        }
    }

    private fun compare(a: UtteranceEnvelope, b: UtteranceEnvelope, expected: Boolean) {
        assertEquals(expected, a.matches(b))
        assertEquals(expected, b.matches(a))
    }

    @Test fun rejectTheSameClipOnlyWhilePendingOrStillSpeakingAcrossTheAdjacentAnswer() {
        val turns = MobileChatUtterances()
        fun repeated(value: UtteranceEnvelope?, continued: Boolean) =
            turns.replayReference(continued)?.matches(value) == true
        val recorded = wave()
        val copy = envelope(replay(recorded, 1794))
        assertFalse(repeated(copy, false))
        assertTrue(turns.accept("问题", 30L, envelope(recorded)))
        assertTrue(repeated(copy, false))
        assertFalse(turns.crossesLastReply(true))
        assertFalse(repeated(envelope(wave(pitch = 1.5)), false))
        turns.finishTurn()
        assertTrue(repeated(copy, true))
        assertTrue(turns.crossesLastReply(true))
        assertFalse(turns.crossesLastReply(false))
        assertFalse(repeated(copy, false))
        assertFalse(repeated(null, true))
        turns.finishTurn()
        assertFalse(repeated(copy, true))
        assertFalse(turns.crossesLastReply(true))
    }

    @Test fun noisyGainAndOffsetMatchInBothDirectionsAcrossPcmAndWav() {
        val pcm = wave()
        val a = envelope(pcm)
        val b = requireNotNull(UtteranceEnvelope.from(encodePcm16ToWav(replay(pcm, 1794)), true))
        pcm.fill(0)
        assertTrue(a.matches(b))
        assertTrue(b.matches(a))
        assertFalse(a.matches(null))
    }

    @Test fun localChangeRejectsHighGlobalSimilarityAndIdenticalLoudnessAtAnotherPitch() {
        val a = envelope(wave())
        // Only 200 ms changed in 3 seconds. The volume cosine is ~0.9977 and ~1 respectively.
        // The last pitch also has nearly identical energy at the first 11-sample lag.
        for (other in listOf(wave(gain = 0.75), wave(pitch = 1.5), wave(pitch = 3.0),
            wave(pitch = 80.0 / 11 - 1))) {
            compare(a, envelope(other), false)
            compare(a, envelope(drift(other, 20, 0.25)), false)
        }
    }

    @Test fun aBriefRecorderSlipCanBeAlignedButAnExtendedEditCannot() {
        val source = wave()
        val a = envelope(source)
        for (ms in listOf(-20, -10, -5, 5, 10, 20)) {
            compare(a, envelope(drift(source, ms)), true)
            compare(a, envelope(replay(drift(source, ms), 45)), true)
        }
        compare(a, envelope(drift(source, 50)), false)
        compare(a, envelope(drift(source, -50)), false)
        val shifted = drift(drift(source, 10, 0.28), -10, 0.72)
        compare(a, envelope(shifted), true)
        compare(a, envelope(drift(drift(wave(pitch = 1.5), 10, 0.28), -10, 0.72)), false)
    }

    @Test fun aLongSharedContextCannotDiluteOneDifferentSyllable() {
        val phrase = wave()
        val source = ByteArray(6 * phrase.size) { phrase[it % phrase.size] }
        val a = envelope(source)
        compare(a, envelope(drift(source, 10)), true)
        for (phraseEdit in listOf(wave(gain = 0.75), wave(pitch = 1.1))) {
            val changed = source.copyOf()
            phraseEdit.copyInto(changed, phrase.size * 2)
            compare(a, envelope(changed), false)
            compare(a, envelope(drift(changed, 10)), false)
        }
    }

    @Test fun silenceNoiseShortOrMalformedInputsDoNotProvideReplayEvidence() {
        val raw = wave()
        val wav = encodePcm16ToWav(raw)
        val noise = ByteArray(raw.size).also { Random(17).nextBytes(it) }
        for (invalid in listOf(ByteArray(0), ByteArray(40_000), noise, raw.copyOf(9500),
            raw.copyOf(raw.size - 1), raw.copyOf(640_002), wav)) {
            assertNull(UtteranceEnvelope.from(invalid, false))
        }
        assertNull(UtteranceEnvelope.from(raw, true))
        for (at in listOf(0, 4, 8, 12, 16, 20, 22, 24, 28, 32, 34, 36, 40)) {
            val invalid = wav.copyOf()
            invalid[at] = (invalid[at].toInt() xor 1).toByte()
            assertNull(UtteranceEnvelope.from(invalid, true))
        }
    }

    /** Optional test-only classpath resources, never included in app assets. */
    @Test fun voiceReplayAndSimilarAlternateRecordingWhenProvided() {
        fun recording(key: String): ByteArray {
            val name = System.getProperty(key)
            assumeNotNull(name)
            return checkNotNull(javaClass.classLoader?.getResourceAsStream(checkNotNull(name))).use { it.readBytes() }
        }
        val source = recording("voice.replay.original")
        val other = recording("voice.replay.alternate")
        val original = envelope(source)
        for (offset in listOf(45, 79, 126, 1794)) {
            val trial = envelope(replay(source, offset))
            assertTrue(original.matches(trial))
            assertTrue(trial.matches(original))
        }
        for (ms in listOf(-10, -5, 5, 10, 20)) {
            compare(original, envelope(drift(source, ms, 0.52)), true)
            compare(original, envelope(replay(drift(source, ms, 0.52), 45)), true)
        }
        compare(original, envelope(other), false)
        for (rate in listOf(0.976, 0.987, 1.011, 1.028, 1.034)) {
            for (pad in listOf(0, 67, 1789)) {
                val copy = sampled(source, rate, pad, 0.91)
                assertTrue("recording $rate $pad", original.resampled(copy, wav = pad == 67))
                assertFalse(original.resampled(sampled(other, rate, pad, 0.91)))
            }
        }
        // Sweep through the entire utterance, including similar-volume words.
        // Don't claim a correction when the replacement is below the mic floor.
        val left = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN)
        val right = ByteBuffer.wrap(other).order(ByteOrder.LITTLE_ENDIAN)
        val samples = 2_400
        for (at in 0..minOf(source.size, other.size) - samples * 2 step 800) {
            var energy = 0L
            for (i in at until at + samples * 2 step 2) {
                val delta = left.getShort(i).toLong() - right.getShort(i)
                energy += delta * delta
            }
            if (energy < 180L * 180 * samples) continue
            val changed = source.copyOf()
            other.copyInto(changed, at, at, at + samples * 2)
            assertFalse("substitution at $at", original.resampled(sampled(changed, 1.012, 74, 0.64)))
        }
        for (part in listOf(0.02, 0.50, 0.86)) {
            val changed = source.copyOf()
            val at = (source.size / 2 * part).toInt() * 2
            other.copyInto(changed, at, at, at + 5_600)
            compare(original, envelope(changed), false)
            assertFalse(original.resampled(sampled(changed, 1.028, 19, 0.91)))
            compare(original, envelope(drift(changed, 10, 0.3)), false)
        }
    }
}
