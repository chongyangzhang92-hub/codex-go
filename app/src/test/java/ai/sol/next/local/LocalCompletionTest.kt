/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import java.io.IOException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import okio.buffer

class LocalCompletionTest {
    @Test fun engineDeathBeforeFirstByteClosesSourceAndNeverClaimsSuccess() {
        var closes = 0
        fun reader(fails: Boolean) = object : okio.ForwardingSource(okio.Buffer()) {
            override fun read(sink: okio.Buffer, byteCount: Long): Long =
                if (fails) throw IOException("child process exited") else -1L
            override fun close() { closes++; super.close() }
        }.buffer()
        assertThrows(IOException::class.java) { requireDeviceReply(reader(false)) }
        assertThrows(IOException::class.java) { requireDeviceReply(reader(true)) }
        assertEquals(2, closes)
    }

    @Test fun preparingTheReplyPreservesTheFirstByteOfJsonAndStreamingData() {
        for (data in listOf("""{"answer":"你好"}""", "data: [DONE]\n\n")) {
            val stream = okio.Buffer().writeUtf8(data)
            assertEquals(data, requireDeviceReply(stream).readUtf8())
        }
    }

    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject
    private val lookup = obj("""{
        "name":"lookup",
        "parameters":{"type":"object","properties":{"q":{"type":"string"},"limit":{"type":"integer"}},
                      "required":["q"],"additionalProperties":false}
    }""")
    private fun query(value: String) = buildJsonObject { put("q", value) }
    private fun prompt(stream: Boolean = true, required: Boolean = false) = LocalChatPrompt(
        system = "Respond in the user's language.",
        messages = listOf(LocalChatPrompt.Turn("user", "Look up a note")),
        tools = listOf(lookup), maxTokens = 32, stream = stream, required = required,
    )
    private fun completion(frames: MutableList<String>, input: LocalChatPrompt = prompt(), model: LocalModel = LocalModel.E4B) =
        LocalCompletion(model, input) { frames.add(it) }

    private val done = "data: [DONE]\n\n"
    private fun packet(frame: String): JsonObject {
        assertTrue(frame.startsWith("data: ") && frame.endsWith("\n\n"))
        assertEquals(1, frame.trimEnd().lines().size)
        return obj(frame.removePrefix("data: ").trimEnd())
    }
    private fun choice(packet: JsonObject) = packet.getValue("choices").jsonArray.single().jsonObject
    private fun delta(packet: JsonObject) = choice(packet).getValue("delta").jsonObject
    private fun message(packet: JsonObject) = choice(packet).getValue("message").jsonObject
    private fun assertEnded(result: LocalCompletion) {
        assertThrows(IllegalStateException::class.java) { result.finish("stop", 1, 2) }
        assertThrows(IllegalStateException::class.java) { result.text("late") }
        assertThrows(IllegalStateException::class.java) { result.request("lookup", query("late")) }
    }

    @Test fun textStreamHasOneRoleStableIdentityAndExactlyOneTerminalEvent() {
        val emitted = mutableListOf<String>()
        val result = completion(emitted)
        result.text("")
        assertTrue(emitted.isEmpty())
        result.text("你好\n")
        result.text("🙂 \"ok\"")
        assertEquals(2, emitted.size)
        result.finish("stop", 5, 8)
        assertEnded(result)
        assertEquals(4, emitted.size)
        assertEquals(done, emitted.last())
        val packets = emitted.dropLast(1).map(::packet)
        assertEquals(1, packets.map { it.str("id") }.distinct().size)
        assertTrue(packets.first().str("id").startsWith("chatcmpl-"))
        assertEquals(1, packets.map { it["created"] }.distinct().size)
        assertTrue(packets.all { it.str("model") == LocalModel.E4B.id && it.str("object") == "chat.completion.chunk" })
        assertTrue(packets.all { choice(it)["index"] == JsonPrimitive(0) })
        assertEquals("assistant", delta(packets.first()).str("role"))
        assertFalse(delta(packets[1]).containsKey("role"))
        assertEquals("你好\n🙂 \"ok\"", packets.joinToString("") { delta(it).str("content") })
        assertTrue(packets.dropLast(1).all { choice(it)["finish_reason"] == JsonNull && "usage" !in it })
        assertTrue(delta(packets.last()).isEmpty())
        assertEquals("stop", choice(packets.last()).str("finish_reason"))
        assertEquals(obj("""{"prompt_tokens":8,"completion_tokens":5,"total_tokens":13}"""), packets.last()["usage"])
    }

