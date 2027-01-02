/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import ai.sol.next.core.net.OnDeviceRoute
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.mirroredDeviceChat
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.SolCcSwitchSingleModelAndExtrasTest.InMemoryPrefs
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalModelRoutingTest {
    private fun profile(model: LocalModel) = ProviderProfile(
        id = model.profileId, name = model.displayName, kind = "local", baseUrl = model.baseUrl,
        protocol = SolProviderGateway.PROTO_AUTO_CHAT,
        chatModel = model.id, agentModel = model.id, status = "ok",
    )

    @Test fun modelPackagesStayPinnedAndSeparate() {
        assertEquals(2, LocalModel.entries.map { it.sha256 }.toSet().size)
        for (m in LocalModel.entries) {
            assertTrue(m.bytes > Int.MAX_VALUE)
            assertTrue(m.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(m.url.contains(Regex("/resolve/[0-9a-f]{40}/")))
            assertTrue(m.url.endsWith("/" + m.fileName))
            assertEquals(m, LocalModel.forEndpoint(m.baseUrl + "/"))
            assertEquals(m, LocalModel.forProfile(m.profileId))
            assertNull(LocalModel.forEndpoint(m.baseUrl + "/proxy"))
            assertTrue(OnDeviceRoute.matches((m.baseUrl + "/chat/completions").toHttpUrl()))
            assertEquals(m.baseUrl, SolProviderGateway.normalizeGatewayBaseUrl(m.baseUrl))
            assertTrue(SolCcSwitchStore.isLocalEndpoint(m.baseUrl))
        }
    }

    @Test fun noWeightsOnLowRamOrUnsupportedAbi() {
        val arm = listOf("arm64-v8a")
        for (m in LocalModel.entries) {
            assertFalse(m.compatible(16_000_000_000, false, listOf("armeabi-v7a")))
            assertFalse(m.compatible(16_000_000_000, true, arm))
            assertFalse(m.compatible(4_000_000_000, false, arm))
            assertTrue(m.compatible(12_000_000_000, false, arm))
        }
        assertTrue(LocalModel.E2B.compatible(5_800_000_000, false, arm))
        assertFalse(LocalModel.E4B.compatible(6_800_000_000, false, arm))
        assertTrue(LocalModel.E4B.compatible(7_600_000_000, false, arm))
        assertEquals(4096, LocalModel.E2B.contextTokens(5_800_000_000))
        assertEquals(8192, LocalModel.E2B.contextTokens(7_600_000_000))
        assertEquals(4096, LocalModel.E4B.contextTokens(7_600_000_000))
        assertEquals(8192, LocalModel.E4B.contextTokens(9_000_000_000))
    }

    @Test fun graphSizeAndSystemReserveBothAffectStartup() {
        fun estimate(model: LocalModel, total: Int, vision: Boolean = false, threshold: Long = 300_000_000L) =
            model.minimumAvailableBytes(total.toLong() shl 30, vision, threshold)
        assertEquals(2_800_000_000L, estimate(LocalModel.E2B, 6))
        assertEquals(3_400_000_000L, estimate(LocalModel.E2B, 8))
        assertEquals(4_250_000_000L, estimate(LocalModel.E4B, 8))
        assertEquals(4_750_000_000L, estimate(LocalModel.E4B, 8, true))
        assertEquals(5_250_000_000L, estimate(LocalModel.E4B, 12, true))
        assertEquals(3_200_000_000L, estimate(LocalModel.E2B, 6, threshold = 900_000_000L))
        assertThrows(IllegalArgumentException::class.java) { estimate(LocalModel.E2B, 8, true) }
    }

    @Test fun offlineChatDoesNotClaimMediaSlots() {
        for (device in LocalModel.entries.map(::profile)) {
            val state = CcSwitchState(activeChatProfileId = device.id, profiles = listOf(device))
            assertTrue(SolCcSwitchStore.isProfileConfiguredInState(device, state))
            for (mobile in listOf(true, false)) {
                for (task in listOf("chat", "agent")) {
                    assertEquals(device.id, SolCcSwitchStore.resolveActiveModuleInState(state, task, mobile)?.id)
                }
                for (task in listOf("voice", "vision", "image", "video")) {
                    assertNull(task, SolCcSwitchStore.resolveActiveModuleInState(state, task, mobile))
                }
            }
        }
    }

    private val media = listOf("voice", "vision", "image", "video")
    private val cloud = ProviderProfile(
        id = "cloud", name = "Cloud", kind = "custom", baseUrl = "https://provider.test/v1",
        apiKey = "test-only", chatModel = "gpt-5.4", voiceModel = "speech", visionModel = "vision",
        imageModel = "art", videoModel = "film", inFailoverQueue = true,
    )

    @Test fun deviceChatNeverAutoSelectsASavedCloudSpecialistEvenIfOneRemains() {
        for (device in LocalModel.entries.map(::profile)) {
            for (saved in listOf(listOf(cloud), listOf(cloud, cloud.copy(id = "other")))) {
                val state = CcSwitchState(activeChatProfileId = device.id, profiles = saved + device)
                for (task in media) {
                    assertNull(task, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, task))
                    for (mobile in listOf(true, false)) {
                        assertNull(task, SolCcSwitchStore.resolveActiveModuleInState(state, task, mobile))
                    }
                }
                val manual = state.copy(activeVisionProfileId = cloud.id, activeVoiceProfileId = cloud.id,
                    activeImageProfileId = cloud.id, activeVideoProfileId = cloud.id)
                for (task in media) {
                    assertEquals(task, cloud.id, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(manual, task)?.id)
                }
                assertNull(SolCcSwitchStore.resolveExplicitOrSingleAutoModule(
                    state.copy(activeVisionProfileId = "removed"), "vision"))
            }
        }
    }

    @Test fun dormantDeviceCardsDoNotOverrideCloudAutoSelectionOrManualAgentBinding() {
        val onlyCloud = CcSwitchState(activeChatProfileId = cloud.id, profiles = listOf(cloud))
        val mixed = onlyCloud.copy(profiles = onlyCloud.profiles + LocalModel.entries.map(::profile))
        for (task in media + listOf("chat", "agent")) {
            val original = SolCcSwitchStore.resolveExplicitOrSingleAutoModule(onlyCloud, task)
            assertEquals(task, cloud.id, original?.id)
            assertEquals(task, original, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(mixed, task))
        }
        val pinned = mixed.copy(activeAgentProfileId = LocalModel.E2B.profileId)
        assertEquals(LocalModel.E2B.profileId, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(pinned, "agent")?.id)
        assertEquals(cloud.id, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(pinned, "chat")?.id)
    }

    @get:Rule val temp = TemporaryFolder()

    @Test fun committedDeviceCardWinsOverAStaleCcMirrorOnly() {
        val mirror = SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID
        for (model in LocalModel.entries) {
            val device = profile(model)
            val current = CcSwitchState(activeChatProfileId = device.id, profiles = listOf(cloud, device))
            val selected = requireNotNull(mirroredDeviceChat(mirror) { current })
            assertEquals(model.baseUrl, selected.baseUrl)
            assertEquals(model.id, selected.model)
            assertTrue(selected.apiKey.isEmpty() && selected.allowKeylessLocal && selected.suppressCloudFallback)
            assertNull(mirroredDeviceChat(mirror) { current.copy(activeChatProfileId = cloud.id) })
            assertNull(mirroredDeviceChat(mirror) { current.copy(profiles = listOf(cloud.copy(id = device.id))) })
            assertNull(mirroredDeviceChat(mirror) { current.copy(profiles = listOf(device.copy(chatModel = "other"))) })
            for (explicit in listOf("legacy_custom", "saved-provider", "")) {
                assertNull(mirroredDeviceChat(explicit) { error("Explicit routes must not consult the mirror") })
            }
        }
    }

    @Test fun restartAndClearingAManualOverrideCannotReintroduceCloudFallbacks() {
        val dir = temp.newFolder("route")
        val prefs = InMemoryPrefs()
        val store = SolCcSwitchStore(dir, SolSettingsStore(prefs))
        store.upsertProfile(cloud.id, cloud.name, cloud.kind, "chat", cloud.baseUrl, cloud.protocol,
            cloud.apiKey, cloud.chatModel, inFailoverQueue = true)
        val device = profile(LocalModel.E2B)
        store.upsertProfile(device.id, device.name, device.kind, "chat", device.baseUrl, device.protocol,
            "", device.chatModel, agentModel = device.agentModel, activateFor = "chat")
        store.setFailoverEnabled(true)
        val restored = SolCcSwitchStore(dir, SolSettingsStore(prefs))
        assertEquals(device.id, restored.activeChatProfile()?.id)
        assertEquals(device.id, restored.activeAgentProfile()?.id)
        for (task in media) {
            assertNull(task, restored.resolveModuleProfile(task))
            assertTrue(task, restored.failoverCandidates(task).isEmpty())
        }
        assertNotNull(restored.assignModuleSlot("vision", cloud.id, "vision"))
        assertEquals(cloud.id, restored.activeVisionProfile()?.id)
        assertTrue(restored.clearModuleSlot("vision"))
        assertNull(restored.activeVisionProfile())
        assertNull(restored.resolveConfiguredVoiceEndpoint())
        assertTrue(restored.failoverCandidates("vision").isEmpty())
    }

    @Test fun keepConfiguredSpecialistWithoutChangingChat() {
        val installed = LocalModel.entries.map(::profile)
        val cloud = ProviderProfile(id = "a", name = "speech", kind = "custom", baseUrl = "https://provider.test/v1",
            apiKey = "test-only", chatModel = "chat", voiceModel = "speech")
        val state = CcSwitchState(activeChatProfileId = installed.last().id, activeVoiceProfileId = cloud.id,
            profiles = installed + cloud)
        assertEquals(cloud.id, SolCcSwitchStore.conversationVoiceProfile(state)?.id)
        assertEquals(installed.last().id, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "chat")?.id)
        assertEquals(installed.last().id, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(state, "agent")?.id)
        val explicit = state.copy(activeAgentProfileId = cloud.id)
        assertEquals(cloud.id, SolCcSwitchStore.resolveActiveModuleInState(explicit, "agent", true)?.id)
    }
}
