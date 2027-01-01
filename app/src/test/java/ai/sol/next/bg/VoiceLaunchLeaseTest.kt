// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLaunchLeaseTest {
    @Test fun hangupTakeoverAndReplacementCannotCommitAnOldLaunch() {
        val display = Any()
        val call = Any()
        val launch = VoiceLaunchLease(display, "example.app", "Demo", 7, call)
        fun owns(active: VoiceLaunchLease<Any>? = launch, vd: Any? = display, owner: Any? = call,
                 epoch: Long = 7, manual: Boolean = false, worker: Boolean = false) =
            launch.owns(active, vd, epoch, owner, manual, worker)
        assertTrue(owns())
        assertFalse(owns(active = null))
        assertFalse(owns(owner = null))
        assertFalse(owns(owner = Any()))
        assertFalse(owns(epoch = 8))
        assertFalse(owns(vd = Any()))
        assertFalse(owns(manual = true))
        assertFalse(owns(worker = true))
        assertFalse(owns(active = VoiceLaunchLease(display, "example.app", "Demo", 7, call)))
        val direct = VoiceLaunchLease(display, "example.app", "Demo", 7, null)
        assertTrue(direct.owns(direct, display, 7, null, false, false))
        assertFalse(direct.owns(direct, display, 7, call, false, false))
    }

    @Test fun pendingPackageIsExclusiveBeforeFirstFrameAndDuringSiblingLaunches() {
        val pkg = "example.app"
        fun conflicts(voice: String? = null, worker: String? = null, top: String = "",
                      cached: String = "", held: Boolean = false) =
            VoiceLaunchLease.occupied(pkg, voice, worker, top, cached, held)
        assertTrue(conflicts(voice = pkg))
        assertTrue(conflicts(worker = pkg.uppercase()))
        assertTrue(conflicts(top = pkg, held = true))
        assertTrue(conflicts(cached = pkg, held = true))
        assertFalse(conflicts(cached = pkg))
        assertFalse(conflicts(voice = "second.app", worker = "third.app", held = true))
    }

    @Test fun manualLaunchReservesBeforeDispatchWithoutShowingVoiceProgress() = runBlocking {
        val lock = Any()
        val slot = SlotLaunchReservations<Any>()
        val voice = VoiceLaunchLease(Any(), "other.app", "Other", 1L, null)
        val before = slot.revision
        val result = slot.withManual(lock, "manual.app", eligible = {
            assertTrue(Thread.holdsLock(lock))
            true
        }) { ticket ->
            assertFalse(Thread.holdsLock(lock))
            synchronized(lock) {
                assertTrue(slot.ownsManual(ticket))
                assertFalse(slot.ownsManual(null))
                assertNull(slot.voice)
                assertTrue(VoiceLaunchLease.occupied("MANUAL.app", slot.pendingPackage, null, "", "", false))
                assertFalse(VoiceLaunchLease.occupied("other.app", slot.pendingPackage, null, "", "", false))
                assertFalse(slot.reserveVoice(voice))
            }
            assertNull(slot.withManual(lock, "manual.app", { true }) { error("duplicate dispatch") })
            "confirmed"
        }
        assertEquals("confirmed", result)
        assertTrue(slot.ownsManual(null))
        assertNull(slot.pendingPackage)
        assertTrue(slot.revision != before)
    }

    @Test fun cancellingManualLaunchReleasesOnlyItsOwnReservation() = runBlocking {
        val lock = Any()
        val slot = SlotLaunchReservations<Any>()
        val launch = launch(start = CoroutineStart.UNDISPATCHED) {
            slot.withManual<Unit>(lock, "manual.app", { true }) { awaitCancellation() }
        }
        assertEquals("manual.app", slot.pendingPackage)
        launch.cancelAndJoin()
        assertNull(slot.pendingPackage)
        val display = Any()
        val first = VoiceLaunchLease(display, "manual.app", "Demo", 1L, null)
        val second = VoiceLaunchLease(display, "manual.app", "Demo", 1L, null)
        assertTrue(slot.reserveVoice(first))
        assertNull(slot.withManual(lock, "manual.app", { true }) { error("voice already owns the display") })
        assertTrue(slot.releaseVoice(first))
        assertTrue(slot.reserveVoice(second))
        assertFalse(slot.releaseVoice(first))
        assertSame(second, slot.voice)
        assertTrue(slot.releaseVoice(second))
    }

    @Test fun staleSelectionAndFailedOrThrowingManualDispatchLeaveNoLaunchBehind() = runBlocking {
        val lock = Any()
        val slot = SlotLaunchReservations<Any>()
        val revision = slot.revision
        assertNull(slot.withManual(lock, "manual.app", { false }) { error("stale selection") })
        assertEquals(revision, slot.revision)
        assertEquals(false, slot.withManual(lock, "manual.app", { true }) { false })
        assertNull(slot.pendingPackage)
        val failure = runCatching { slot.withManual<Unit>(lock, "manual.app", { true }) { error("failed") } }
        assertTrue(failure.isFailure)
        assertNull(slot.pendingPackage)
    }

    @Test fun simultaneousManualAndVoiceClaimsOnDifferentDisplaysCannotBothStartTheSameApp() = runBlocking {
        withTimeout(5_000L) {
            val lock = Any()
            val left = SlotLaunchReservations<Any>()
            val right = SlotLaunchReservations<Any>()
            val voiceTicket = VoiceLaunchLease(Any(), "sample.app", "Sample", 1L, null)
            fun free(peer: SlotLaunchReservations<Any>) =
                !VoiceLaunchLease.occupied("sample.app", peer.pendingPackage, null, "", "", false)
            // Keep the winner in flight until the other display has tried to claim the app.
            val start = CompletableDeferred<Unit>()
            val manualChecked = CompletableDeferred<Unit>()
            val voiceChecked = CompletableDeferred<Unit>()
            val manual = async(Dispatchers.Default) {
                start.await()
                left.withManual(lock, "sample.app", eligible = {
                    manualChecked.complete(Unit)
                    free(right)
                }) {
                    voiceChecked.await()
                    true
                } ?: false
            }
            val voice = async(Dispatchers.Default) {
                start.await()
                val granted = synchronized(lock) { free(left) && right.reserveVoice(voiceTicket) }
                voiceChecked.complete(Unit)
                try {
                    manualChecked.await()
                    granted
                } finally {
                    if (granted) synchronized(lock) { right.releaseVoice(voiceTicket) }
                }
            }
            start.complete(Unit)
            assertTrue(manual.await() xor voice.await())
            assertNull(left.pendingPackage)
            assertNull(right.pendingPackage)
        }
    }
}
