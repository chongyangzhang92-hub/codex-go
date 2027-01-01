// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OfficialModelSaveTest {
    @Test fun badLegacyBackupCannotReachActivation() = runBlocking {
        var activated = false
        val result = saveOfficialModel {
            requireNotNull(SolCcSwitchStore.safeImportedEndpoints(
                "https://models.example.org", listOf("https://other.example.org/v1?old=true")
            ))
            activated = true
            true
        }
        assertFalse(activated)
        assertEquals(OfficialModelSave.INVALID_CONFIGURATION, result)
    }

    @Test fun failuresReturnOnlyAStatusAndSuccessfulRetryIsAllowed() = runBlocking {
        assertEquals(OfficialModelSave.STORAGE_FAILURE, saveOfficialModel { throw SecurityException("internal") })
        assertEquals(OfficialModelSave.STORAGE_FAILURE, saveOfficialModel { false })
        assertEquals(OfficialModelSave.SAVED, saveOfficialModel { true })
    }

    @Test(expected = CancellationException::class)
    fun closingThePanelStillCancelsSave() {
        runBlocking { saveOfficialModel { throw CancellationException("closed") } }
    }
}
