/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import ai.sol.next.auth.SolTrialGatewayClient.TrialState
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.SolCcSwitchSingleModelAndExtrasTest.InMemoryPrefs
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalRemovalTest {
    @get:Rule val dir = TemporaryFolder()
    private val model = LocalModel.E4B
    private val other = LocalModel.E2B
    private fun card(m: LocalModel) = ProviderProfile(
        id = m.profileId, name = m.displayName, kind = "local", category = "chat",
        baseUrl = m.baseUrl, chatModel = m.id, agentModel = m.id,
    )
    private val config = CcSwitchState(activeChatProfileId = model.profileId, profiles = listOf(card(model)))
    private val trial = TrialState(gatewayUrl = "https://trial.invalid", signedIn = true, sessionToken = "synthetic", remainingYuan = "1")
    private val removal = LocalRemoval(model, config, true, trial)

    @Test fun admissionAndDeletionCannotBothWinEvenWhenRacing() {
        val workers = Executors.newFixedThreadPool(2)
        try {
            repeat(64) {
                val requests = LocalModelRequests()
                val ready = CyclicBarrier(2)
                val start = workers.submit<Boolean> { ready.await(5, TimeUnit.SECONDS); requests.start(1, model) }
                val remove = workers.submit<Boolean> { ready.await(5, TimeUnit.SECONDS); requests.beginRemoval(model) }
                assertNotEquals(start.get(5, TimeUnit.SECONDS), remove.get(5, TimeUnit.SECONDS))
                assertTrue(requests.start(2, other))
                if (requests.inUse(model)) {
                    assertFalse(requests.beginRemoval(model))
                    assertTrue(requests.finish(1))
                } else {
                    assertFalse(requests.start(3, model))
                    assertFalse(requests.beginRemoval(model))
                    requests.endRemoval(model)
                }
                assertTrue(requests.inUse(other))
                assertTrue(requests.start(4, model))
            }
        } finally { workers.shutdownNow() }
    }

    @Test fun allStreamsMustEndAndTheOtherModelKeepsItsReservation() {
        val requests = LocalModelRequests()
        repeat(4) { assertTrue(requests.start(it.toLong(), if (it == 0) other else model)) }
        assertFalse(requests.start(5, model))
        for (token in 1L..3L) {
            assertFalse(requests.beginRemoval(model))
            assertTrue(requests.finish(token))
            assertFalse(requests.finish(token))
        }
        assertTrue(requests.beginRemoval(model))
        assertTrue(requests.inUse(other))
        assertFalse(requests.isEmpty())
        requests.endRemoval(model)
        assertTrue(requests.finish(0))
        assertTrue(requests.isEmpty())
    }

    @Test fun changesInSelectionAccountGatewayOrProfileInvalidateConfirmation() {
        assertTrue(removal.matches(config, true, trial))
        assertFalse(removal.matches(config, false, trial))
        assertFalse(removal.matches(config, true, trial.copy(signedIn = false)))
        assertFalse(removal.matches(config, true, trial.copy(remainingYuan = "0.00")))
        assertFalse(removal.matches(config, true, trial.copy(sessionToken = "another")))
        assertFalse(removal.matches(config.copy(profiles = config.profiles + card(other)), true, trial))
        assertFalse(removal.matches(config.copy(activeChatProfileId = other.profileId), true, trial))
        assertTrue(LocalRemoval(model, config, false, null).matches(config, false, trial))
    }

    @Test fun noSwitchOnFailedEraseOrStaleConfirmation() = runBlocking {
        var erased = false
        var detached = false
        assertEquals(LocalRemoval.Outcome.CHANGED, removal.commit({ false }, { erased = true; true }, { detached = true; true }))
        assertFalse(erased)
        assertEquals(LocalRemoval.Outcome.FILE_ERROR, removal.commit({ true }, { false }, { detached = true; true }))
        assertFalse(detached)
        assertEquals(LocalRemoval.Outcome.SETTINGS_ERROR,
            removal.commit({ !erased }, { erased = true; true }, { detached = true; true }))
        assertTrue(erased)
        assertFalse(detached)
        assertEquals(LocalRemoval.Outcome.SETTINGS_ERROR, removal.commit({ true }, { true }, { false }))
    }

    @Test fun cancellationWhileErasingDoesNotAbandonProfileOrReleaseTheModelEarly() = runBlocking {
        val requests = LocalModelRequests()
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var detached = false
        val task = launch {
            check(requests.beginRemoval(model))
            try {
                removal.commit({ true }, { started.complete(Unit); proceed.await(); true }, { detached = true; true })
            } finally { requests.endRemoval(model) }
        }
        started.await()
        task.cancel()
        yield()
        assertFalse(requests.start(1, model))
        proceed.complete(Unit)
        task.join()
        assertTrue(detached)
        assertTrue(requests.start(2, model))
    }

    @Test fun aPartialDownloadCannotDeleteAnUnrelatedProviderWithTheSameId() = runBlocking {
        val collision = card(model).copy(baseUrl = "https://example.invalid/v1")
        for (profiles in listOf(emptyList(), listOf(collision), listOf(card(other)))) {
            val pending = LocalRemoval(model, CcSwitchState(profiles = profiles), false, null)
            assertEquals(LocalRemoval.Outcome.REMOVED, pending.commit({ true }, { true }, { error("No owned profile") }))
        }
    }

    @Test fun storeRejectsChangesBetweenConfirmationAndDeletionAndKeepsTheOtherProfile() {
        val prefs = InMemoryPrefs()
        val root = dir.newFolder("profiles")
        val store = SolCcSwitchStore(root, SolSettingsStore(prefs))
        fun save(m: LocalModel) {
            val p = card(m)
            store.upsertProfile(p.id, p.name, p.kind, "chat", p.baseUrl, p.protocol, "", p.chatModel,
                agentModel = p.agentModel, activateFor = "chat")
        }
        save(model)
        val before = store.state.value
        save(other)
        assertFalse(store.deleteProfile(model.profileId, before))
        val now = store.state.value
        assertTrue(now.profiles.any { it.id == model.profileId })
        assertTrue(store.deleteProfile(model.profileId, now))
        val restored = SolCcSwitchStore(root, SolSettingsStore(prefs))
        assertFalse(restored.state.value.profiles.any { it.id == model.profileId })
        assertEquals(other.profileId, restored.activeChatProfile()?.id)
        assertEquals(other.profileId, restored.activeAgentProfile()?.id)
    }
}
