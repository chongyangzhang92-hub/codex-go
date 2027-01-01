// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class OfficialModelSave { SAVED, INVALID_CONFIGURATION, STORAGE_FAILURE }

// Never surface exception text from the credential store. Legacy failover addresses
// are validated by upsertProfile before it changes the active chat configuration.
internal suspend fun saveOfficialModel(write: () -> Boolean): OfficialModelSave =
    withContext(Dispatchers.IO) {
        try {
            if (write()) OfficialModelSave.SAVED else OfficialModelSave.STORAGE_FAILURE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            OfficialModelSave.INVALID_CONFIGURATION
        } catch (_: Exception) {
            OfficialModelSave.STORAGE_FAILURE
        }
    }
