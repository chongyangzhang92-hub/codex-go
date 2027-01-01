// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceIdleLimitTest {
    @Test fun usesShortestDeadlineAndReservesTimeForDispatch() {
        assertEquals(4_000L, VoiceHttpConnections.reuseMs("timeout=5, max=500"))
        assertEquals(750L, VoiceHttpConnections.reuseMs("max=15; TIMEOUT = 1 ; timeout=8"))
        assertEquals(0L, VoiceHttpConnections.reuseMs("timeout=5,timeout=0"))
        assertEquals(179_000L, VoiceHttpConnections.reuseMs("timeout=999999999"))
    }

    @Test fun ignoresUnrelatedOrMalformedFields() {
        listOf("maxtimeout=4", "timeout=-1", "timeout=3.5", "timeout=5foo", "max=4", "timeout=999999999999999")
            .forEach { assertNull(it, VoiceHttpConnections.reuseMs(it)) }
    }
}
