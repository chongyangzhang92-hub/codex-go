// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CheckNodeActionTest {
    @Test fun aggregateOrUnknownStateCannotSelectEitherDirection() {
        assertEquals(true, CheckNodeAction.binary(AccessibilityNodeInfo.CHECKED_STATE_TRUE))
        assertEquals(false, CheckNodeAction.binary(AccessibilityNodeInfo.CHECKED_STATE_FALSE))
        assertNull(CheckNodeAction.binary(AccessibilityNodeInfo.CHECKED_STATE_PARTIAL))
        assertNull(CheckNodeAction.binary(-1))
    }

    @Test fun customMissingOrAmbiguousClickIsNotANativeSelection() {
        val click = AccessibilityNodeInfo.ACTION_CLICK
        val focus = AccessibilityNodeInfo.ACTION_FOCUS
        fun standard(vararg actions: Pair<Int, String?>) =
            CheckNodeAction.standardClick(actions.toList(), { it.first }, { it.second })
        assertTrue(standard(focus to "Focus", click to null))
        assertTrue(standard(click to ""))
        assertFalse(standard(focus to "Focus"))
        assertFalse(standard(click to "Open"))
        assertFalse(standard(click to "", click to ""))
    }

    @Test fun reboundWindowOrOwnerChangeConsumesAttemptWithoutInput() {
        for (stop in 0..3) {
            val permit = CheckNodeAction.Permit()
            val seen = mutableListOf<Int>()
            fun check(i: Int): Boolean { seen += i; return i != stop }
            repeat(2) {
                assertFalse(permit.send({ check(0) }, { check(1) }, { check(2) }, { check(3) },
                    { error("unverified action") }))
            }
            assertEquals((0..stop).toList(), seen)
        }
    }

    @Test fun takeoverBetweenTheWindowAndDispatchStopsTheClick() {
        var bound = true
        assertFalse(CheckNodeAction.Permit().send({ true }, { bound }, { bound = false; true },
            { bound }, { error("late click") }))
    }

    @Test fun successMissingReceiptAndThrownDispatchAreAllSingleUse() {
        for (mode in 0..2) {
            val permit = CheckNodeAction.Permit()
            var calls = 0
            fun send() = permit.send({ true }, { true }, { true }, { true }) {
                calls++
                if (mode == 2) throw IllegalStateException("service changed")
                mode == 1
            }
            val result = runCatching { send() }
            if (mode == 2) assertTrue(result.isFailure) else assertEquals(mode == 1, result.getOrThrow())
            assertFalse(send())
            assertEquals(1, calls)
        }
    }

    @Test fun overlappingCallsShareOnePermit() {
        val pool = Executors.newFixedThreadPool(4)
        val calls = AtomicInteger()
        val gate = CountDownLatch(1)
        val permit = CheckNodeAction.Permit()
        try {
            val futures = List(16) {
                pool.submit<Boolean> {
                    gate.await()
                    permit.send({ true }, { true }, { true }, { true }) { calls.incrementAndGet(); true }
                }
            }
            gate.countDown()
            assertEquals(1, futures.count { it.get(5, TimeUnit.SECONDS) })
            assertEquals(1, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