    @Test fun interleavedModelSwitchKeepsConversationOutputAndIdsIndependent() {
        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        val a = completion(first, prompt(stream = false), LocalModel.E4B)
        val b = completion(second, prompt(stream = false), LocalModel.E2B)
        a.text("one")
        b.text("other")
        assertTrue(first.isEmpty() && second.isEmpty())
        b.finish("stop", 0, 0)
        assertTrue(first.isEmpty())
        a.text(" two")
        a.finish("stop", 2, 4)
        val (left, right) = listOf(obj(first.single()), obj(second.single()))
        assertNotEquals(left.str("id"), right.str("id"))
        assertEquals(LocalModel.E4B.id, left.str("model"))
        assertEquals(LocalModel.E2B.id, right.str("model"))
        assertEquals("one two", message(left).str("content"))
        assertEquals("other", message(right).str("content"))
        assertEquals("chat.completion", right.str("object"))
        assertFalse("usage" in right)
        assertEquals("assistant", message(left).str("role"))
        assertEnded(a)
        assertEnded(b)
    }

    @Test fun onlyCompletedToolCallsReachTheStreamAndTheyCarryDistinctIdsAndIndexes() {
        val frames = mutableListOf<String>()
        val result = completion(frames, prompt(required = true))
        val args = listOf(query("line\nbreak"), query("second"))
        for (arg in args) result.request("lookup", arg)
        assertTrue(frames.isEmpty())
        result.finish("tool_calls", 4, 9)
        assertEnded(result)
        assertEquals(3, frames.size)
        val first = delta(packet(frames.first()))
        assertEquals("assistant", first.str("role"))
        val calls = first.getValue("tool_calls").jsonArray.map { it.jsonObject }
        assertEquals(2, calls.size)
        assertEquals(2, calls.map { it.str("id") }.distinct().size)
        calls.forEachIndexed { i, call ->
            assertEquals(JsonPrimitive(i), call["index"])
            assertTrue(call.str("id").startsWith("call_"))
            assertEquals("function", call.str("type"))
            val function = call.getValue("function").jsonObject
            assertEquals("lookup", function.str("name"))
            assertEquals(args[i], obj(function.str("arguments")))
        }
        assertEquals("tool_calls", choice(packet(frames[1])).str("finish_reason"))
        assertEquals(done, frames.last())
    }

    @Test fun bufferedToolResponseCanBeParsedAsTheNextTurnWithoutReissuingIt() {
        val output = mutableListOf<String>()
        val result = completion(output, prompt(stream = false))
        result.request("lookup", query("current"))
        assertTrue(output.isEmpty())
        result.finish("stop", 4, 9)
        val response = obj(output.single())
        val assistant = message(response)
        assertEquals("tool_calls", choice(response).str("finish_reason"))
        assertEquals(JsonNull, assistant["content"])
        val call = assistant.getValue("tool_calls").jsonArray.single().jsonObject
        assertFalse("index" in call)
        val followUp = LocalChatPrompt.parse(buildJsonObject {
            putJsonArray("messages") {
                addJsonObject { put("role", "user"); put("content", "find it") }
                add(assistant)
                addJsonObject { put("role", "tool"); put("tool_call_id", call.str("id")); put("content", "found") }
            }
        }, LocalModel.CONTEXT_TOKENS)
        assertEquals("lookup", followUp.messages.last().name)
        assertEquals("found", followUp.messages.last().text)
        assertEquals(query("current"), followUp.messages[1].calls.single().args)
        assertFalse(followUp.required)
    }

    @Test fun partialTextAndCallsShareOnlyTheFirstAssistantRole() {
        val frames = mutableListOf<String>()
        val result = completion(frames)
        result.text("Checking")
        result.request("lookup", query("note"))
        assertEquals(1, frames.size)
        result.finish("tool_calls", 3, 6)
        val packets = frames.dropLast(1).map(::packet)
        assertEquals(1, packets.count { "role" in delta(it) })
        assertEquals(1, packets.count { "tool_calls" in delta(it) })
        assertEquals(done, frames.last())
    }

    @Test fun toolNamesDuplicateCallsAndInvalidArgumentsAreRejectedBeforeEmission() {
        val invalid = listOf("{}", """{"q":"value","extra":true}""", """{"q":null}""", """{"q":42}""",
            """{"q":{"bad":true}}""", """{"q":"value","limit":"two"}""", """{"q":"value","limit":2.5}""")
        val frames = mutableListOf<String>()
        for (bad in invalid) {
            val result = completion(frames)
            assertThrows(bad, IllegalArgumentException::class.java) { result.request("lookup", obj(bad)) }
        }
        val result = completion(frames)
        assertThrows(RuntimeException::class.java) { result.request("missing", query("a")) }
        val args = obj("""{"q":"a","limit":2}""")
        val duplicate = completion(frames)
        duplicate.request("lookup", args)
        assertThrows(IllegalArgumentException::class.java) { duplicate.request("lookup", args) }
        val reordered = completion(frames)
        reordered.request("lookup", args)
        assertThrows(IllegalArgumentException::class.java) {
            reordered.request("lookup", obj("""{"limit":2,"q":"a"}"""))
        }
        assertTrue(frames.isEmpty())
    }

