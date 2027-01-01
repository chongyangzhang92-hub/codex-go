// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class MobileScreenOwnerTest {
    private val a = MobileScreenOwner("alice@1", "thread-a")
    private val b = a.copy(thread = "thread-b")
    private val pkg = "test.local.notes"

    @Test fun manualHandoffKeepsTheSecondScreenWithoutKeepingItsInputTicket() {
        val feed = VirtualScreenFeed()
        val first = MobileScreenLease()
        val second = MobileScreenLease { feed.clear() }
        fun selected() = listOf(first, second).filter { it.prefers(a, 10, false, a.account, pkg) }
            .maxByOrNull { it.lastUse }
        assertTrue(second.bind(a, 1, false, a.account))
        val old = feed.open(a, 2, 7, operation = true)
        second.releaseForManual(3, feed.active(3), a.account, pkg)
        second.finish(a, 4, a.account)
        assertNull(second.current(5, false, a.account))
        assertFalse(feed.nextStep(old, 6))
        assertSame(second, selected())
        assertTrue(second.bind(a, 11, false, a.account))
        val fresh = feed.open(a, 12, 8, operation = true)
        assertFalse(feed.nextStep(old, 13))
        assertTrue(feed.nextStep(fresh, 13))
    }

    @Test fun selectingAnotherScreenOrClaimingItFromAnotherThreadSupersedesTheHint() {
        val first = MobileScreenLease()
        val second = MobileScreenLease()
        assertTrue(second.bind(a, 1, false, a.account))
        assertTrue(first.bind(a, 2, false, a.account))
        second.releaseForManual(3, false, a.account, pkg)
        assertTrue(first.lastUse > second.lastUse)
        assertTrue(second.available(b, 4, false, a.account))
        assertFalse(second.prefers(b, 5, false, a.account, pkg))
        assertTrue(second.bind(b, 6, false, a.account))
        assertFalse(second.prefers(a, 7, false, a.account, pkg))
        assertEquals(b, second.current(8, false, a.account))
    }

    @Test fun manualPreferenceExpiresAndCannotSurviveAccountAppDisplayOrAnonymousUseChanges() {
        fun released() = MobileScreenLease().apply {
            assertTrue(bind(a, 0, false, a.account))
            releaseForManual(1, false, a.account, pkg)
            assertTrue(prefers(a, 2, false, a.account, pkg))
        }
        val until = 1 + MobileScreenLease.IDLE_MS
        val expired = released()
        assertTrue(expired.prefers(a, until - 1, false, a.account, pkg))
        assertFalse(expired.prefers(a, until, true, a.account, pkg))
        val signedOut = released().apply { current(3, true, "alice@2") }
        val changed = released().apply { assertFalse(prefers(a, 3, false, a.account, "other.app")) }
        val detached = released().apply { clear() }
        val anonymous = released().apply { assertTrue(bind(null, 3, false, a.account)) }
        for (screen in listOf(signedOut, changed, detached, anonymous)) {
            assertFalse(screen.prefers(a, 4, false, a.account, pkg))
        }
    }

    @Test fun missingAppOrExpiredLeaseCannotCreateAPreference() {
        for (app in listOf(null, "", pkg)) {
            val screen = MobileScreenLease()
            assertTrue(screen.bind(a, 0, false, a.account))
            val now = if (app == pkg) MobileScreenLease.IDLE_MS else 1L
            screen.releaseForManual(now, false, a.account, app)
            assertNull(screen.current(now, false, a.account))
            assertFalse(screen.prefers(a, now, false, a.account, pkg))
        }
    }

    @Test fun otherConversationAndAnonymousReadCannotStealOrRenew() {
        var changes = 0
        val lease = MobileScreenLease { changes++ }
        assertTrue(lease.bind(a, 1, false, a.account))
        assertTrue(lease.bind(a.copy(), 2, false, a.account))
        assertFalse(lease.bind(b, 3, false, a.account))
        assertFalse(lease.available(null, 4, false, a.account))
        assertEquals(2L, lease.lastUse)
        assertEquals(1, changes)
        assertEquals(a, lease.current(5, false, a.account))
        lease.clear()
        assertEquals(2, changes)
        assertTrue(lease.bind(b, 6, false, a.account))
    }

    @Test fun leaseExpiresOnlyAfterIdleWithNoJobOrFrameTicket() {
        val lease = MobileScreenLease()
        assertTrue(lease.bind(a, 0, false, a.account))
        assertFalse(lease.bind(b, MobileScreenLease.IDLE_MS - 1, false, a.account))
        assertFalse(lease.bind(b, MobileScreenLease.IDLE_MS, true, a.account))
        assertTrue(lease.bind(b, MobileScreenLease.IDLE_MS + 1, false, a.account))
    }

    @Test fun lateJobCompletionCannotRenewOrReviveAfterTakeover() {
        val lease = MobileScreenLease()
        assertTrue(lease.bind(a, 0, false, a.account))
        lease.finish(a, MobileScreenLease.IDLE_MS, a.account)
        assertEquals(a, lease.current(MobileScreenLease.IDLE_MS + 1, false, a.account))
        lease.clear()
        lease.finish(a, MobileScreenLease.IDLE_MS + 2, a.account)
        assertNull(lease.current(MobileScreenLease.IDLE_MS + 3, false, a.account))
    }

    @Test fun accountSwitchInvalidatesEvenBusyLeaseAndRejectsStaleCaller() {
        val lease = MobileScreenLease()
        val next = a.copy(account = "alice@2")
        assertTrue(lease.bind(a, 1, false, a.account))
        assertNull(lease.current(2, true, next.account))
        assertTrue(lease.bind(next, 3, false, next.account))
        assertFalse(lease.bind(a, 4, false, next.account))
        assertEquals(next, lease.current(5, false, next.account))
    }
}
