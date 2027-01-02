// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.local.LocalModel
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LocalPhotoBridgeTest {
    // Synthetic inline signatures only. The separate inference process checks image dimensions.
    private val a = "data:image/png;base64,iVBORw0KGgo" + "A".repeat(140_001)
    private val b = "data:image/jpeg;base64,/9j/QUJDREVG/9k="
    private fun turn(vararg images: String) = buildJsonObject {
        put("role", "user")
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "input_text"); put("text", "describe it") })
            images.forEach { url -> add(buildJsonObject { put("type", "input_image"); put("image_url", url) }) }
        })
    }

    private fun translate(vararg items: JsonObject, model: LocalModel? = LocalModel.E4B) =
        SolEmbeddedAgentRuntime.translateResponsesRequestToChat(
            buildJsonObject { put("input", JsonArray(items.toList())) }, LocalModel.E4B.id, "none",
            modelMetadata = SolProviderGateway.ModelMetadata(LocalModel.E4B.id, inputModalities = listOf("text", "image")),
            deviceModel = model,
        ).getValue("messages").jsonArray.toString()

    @Test fun latestInlineImageSurvivesFollowUpAndIsEvictedByNextUpload() {
        assertTrue(a in translate(turn(a), turn()))
        val later = translate(turn(a), turn(b), turn())
        assertTrue(b in later)
        assertFalse(a in later)
        assertFalse(a in translate(turn(a), turn(), model = null))
    }

    @Test fun localLimitOnlyAppliesToTheReservedRoute() {
        assertThrows(IllegalStateException::class.java) { translate(turn(a, b)) }
        assertThrows(IllegalStateException::class.java) { translate(turn(a), model = LocalModel.E2B) }
        assertThrows(IllegalStateException::class.java) { translate(turn("https://example.invalid/photo")) }
        val other = translate(turn(a, b), model = null)
        assertTrue(a in other && b in other)
    }

    @Test fun toolFrameIsNeverConvertedToALocalUserPicture() {
        val call = buildJsonObject {
            put("type", "function_call")
            put("name", "preview")
            put("call_id", "photo-test")
            put("arguments", "{}")
        }
        val reply = buildJsonObject {
            put("type", "function_call_output")
            put("call_id", "photo-test")
            put("output", turn(b).getValue("content"))
        }
        val body = translate(turn(a), call, reply)
        assertTrue(a in body)
        assertFalse(b in body)
        assertTrue("photo-test" in body)
    }
}