    @Test fun schemaChecksReachNestedObjectsArraysUnionsAndAlternatives() {
        val schema = obj("""{"name":"lookup","parameters":{"type":"object","properties":{
            "rows":{"type":"array","items":{"type":"object","required":["mode"],
                "properties":{"mode":{"enum":["read","list"]}},"additionalProperties":false}},
            "flag":{"type":["null","boolean"]},
            "choice":{"oneOf":[{"type":"number"},{"type":"integer"}]},
            "kind":{"anyOf":[{"const":"local"},{"const":"file"}]},
            "group":{"allOf":[{"type":"string"},{"enum":["notes","tasks"]}]}
        }}}""")
        val prompt = prompt(stream = false).copy(tools = listOf(schema))
        val valid = obj("""{"rows":[{"mode":"read"},{"mode":"list"}],"flag":null,
                           "choice":1.5,"kind":"file","group":"notes"}""")
        val emitted = mutableListOf<String>()
        val successful = completion(emitted, prompt)
        successful.request("lookup", valid)
        successful.finish("tool_calls", 2, 7)
        val call = message(obj(emitted.single())).getValue("tool_calls").jsonArray.single().jsonObject
        assertEquals(valid, obj(call.getValue("function").jsonObject.str("arguments")))
        for (input in listOf(
            """{"rows":[{"mode":"list"},{"mode":"invalid"}]}""", """{"rows":[{}]}""",
            """{"rows":[{"mode":"read","unexpected":1}]}""", """{"rows":["read"]}""",
            """{"flag":"false"}""", """{"choice":1}""", """{"choice":"1.5"}""",
            """{"kind":"cloud"}""", """{"group":"other"}""",
        )) {
            val invalid = completion(emitted, prompt)
            assertThrows(input, IllegalArgumentException::class.java) { invalid.request("lookup", obj(input)) }
        }
        assertEquals(1, emitted.size)
    }

    @Test fun lengthLimitCanEndTextButNeverPublishAPartialAction() {
        for ((reason, count) in listOf("max_tokens" to 5, "stop" to 32, "tool_calls" to 33)) {
            val emitted = mutableListOf<String>()
            val action = completion(emitted)
            action.request("lookup", query("partial"))
            assertThrows(IllegalStateException::class.java) { action.finish(reason, count, 9) }
            assertEnded(action)
            assertTrue(emitted.isEmpty())
            if (reason != "tool_calls") {
                val text = completion(emitted)
                text.text("part")
                text.finish(reason, count, 9)
                assertEquals("length", choice(packet(emitted[1])).str("finish_reason"))
                assertEquals(done, emitted.last())
            }
        }
    }

    @Test fun cancellationAndUnknownStopsDoNotPublishAQueuedToolOrDone() {
        for (reason in listOf(null, "cancelled", "error", "unexpected")) {
            val emitted = mutableListOf<String>()
            val result = completion(emitted)
            result.text("partial")
            result.request("lookup", query("pending"))
            assertThrows(IllegalStateException::class.java) { result.finish(reason, 2, 3) }
            assertEnded(result)
            val only = packet(emitted.single())
            assertEquals("partial", delta(only).str("content"))
            assertFalse("tool_calls" in delta(only))
            assertEquals(JsonNull, choice(only)["finish_reason"])
        }
    }

    @Test fun missingRequiredToolSpuriousToolStopAndEmptyOutputFailClosed() {
        for ((required, reason, text) in listOf(Triple(true, "stop", "not a call"),
            Triple(false, "tool_calls", "no action"), Triple(false, "stop", " "))) {
            val frames = mutableListOf<String>()
            val result = completion(frames, prompt(stream = false, required = required))
            result.text(text)
            assertThrows(IllegalStateException::class.java) { result.finish(reason, 1, 2) }
            assertEnded(result)
            assertTrue(frames.isEmpty())
        }
    }

    @Test fun disconnectedEmitterStopsBeforeDoneAndCannotRetryAnAction() {
        var writes = 0
        val result = LocalCompletion(LocalModel.E2B, prompt()) {
            writes++
            throw IOException("disconnected")
        }
        result.request("lookup", query("once"))
        assertThrows(IOException::class.java) { result.finish("tool_calls", 3, 5) }
        assertEnded(result)
        assertEquals(1, writes)
    }
}
