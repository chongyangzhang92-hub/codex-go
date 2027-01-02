// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SkydiveAppIndexTest {
    private val one = listOf("sample.one" to "Sample")
    private val two = one + ("sample.two" to "Sample")

    @Test fun everyForcedReadIsFreshAndEmptyResultsDoNotResurrectOldPackages() {
        var installed = one
        var reads = 0
        val index = SkydiveAppIndex({ 42L }) { reads++; installed }
        assertEquals(one, index.load(false))
        assertEquals(one, index.load(false))
        installed = two
        assertEquals(two, index.load(true))
        assertNull(SkydiveVirtualCore.installedLaunch("Sample", index.load(true)))
        installed = emptyList()
        assertTrue(index.load(true).isEmpty())
        assertTrue(index.load(false).isEmpty())
        assertEquals(5, reads)
    }

    @Test fun expiryIsMeasuredFromQueryStartAndClockRollbackIsNotAHit() {
        var now = 100L
        var reads = 0
        val index = SkydiveAppIndex({ now }) { reads++; now += 4_000L; one }
        index.load(false)
        now = 60_099L
        index.load(false)
        assertEquals(1, reads)
        now++
        index.load(false)
        assertEquals(2, reads)
        now = 60_099L
        index.load(false)
        assertEquals(3, reads)
    }

    @Test fun overlappingColdReadersShareOneScanAndNeverHoldUpForcedChecks() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val index = SkydiveAppIndex({ 100L }) {
            if (calls.incrementAndGet() == 1) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                one
            } else two
        }
        val cold = async(Dispatchers.IO) { index.load(false) }
        try {
            withTimeout(5_000L) { entered.await() }
            val alsoCold = async(Dispatchers.IO) { index.load(false) }
            val forced = async(Dispatchers.IO) { index.load(true) }
            assertEquals(two, withTimeout(5_000L) { forced.await() })
            release.countDown()
            assertEquals(two, cold.await())
            assertEquals(two, alsoCold.await())
            assertEquals(two, index.load(false))
            assertEquals(2, calls.get())
        } finally { release.countDown() }
    }

    @Test fun parallelColdReadsScanJustOnce() = runBlocking {
        val calls = AtomicInteger()
        val index = SkydiveAppIndex({ 100L }) { calls.incrementAndGet(); one }
        val lists = List(12) { async(Dispatchers.IO) { index.load(false) } }.awaitAll()
        assertTrue(lists.all { it == one })
        assertEquals(1, calls.get())
    }

    @Test fun slowIndexDoesNotDelayStandbyAndAnOverlappingClaimRechecksThePool() = runBlocking {
        val standby = SkydiveStandby()
        val releaseIndex = CountDownLatch(1)
        val releaseDisplay = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val creating = CompletableDeferred<Unit>()
        val count = AtomicInteger()
        val caller = Thread.currentThread()
        var published = false
        coroutineScope {
            standby.prepare(this, index = {
                if (Thread.currentThread() !== caller) started.complete(Unit)
                check(releaseIndex.await(5, TimeUnit.SECONDS))
            }) {
                if (Thread.currentThread() !== caller) creating.complete(Unit)
                check(releaseDisplay.await(5, TimeUnit.SECONDS))
                count.incrementAndGet()
                published = true
            }
            try {
                withTimeout(5_000L) { started.await(); creating.await() }
                val requested = CompletableDeferred<Unit>()
                val claim = async(Dispatchers.IO) {
                    requested.complete(Unit)
                    standby.provision { if (!published) count.incrementAndGet(); published }
                }
                withTimeout(5_000L) { requested.await() }
                releaseDisplay.countDown()
                assertTrue(withTimeout(5_000L) { claim.await() })
                assertEquals(1, count.get())
            } finally {
                releaseDisplay.countDown()
                releaseIndex.countDown()
            }
        }
    }

    @Test fun prewarmFailureCannotCancelTheDisplayOrPoisonColdLookups() = runBlocking {
        val standby = SkydiveStandby()
        var completed = false
        val calls = AtomicInteger()
        val index = SkydiveAppIndex({ 0L }) {
            if (calls.incrementAndGet() == 1) error("transient read")
            one
        }
        coroutineScope { standby.prepare(this, { index.load(false) }) { completed = true } }
        assertTrue(completed)
        assertEquals(one, index.load(false))
    }
}
