// Copyright 2027 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.auth.SolModelServiceProtocol as Service
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.serialization.json.*
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class MisroutedChatDeliveryTest {
    private val request = Json.parseToJsonElement(
        """{"stream":true,"tools":[{"type":"function","name":"inspect","parameters":{"type":"object","required":["n"]}}]}"""
    ).jsonObject
    private val start = frame(
        """{"id":"chat1","model":"m","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":"first"}}]}"""
    )
    private val stop = frame("""{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
    private val done = frame("[DONE]")
    private val counts = """{"prompt_tokens":7,"completion_tokens":5,"total_tokens":12,"completion_tokens_details":{"reasoning_tokens":1}}"""
    private val tool = frame(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"a","type":"function","function":{"name":"inspect","arguments":"{\"n\":"}}]}}]}"""
    )
    private val args = frame(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"1}"}}]}}]}"""
    )
    private val toolStop = stop.replace("\"stop\"", "\"tool_calls\"")
    private fun frame(payload: String) = "data: $payload\n\n"
    private fun labeled(label: String, payload: String) = "event: $label\n" + frame(payload)

    private fun deliver(
        rest: String, success: Boolean, misrouted: Boolean = true, opening: String = start,
        disconnect: Boolean = false,
    ): List<JsonObject> {
        val input = Buffer().writeUtf8(opening + rest)
        val source: BufferedSource = if (!disconnect) input else object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (input.exhausted()) throw IOException("PRIVATE connection reset")
                return input.read(sink, minOf(1L, byteCount))
            }
        }.buffer()
        assertTrue(MisroutedChatStream.matches(source))
        val out = ByteArrayOutputStream()
        val delivery = ManagedResponsesStream.Delivery()
        ManagedResponsesStream.forwardChat(source, out, "m", request, delivery, misrouted = misrouted)
        val wire = out.toString("UTF-8")
        assertEquals(1, wire.split("HTTP/1.1").size - 1)
        assertEquals(success, delivery.completed)
        val events = wire.lineSequence().filter { it.startsWith("data: ") }
            .map { Json.parseToJsonElement(it.substring(6)).jsonObject }.toList()
        val types = events.map { it.getValue("type").jsonPrimitive.content }
        assertEquals(1, types.count { it == "response.failed" || it == "response.completed" })
        assertEquals(if (success) "response.completed" else "response.failed", types.last())
        if (!success) {
            assertFalse("PRIVATE" in wire)
            assertFalse("response.output_item.done" in types)
            assertFalse("function_call" in wire)
        }
        return events
    }

    private fun failure(events: List<JsonObject>) =
        events.last().getValue("response").jsonObject.getValue("error").jsonObject

    private fun assertFailure(rest: String, issue: NativeStreamFailure, opening: String = start, disconnect: Boolean = false) {
        val error = failure(deliver(rest, false, opening = opening, disconnect = disconnect))
        assertEquals(JsonPrimitive(issue.code), error["code"])
        assertEquals(JsonPrimitive(issue.reason), error["message"])
    }

    @Test fun explicitRelayErrorsWinOverLaterSuccessAndNeverPublishTools() {
        for ((error, issue) in listOf(
            labeled("error", """{"code":"invalid_api_key","message":"PRIVATE"}""") to NativeStreamFailure.AUTH,
            labeled("response.error", """{"error":{"code":"insufficient_quota"}}""") to NativeStreamFailure.QUOTA,
            frame("""{"error":{"code":"rate_limit_exceeded","message":"PRIVATE"}}""") to NativeStreamFailure.LIMIT,
            frame("""{"type":"error","code":"model_not_found"}""") to NativeStreamFailure.MODEL,
            frame("""{"type":"response.error","code":"context_length_exceeded"}""") to NativeStreamFailure.SIZE,
            labeled("message", """{"error":{"type":"unsupported_region"}}""") to NativeStreamFailure.REGION,
            frame("""{"error":{"code":"content_policy_violation"}}""") to NativeStreamFailure.POLICY,
            frame("""{"code":"channel_disabled","message":"PRIVATE"}""") to NativeStreamFailure.CHANNEL,
            frame("""{"error":{"message":"PRIVATE invalid_api_key"}}""") to NativeStreamFailure.SERVICE,
        )) {
            assertFailure(error + stop + done, issue)
            assertFailure(error + tool + args + toolStop + done, issue)
            assertFailure(tool + args + toolStop + error + done, issue)
        }
    }

    @Test fun anErrorLabelCannotDisguiseAChunkAFinishOrASentinel() {
        for (name in listOf("error", "response.error")) {
            for (body in listOf(
                "", "[DONE]", "PRIVATE plain text", """{"type":"response.completed"}""",
                """{"choices":[{"delta":{"content":"PRIVATE"},"finish_reason":"stop"}]}""",
                """{"code":"invalid_api_key","code":"insufficient_quota"}""",
                """{"code":"invalid_api_key","error":{"code":"insufficient_quota"}}""",
                """{"metadata":{"error":{"code":"invalid_api_key"}}}""",
            )) {
                assertFailure(tool + args + toolStop + labeled(name, body) + done, NativeStreamFailure.SERVICE)
            }
            assertFailure("event: " + name + "\n\n" + stop + done, NativeStreamFailure.SERVICE)
            assertFailure("event: " + name + "\n" + tool + args + toolStop + done, NativeStreamFailure.SERVICE)
        }
        for (labels in listOf(
            "event:\nevent: done\n", "event: done\nevent:\n", "event\nevent: done\n",
            "event: done\nevent\n", "event: delta\nevent\n", "event: error\nevent\n",
            "event: error\nevent: message\n", "event:\nevent: response.error\n",
            "event: response.error\nevent:\n", "event: done\nevent: error\n",
        )) deliver(tool + args + toolStop + labels + done, false)
    }

    @Test fun diagnosticRequiresACompleteFrameOrCleanEofAndDoesNotReadPastIt() {
        val error = labeled("error", """{"code":"invalid_api_key","message":"PRIVATE"}""")
        val bare = frame("""{"error":{"code":"invalid_api_key","message":"PRIVATE"}}""")
        val pending = tool + args + toolStop
        for (event in listOf(error, bare)) {
            assertFailure(pending + event, NativeStreamFailure.AUTH, disconnect = true)
            assertFailure(pending + event.trimEnd(), NativeStreamFailure.AUTH)
            assertFailure(pending + event.trimEnd(), NativeStreamFailure.DISCONNECTED, disconnect = true)
        }
        val hidden = frame("""{"object":"chat.completion.chunk","choices":[{"delta":{"reasoning_content":"PRIVATE"}}]}""")
        assertFailure(error + stop + done, NativeStreamFailure.AUTH, opening = hidden)
    }

    @Test fun finalUsageCanBeStandaloneOrAttachedWithoutReplayingText() {
        for (trailer in listOf(
            """{"usage":$counts}""",
            """{"choices":null,"usage":$counts}""",
            """{"choices":[],"usage":$counts}""",
            """{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":$counts}""",
        )) {
            val events = deliver(stop + frame(trailer) + done, true)
            assertEquals(1, events.count { it["type"] == JsonPrimitive("response.output_text.delta") })
            val usage = events.last().getValue("response").jsonObject.getValue("usage").jsonObject
            assertEquals(JsonPrimitive(12), usage["total_tokens"])
        }
        deliver(stop.replace("""{"choices":""", """{"usage":$counts,"choices":"""), true)
        deliver(frame("""{"usage":$counts}""") + stop + done, false)
        deliver(stop + frame("""{"usage":$counts}""") + frame("""{"usage":{"prompt_tokens":6,"completion_tokens":5}}""") + done, false)
    }

    @Test fun protocolWordsInTextRemainOrdinaryTextAndCommentsAreHarmless() {
        val text = """[DONE] event: error {"type":"response.failed"} response.completed 你好"""
        val content = JsonPrimitive(text)
        val delta = """{"choices":[{"delta":{"content":$content}}]}"""
        val keepalive = ": event: response.failed\n\n" + labeled("ping", """{"type":"ping","time":3}""")
        val events = deliver(keepalive + labeled("delta", delta) + stop + labeled("done", "[DONE]"), true)
        assertTrue(events.any { it["delta"] == content })
        deliver(frame("""{"type":"ping"}""") + stop + labeled("message", "[DONE]"), true)
        deliver(stop, true)
    }

    @Test fun responsesEventsAndSplicedChunksCannotFinishAChatReply() {
        for (field in listOf(
            """"type":"response.failed"""", """"type":"response.completed"""",
            """"ty\u0070e":"response.incomplete"""", """"response":{"status":"failed"}""",
            """"status":"cancelled"""", """"error":{"message":"PRIVATE"}""",
            """"object":"response"""", """"id":"chat2"""", """"model":"other"""",
            """"choices":null""", """"cho\u0069ces":[]""", """"id":"other","id":"chat1"""",
        )) {
            val forged = stop.replaceFirst("{", "{$field,")
            deliver(forged + done, false)
        }
        for (payload in listOf(
            """{"type":"response.failed","choices":[{"delta":{"content":"PRIVATE"}}]}""",
            """{"choices":[{"delta":{"content":"PRIVATE","content":"ok"}}]}""",
            """{"choices":[{"delta":{"content":"PRIVATE","type":"response.output_text.delta"}}]}""",
            """{"choices":[{"delta":{"refusal":"PRIVATE"}}]}""",
            """{"choices":[{"delta":{"role":"user","content":"PRIVATE"}}]}""",
            """{"choices":[{"delta":{"content":"PRIVATE"}},{"index":1,"delta":{}}]}""",
            """{"choices":[{"delta":{"content":"PRIVATE"},"message":{"role":"assistant"}}]}""",
            """{"choices":[{"delta":{"content":"PRIVATE"}}],"usage":{"error":{}}}""",
        )) deliver(frame(payload) + stop + done, false)
    }

    @Test fun fakeEventLabelsAndSentinelsDoNotReleaseAnOtherwiseValidTool() {
        for (tail in listOf(
            "", "data: [DONE]", "data: [DONE]\n", labeled("delta", "[DONE]"),
            labeled("chat.completion.chunk", "[DONE]"), labeled("response.completed", "[DONE]"),
            labeled("error", "[DONE]"), labeled("ping", "[DONE]"), "event: done\n\n",
            "event: message\nevent: done\n" + done, "data: [DONE]\ndata: PRIVATE\n\n",
            labeled("ping", """{"type":"response.failed","type":"ping"}"""),
            labeled("ping", """{"time":{"error":"PRIVATE"}}"""),
            frame("""{"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":5,"error":"PRIVATE"}}"""),
        )) deliver(tool + args + toolStop + tail, false)
        deliver(tool + args + done, false)
        deliver(tool + args + toolStop + labeled("done", "{}") + done, false)
    }

    @Test fun fragmentedToolBatchIsPublishedOnceAfterCompleteValidation() {
        val events = deliver(tool + args + toolStop + frame("""{"usage":$counts}""") + done, true)
        val item = events.filter { it["type"] == JsonPrimitive("response.output_item.done") }
            .map { it.getValue("item").jsonObject }.single { it["type"] == JsonPrimitive("function_call") }
        assertEquals(JsonPrimitive("a"), item["call_id"])
        assertEquals(JsonPrimitive("""{"n":1}"""), item["arguments"])
        for (bad in listOf(
            args.replace("\"arguments\"", "\"error\":\"PRIVATE\",\"arguments\""),
            args.replace("\"arguments\"", "\"arguments\":\"PRIVATE\",\"arguments\""),
            args.replace("\"function\"", "\"response\":{},\"function\""),
            args.replace("\"function\"", "\"id\":\"other\",\"function\""),
        )) deliver(tool + bad + toolStop + done, false)
        deliver(tool.replace("inspect", "other") + args + toolStop + done, false)
    }

    @Test fun ordinaryChatRetainsItsEstablishedExtensionHandling() {
        val extension = frame("""{"vendor_hint":1,"choices":[{"delta":{"content":"ok"}}]}""")
        deliver(extension + stop + done, true, misrouted = false)
        deliver(extension + stop + done, false)
        val error = labeled("error", """{"code":"invalid_api_key","message":"PRIVATE"}""")
        assertEquals(JsonPrimitive("stream_interrupted"), failure(deliver(error, false, misrouted = false))["code"])

        val out = ByteArrayOutputStream()
        ManagedResponsesStream.forward(Buffer().writeUtf8(start.replace("\"model\":\"m\",", "") + error), out, Service.CLI_MODEL)
        val wire = out.toString("UTF-8")
        assertTrue("\"code\":\"stream_interrupted\"" in wire)
        assertFalse("PRIVATE" in wire || "chat_auth" in wire || "response.completed" in wire)
    }
}
