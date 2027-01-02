/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import ai.sol.next.canvas.orbit.LocalRemovalTarget
import ai.sol.next.canvas.orbit.localRemovalTarget
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.SolCcSwitchSingleModelAndExtrasTest.InMemoryPrefs
import ai.sol.next.superapp.SolCcSwitchStore
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiskRemovalTest {
    @get:Rule val dir = TemporaryFolder()
    private val model = LocalModel.E4B
    private val spare = LocalModel.E2B
    private val bytes = ByteArray(127) { (it * 3).toByte() }
    private fun install(m: LocalModel, root: File): ModelArtifact {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val artifact = ModelArtifact(File(root, m.id), listOf("https://test.invalid/unused"), bytes.size.toLong(), hash)
        artifact.file.writeBytes(bytes)
        assertTrue(artifact.remember())
        artifact.incoming.writeBytes(bytes.copyOf(10))
        artifact.partial.writeBytes(bytes.copyOf(17))
        return artifact
    }
    private fun SolCcSwitchStore.add(m: LocalModel, slot: String = "chat") {
        upsertProfile(m.profileId, m.displayName, "local", "chat", m.baseUrl, "openai", "", m.id,
            agentModel = m.id, activateFor = slot)
    }
    private fun SolCcSwitchStore.cloud(i: Int) {
        upsertProfile("cloud$i", "Cloud $i", "custom", "chat", "https://test$i.invalid/v1",
            "openai", "synthetic", "cloud-chat", agentModel = "cloud-chat", activateFor = "chat")
    }
    private suspend fun remove(artifact: ModelArtifact, store: SolCcSwitchStore): LocalRemoval.Outcome {
        val before = store.state.value
        val active = before.activeChatProfileId == model.profileId
        val removal = LocalRemoval(model, before, active, null)
        return removal.commit(
            current = { removal.matches(store.state.value, store.state.value.activeChatProfileId == model.profileId, null) },
            erase = { try { artifact.delete(); true } catch (_: IOException) { false } },
            detach = { store.deleteProfile(model.profileId, before) },
        )
    }
    @Test fun brokenPartialLeavesSelectionAndRetryCleansOnlyTheTarget() = runBlocking {
        val prefs = InMemoryPrefs()
        val root = dir.newFolder("files")
        val store = SolCcSwitchStore(root, SolSettingsStore(prefs))
        store.cloud(1)
        store.add(spare)
        store.add(model)
        val a = install(model, root)
        val b = install(spare, root)
        val conversation = File(root, "thread.json").also { it.writeText("preserve") }
        assertTrue(a.partial.delete())
        assertTrue(a.partial.mkdir())
        val occupied = File(a.partial, "occupied").also { it.writeText("fixture") }
        val before = store.state.value
        assertEquals(LocalRemoval.Outcome.FILE_ERROR, remove(a, store))
        assertFalse(a.file.exists())
        assertTrue(a.receipt.exists())
        assertFalse(a.installed())
        assertSame(before, store.state.value)
        assertEquals(model.profileId, store.activeChatProfile()?.id)
        assertTrue(occupied.delete())
        val restored = SolCcSwitchStore(root, SolSettingsStore(prefs))
        assertEquals(model.profileId, restored.activeChatProfile()?.id)
        assertEquals(LocalRemoval.Outcome.REMOVED, remove(a, restored))
        assertTrue(listOf(a.file, a.partial, a.receipt, a.incoming).none { it.exists() })
        assertTrue(b.installed())
        assertArrayEquals(bytes.copyOf(10), b.incoming.readBytes())
        assertArrayEquals(bytes.copyOf(17), b.partial.readBytes())
        assertEquals("preserve", conversation.readText())
        assertEquals(LocalRemoval.Outcome.REMOVED, remove(a, restored))
        assertTrue(b.installed())
    }
    @Test fun previewMatchesPersistedSelectionForEveryMix() = runBlocking {
        for (count in 0..2) for (device in listOf(false,true)) {
            val prefs = InMemoryPrefs()
            val root = dir.newFolder("mix-$count-$device")
            val store = SolCcSwitchStore(root, SolSettingsStore(prefs))
            repeat(count) { store.cloud(it) }
            if (device) store.add(spare)
            store.add(model)
            val a = install(model, root)
            val preview = localRemovalTarget(store.state.value, model)
            val predicted = SolCcSwitchStore.resolveActiveModuleInState(
                SolCcSwitchStore.afterRemoval(store.state.value, model.profileId), "chat", mobileEdition = true,
            )
            assertEquals(LocalRemoval.Outcome.REMOVED, remove(a, store))
            val restored = SolCcSwitchStore(root, SolSettingsStore(prefs))
            for (s in listOf(store, restored)) {
                val resolved = s.activeChatProfile()
                assertEquals(predicted?.id, resolved?.id)
                assertEquals(predicted?.baseUrl, resolved?.baseUrl)
                assertEquals(predicted?.chatModel, resolved?.chatModel)
                val actual = resolved?.let {
                    if (it.baseUrl == spare.baseUrl) LocalRemovalTarget.Device(spare) else LocalRemovalTarget.Provider
                }
                assertEquals("cloud=$count spare=$device", preview, actual)
            }
        }
    }
    @Test fun agentOnlyFootprintDoesNotChangePrimarySelection() = runBlocking {
        val root = dir.newFolder("agent-only")
        val store = SolCcSwitchStore(root, SolSettingsStore(InMemoryPrefs()))
        store.cloud(1)
        store.add(model, "agent")
        val a = install(model, root)
        assertEquals("cloud1", store.activeChatProfile()?.id)
        assertEquals(model.profileId, store.activeAgentProfile()?.id)
        assertNull(localRemovalTarget(store.state.value, model))
        assertEquals(LocalRemoval.Outcome.REMOVED, remove(a, store))
        assertEquals("cloud1", store.activeChatProfile()?.id)
        assertEquals("cloud1", store.activeAgentProfile()?.id)
    }
}
