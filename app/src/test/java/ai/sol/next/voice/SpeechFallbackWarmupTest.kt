// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.voice

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SpeechFallbackWarmupTest {
    @Test fun inactiveSpeechDoesNotConsumeTheFirstEligibleOnset() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val pending = SpeechFallbackWarmup()
        val results = mutableListOf<Boolean>()
        var loads = 0
        fun speech(allowed: Boolean) {
            pending.onSpeech(this, worker, { allowed }, { ++loads; true }, { results.add(it) })
        }
        speech(false)
        testScheduler.runCurrent()
        assertEquals(0, loads)
        repeat(6) { speech(true) }
        assertEquals(0, loads) // the recording callback never loads the model
        testScheduler.runCurrent()
        speech(true)
        testScheduler.runCurrent()
        assertEquals(1, loads)
        assertEquals(listOf(true), results)
    }

    @Test fun stoppingOrMutingBeforeDispatchSuppressesThePendingLoad() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        for (cancelFirst in listOf(false, true)) {
            val owner = CoroutineScope(Job() + worker)
            if (cancelFirst) owner.cancel()
            SpeechFallbackWarmup().onSpeech(owner, worker, { true },
                { fail("closed session loaded model"); false }, { fail("callback after cancellation") })
            owner.cancel()
            testScheduler.runCurrent()
        }
    }

    @Test fun releaseDuringNativeLoadHasNoLateCallback() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(Job() + worker)
        var entered = false
        SpeechFallbackWarmup().onSpeech(owner, worker, { true },
            { entered = true; owner.cancel(); true }, { fail("released voice") })
        testScheduler.runCurrent()
        assertTrue(entered)
    }

    @Test fun loadingErrorsDoNotEndTheVoiceCallOrCreateARetryLoop() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val job = SpeechFallbackWarmup()
        val results = mutableListOf<Boolean>()
        repeat(3) {
            job.onSpeech(this, worker, { true }, { throw IOException("missing") }, { results.add(it) })
            testScheduler.runCurrent()
        }
        assertEquals(listOf(false), results)
    }

    @Test fun constrainedDevicesKeepTheOnDemandPath() {
        val reserve = 128L * 1024 * 1024
        val needed = 3L * SolSenseVoiceModelManager.MODEL_EXPECTED_BYTES
        assertTrue(SpeechFallbackWarmup.hasRoom(false, false, reserve + needed, reserve))
        assertFalse(SpeechFallbackWarmup.hasRoom(false, false, reserve + needed - 1, reserve))
        assertFalse(SpeechFallbackWarmup.hasRoom(true, false, Long.MAX_VALUE, reserve))
        assertFalse(SpeechFallbackWarmup.hasRoom(false, true, Long.MAX_VALUE, reserve))
        assertFalse(SpeechFallbackWarmup.hasRoom(false, false, 0L, Long.MAX_VALUE))
        assertFalse(SpeechFallbackWarmup.hasRoom(false, false, Long.MAX_VALUE, -1L))
    }
}
