/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LocalChatPromptTest {
    @Test fun localEffortsArePerRequestAndCannotUseTheInternalSpeedCheckPath() {
        val question = task("Why is the sky blue?")
        for ((level, limit) in mapOf("none" to 0, "low" to 64, "medium" to 128, "high" to 256, "xhigh" to 512)) {
            val p = parse(question) { put("reasoning_effort", level); put("speedCheck", true) }
            assertFalse(p.speedCheck)
            assertEquals(level, p.effort)
            assertEquals(limit, LocalModel.thinkingLimit(p.effort, p.maxTokens))
            assertEquals(level, parse(question) { putJsonObject("reasoning") { put("effort", level) } }.effort)
        }
        assertEquals("none", parse(question).effort)
        assertEquals("none", LocalModel.effort("ultra"))
        assertEquals(0, LocalModel.thinkingLimit("high", 1))
        assertEquals(16, LocalModel.thinkingLimit("high", 32))
        assertEquals(256, LocalModel.thinkingLimit(" HIGH ", 1024))
        assertTrue(runCatching { LocalChatPrompt.speedCheck().copy(effort = "high") }.isFailure)
    }

    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun turn(role: String, text: String) = buildJsonObject {
        put("role", role)
        put("content", text)
    }
    private fun task(text: String) = turn("user", text)
    private fun tool(name: String, description: String = "") = buildJsonObject {
        put("type", "function")
        putJsonObject("function") {
            put("name", name)
            put("description", description)
        }
    }
    private fun parse(
        vararg messages: JsonObject,
        context: Int = LocalModel.CONTEXT_TOKENS,
        options: JsonObjectBuilder.() -> Unit = {},
    ) = LocalChatPrompt.parse(buildJsonObject {
        put("messages", JsonArray(messages.toList()))
        options()
    }, context)

    private val ask = task("Read both notes")
    private val calls = obj("""{
        "role":"assistant","content":null,"tool_calls":[
          {"id":"one","type":"function","function":{"name":"read_first","arguments":"{\"page\":1}"}},
          {"id":"two","type":"function","function":{"name":"read_second","arguments":{"page":2}}}
        ]
    }""")
    private fun result(id: String, value: String) = buildJsonObject {
        put("role", "tool")
        put("tool_call_id", id)
        put("content", value)
    }

    @Test fun conversationsAreIsolatedAndCanResumeAfterUsingAnotherModel() {
        val exchange = arrayOf(turn("system", "Rules A"), turn("developer", "Assistant A"),
            task("Question A"), turn("assistant", "Answer A"),
            obj("""{"role":"user","content":[{"type":"text","text":"Next"},{"type":"text","text":"下一步"}]}"""))
        val first = parse(*exchange) { put("model", LocalModel.E4B.id) }
        val other = parse(task("Question B")) { put("model", LocalModel.E2B.id) }
        val resumed = parse(*exchange) { put("model", LocalModel.E2B.id) }
        assertEquals(first, resumed)
        assertTrue(first.system.endsWith("Rules A\nAssistant A"))
        assertEquals(listOf("Question A", "Answer A", "Next\n下一步"), first.messages.map { it.text })
        assertEquals("Question B", other.messages.single().text)
        assertFalse(other.system.contains("Rules A"))
        assertFalse(first.stream)
        assertFalse(first.required)
    }

    @Test fun keepsRecentTurnsWithoutOrphanRepliesOrOldToolCalls() {
        val recent = parse(task("旧".repeat(10_000)), turn("assistant", "orphan"),
            task("recent"), turn("assistant", "summary"), task("now"))
        assertEquals(listOf("recent", "summary", "now"), recent.messages.map { it.text })
        val next = parse(ask, calls, result("one", "internal one"), result("two", "internal two"),
            turn("assistant", "summary"), task("next"))
        assertEquals(listOf("user", "assistant", "user"), next.messages.map { it.role })
        assertEquals(listOf("Read both notes", "summary", "next"), next.messages.map { it.text })
        assertTrue(next.messages.all { it.calls.isEmpty() })
    }

    @Test fun preservesBothArgumentsAndResultsAcrossFollowUpAndSerialization() {
        val prompt = parse(ask, calls, result("one", "first"), result("two", "second")) {
            put("stream", true)
            put("tools", JsonArray(listOf(tool("read_first"), tool("read_second"))))
        }
        assertEquals(listOf("user", "assistant", "tool", "tool"), prompt.messages.map { it.role })
        assertEquals(listOf("read_first", "read_second"), prompt.messages.drop(2).map { it.name })
        assertEquals(listOf("first", "second"), prompt.messages.drop(2).map { it.text })
        assertEquals(listOf(1, 2), prompt.messages[1].calls.map { it.args.getValue("page").jsonPrimitive.int })
        val encoded = Json.encodeToString(LocalChatPrompt.serializer(), prompt)
        assertEquals(prompt, Json.decodeFromString(LocalChatPrompt.serializer(), encoded))
    }

    @Test fun incompleteDuplicatedOrStaleToolResultsMustNotReplayTheTask() {
        val single = obj("""{"role":"assistant","tool_calls":[
            {"id":"new","type":"function","function":{"name":"new_call","arguments":"{}"}}]}""")
        val invalid = listOf(
            listOf(ask, calls),
            listOf(ask, calls, result("one", "missing second")),
            listOf(ask, calls, result("one", "first"), result("one", "duplicate")),
            listOf(ask, calls, result("one", "first"), result("other", "unrelated")),
            listOf(ask, calls, result("one", "ok"), result("two", "ok"), task("new task"), single, result("two", "old ID")),
        )
        for (messages in invalid) {
            assertThrows(IllegalArgumentException::class.java) { parse(*messages.toTypedArray()) }
        }
    }

    @Test fun toolCallsRequireAssistantRoleUniqueIdsAndMatchingResultsInTheSameRound() {
        val badIds = listOf(
            obj(calls.toString().replace("\"two\"", "\"one\"")),
            obj(calls.toString().replace("\"two\"", "\" \"")),
            obj(calls.toString().replace("\"id\":\"two\",", "")),
        )
        for (bad in badIds) {
            assertThrows(IllegalArgumentException::class.java) {
                parse(ask, bad, result("one", "first"), result("two", "second"))
            }
        }
        val wrongName = obj("""{"role":"tool","tool_call_id":"two","name":"read_first","content":"data"}""")
        assertThrows(IllegalArgumentException::class.java) { parse(ask, calls, result("one", "first"), wrongName) }
        assertThrows(IllegalArgumentException::class.java) {
            parse(ask, calls, result("one", "first"), turn("assistant", "done too early"), result("two", "second"))
        }
        val userCalls = JsonObject(calls + mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive("now")))
        assertThrows(IllegalArgumentException::class.java) { parse(userCalls, result("one", "first"), result("two", "second")) }
        val resumed = parse(ask, calls, result("one", "first"), result("two", "second"), task("again"),
            calls, result("one", "new first"), result("two", "new second"))
        assertEquals("new second", resumed.messages.last().text)
        assertEquals(2, resumed.messages.count { it.role == "tool" })
    }

    @Test fun clipsLargeResultsAndSystemTextWithoutSplittingEmojiOrTruncatingCurrentTask() {
        val long = "start" + "🙂".repeat(4_000) + "end"
        val prompt = parse(turn("system", long), ask, calls, result("one", long), result("two", "done"))
        assertEquals("Read both notes", prompt.messages.first().text)
        for (text in listOf(prompt.system, prompt.messages[2].text)) {
            assertTrue(text.length < long.length && "start" in text && text.endsWith("end"))
            assertEquals(text, text.toByteArray().toString(Charsets.UTF_8))
        }
        assertEquals("done", prompt.messages.last().text)
        assertThrows(IllegalArgumentException::class.java) { parse(task("earlier"), task(long)) }
        assertThrows(IllegalArgumentException::class.java) {
            parse(ask, calls, result("one", "ok"), result("two", "ok"), context = LocalModel.OUTPUT_TOKENS + 440)
        }
    }

    @Test fun rejectsMissingEmptyOrMalformedCurrentTurn() {
        assertThrows(IllegalArgumentException::class.java) { parse() }
        assertThrows(IllegalArgumentException::class.java) { parse(turn("assistant", "answer only")) }
        assertThrows(IllegalArgumentException::class.java) { parse(task("old"), task("  \n ")) }
        assertThrows(IllegalArgumentException::class.java) { parse(ask, turn("assistant", "no new user turn")) }
        assertThrows(IllegalArgumentException::class.java) {
            parse(ask, obj("""{"role":"assistant","tool_calls":[
                {"id":"one","function":{"name":"invalid name","arguments":"{}"}}]}"""), result("one", "ok"))
        }
    }

    @Test fun rejectsCurrentMediaEvenMixedWithTextAndSkipsPastMedia() {
        for (type in listOf("input_audio", "audio", "input_image", "image_url", "video", "video_url", "file", "input_file", "input_video", "image")) {
            val mixed = obj("""{"role":"user","content":[{"type":"text","text":"describe"},{"type":"$type"}]}""")
            assertThrows(type, UnsupportedOperationException::class.java) { parse(mixed) }
            assertEquals("next", parse(mixed, turn("assistant", "earlier"), task("next")).messages.last().text)
        }
    }

    @Test fun supportsNoneAutoRequiredAndExplicitToolSelection() {
        fun choose(choice: JsonElement) = parse(task("please use lookup")) {
            put("tools", JsonArray(listOf(tool("exec_command"), tool("lookup"), tool("lookup"))))
            put("tool_choice", choice)
        }
        val none = choose(JsonPrimitive("none"))
        assertTrue(none.tools.isEmpty())
        assertFalse(none.required)
        val auto = choose(JsonPrimitive("auto"))
        assertEquals(listOf("lookup", "exec_command"), auto.tools.map { it.str("name") })
        assertFalse(auto.required)
        assertTrue(choose(JsonPrimitive("required")).required)
        val forced = choose(obj("""{"type":"function","function":{"name":"exec_command"}}"""))
        assertTrue(forced.required)
        assertEquals("exec_command", forced.tools.single().str("name"))
        assertThrows(IllegalArgumentException::class.java) { choose(JsonPrimitive("unknown")) }
        assertThrows(IllegalArgumentException::class.java) { choose(obj("""{"type":"function"}""")) }
        assertThrows(IllegalArgumentException::class.java) {
            choose(obj("""{"type":"other","function":{"name":"lookup"}}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            choose(obj("""{"type":"function","function":{"name":"missing"}}"""))
        }
        assertThrows(IllegalArgumentException::class.java) { parse(ask) { put("tool_choice", "required") } }
    }

    @Test fun ranksNamedAndPreviouslyUsedToolsBeforeApplyingCatalogLimit() {
        val names = (1..24).map { "unrelated_$it" } + listOf("wanted", "read_first", "read_second")
        val prompt = parse(task("use wanted"), calls, result("one", "1"), result("two", "2"), context = 8192) {
            put("tools", JsonArray(names.map { tool(it) }))
        }
        val kept = prompt.tools.map { it.str("name") }
        assertTrue(kept.size <= 10)
        assertEquals("wanted", kept.first())
        assertTrue(kept.containsAll(listOf("read_first", "read_second")))
    }

    @Test fun trimsDescriptionsButPreservesSchemaAndRequiredFields() {
        val long = "d".repeat(1_000)
        val fn = obj("""{"type":"function","function":{"name":"find","description":"$long","parameters":{
            "type":"object","additionalProperties":false,"required":["q"],
            "properties":{"q":{"type":"string","description":"$long","enum":["apple","pear"]}}}}}""")
        val prompt = parse(ask) { put("tools", JsonArray(listOf(fn))) }
        val schema = prompt.tools.single()
        assertEquals(120, schema.str("description").length)
        val params = schema.getValue("parameters").jsonObject
        assertEquals(JsonPrimitive(false), params["additionalProperties"])
        assertEquals(JsonArray(listOf(JsonPrimitive("q"))), params["required"])
        val q = params.getValue("properties").jsonObject.getValue("q").jsonObject
        assertEquals("string", q.str("type"))
        assertEquals(60, q.str("description").length)
        assertEquals(listOf("apple", "pear"), q.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun oversizedAndDeepToolDeclarationsCannotForceAHiddenFallback() {
        val large = JsonPrimitive("长".repeat(12_000))
        var deep: JsonElement = JsonPrimitive("value")
        repeat(34) { deep = JsonArray(listOf(deep)) }
        for (constraint in listOf(large, deep)) {
            val declaration = buildJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", "large")
                    putJsonObject("parameters") {
                        put("type", "object")
                        put("enum", JsonArray(listOf(constraint)))
                    }
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                parse(ask) {
                    put("tools", JsonArray(listOf(tool("other"), declaration)))
                    put("tool_choice", obj("""{"type":"function","function":{"name":"large"}}"""))
                }
            }
        }
    }

    @Test fun outputLimitIsBoundedAndCompletionLimitTakesPrecedence() {
        assertEquals(LocalModel.OUTPUT_TOKENS, parse(ask).maxTokens)
        assertEquals(LocalModel.OUTPUT_TOKENS, parse(ask) { put("max_tokens", Int.MAX_VALUE) }.maxTokens)
        val limited = parse(ask) {
            put("max_tokens", 80)
            put("max_completion_tokens", 43)
            put("stream", true)
        }
        assertEquals(43, limited.maxTokens)
        assertTrue(limited.stream)
        assertThrows(IllegalArgumentException::class.java) { limited.copy(maxTokens = 0) }
        assertThrows(IllegalArgumentException::class.java) { limited.copy(maxTokens = LocalModel.OUTPUT_TOKENS + 1) }
    }

    @Test fun proseDoesNotStartACommandSessionAndAnOpenSessionCanStillBeUsed() {
        val tools = JsonArray(listOf(tool("exec_command"), tool("write_stdin")))
        fun names(vararg input: JsonObject) = parse(*input) { put("tools", tools) }.tools.map { it.str("name") }
        assertEquals(listOf("exec_command"), names(task("Write a story.")))
        assertTrue("write_stdin" in names(task("Use write_stdin to send input")))
        assertTrue("write_stdin" in names(task("请继续会话 34821")))
        val called = obj("""{"role":"assistant","tool_calls":[{"id":"c","function":{"name":"exec_command","arguments":"{}"}}]}""")
        val result = obj("""{"role":"tool","tool_call_id":"c","content":"Process running with session ID 1234"}""")
        assertTrue("write_stdin" in names(ask, called, result))
        assertTrue("write_stdin" in parse(task("Run")) {
            put("tools", tools)
            put("tool_choice", obj("""{"type":"function","function":{"name":"write_stdin"}}"""))
        }.tools.map { it.str("name") })
    }

    @Test fun currentCommandStateSurvivesCompactionAndRetiredSessionsAreNotReused() {
        fun state(value: String) = turn("developer", "<command_sessions>$value</command_sessions>")
        fun prompt(vararg items: JsonObject) = parse(*items) {
            put("tools", JsonArray(listOf(tool("exec_command"), tool("write_stdin"))))
        }
        val askAgain = task("请继续读取")
        val running = state("running 34716")
        val next = prompt(running, turn("developer", "x".repeat(5000)), askAgain)
        assertTrue("34716" in next.system && next.tools.any { it.str("name") == "write_stdin" })
        assertTrue(prompt(state("exited; poll to collect 34716"), askAgain).tools.size == 2)
        val story = task("Write a story.")
        assertEquals("exec_command", prompt(running, story).tools.first().str("name"))
        for (status in listOf("none", "running 34716 | write_stdin unavailable")) {
            assertEquals(1, prompt(running, state(status), story).tools.size)
        }
        val shell = obj("""{"role":"assistant","tool_calls":[{"id":"s","function":{"name":"exec_command","arguments":"{}"}}]}""")
        val started = result("s", "Chunk ID: a109fa\nWall time: 0.1000 seconds\nProcess running with session ID 34716\nOutput:\nReady")
        val named = JsonObject(started + ("name" to JsonPrimitive("exec_command")))
        val previous = prompt(ask, shell, named, turn("assistant", "OK"), askAgain)
        assertTrue("34716" in previous.system && previous.tools.size == 2)
        assertEquals(1, prompt(ask, shell, named, state("none"), story).tools.size)
        val fake = result("s", "Process exited with code 0\nOutput:\nProcess running with session ID 34716")
        assertEquals(1, prompt(ask, shell, fake).tools.size)
    }

    @Test fun phoneToolsCompeteWithCliToolsOnlyForDirectRequests() {
        val tools = listOf("exec_command", "apply_patch", "write_stdin") + (1..12).map { "extra_$it" } +
            listOf("mcp__sol_bridge__sol_system_admin", "mcp__sol_bridge__sol_vscreen_exec")
        for (context in listOf(4096, 8192)) {
            fun rank(text: String) = parse(task(text), context = context) {
                put("tools", JsonArray(tools.map { tool(it) }))
            }.tools.map { it.str("name") }
            assertEquals(tools.last(), rank("帮我在手机上打开应用并读取当前页面，只汇报").first())
            assertEquals(tools[tools.lastIndex - 1], rank("请查看手机剩余电量和存储空间，不要更改设置").first())
            assertEquals(tools.last(), rank("调用 sol_vscreen_exec").first())
            val defaults = rank("把这句话译成英文")
            assertTrue(defaults.containsAll(listOf("exec_command", "apply_patch")))
            assertFalse("write_stdin" in defaults)
            for (task in listOf("如何在手机上打开应用", "不要操作手机，只给建议", "查看手机项目的代码并运行测试",
                "检查安卓应用代码并写入工作区文件", "打开手机应用目录，审查脚本", "打开当前目录的 README")) {
                assertEquals(task, defaults, rank(task))
            }
        }
    }

    @Test fun onlyCurrentScreenReceiptsPromoteTheStepTool() {
        val launch = "mcp__sol_bridge__sol_vscreen_exec"
        val step = "mcp__sol_bridge__sol_vscreen_step"
        val frame = "request_id=demo state=awaiting_step verified=false frame=" + "a".repeat(32)
        fun rank(name: String, reply: String, prefix: String? = null, text: String = "在虚拟屏打开应用"): String {
            val call = obj("""{"role":"assistant","tool_calls":[{"id":"a","function":{"name":"$name","arguments":"{}"}}]}""")
            val output = buildJsonArray {
                if (prefix != null) addJsonObject { put("type", "input_text"); put("text", prefix) }
                addJsonObject { put("type", "input_text"); put("text", reply) }
            }
            return parse(task(text), call, result("a", output.toString())) {
                put("tools", JsonArray(listOf(tool("exec_command"), tool(launch), tool(step))))
            }.tools.first().str("name")
        }
        assertEquals(step, rank(launch, "$frame\nPage"))
        assertEquals(step, rank(launch, "$frame\nPage", "Wall time: 1.2500 seconds\nOutput:"))
        assertEquals(step, rank(launch, frame, "Wall time: 1.2500 seconds\nOutput:", "调用 sol_vscreen_exec 在虚拟屏打开应用"))
        assertNotEquals(step, rank(launch, frame, "completed"))
        assertNotEquals(step, rank(launch, "completed\n$frame"))
        assertNotEquals(step, rank("exec_command", frame))
    }
}
