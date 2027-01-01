// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class VoiceCorrectionTest {
    @Test fun onlyTheMostRecentAcceptedCorrectionOwnsPlayback() {
        val c = VoiceCorrection()
        c.submitted("first")
        assertFalse(c.canRestart("first"))
        assertTrue(c.acknowledge("first", true))
        assertFalse(c.acknowledge("first", true))
        assertTrue(c.canRestart("first"))
        c.submitted("second")
        assertFalse(c.acknowledge("first", true))
        assertFalse(c.canRestart("first"))
        assertTrue(c.acknowledge("second", true))
        assertTrue(c.requiresMatch)
        assertFalse(c.canRestart(""))
        assertFalse(c.canRestart("first"))
        assertTrue(c.canRestart("second"))
        c.reset()
        assertFalse(c.canRestart("second"))
        assertFalse(c.requiresMatch)
    }
    @Test fun noRestartOnHaltOrLegacyAck() {
        val c = VoiceCorrection()
        c.submitted("halt")
        assertTrue(c.acknowledge("halt", false))
        assertFalse(c.canRestart("halt"))
        c.submitted("legacy")
        assertTrue(c.acknowledge("", true))
        assertFalse(c.requiresMatch)
        assertFalse(c.canRestart("legacy"))
        assertFalse(c.canRestart(""))
    }
}
