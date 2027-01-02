// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SkydiveVoiceAppLaunchTest {
    @Test fun resolutionLeavesTheCallerAndOnlyOneCurrentTargetCanLaunch() = runBlocking {
        val caller = Thread.currentThread()
        var checks = 0
        var launches = 0
        val result = launchCurrentVoiceApp(
            current = { assertSame(caller, Thread.currentThread()); checks++; true },
            resolve = { assertNotSame(caller, Thread.currentThread()); "target" },
            launch = { assertSame(caller, Thread.currentThread()); launches++; it == "target" },
        )
        assertTrue(result)
        assertEquals(2, checks)
        assertEquals(1, launches)
    }

    @Test fun staleOrMissingTargetIsNeverDispatched() = runBlocking {
        assertFalse(launchCurrentVoiceApp<String>({ false }, { error("stale scan") }, { error("stale launch") }))
        assertFalse(launchCurrentVoiceApp<String>({ true }, { null }, { error("missing target") }))
        var held = true
        assertFalse(launchCurrentVoiceApp({ held }, { held = false; "target" }, { error("ownership changed") }))
    }

    @Test fun cancellationDuringPackageLookupDoesNotLaunch() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        var launched = false
        val request = async {
            launchCurrentVoiceApp(
                { true },
                { entered.complete(Unit); check(finish.await(5, TimeUnit.SECONDS)); "target" },
                { launched = true; true },
            )
        }
        try {
            withTimeout(5_000L) { entered.await() }
            request.cancel()
        } finally {
            finish.countDown()
            request.cancelAndJoin()
        }
        assertFalse(launched)
    }
}
