/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.SolTrialGatewayClient.TrialState
import ai.sol.next.local.LocalModel
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import org.junit.Assert.*
import org.junit.Test

class LocalModelsPanelTest {
    private val tasks = listOf("chat", "agent", "image", "video", "vision", "voice", "other")

    private fun actions(ready: Set<LocalModel>) = LocalModelActions(
        active = null, registered = LocalModel.entries.toSet(), ready = ready,
        importFile = { error("An eligibility check must not open the picker") },
        working = null, deleting = false,
        activate = { error("An eligibility check must not switch models") },
        remove = { error("An eligibility check must not remove models") },
    )

    @Test fun deletionFollowsTheEffectiveChatRouteEvenWithSeveralRemainingCards() {
        val phone = LocalModel.E4B
        fun card(m: LocalModel) = ProviderProfile(
            id = m.profileId, name = m.displayName, kind = "local", baseUrl = m.baseUrl, chatModel = m.id,
        )
        val external = ProviderProfile(
            id = "outside", name = "Outside", kind = "custom", baseUrl = "https://remote.test/v1",
            apiKey = "test-only", chatModel = "chat",
        )
        val local = CcSwitchState(activeChatProfileId = phone.profileId, profiles = listOf(card(phone)))
        val spare = card(LocalModel.E2B)
        assertNull(localRemovalTarget(local, phone))
        assertEquals(LocalRemovalTarget.Device(LocalModel.E2B), localRemovalTarget(local.copy(profiles = local.profiles + spare), phone))
        val reverse = local.copy(activeChatProfileId = spare.id, profiles = listOf(spare, card(phone)))
        assertEquals(LocalRemovalTarget.Device(phone), localRemovalTarget(reverse, LocalModel.E2B))
        for (providers in listOf(listOf(external), listOf(external, external.copy(id = "second")))) {
            val mixed = local.copy(profiles = local.profiles + providers)
            assertEquals(LocalRemovalTarget.Provider, localRemovalTarget(mixed, phone))
            assertEquals(LocalRemovalTarget.Provider, localRemovalTarget(mixed.copy(profiles = mixed.profiles + spare), phone))
            assertNull(localRemovalTarget(mixed.copy(activeChatProfileId = external.id), phone))
        }
        val trial = TrialState(gatewayUrl = "https://trial.test", signedIn = true, sessionToken = "test", remainingYuan = "1")
        assertEquals(LocalRemovalTarget.Trial, localRemovalTarget(local, phone, trial))
        assertEquals(LocalRemovalTarget.Device(LocalModel.E2B), localRemovalTarget(local.copy(profiles = local.profiles + spare), phone, trial))
        assertEquals(LocalRemovalTarget.Provider, localRemovalTarget(local.copy(profiles = local.profiles + external), phone, trial))
        for (disabled in listOf(trial.copy(signedIn = false), trial.copy(shadowReviewPending = true),
            trial.copy(sessionToken = ""), trial.copy(gatewayUrl = ""), trial.copy(channelMode = "account_charity"),
            trial.copy(remainingYuan = "0.005"))) {
            assertNull(localRemovalTarget(local, phone, disabled))
        }
    }

    @Test fun onlyAnExactProfileAndEndpointPairBelongsToTheDeviceManager() {
        for (model in LocalModel.entries) {
            val other = LocalModel.entries.single { it != model }
            assertEquals(model, localModelForProfile(model.profileId, model.baseUrl))
            assertNull(localModelForProfile(model.profileId, other.baseUrl))
            assertNull(localModelForProfile(other.profileId, model.baseUrl))
            assertNull(localModelForProfile(model.id, model.baseUrl))
            assertNull(localModelForProfile(null, model.baseUrl))
            assertNull(localModelForProfile(model.profileId, null))
        }
    }

    @Test fun collidingImportedIdsRemainAvailableToTheNormalProviderControls() {
        for (model in LocalModel.entries) {
            for (baseUrl in listOf("", "https://example.org/v1", "http://127.0.0.1:11434/v1", model.baseUrl + "/other")) {
                val match = localModelForProfile(model.profileId, baseUrl)
                assertNull(match)
                for (task in tasks) {
                    assertTrue(canAssignLocalModel(match, null, task))
                    assertTrue(canAssignLocalModel(match, actions(emptySet()), task))
                }
            }
        }
    }

    @Test fun onlyVerifiedCompatibleModelsCanBeSelectedForChatAndAgents() {
        for (model in LocalModel.entries) {
            for (ready in listOf(emptySet(), setOf(LocalModel.E2B), setOf(LocalModel.E4B), LocalModel.entries.toSet())) {
                for (task in tasks) {
                    assertFalse(canAssignLocalModel(model, null, task))
                    val expected = model in ready && (task == "chat" || task == "agent")
                    assertEquals("$model / $task / $ready", expected, canAssignLocalModel(model, actions(ready), task))
                }
            }
        }
    }
}
