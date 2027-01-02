// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.local.LocalModel
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class SolEmbeddedTransportTest {
    @get:Rule val temp = TemporaryFolder()

    private fun response(code: Int, body: ResponseBody): Response = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/v1/responses").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body)
        .build()

    private val stepLeaf = """{"type":"function","name":"sol_vscreen_step"}"""
    private val stepGroup = """{"type":"namespace","name":"mcp__sol_bridge","tools":[$stepLeaf]}"""
    private val stepFlat = stepLeaf.replace("sol_vscreen_step", "mcp__sol_bridge__sol_vscreen_step")
    private val stepCall = """{"type":"function_call","name":"sol_vscreen_step","id":"fc_1","call_id":"call_1","arguments":"{\"note\":\"中文\"}"}"""
    private val stepFrame = "data: {\"type\":\"response.output_item.done\",\"item\":$stepCall}\n\n"

    private fun screenRequest(tools: String) =
        Json.parseToJsonElement("""{"stream":true,"input":"test","tools":[$tools]}""").jsonObject

    private fun screenWire(tools: String, wire: String): String {
        val out = ByteArrayOutputStream()
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "", "model", "openai_responses")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        var sends = 0
        assertTrue(session.forward(screenRequest(tools), route, out, true) {
            sends++
            response(200, wire.toResponseBody())
        })
        assertEquals(1, sends)
        return out.toString("UTF-8").substringAfter("\r\n\r\n")
    }

    private fun completePrefix(tools: String, wire: String): String {
        val terminal = completed + "\n\n"
        val body = screenWire(tools, wire + terminal)
        assertTrue(body.endsWith(terminal))
        return body.removeSuffix(terminal)
    }

    private val completed = """data: {"type":"response.completed","response":{"id":"resp_42","status":"completed","output":[]}}"""
    private val delta = """data: {"type":"response.output_text.delta","delta":"part 中文"}""" + "\n\n"

    private fun nativeBody(input: InputStream, out: ByteArrayOutputStream, tools: String = ""): String {
        var posts = 0
        val handled = SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = screenRequest(tools)) {
            posts++
            response(200, input.source().buffer().asResponseBody("text/event-stream".toMediaType()))
                .newBuilder().header("Content-Type", "text/event-stream").build()
        }
        assertTrue(handled)
        assertEquals(1, posts)
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 200 "))
        assertFalse("HTTP/1.1" in wire.substringAfter("\r\n\r\n"))
        return wire.substringAfter("\r\n\r\n")
    }

    private fun responseEvents(body: String) = body.lineSequence()
        .filter { it.startsWith("data:") }.map { Json.parseToJsonElement(it.substringAfter(':')).jsonObject }.toList()

    @Test fun eventOnlyRelayNeedsIdenticalStatusAndIdAndWritesTheActualTypeOnce() {
        for (end in listOf("", "\r\n\r\n", "\n\n")) {
            val first = "event: response.created\r\ndata: {\"response\":{\"id\":\"resp_42\",\"status\":\"in_progress\"}}\r\n\r\n"
            val final = "event: response.completed\r\ndata: {\"response\":\r\ndata: {\"id\":\"resp_42\",\"status\":\"completed\"}}"
            val wire = nativeBody((first + delta + final + end).byteInputStream(), ByteArrayOutputStream())
            val events = responseEvents(wire)
            assertEquals(listOf("response.created", "response.output_text.delta", "response.completed"),
                events.map { it["type"]?.jsonPrimitive?.content })
            for (invalid in listOf(final.replace("resp_42","resp_43"), final.replace(":\"completed\"", ":\"failed\""),
                final.replace("\"status\"", "\"status\":\"failed\",\"status\""), final.replace("\"status\"", "\"not_status\""),
                final.replace("\"response\":", "\"type\":null,\"response\":"), "event: error\n" + final,
                final.replace("\ndata:", "\nevent: message\ndata:"),
                final.replace("\ndata:", "\nevent:\ndata:"),
                final.replace("\ndata:", "\nevent\ndata:"),
                "event: message\n" + final)) {
                val guarded = nativeBody((first + invalid + end).byteInputStream(), ByteArrayOutputStream())
                assertEquals(JsonPrimitive("response.failed"), responseEvents(guarded).last()["type"])
                assertFalse("response.completed" in guarded)
            }
        }
    }

    @Test fun explicitStreamErrorsAreRedactedAndCannotBeOverwrittenByLaterSuccess() {
        val message = """{"message":"PRIVATE_DETAILS","code":"rate_limit_exceeded"}"""
        val cases = mapOf(
            "data: {\"error\":$message}" to "chat_rate_limit",
            "event: error\ndata: $message" to "chat_rate_limit",
            "event: error\ndata: [DONE]" to "upstream_error",
            "event: response.error\ndata: PRIVATE_DETAILS" to "upstream_error",
            "event: error\ndata:" to "upstream_error",
            "data: {\"type\":\"error\",\"code\":\"insufficient_quota\",\"message\":\"PRIVATE_DETAILS\"}" to "chat_quota",
            "data: {\"type\":\"response.error\",\"error\":{\"code\":\"invalid_api_key\"}}" to "chat_auth",
            "data: {\"type\":\"response.canceled\"}" to "upstream_cancelled",
            "data: {\"type\":\"response.cancelled\"}" to "upstream_cancelled",
            "data: {\"type\":\"error\",\"error\":{\"message\":\"PRIVATE_DETAILS\"}}" to "upstream_error",
            "data: [DONE]" to "upstream_missing_end",
        )
        for ((failure,code) in cases) {
            val wire = nativeBody((delta + failure + "\n\n" + completed + "\n\n").byteInputStream(), ByteArrayOutputStream())
            assertTrue(wire.startsWith(delta))
            assertFalse("PRIVATE_DETAILS" in wire || "response.completed" in wire)
            val events = responseEvents(wire)
            assertEquals(2, events.size)
            assertEquals(JsonPrimitive("response.failed"), events.last()["type"])
            assertEquals(JsonPrimitive(code), events.last()["response"]!!.jsonObject["error"]!!.jsonObject["code"])
        }
        val text = delta.replace("part 中文", "response.error error [DONE] response.canceled")
        assertEquals(text + completed, nativeBody((text + completed).byteInputStream(), ByteArrayOutputStream()).trimEnd())
    }

    @Test fun mislabeledChatStreamUsesTheOriginalPostAndTheChatCompletionContract() {
        val start = """data: {"object":"chat.completion.chunk","id":"chat1","choices":[{"index":0,"delta":{"role":"assistant","content":"你好"},"finish_reason":null}]}""" + "\n\n"
        val stop = """data: {"object":"chat.completion.chunk","id":"chat1","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""" + "\n\n"
        for (tail in listOf("", "data: [DONE]\n\n")) {
            val events = responseEvents(nativeBody((start + stop + tail).byteInputStream(), ByteArrayOutputStream()))
            assertEquals(1, events.count { it["type"] == JsonPrimitive("response.completed") })
            assertEquals("你好", events.single { it["type"] == JsonPrimitive("response.output_text.delta") }["delta"]?.jsonPrimitive?.content)
            val noFinish = nativeBody((start + tail).byteInputStream(), ByteArrayOutputStream())
            assertTrue("response.failed" in noFinish)
            assertFalse("response.completed" in noFinish)
        }
    }

    @Test fun textOnAnSseLabelCanBeRecoveredButAnUntypedToolCannotBePublished() {
        val start = "event: response.output_text.delta\ndata: {\"delta\":\"已检查\"}\n\n"
        val last = "event: response.completed\ndata: {\"response\":{\"status\":\"completed\",\"id\":\"resp_42\"}}\n\n"
        val ok = responseEvents(nativeBody((start + last).byteInputStream(), ByteArrayOutputStream()))
        assertEquals(listOf("response.output_text.delta", "response.completed"), ok.map { it["type"]?.jsonPrimitive?.content })
        assertEquals(JsonPrimitive("已检查"), ok.first()["delta"])
        for (bad in listOf(
            "event: response.output_item.done\ndata: {\"item\":$stepCall}\n\n",
            "event: response.output_item.added\ndata: {\"item\":$stepCall}\n\n",
            "event: response.output_item.added\ndata: {\"type\":\"response.output_item.done\",\"item\":$stepCall}\n\n",
            start.replace("{\"delta\"", "{\"item\":$stepCall,\"delta\""),
        )) {
            val body = nativeBody((bad + last).byteInputStream(), ByteArrayOutputStream(), stepGroup)
            assertFalse("function_call" in body || "response.completed" in body)
            assertEquals(JsonPrimitive("response.failed"), responseEvents(body).single()["type"])
        }
    }

    @Test fun mislabeledChatNeverClaimsANativeReferenceOrStoredReply() {
        val start = """data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"test"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
        for ((field, value) in listOf(
            "store" to JsonPrimitive(true), "previous_response_id" to JsonPrimitive("resp_last"),
            "conversation" to JsonPrimitive("cv"), "background" to JsonPrimitive(true),
        )) {
            val request = JsonObject(screenRequest("") + (field to value))
            val out = ByteArrayOutputStream()
            var posts = 0
            assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = request) {
                posts++
                response(200, start.toResponseBody("text/event-stream".toMediaType()))
                    .newBuilder().header("Content-Type", "text/event-stream").build()
            })
            assertEquals(1, posts)
            val wire = out.toString("UTF-8")
            assertFalse(wire.startsWith("HTTP/1.1 200") || "response.completed" in wire)
        }
    }

    @Test fun translatedToolCallsAreValidatedAtFinishAndNeverEmittedOnTruncation() {
        val call = """data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"sol_vscreen_step","arguments":"{}"}}]},"finish_reason":null}]}""" + "\n\n"
        val stop = """data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\n"
        val done = "data: [DONE]\n\n"
        val body = nativeBody((call + stop + done).byteInputStream(), ByteArrayOutputStream(), stepLeaf)
        val events = responseEvents(body)
        assertEquals(JsonPrimitive("response.completed"), events.last()["type"])
        assertEquals(1, events.count { it["type"] == JsonPrimitive("response.output_item.done") &&
            it["item"]?.jsonObject?.get("name") == JsonPrimitive("sol_vscreen_step") })
        for (partial in listOf(
            call, call + done, call + stop, call + stop + done.trimEnd(),
            call.replace("sol_vscreen_step", "wrong") + stop + done,
        )) {
            val out = jsonReply(partial,"text/event-stream",screenRequest(stepLeaf))
            assertFalse("response.completed" in out || "response.output_item.done" in out)
            assertTrue("response.failed" in out || !out.startsWith("HTTP/1.1 200 "))
        }
    }

    @Test fun cleanEofOnlyDelimitsRealUpstreamTerminalsWithOrWithoutTools() {
        for (tools in listOf("", stepGroup)) for (end in listOf("", "\r", "\n", "\r\n", "\n\n")) {
            val actual = nativeBody((delta + completed + end).byteInputStream(), ByteArrayOutputStream(), tools)
            assertEquals(delta + completed, actual.trimEnd())
            assertTrue("missing event delimiter", actual.endsWith("\n\n") || actual.endsWith("\r\n\r\n"))
        }
    }

    @Test fun aDeliveredToolFollowedByDisconnectIsVisibleExactlyOnceAndNeverReposted() {
        for (tail in listOf("", delta, "data: [DONE]\n\n", delta + "data: {")) {
            val wire = screenWire(stepGroup, stepFrame + tail)
            val frames = wire.lineSequence().filter { it.startsWith("data: ") }
                .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()
            val receipt = frames.single { it["type"] == JsonPrimitive("response.output_item.done") }
            assertEquals(JsonPrimitive("call_1"), receipt["item"]?.jsonObject?.get("call_id"))
            assertEquals(1, frames.count { it["type"] == JsonPrimitive("response.failed") })
            assertEquals(JsonPrimitive("response.failed"), frames.last()["type"])
            assertFalse("response.completed" in wire)
        }
    }

    @Test fun repeatedToolReceiptsAreNotRedeliveredOrConfusedWithSnapshots() {
        fun checkStream(input: String, count: Int, successful: Boolean) {
            val records = responseEvents(screenWire(stepGroup, input))
            assertEquals(count, records.count { it["type"] == JsonPrimitive("response.output_item.done") })
            val end = if (successful) "response.completed" else "response.failed"
            assertEquals(JsonPrimitive(end), records.last()["type"])
        }
        val opened = stepFrame.replace("output_item.done", "output_item.added")
        val snapshot = completed.replace("\"output\":[]", "\"output\":[$stepCall]") + "\n\n"
        checkStream(opened + stepFrame + stepFrame + snapshot, 1, true)
        checkStream(stepFrame + stepFrame + "data: [DONE]\n\n", 1, false)
        checkStream(stepFrame + stepFrame.replace("中文", "另一个请求") + snapshot, 1, false)
        checkStream(stepFrame + stepFrame.replace("call_1", "call_2").replace("fc_1", "fc_2") + completed, 2, true)
        checkStream(stepFrame + snapshot.replace(stepCall, "$stepCall,$stepCall"), 1, false)
        val custom = stepFrame.replace("function_call", "custom_tool_call").replace("arguments", "input")
        checkStream(custom + custom + completed, 1, true)
    }

    @Test fun toolIdentityIsCheckedBeforeEveryDeliveryIncludingUnfinishedStreams() {
        val created = """data: {"type":"response.created","response":{"id":"resp_42"}}""" + "\n\n"
        fun withId(raw: String, id: String) = raw.replaceFirst("{", "{\"response_id\":$id,")
        for (tools in listOf("", stepGroup)) {
            for (frame in listOf(stepFrame, stepFrame.replace("done", "added"),
                stepFrame.replace("function_call", "custom_tool_call").replace("arguments", "input"), delta)) {
                for (bad in listOf("\"resp_other\"", "\"\"", "42")) {
                    val wire = screenWire(tools, created + withId(frame, bad) + completed)
                    assertEquals(JsonPrimitive("response.failed"), responseEvents(wire).last()["type"])
                    assertFalse("call_1" in wire || "part 中文" in wire || "response.completed" in wire)
                }
            }
            val noTail = screenWire(tools, created + withId(stepFrame, "\"other\""))
            assertFalse("call_1" in noTail)
            assertTrue("response.failed" in noTail)
            for (ok in listOf("null", "\"resp_42\"")) {
                val wire = screenWire(tools, created + withId(stepFrame, ok) + completed)
                assertTrue("call_1" in wire && "response.completed" in wire)
            }
            val unbound = screenWire(tools, withId(delta, "\"resp_99\"") + withId(stepFrame, "\"resp_42\"") + completed)
            assertFalse("call_1" in unbound || "response.completed" in unbound)
            assertTrue("response.failed" in unbound)
        }
    }

    @Test fun namedAssistantMessageFramesCanWrapTextButCannotActivateUnlabelledTools() {
        val added = """event: response.output_item.added
data: {"output_index":0,"item":{"id":"m","type":"message","role":"assistant","status":"in_progress","content":[]}}

"""
        val done = added.replace("added", "done").replace("in_progress", "completed")
            .replace("[]", """[{"type":"output_text","text":"part 中文"}]""")
        for (tools in listOf("", stepGroup)) {
            val wire = screenWire(tools, added + delta + done + completed)
            assertEquals(listOf("response.output_item.added", "response.output_text.delta",
                "response.output_item.done", "response.completed"),
                responseEvents(wire).map { it["type"]?.jsonPrimitive?.content })
            for (unsafe in listOf(added.replace("assistant", "user"), added.replace("message", "function_call"),
                added.replace("in_progress", "failed"), done.replace("output_text", "function_call"),
                done.replace("\"output_index\":0", "\"output_index\":-1"),
                "event: response.output_item.done\ndata: {\"item\":$stepCall}\n\n")) {
                val rejected = screenWire(tools, unsafe + completed)
                assertFalse("call_1" in rejected || "response.completed" in rejected)
                assertEquals(JsonPrimitive("response.failed"), responseEvents(rejected).last()["type"])
            }
        }
    }

    @Test fun lostNativeCompletionIsExplicitAndCannotReissueWork() {
        for (tools in listOf("", stepGroup)) for (tail in listOf(
            "", "data: [DONE]\n\n", "data: {\"type\":\"response.completed\"",
            """data: {"type":"response.completed","response":{"id":"resp_42","status":"failed"}}""",
            """data: {"type":"response.output_item.done","item":{"type":"function_call","arguments":"{}"}}""",
            """data: {"type":"response.output_text.delta","delta":"response.completed"}""" + "\n\n"
        )) {
            val actual = nativeBody((delta + tail).byteInputStream(), ByteArrayOutputStream(), tools)
            assertTrue(actual.startsWith(delta))
            assertFalse("\"type\":\"response.completed\"" in actual)
            assertFalse("function_call" in actual)
            assertTrue("missing response.failed", actual.endsWith("\n\n"))
            val events = actual.lineSequence().filter { it.startsWith("data: ") }
                .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()
            assertEquals(1, events.count { it["type"] == JsonPrimitive("response.failed") })
            assertEquals(JsonPrimitive("failed"), events.last()["response"]?.jsonObject?.get("status"))
        }
    }

    @Test fun responseTerminalStopsUpstreamReadsAndPreservesOriginalFailure() {
        for (last in listOf(completed,
            """data: {"type":"response.failed","response":{"id":"resp_42","status":"failed","error":{"code":"declined","message":"no"}}}""",
            """data: {"type":"response.incomplete","response":{"id":"resp_42","status":"incomplete"}}""")) {
            val wire = delta + last + "\n\n"
            val input = object : InputStream() {
                val bytes = wire.byteInputStream()
                override fun read(b: ByteArray, off: Int, len: Int) =
                    bytes.read(b, off, 1).also { assertTrue("waited past terminal", it > 0) }
                override fun read(): Int = error("bulk only")
            }
            assertEquals(wire, nativeBody(input, ByteArrayOutputStream()))
        }
    }

    @Test fun interruptedNativeStreamNeverPromotesAnUnframedTailOrExposesTheCause() {
        val stream = object : InputStream() {
            val bytes = (delta + completed).byteInputStream()
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                bytes.read(b, off, len).takeIf { it >= 0 } ?: throw IOException("private upstream failure")
            override fun read(): Int = error("bulk only")
        }
        val actual = nativeBody(stream, ByteArrayOutputStream())
        assertTrue(actual.startsWith(delta))
        assertTrue("response.failed" in actual)
        assertFalse("response.completed" in actual || "private" in actual)
    }

    @Test fun mismatchedIdsStatusAndErrorCannotCompleteANativeResponse() {
        val created = """data: {"type":"response.created","response":{"id":"resp_42","status":"in_progress"}}""" + "\n\n"
        for (tail in listOf(completed.replace("resp_42", "resp_other"),
            completed.replace("\"status\":\"completed\"", "\"status\":\"incomplete\""),
            completed.replace("\"output\":[]", "\"error\":{\"code\":\"no\"}"),
            completed.replace("\"output\":[]", "\"incomplete_details\":{\"reason\":\"length\"}"),
            "event: response.failed\n$completed", "data: [DONE]", "data: {\"type\":\"response.completed\"}")) {
            val body = nativeBody((created + tail + "\n\n").byteInputStream(), ByteArrayOutputStream())
            assertTrue(body.startsWith(created))
            assertFalse("response.completed" in body)
            val failure = Json.parseToJsonElement(body.substringAfterLast("data: ")).jsonObject
            assertEquals(JsonPrimitive("response.failed"), failure["type"])
            assertEquals(JsonPrimitive("resp_42"), failure["response"]?.jsonObject?.get("id"))
        }
    }

    private fun jsonReply(payload: String, type: String?, request: JsonObject = screenRequest("")): String {
        val out = ByteArrayOutputStream()
        var posts = 0
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = request) {
            posts++
            response(200, payload.toResponseBody()).newBuilder().apply {
                if (type != null) header("Content-Type", type)
            }.build()
        })
        assertEquals(1, posts)
        return out.toString("UTF-8")
    }

    @Test fun fullJsonIsTranslatedOnlyForClientsThatRequestedAStream() {
        val message = """{"type":"message","role":"assistant","id":"msg_1","content":[{"type":"output_text","text":"完成🌟"}]}"""
        val payload = """{"object":"response","id":"resp_42","status":"completed","output":[$message],"usage":{"input_tokens":1,"output_tokens":3,"total_tokens":4}}"""
        for (type in listOf("application/json", "text/plain", "text/event-stream", null)) {
            for (body in listOf(payload, """{"type":"response.completed","response":$payload}""")) {
                val wire = jsonReply("\uFEFF \n$body", type)
                assertTrue("Content-Type: text/event-stream" in wire)
                val data = wire.lineSequence().filter { it.startsWith("data: ") }
                    .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()
                assertEquals(JsonPrimitive("response.created"), data.first()["type"])
                assertEquals(Json.parseToJsonElement(message),
                    data.single { it["type"] == JsonPrimitive("response.output_item.done") }["item"])
                assertEquals(JsonPrimitive("response.completed"), data.last()["type"])
                assertEquals(Json.parseToJsonElement(payload), data.last()["response"])
                assertEquals(1, wire.lines().count { it == "event: response.completed" })
            }
        }
        val raw = jsonReply(payload, "application/json", buildJsonObject { put("stream", false) })
        assertTrue("Content-Type: application/json" in raw)
        assertEquals(payload, raw.substringAfter("\r\n\r\n"))
    }

    @Test fun jsonToolsRequireDeclaredNamesAndAtomicValidationBeforeDispatch() {
        fun doc(items: String) = """{"object":"response","id":"resp_42","status":"completed","output":[$items]}"""
        val request = screenRequest(stepGroup)
        val valid = jsonReply(doc(stepCall), "application/json", request)
        assertTrue("event: response.completed" in valid)
        assertTrue(""""namespace":"mcp__sol_bridge"""" in valid)
        for (bad in listOf("", "not an event", doc(stepCall).dropLast(1), doc(stepCall) + "{}",
                doc(stepCall).replace("completed", "incomplete"), doc(stepCall).replace("completed", "failed"),
                doc(stepCall).replace("resp_42", ""), doc(stepCall).replace("sol_vscreen_step", "undeclared"),
                doc(stepCall).replaceFirst("{", """{"error":{"message":"private"},"""), doc("$stepCall,$stepCall"),
                doc("$stepCall,{}"), doc("""{"type":"computer_call","call_id":"x"}"""),
                doc(stepCall.replace("""arguments":"{""", """arguments":"[""")))) {
            val wire = jsonReply(bad, "application/json", request)
            assertFalse(wire.startsWith("HTTP/1.1 200"))
            assertFalse("response.completed" in wire || "private" in wire || "function_call" in wire)
        }
    }

    @Test fun downstreamWriteFailureCannotTriggerAnotherWriteOrPost() {
        var attempts = 0
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (size() > 0) {
                    attempts++
                    throw IOException("downstream already gone")
                }
                super.write(b, off, len)
            }
        }
        assertEquals("", nativeBody((delta + completed + "\n\n").byteInputStream(), out))
        assertEquals(1, attempts)
    }

    @Test fun nativeScreenNamesMatchTheAdvertisedToolAtEveryStage() {
        for (name in listOf("sol_vscreen_exec", "sol_vscreen_step", "sol_task_bridge", "sol_vscreen_observe")) {
            val group = stepGroup.replace("sol_vscreen_step", name)
            for (returned in listOf(name, "mcp__sol_bridge__$name")) {
                val call = stepCall.replace("sol_vscreen_step", returned)
                val wire = "event: response.output_item.added\r\ndata: {\"type\":\"response.output_item.added\",\r\ndata: \"item\":$call}\r\n\r\n" +
                    stepFrame.replace(stepCall, call) +
                    "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_42\",\"status\":\"completed\",\"output\":[$call],\"usage\":{\"input_tokens\":7}}}\n\n"
                val events = screenWire(group, wire).lineSequence().filter { it.startsWith("data:") }
                    .map { Json.parseToJsonElement(it.substringAfter("data:")).jsonObject }.toList()
                val expected = JsonObject(Json.parseToJsonElement(call).jsonObject +
                    mapOf("namespace" to JsonPrimitive("mcp__sol_bridge"), "name" to JsonPrimitive(name)))
                assertEquals(3, events.size)
                assertEquals(expected, events[0]["item"])
                assertEquals(expected, events[1]["item"])
                val response = events[2].getValue("response").jsonObject
                assertEquals(expected, response.getValue("output").jsonArray.single())
                assertEquals(JsonPrimitive(7), response.getValue("usage").jsonObject["input_tokens"])
            }
        }
        assertEquals(stepFrame.replace("sol_vscreen_step", "mcp__sol_bridge__sol_vscreen_step"), completePrefix(stepFlat, stepFrame))
    }

    @Test fun nativeScreenNamesNeverGuessAcrossConflictingOrAbsentDeclarations() {
        val other = stepGroup.replace("mcp__sol_bridge", "mcp__external")
        for (tools in listOf("", stepLeaf, other, "$stepGroup,$other", "$stepGroup,$stepGroup",
            "$stepGroup,$stepFlat", "$stepGroup,$stepLeaf", "$stepGroup," + stepLeaf.replace("function", "custom"))) {
            assertEquals(tools, stepFrame, completePrefix(tools, stepFrame))
        }
        for (wire in listOf(stepFrame.replace("sol_vscreen_step", "sol_vscreen_exec"),
            stepFrame.replace("sol_vscreen_step", "mcp__other__sol_vscreen_step"),
            stepFrame.replace("function_call", "message"), stepFrame.replace("function_call", "function_call\",\"namespace\":\"mcp__other"),
            "data: broken function_call\n\n")) {
            assertEquals(wire, completePrefix(stepGroup, wire))
        }
        // A contradictory tool label previously passed through to the CLI unmodified.
        val conflict = screenWire(stepGroup, "event: response.output_text.delta\n$stepFrame$completed\n\n")
        assertTrue("invalid_tool_choice" in conflict)
        assertFalse("function_call" in conflict || "response.completed" in conflict)
    }

    @Test fun nativeScreenStreamForwardsOversizedEventsAndResumesAfterTheNextBlankLine() {
        val huge = stepFrame.replace("中文", "a".repeat(330_000))
        val prefix = ": heartbeat\r\n\r\n" + huge + "data: {\"type\":\"response.output_text.delta\",\"delta\":\"中文\"}\n\n"
        val tail = "data: incomplete"
        val next = stepFrame.replace("call_1", "call_2").replace("fc_1", "fc_2")
        val wire = screenWire(stepGroup, prefix + next + tail)
        assertEquals(prefix + completePrefix(stepGroup, next), wire.substringBefore("event: response.failed"))
        assertTrue("event: response.failed" in wire)
        assertFalse(tail in wire)
        // A large first event must not disable the duplicate-id guard.
        val conflict = screenWire(stepGroup, prefix + stepFrame + completed)
        assertEquals(prefix, conflict.substringBefore("event: response.failed"))
        assertTrue("invalid_tool_choice" in conflict)
        assertFalse("response.completed" in conflict)
    }

    @Test fun mislabeledNativeStreamPreservesTheFirstEventAndRestoresTheAdvertisedScreenTool() {
        val out = ByteArrayOutputStream()
        var sends = 0
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = screenRequest(stepGroup)) {
            sends++
            response(200, stepFrame.toResponseBody()).newBuilder()
                .header("Content-Type", "application/json").build()
        })
        val wire = out.toString("UTF-8")
        assertEquals(1, sends)
        assertTrue("Content-Type: text/event-stream" in wire.substringBefore("\r\n\r\n"))
        assertEquals(screenWire(stepGroup, stepFrame), wire.substringAfter("\r\n\r\n"))
    }

    @Test fun nativeScreenStreamFlushesBeforeNextReadEvenOnFragmentedInputAndDisconnect() {
        val out = ByteArrayOutputStream()
        val stream = object : InputStream() {
            val data = stepFrame.replace("\n", "\r\n").byteInputStream()
            override fun read(bytes: ByteArray, off: Int, len: Int): Int = data.read(bytes, off, 1)
                .takeIf { it > 0 } ?: run {
                    assertTrue("mcp__sol_bridge" in out.toString("UTF-8"))
                    throw IOException("disconnect")
                }
            override fun read(): Int = error("bulk reads only")
        }
        var sends = 0
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = screenRequest(stepGroup)) {
            sends++
            response(200, stream.source().buffer().asResponseBody("text/event-stream".toMediaType()))
        })
        assertEquals(1, sends)
        val wire = out.toString("UTF-8").substringAfter("\r\n\r\n")
        assertEquals(completePrefix(stepGroup, stepFrame).replace("\n", "\r\n"), wire.substringBefore("event: response.failed"))
        assertTrue("event: response.failed" in wire)
    }

    @Test fun partialSseCannotStartAnotherInferenceOrAppendAnErrorHeader() {
        val prefix = "data: {\"type\":\"response.output_item.done\"}\n\n"
        val source = object : InputStream() {
            val bytes = prefix.byteInputStream()
            override fun read(): Int = bytes.read().takeIf { it >= 0 } ?: throw IOException("disconnect")
        }
        val out = ByteArrayOutputStream()
        var sends = 0
        val handled = SolEmbeddedAgentRuntime.forwardNativeResponse(out) {
            sends++
            response(200, source.source().buffer().asResponseBody("text/event-stream".toMediaType()))
        }
        assertTrue(handled)
        assertEquals(1, sends)
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 200"))
        assertEquals(prefix, wire.substringAfter("\r\n\r\n"))
    }

    @Test fun transportFailureBeforeHeadersIsRedactedAndNeverRetriedAsChat() {
        val out = ByteArrayOutputStream()
        assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { throw IOException("private") })
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 502"))
        assertFalse("private" in wire)
    }

    private fun deviceRoute(model: LocalModel) = SolMeshClient.PrimaryRouteSnapshot(
        model.baseUrl, "", model.id, SolProviderGateway.PROTO_AUTO_CHAT,
        allowKeylessLocal = true, suppressCloudFallback = true,
    )

    private fun deviceResponse(request: Request, code: Int, body: String): Response =
        response(code, body.toResponseBody("application/json; charset=utf-8".toMediaType())).newBuilder()
            .request(request).message("On-device model")
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Cache-Control", "no-store").build()

    @Test fun deviceChatRejectionsReachTheCliOnceWithTheirSpecificInstructions() {
        val cases = listOf(
            409 to "请先下载并校验本地模型。",
            409 to "请先在模型设置中启用本地模型。",
            409 to "所选本地模型已更改，请重新选择。",
            409 to "可用内存不足，请关闭其他应用或选择轻量版。",
            409 to "本地模型未能运行，请检查可用内存，必要时选择轻量版。",
            400 to "未收到对话内容。",
            400 to "本地模型当前仅支持文字输入。",
            400 to "对话内容超出本地模型支持的范围，请缩短输入或新建对话。",
            413 to "内容过长，请缩短后重试。",
            404 to "本地模型不存在。",
            404 to "此本地模型仅支持文字对话和工具调用。",
        )
        for (model in LocalModel.entries) for ((code, detail) in cases) {
            val route = deviceRoute(model)
            val request = Request.Builder().url(model.baseUrl + "/chat/completions").post("{}".toRequestBody()).build()
            var sends = 0
            val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                sends++
                assertEquals(request.url, chain.request().url)
                assertNull(chain.request().header("Authorization"))
                val json = """{"error":{"code":"local_model","message":"$detail"}}"""
                deviceResponse(chain.request(), code, json)
            }.addNetworkInterceptor { error("Unexpected network request") }.build()
            val result = MobileInferenceTransport(client).execute(request) { true }
            val failure = result.use {
                assertThrows(IOException::class.java) { SolEmbeddedAgentRuntime.checkDeviceChatResponse(route, it) }
            }
            val out = ByteArrayOutputStream()
            SolEmbeddedAgentRuntime.writeInferenceFailure(out, failure, route)
            val wire = out.toString("UTF-8")
            assertEquals(1, sends)
            // A restored native provider retries 409 five times but stops on 400.
            assertTrue(wire.startsWith("HTTP/1.1 400 Bad Request"))
            assertEquals("""{"error":{"type":"local_model","message":"$detail"}}""", wire.substringAfter("\r\n\r\n"))
        }
    }

    @Test fun deviceDiagnosticsRequireAnExactKeylessDeviceRouteAndClosedErrorEnvelope() {
        val route = deviceRoute(LocalModel.E2B)
        val url = route.baseUrl + "/chat/completions"
        val request = Request.Builder().url(url).post("{}".toRequestBody()).build()
        val detail = "请先下载并校验本地模型。"
        val known = """{"error":{"code":"local_model","message":"$detail"}}"""
        fun redacted(
            selected: SolMeshClient.PrimaryRouteSnapshot = route,
            sent: Request = request,
            code: Int = 409,
            body: String = known,
        ) {
            deviceResponse(sent, code, body).use { reply ->
                val failure = assertThrows(SolEmbeddedAgentRuntime.UpstreamStatus::class.java) {
                    SolEmbeddedAgentRuntime.checkDeviceChatResponse(selected, reply)
                }
                val out = ByteArrayOutputStream()
                SolEmbeddedAgentRuntime.writeInferenceFailure(out, failure, selected)
                val wire = out.toString("UTF-8")
                assertFalse("PRIVATE" in wire || detail in wire || "local_model" in wire)
            }
        }
        for (other in listOf("https://provider.invalid/v1", "http://127.0.0.1:11434/v1", route.baseUrl + "/proxy")) {
            val selected = route.copy(baseUrl = other)
            deviceResponse(request.newBuilder().url(other + "/chat/completions").build(), 409, known).use {
                SolEmbeddedAgentRuntime.checkDeviceChatResponse(selected, it)
                assertEquals(known, it.body!!.string())
            }
        }
        redacted(route.copy(model = LocalModel.E4B.id))
        redacted(route.copy(apiKey = "PRIVATE"))
        redacted(route.copy(allowKeylessLocal = false))
        redacted(sent = request.newBuilder().header("Authorization", "PRIVATE").build())
        redacted(sent = request.newBuilder().url(url + "?echo=PRIVATE").build())
        redacted(sent = request.newBuilder().url(LocalModel.E4B.baseUrl + "/chat/completions").build())
        redacted(sent = request.newBuilder().get().build())
        redacted(code = 400)
        redacted(body = known.replace("local_model", "PRIVATE"))
        redacted(body = known.replace(detail, detail + "PRIVATE"))
        redacted(body = known.replace(detail, "PRIVATE".repeat(3_000)))
        redacted(body = known.replace("{\"error\"", "{\"token\":\"PRIVATE\",\"error\""))
        redacted(body = known.replace("\"message\"", "\"message\":\"PRIVATE\",\"message\""))
        redacted(body = "PRIVATE")
        deviceResponse(request, 200, known).use {
            SolEmbeddedAgentRuntime.checkDeviceChatResponse(route, it)
            assertEquals(known, it.body!!.string())
        }
    }

    @Test fun translatedFailuresHaveDistinctActionableMessagesAndNeverExposeExceptions() {
        for ((failure, code, kind) in listOf(
            Triple(IOException("private"), 502, "upstream_disconnected"),
            Triple(java.net.SocketTimeoutException("private"), 504, "upstream_timeout"),
            Triple(java.net.UnknownHostException("private"), 502, "upstream_dns"),
            Triple(java.net.UnknownServiceException("CLEARTEXT private"), 502, "upstream_tls"),
            Triple(javax.net.ssl.SSLHandshakeException("private"), 502, "upstream_tls"),
            Triple(IllegalStateException("private"), 502, "upstream_format"),
            Triple(SolEmbeddedAgentRuntime.UpstreamStatus(502), 502, "upstream_error"),
            Triple(SolEmbeddedAgentRuntime.UpstreamStatus(429), 429, "upstream_error"),
        )) {
            val out = ByteArrayOutputStream()
            SolEmbeddedAgentRuntime.writeInferenceFailure(out, failure)
            val wire = out.toString("UTF-8")
            assertTrue(wire.startsWith("HTTP/1.1 $code "))
            val data = Json.parseToJsonElement(wire.substringAfter("\r\n\r\n")).jsonObject.getValue("error").jsonObject
            assertEquals(JsonPrimitive(kind), data["type"])
            assertFalse("private" in wire)
            if (failure is SolEmbeddedAgentRuntime.UpstreamStatus) assertTrue("HTTP $code" in wire)
        }
    }

    @Test fun onlyUnsupportedEndpointsAllowFallbackBeforeWritingToTheClient() {
        for ((code, text) in listOf(
            404 to """{"detail":"Not Found"}""",
            404 to "Cannot POST /v1/responses",
            404 to "<!DOCTYPE html><html><body><pre>Cannot POST /v1/responses</pre></body></html>",
            404 to """<!DOCTYPE HTML>
<html><head><title>Error response</title></head>
<body><p>Error code: 404</p><p>Message: Not Found.</p>
<p>Error code explanation: 404 - Nothing matches the given URI.</p></body></html>""",
            400 to """{"error":{"code":"unsupported_endpoint"}}""",
            405 to "", 501 to "",
        )) {
            val out = ByteArrayOutputStream()
            assertFalse(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { response(code, text.toResponseBody()) })
            assertEquals(0, out.size())
        }
        for ((code, text) in listOf(
            400 to "invalid request",
            401 to "unauthorized",
            403 to """{"error":{"code":"unsupported_endpoint"}}""",
            404 to "",
            404 to """{"error":"not found"}""",
            404 to "<!DOCTYPE HTML><title>Error response</title><p>Error code: 404</p><p>Message: Model missing.</p>",
            404 to "<!DOCTYPE html><body><pre>Cannot POST /v1/chat/completions</pre></body>",
            404 to """{"error":{"code":"model_not_found","message":"Not Found"}}""",
            404 to """{"error":{"message":"previous response not found"}}""",
            405 to """{"error":{"code":"model_not_found"}}""",
            422 to """{"error":{"type":"invalid_request_error"}}""",
            429 to "rate limit", 500 to "server error", 501 to "missing model",
            502 to """{"error":{"code":"unsupported_endpoint"}}""", 503 to "gateway unavailable",
        )) {
            val out = ByteArrayOutputStream()
            assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { response(code, text.toResponseBody()) })
            val wire = out.toString("UTF-8")
            assertTrue(wire.startsWith("HTTP/1.1 $code "))
            val responseBody = wire.substringAfter("\r\n\r\n")
            if (code in 500..599 || code in listOf(401, 403, 429)) {
                assertFalse("Provider details should be redacted", text in responseBody)
                assertTrue("upstream_error" in responseBody && "HTTP $code" in responseBody)
            } else {
                assertEquals(text, responseBody)
            }
        }
    }

    @Test fun autoDowngradeIsBoundToTheSessionCredentialAndExpires() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "a", "6.3 Astra", "auto")
        var now = 0L
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route) { now }
        val request = Json.parseToJsonElement("""{"input":"test","stream":true}""").jsonObject
        var calls = 0
        fun send(selected: SolMeshClient.PrimaryRouteSnapshot) {
            val out = ByteArrayOutputStream()
            assertFalse(session.forward(request, selected, out, true) {
                calls++
                assertEquals("/v1/responses", it.url.encodedPath)
                assertEquals("Bearer " + selected.apiKey, it.header("Authorization"))
                response(405, "".toResponseBody())
            })
            assertEquals(0, out.size())
        }
        send(route)
        send(route)
        assertEquals(1, calls)
        assertTrue(SolEmbeddedAgentRuntime.ResponsesSession(route).usesNative(route))
        send(route.copy(apiKey = "b"))
        assertEquals(2, calls)
        now = java.util.concurrent.TimeUnit.MINUTES.toNanos(5)
        send(route)
        assertEquals(3, calls)
    }

    @Test fun nativeRequestsRetainToolsEffortImagesAndHistoryWithoutRewritingTheModelAlias() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/custom/v1/responses", "a", "relay/gpt-6.3-astra", "sub2")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        val req = Json.parseToJsonElement("""
            {"model":"stale","reasoning":{"effort":"persistent"},"stream":true,
            "tools":[{"type":"function","name":"lookup"}],
            "input":[{"role":"assistant","content":"earlier"},
                {"role":"user","content":[{"type":"input_image","image_url":"$dataUrl"}]}]}
        """).jsonObject
        val out = ByteArrayOutputStream()
        val body = completed + "\n\n"
        assertTrue(session.forward(req, route, out, true) { request ->
            assertEquals("/custom/v1/responses", request.url.encodedPath)
            assertEquals("text/event-stream", request.header("Accept"))
            assertTrue(request.body!!.isOneShot())
            val posted = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertEquals(JsonObject((req - "reasoning") + ("model" to JsonPrimitive(route.model))), Json.parseToJsonElement(posted))
            response(200, body.toResponseBody())
        })
        assertEquals(body, out.toString("UTF-8").substringAfter("\r\n\r\n"))
    }

    @Test fun strictResponsesAndServerSideContinuationsNeverSwitchProtocols() {
        for ((protocol, payload) in listOf(
            "openai_responses" to """{"input":"test"}""",
            "auto" to """{"previous_response_id":"previous","input":"more"}""",
            "sub2api" to """{"conversation":"conversation-id","input":"more"}""",
        )) {
            val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "", "model", protocol)
            val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
            val out = ByteArrayOutputStream()
            assertTrue(session.forward(Json.parseToJsonElement(payload).jsonObject, route, out, true) {
                response(404, "Cannot POST /v1/responses".toResponseBody())
            })
            assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 404"))
            assertTrue(session.usesNative(route))
        }
    }

    @Test fun cwdResolvesDeviceWidePathsAndRejectsMissingOrInvalidTargets() {
        val root = temp.newFolder("work")
        val dir = File(root, "child folder").apply { mkdir() }
        val outside = temp.newFolder("work-other")
        File(root, "file").createNewFile()
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        assertEquals(root.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, ""))
        assertEquals(dir.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, dir.name))
        assertEquals(outside.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, outside.path))
        assertEquals(outside.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, "../work-other"))
        assertEquals(outside.canonicalFile, SolEmbeddedAgentRuntime.resolveTermuxCwd(root, "escape"))
        for (bad in listOf(" ", "file", "missing", "missing/..", "bad\u0000path")) {
            val failure = runCatching { SolEmbeddedAgentRuntime.resolveTermuxCwd(root, bad) }.exceptionOrNull()
            assertTrue(bad, failure is IllegalArgumentException && "cwd" in failure.message.orEmpty())
        }
        // Opt-in strict confinement mode still enforces workspace boundary when explicitly requested.
        for (confined in listOf("../work-other", outside.path, "escape")) {
            val failure = runCatching { SolEmbeddedAgentRuntime.resolveTermuxCwd(root, confined, allowDevicePath = false) }.exceptionOrNull()
            assertTrue(confined, failure is IllegalArgumentException && "cwd" in failure.message.orEmpty())
        }
    }

    @Test fun childProcessChecksTheActualWorkingDirectoryBeforeUserCode() {
        val root = temp.newFolder("work")
        val dir = File(root, "child folder").apply { mkdir() }
        val command = SolEmbeddedAgentRuntime.guardedTermuxCommand("printf ran")
        fun execute(cwd: File): Pair<Int, String> {
            val pb = ProcessBuilder("/bin/sh", "-c", command).directory(cwd).redirectErrorStream(true)
            pb.environment()["SOL_EXPECTED_CWD"] = dir.canonicalPath
            val process = pb.start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            return process.waitFor() to output
        }
        assertEquals(0 to "ran", execute(dir))
        val (exit, output) = execute(root)
        assertEquals(125, exit)
        assertTrue("cwd" in output && "ran" !in output)
    }

    private val dataUrl = "data:image/png;base64,AABB+/=="
    private fun translate(items: String, replay: ToolReasoningCache.Route? = null): JsonArray {
        val req = Json.parseToJsonElement("""{"input":[$items]}""").jsonObject
        return SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, "deepseek-flash", "high", replay)
            .getValue("messages").jsonArray
    }

    @Test fun mixedImagePromptRetainsOrderDetailAndContinuationHistory() {
        val replay = ToolReasoningCache().Route("u", "https://example.invalid/v1", "deepseek-flash")
        replay.remember(listOf("call1"), JsonPrimitive("state"))
        val messages = translate("""
            {"role":"user","content":[{"type":"input_text","text":"before"},
                {"type":"input_image","image_url":"$dataUrl","detail":"high"},
                {"type":"input_text","text":"after"}]},
            {"role":"assistant","content":"checking"},
            {"type":"function_call","name":"read","call_id":"call1","arguments":"{}"},
            {"type":"function_call_output","call_id":"call1","output":"done"}
        """, replay)
        assertEquals(3, messages.size)
        val parts = messages[0].jsonObject.getValue("content").jsonArray
        assertEquals(JsonPrimitive("before"), parts[0].jsonObject["text"])
        assertEquals(JsonPrimitive("image_url"), parts[1].jsonObject["type"])
        val image = parts[1].jsonObject.getValue("image_url").jsonObject
        assertEquals(JsonPrimitive(dataUrl), image["url"])
        assertEquals(JsonPrimitive("high"), image["detail"])
        assertEquals(JsonPrimitive("after"), parts[2].jsonObject["text"])
        val assistant = messages[1].jsonObject
        assertEquals(JsonPrimitive("state"), assistant["reasoning_content"])
        assertEquals(JsonPrimitive("checking"), assistant["content"])
        assertEquals(JsonPrimitive("call1"), assistant.getValue("tool_calls").jsonArray.single().jsonObject["id"])
        assertEquals(JsonPrimitive("call1"), messages[2].jsonObject["tool_call_id"])
        assertEquals(JsonPrimitive("done"), messages[2].jsonObject["content"])
        assertEquals(JsonPrimitive("read"), messages[2].jsonObject["name"])
        for (gemini in listOf(false, true)) {
            val native = SolEmbeddedAgentRuntime.providerImageBlocks(parts, gemini)
            assertEquals(JsonPrimitive("before"), native[0].jsonObject["text"])
            val payload = native[1].jsonObject.getValue(if (gemini) "inlineData" else "source").jsonObject
            assertEquals(JsonPrimitive("image/png"), payload[if (gemini) "mimeType" else "media_type"])
            assertEquals(JsonPrimitive(dataUrl.substringAfter(',')), payload["data"])
            assertEquals(JsonPrimitive("after"), native[2].jsonObject["text"])
        }
    }

    @Test fun imageOnlyMessagesSurviveAndPlainTextKeepsItsFormat() {
        val messages = translate("""
            {"role":"user","content":[{"type":"image_url","image_url":{"url":"$dataUrl"}}]},
            {"role":"assistant","content":[{"type":"output_text","text":"a"},{"type":"output_text","text":"b"}]}
        """)
        val image = messages.first().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(dataUrl), image.getValue("image_url").jsonObject["url"])
        assertEquals(JsonPrimitive("a\nb"), messages.last().jsonObject["content"])
    }

    @Test fun unsupportedAttachmentsAreRejectedWithoutExposingTheirContents() {
        val file = """{"type":"input_file","file_data":"private"}"""
        for (input in listOf(
            file,
            """{"role":"user","content":[{"type":"input_text","text":"hi"},$file]}""",
            """{"role":"user","content":[{"type":"input_image","file_id":"private"}]}""",
            """{"type":"input_image","image_url":"file:///private"}""",
            """{"type":"function_call_output","call_id":"x","output":[$file]}""",
        )) {
            val failure = runCatching { translate(input) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue("附件" in failure?.message.orEmpty())
            assertFalse("private" in failure?.message.orEmpty())
        }
    }

    @Test fun autoModeDetectsInvalidResponsesUrlAndCachesNativeFallbackForClaudeAndGemini() {
        for ((code, text) in listOf(
            404 to """{"error":{"message":"Invalid URL (POST /v1/responses)","type":"invalid_request_error"}}""",
            400 to """{"error":{"message":"Responses API is not supported on this gateway"}}""",
        )) {
            val out = ByteArrayOutputStream()
            assertFalse(SolEmbeddedAgentRuntime.forwardNativeResponse(out) { response(code, text.toResponseBody()) })
            assertEquals(0, out.size())
        }
        var now = 0L
        val claudeRoute = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "k", "claude-sonnet-4-6", "auto")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(claudeRoute) { now }
        assertTrue(session.canAutoProbeNativeFallback(claudeRoute, 404))
        assertEquals("anthropic", session.inferNativeFallbackWire("claude-sonnet-4-6"))
        assertEquals("gemini", session.inferNativeFallbackWire("gemini-2.5-pro"))
        assertEquals(null, session.inferNativeFallbackWire("gpt-5.4"))
        session.rememberAutoFallbackWire(claudeRoute, "anthropic")
        assertEquals("anthropic", session.effectiveFallbackWire(claudeRoute))
        now = java.util.concurrent.TimeUnit.MINUTES.toNanos(5)
        assertEquals("openai_responses", session.effectiveFallbackWire(claudeRoute))
    }

    @Test fun responsesSessionCachesPerRouteCapabilitiesAndClearsOnRotationOrExpiry() {
        var now = 0L
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "k1", "qwen3-coder", "chat_completions")
        val rotated = route.copy(apiKey = "k2")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route) { now }
        assertTrue(session.supportsChatEffort(route))
        assertTrue(session.supportsStream(route))
        assertTrue(session.supportsAnthropicCacheControl(route))
        assertTrue(session.supportsParallelToolCalls(route))

        session.rememberChatEffortUnsupported(route)
        session.rememberStreamUnsupported(route)
        session.rememberAnthropicCacheControlUnsupported(route)
        session.rememberParallelToolCallsUnsupported(route)

        assertFalse(session.supportsChatEffort(route))
        assertFalse(session.supportsStream(route))
        assertFalse(session.supportsAnthropicCacheControl(route))
        assertFalse(session.supportsParallelToolCalls(route))
        // Rotated key must re-probe cleanly.
        assertTrue(session.supportsChatEffort(rotated))
        assertTrue(session.supportsStream(rotated))
        assertTrue(session.supportsAnthropicCacheControl(rotated))
        assertTrue(session.supportsParallelToolCalls(rotated))

        now = java.util.concurrent.TimeUnit.MINUTES.toNanos(5)
        assertTrue(session.supportsChatEffort(route))
        assertTrue(session.supportsStream(route))
        assertTrue(session.supportsAnthropicCacheControl(route))
        assertTrue(session.supportsParallelToolCalls(route))
    }

    @Test fun resilientDnsCachesIpv4FirstResultsAndClearsOnEviction() {
        SolSharedHttp.clearDnsCache()
        var now = 0L
        var lookups = 0
        val v6 = java.net.InetAddress.getByName("2001:db8::1")
        val v4 = java.net.InetAddress.getByName("203.0.113.10")
        val dns = SolSharedHttp.cachedDns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                lookups++
                return listOf(v6, v4)
            }
        }) { now }

        assertEquals(listOf(v4, v6), dns.lookup("api.example.invalid"))
        assertEquals(listOf(v4, v6), dns.lookup("API.EXAMPLE.INVALID"))
        assertEquals(1, lookups)

        // Localhost and IP literals are never cached.
        dns.lookup("localhost")
        dns.lookup("127.0.0.1")
        assertEquals(3, lookups)

        // Network handoff eviction clears cache immediately.
        SolSharedHttp.evictIdleConnections()
        assertEquals(listOf(v4, v6), dns.lookup("api.example.invalid"))
        assertEquals(4, lookups)

        // TTL expiry refreshes automatically.
        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(61)
        assertEquals(listOf(v4, v6), dns.lookup("api.example.invalid"))
        assertEquals(5, lookups)

        // Fastest healthy IPv4 address rises ahead of slower / failed edge IPs.
        val slowV4 = java.net.InetAddress.getByName("203.0.113.20")
        val fastV4 = java.net.InetAddress.getByName("203.0.113.21")
        val deadV4 = java.net.InetAddress.getByName("203.0.113.22")
        SolSharedHttp.recordConnectSuccess(slowV4, 240L) { now }
        SolSharedHttp.recordConnectSuccess(fastV4, 28L) { now }
        SolSharedHttp.recordConnectFailure(deadV4) { now }
        assertEquals(
            listOf(fastV4, slowV4, v6, deadV4),
            SolSharedHttp.orderAddressesPreferIpv4(listOf(v6, deadV4, slowV4, fastV4)) { now },
        )
        SolSharedHttp.clearDnsCache()
    }

    @Test fun toolReasoningCachePreservesAnthropicThinkingAndGeminiSignaturesWithoutLeakingToStream() {
        val cache = ToolReasoningCache()
        val route = cache.Route("user1", "https://api.anthropic.com/v1", "claude-sonnet-4-6")
        val blocks = listOf(
            buildJsonObject {
                put("type", "thinking")
                put("thinking", "deep-plan")
                put("signature", "sig_abc123")
            },
        )
        route.rememberAnthropicThinking(listOf("toolu_1", "toolu_2"), blocks)
        assertEquals(blocks, route.restoreAnthropicThinking(listOf("toolu_2")))
        assertNull(cache.Route("user2", "https://api.anthropic.com/v1", "claude-sonnet-4-6").restoreAnthropicThinking(listOf("toolu_2")))

        val gemRoute = cache.Route("user1", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-pro")
        gemRoute.rememberGeminiSignature("call_g1", "thought_sig_xyz")
        assertEquals("thought_sig_xyz", gemRoute.geminiSignature("call_g1"))
        assertNull(cache.Route("user1", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash").geminiSignature("call_g1"))
    }
}
