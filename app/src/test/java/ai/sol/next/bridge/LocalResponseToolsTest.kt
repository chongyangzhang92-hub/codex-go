// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class LocalResponseToolsTest {
    private val base = "http://127.0.0.1:9080/v1"
    private val group = "mcp__sol_bridge"
    private val leaf = "sol_vscreen_skydive"
    private val key = group + "__" + leaf
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
    private val fn = obj("""{"type":"function","name":"$leaf","parameters":{"type":"object","required":["op"]}}""")
    private val ns = obj("""{"type":"namespace","name":"$group","tools":[$fn]}""")
    private val call = obj("""{"type":"function_call","namespace":"$group","name":"$leaf","call_id":"t","arguments":"{}"}""")
    private val output = obj("""{"type":"function_call_output","call_id":"t","output":"result"}""")
    private val request = obj("""{"tools":[$ns],"input":[$call,$output],"model":"local-vl","stream":true}""")

    @Test fun onlyExplicitBooleanStreamingAllowsWireAliases() {
        val missing = JsonObject(request - "stream")
        assertSame(missing, LocalResponseTools.onWire(base, missing))
        for (flag in listOf(JsonPrimitive(false), JsonNull, JsonPrimitive("true"), JsonPrimitive(1))) {
            val before = JsonObject(request + ("stream" to flag))
            assertSame(before, LocalResponseTools.onWire(base, before))
        }
    }

    @Test fun streamingRequestRestoresToolNamesForBothSseAndJsonReplies() {
        val first = JsonObject(request + ("input" to JsonPrimitive("Inspect the shared screen")))
        val sent = LocalResponseTools.onWire(base, first)
        val wireName = sent.getValue("tools").jsonArray.single().jsonObject.getValue("name")
        assertEquals(JsonPrimitive(key), wireName)
        val item = JsonObject(call - "namespace" + mapOf(
            "name" to wireName,
            "arguments" to JsonPrimitive("""{"op":"observe"}"""),
        ))
        val expected = JsonObject(item + mapOf("name" to JsonPrimitive(leaf), "namespace" to JsonPrimitive(group)))
        val response = obj("""{"id":"resp_A","status":"completed","output":[$item]}""")
        val source = Buffer()
            .writeUtf8("""data: {"type":"response.output_item.added","output_index":0,"item":$item}""" + "\n\n")
            .writeUtf8("""data: {"type":"response.output_item.done","output_index":0,"item":$item}""" + "\n\n")
            .writeUtf8("""data: {"type":"response.completed","response":$response}""" + "\n\n")
        val out = ByteArrayOutputStream()
        NativeScreenResponse.forStream(first).forward(source, out, requireTerminal = true)
        val converted = checkNotNull(NativeJsonResponse.adapt(Buffer().writeUtf8(response.toString()), first))
        fun events(wire: String) = wire.lineSequence().filter { it.startsWith("data:") }
            .map { obj(it.removePrefix("data:").trim()) }.toList()
        val sse = events(out.toString("UTF-8"))
        assertEquals(expected, sse.first()["item"])
        for (events in listOf(sse, events(converted.readUtf8()))) {
            assertEquals(expected, events.single { it["type"] == JsonPrimitive("response.output_item.done") }["item"])
            assertEquals(JsonPrimitive("response.completed"), events.last()["type"])
            assertEquals(expected, events.last().getValue("response").jsonObject.getValue("output").jsonArray.single())
        }
    }

    @Test fun ordinaryFunctionMatchesTheOriginalSchemaAndHistoryAndRepairsOnReturn() {
        for (url in listOf(base, "http://localhost:11434/v1","http://[::1]/v1")) {
            val sent = LocalResponseTools.onWire(url, request)
            assertEquals(JsonObject(fn + ("name" to JsonPrimitive(key))), sent.getValue("tools").jsonArray.single())
            val (first, second) = sent.getValue("input").jsonArray
            assertEquals(JsonObject(call - "namespace" + ("name" to JsonPrimitive(key))), first)
            assertEquals(output, second)
            assertEquals(call, NativeScreenResponse.forStream(request).repair(first.jsonObject))
            assertEquals(request - "tools" - "input",sent - "tools" - "input")
            assertSame(sent, LocalResponseTools.onWire(url, sent))
        }
    }

    @Test fun noAmbiguousDeclarationsForcedChoicesOrStoredTurns() {
        for (url in listOf("https://api.openai.com/v1","https://localhost.example/v1","http://127.0.0.1@foo.net/v1"))
            assertSame(request, LocalResponseTools.onWire(url,request))
        for (extra in listOf(
            obj("""{"tools":[$ns,$ns]}"""),
            obj("""{"tools":[$ns,{"type":"function","name":"$key"}]}"""),
            obj("""{"tool_choice":"none"}"""),
            obj("""{"previous_response_id":"prior"}"""),
            obj("""{"store":true}"""),
            obj("""{"tools":[{"type":"namespace","name":"$group","defer_loading":true,"tools":[$fn]}]}"""),
        )) {
            val before = JsonObject(request + extra)
            assertSame(before, LocalResponseTools.onWire(base,before))
        }
    }

    @Test fun deferredOrCustomToolsAreNotPromotedAndOnlyMatchingCallsChange() {
        val later = obj("""{"type":"function","name":"later","defer_loading":true}""")
        val other = obj("""{"type":"custom","name":"plain"}""")
        val third = obj("""{"type":"function_call","namespace":"other","name":"$leaf"}""")
        val req = obj("""{"stream":true,"tools":[{"type":"namespace","name":"$group","tools":[$fn,$other,$later]}],"input":[$third]}""")
        val result = LocalResponseTools.onWire(base,req)
        assertEquals(req["input"],result["input"])
        val tools = result.getValue("tools").jsonArray
        assertEquals(JsonArray(listOf(other,later)),tools.last().jsonObject["tools"])
        assertEquals(JsonPrimitive(key),tools.first().jsonObject["name"])
    }
}
