/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import com.google.ai.edge.litertlm.Content
import java.util.Base64
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LocalUserImageTest {
    // A synthetic, solid red 32 x 32 PNG.
    private val png = "iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAIAAAD8GO2jAAAAKElEQVR4nO3NsQ0AAAzCMP5/un0CNkuZ41wybXsHAAAAAAAAAAAAxR4yw/wuPL6QkAAAAABJRU5ErkJggg=="
    private val url = "data:image/png;base64,$png"
    private val raw = Base64.getDecoder().decode(png)
    private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun ask(text: String) = buildJsonObject { put("role", "user"); put("content", text) }
    private fun picture(value: String = url, text: String = "What color?", copies: Int = 1) = buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            addJsonObject { put("type", "text"); put("text", text) }
            repeat(copies) { addJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") { put("url", value); put("detail", "high") }
            } }
        }
    }
    private fun parse(vararg turns: JsonObject, model: LocalModel = LocalModel.E4B) =
        LocalChatPrompt.parse(buildJsonObject { put("messages", JsonArray(turns.toList())) }, 4096, model)

    private val call = obj("""{"role":"assistant","tool_calls":[{"id":"a","function":{"name":"lookup","arguments":"{}"}}]}""")
    private val result = obj("""{"role":"tool","tool_call_id":"a","content":"done"}""")

    @Test fun inlinePixelsDoNotRequestAnotherViewButToolsForActionsRemain() {
        fun toolNames(message: JsonObject, choice: String) = LocalChatPrompt.parse(buildJsonObject {
            putJsonArray("messages") { add(message) }
            put("tool_choice", choice)
            putJsonArray("tools") {
                listOf("view_image", "exec_command").forEach { name ->
                    addJsonObject {
                        put("type", "function")
                        putJsonObject("function") { put("name", name) }
                    }
                }
            }
        }, 4096, LocalModel.E4B).tools.map { it.getValue("name").jsonPrimitive.content }.toSet()
        val all = setOf("view_image", "exec_command")
        assertEquals(setOf("exec_command"), toolNames(picture(), "auto"))
        assertEquals(all, toolNames(ask("Open the file"), "auto"))
        assertEquals(all, toolNames(picture(text = "Use view_image for the other file"), "auto"))
        assertEquals(all, toolNames(picture(), "required"))
    }

    @Test fun onlyBinaryContentEntersTheMarkedUserMessageAndNeverTheParcelString() {
        val request = parse(ask("Earlier"), obj("""{"role":"assistant","content":"ok"}"""), picture(), call, result)
        assertArrayEquals(raw, request.image!!.bytes)
        val payload = Json.encodeToString(request)
        assertFalse("data:image" in payload || png in payload)
        val received = Json.decodeFromString<LocalChatPrompt>(payload)
        assertNull(received.image)
        assertEquals(listOf(false, false, true, false, false), received.messages.map { it.hasImage })
        assertEquals(listOf("user", "assistant", "user", "assistant", "tool"), received.messages.map { it.role })
        assertEquals("lookup", received.messages.last().name)
        received.checkImage(LocalModel.E4B, true)
        val user = received.messages[2]
        val parts = gemmaUserMessage(user, raw).contents.contents
        assertArrayEquals(raw, (parts.first() as Content.ImageBytes).bytes)
        assertEquals("What color?", (parts.last() as Content.Text).text)
        assertTrue(gemmaUserMessage(received.messages.first(), raw).contents.contents.single() is Content.Text)
        assertThrows(IllegalArgumentException::class.java) { gemmaUserMessage(user, null) }
        assertThrows(IllegalArgumentException::class.java) { gemmaUserMessage(received.messages.last(), raw) }
    }

    @Test fun aFollowUpKeepsOnlyItsOwnMostRecentImageAndNoOtherChatCanInheritIt() {
        val reply = obj("""{"role":"assistant","content":"Red"}""")
        val first = picture(text = "First")
        val follow = parse(first, reply, ask("What shape?"))
        assertArrayEquals(raw, follow.image!!.bytes)
        assertEquals("First", follow.messages.single { it.hasImage }.text)
        val changed = parse(first, reply, picture(text = "Now?"))
        assertEquals("Now?", changed.messages.single { it.hasImage }.text)
        assertNull(parse(ask("Other conversation")).image)
        assertNull(parse(first, reply, ask("Text"), model = LocalModel.E2B).image)
        assertNull(parse(first, obj("""{"role":"assistant","content":"${"界".repeat(4000)}"}"""), ask("Next")).image)
        assertThrows(UnsupportedOperationException::class.java) { parse(first, model = LocalModel.E2B) }
        assertThrows(IllegalArgumentException::class.java) { parse(picture(copies = 2)) }
        assertThrows(IllegalArgumentException::class.java) { parse(first, call) }
    }

    @Test fun toolScreenshotsNeverBecomeUserAttachments() {
        for (type in listOf("image", "image_url", "input_image", "computer_screenshot", "input_file")) {
            val toolImage = obj("""{"role":"tool","tool_call_id":"a","content":[{"type":"$type","image_url":"$url"}]}""")
            assertThrows(type, UnsupportedOperationException::class.java) { parse(picture(), call, toolImage) }
        }
        val img = parse(obj("""{"role":"user","content":[{"type":"input_image","image_url":"$url"}]}"""))
        assertTrue(gemmaUserMessage(img.messages.single(), raw).contents.contents.single() is Content.ImageBytes)
        assertThrows(IllegalArgumentException::class.java) { img.checkImage(LocalModel.E4B, false) }
        assertThrows(IllegalArgumentException::class.java) { img.checkImage(LocalModel.E2B, true) }
        assertThrows(IllegalArgumentException::class.java) { parse(ask("Text")).checkImage(LocalModel.E4B, true) }
        assertThrows(IllegalArgumentException::class.java) { img.copy(messages = img.messages + img.messages) }
        assertThrows(IllegalArgumentException::class.java) { img.copy(messages = listOf(img.messages.single().copy(role = "tool"))) }
    }

    @Test fun rejectsExternalSourcesBadDataMultipleImagesAndOversizedInputs() {
        val apng = raw.copyOf().apply { "acTL".toByteArray().copyInto(this, 37) }
        for (value in listOf("https://example.invalid/x.png", "http://127.0.0.1/", "content://example/photo",
            "file:///tmp/image.png", "/sdcard/image.png", "data:image/svg+xml;base64,$png", "data:image/gif;base64,$png",
            "data:image/webp;base64,$png", "data:image/jpeg;base64,$png", "data:image/png,not-base64",
            "data:image/png;base64," + Base64.getEncoder().encodeToString(apng),
            "data:image/png;base64," + "A".repeat(7_000_000), url.dropLast(1), url.replace("VBOR", "!!!!"))) {
            assertThrows(IllegalArgumentException::class.java) { parse(picture(value)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse(obj("""{"role":"user","content":[{"type":"input_image","file_id":"x","image_url":"$url"}]}"""))
        }
    }

    @Test fun boundsDecodedSideAndPixelCountAndReservesVisualTokens() {
        assertEquals(512 to 128, LocalUserImage.targetSize(8192, 2048))
        assertEquals(192 to 512, LocalUserImage.targetSize(1536, 4096))
        assertEquals(1 to 512, LocalUserImage.targetSize(1, 8192))
        assertEquals(41 to 35, LocalUserImage.targetSize(41, 35))
        for ((w, h) in listOf(0 to 0, 8193 to 1, 8192 to 8192, Int.MAX_VALUE to 2, -1 to 1)) {
            assertThrows(IllegalArgumentException::class.java) { LocalUserImage.targetSize(w, h) }
        }
        val long = "界".repeat(2500)
        assertEquals(long, parse(ask(long)).messages.single().text)
        assertThrows(IllegalArgumentException::class.java) { parse(picture(text = long)) }
        val short = "界".repeat(2000)
        assertEquals(short, parse(picture(text = short)).messages.single().text)
    }

    @Test fun adjacentCliUploadLabelsAreNotUserInstructions() {
        val label = """<image name=[Image #1] path="/data/user/0/sol_vscreen_exec/view_image.png">"""
        val pic = picture().getValue("content").jsonArray.last()
        fun labeled(closing: String) = buildJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject { put("type", "text"); put("text", label) }
                add(pic)
                addJsonObject { put("type", "text"); put("text", closing) }
                addJsonObject { put("type", "text"); put("text", "只说颜色，保留用户写的 /tmp/a.png") }
            }
        }
        val prompt = parse(labeled("</image>"))
        assertEquals("只说颜色，保留用户写的 /tmp/a.png", prompt.messages.single().text)
        assertArrayEquals(raw, prompt.image!!.bytes)
        assertTrue(label in parse(labeled("用户文字")).messages.single().text)
    }
}
