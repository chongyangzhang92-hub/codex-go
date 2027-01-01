// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.bg.SkydiveCheckOrder
import ai.sol.next.canvas.MyDotWire
import ai.sol.next.core.net.SolProviderGateway
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SkydiveVoiceOrderTest {
    private val goal = "打开「书架 B」，逐项勾选全部23个蓝组条目，不要动其他项目。"
    private val order = checkNotNull(SkydiveCheckOrder.parse(goal))
    private fun action(app: String) = """{"type":"open_app","text":""" + JsonPrimitive(app) + "}"
    private val launch = action(order.app)
    private val complete = """{"action":$launch}"""

    @Test fun promptUsesTheCommittedUtteranceWithoutSupplyingAnAnswer() {
        for (original in listOf(goal, """In Book Shelf, uncheck the four checkboxes starting with "Green" one at a time.""")) {
            val current = checkNotNull(SkydiveCheckOrder.parse(original))
            val prompt = SkydiveVoiceOrder.prompt(original, current)
            assertTrue(prompt.contains(JsonPrimitive(original).toString()))
            assertEquals(prompt.indexOf(current.app), prompt.lastIndexOf(current.app))
            assertTrue(prompt.contains(current.count.toString()))
            assertTrue(prompt.contains(if (current.checked) "逐项勾选" else "逐项取消勾选"))
            assertTrue(SkydiveVoiceOrder.SYSTEM.contains("open_app"))
            assertTrue(SkydiveVoiceOrder.SYSTEM.contains("need_user"))
            assertFalse(SkydiveVoiceOrder.SYSTEM.contains(current.app))
            assertTrue(prompt.endsWith(JsonPrimitive(original).toString()))
            assertFalse(SkydiveVoiceOrder.accepts("""{"action":{"type":"need_user"}}""", current))
            val selected = action(current.app)
            val payload = """{"action":$selected}"""
            assertTrue(SkydiveVoiceOrder.accepts(payload, current))
            val decision = checkNotNull(SolUniversalSkydiveEngine.parseDecision(payload))
            assertEquals("open_app", decision.action.type)
            assertEquals(current.app, decision.action.text)
        }
    }

    @Test fun appAndGroupRemainIndependentAcrossSpokenForms() {
        for (utterance in listOf(
            "打开阅读架，把12个排队条目逐项取消勾选。",
            "在工单簿里，将两百四十个「南区」任务逐一取消勾选！",
            "Open My Catalog and check all 120 Blue Team items one by one.",
        )) {
            val request = checkNotNull(SkydiveCheckOrder.parse(utterance))
            val prompt = SkydiveVoiceOrder.prompt(utterance, request)
            val name = request.app
            assertEquals(prompt.indexOf(name), prompt.lastIndexOf(name))
            assertTrue(prompt.contains(JsonPrimitive(request.prefix).toString()))
            assertTrue(prompt.endsWith(JsonPrimitive(utterance).toString()))
            assertFalse(SkydiveVoiceOrder.accepts("""{"action":${action(request.prefix)}}""", request))
            assertFalse(SkydiveVoiceOrder.accepts("""{"action":{"type":"need_user"}}""", request))
            assertTrue(SkydiveVoiceOrder.accepts("""{"action":${action(name)}}""", request))
        }
    }

    @Test fun missingOrAmbiguousNamesAndAdditionalActionsNeverBecomeBatchRequests() {
        for (unsafe in listOf(
            "勾选全部12个文学条目。",
            "打开相册或图片库，逐项勾选14个近期项目。",
            "打开超市，逐个勾选8个蔬菜项目然后付款。",
            "打开素材，逐项勾选全部8个音轨并删除。",
            "打开打卡器，选中三个拍照选项，再授权麦克风。",
            "打开读书单，逐个勾选10个黄组记录，发消息给小明。",
            "打开试题，逐一勾选全部十个答题项后提交。",
            "Open One or Two and check all 32 white items one by one.",
            "Open Photos, select 4 Blue items individually and send them to Bob.",
        )) {
            assertNull(unsafe, SkydiveCheckOrder.parse(unsafe))
        }
    }

    @Test fun changedOrdersAndUncommittedExtraInstructionsCannotBePrompted() {
        for (stale in listOf(
            order.copy(app = "书架 A"), order.copy(prefix = "紫组"),
            order.copy(count = order.count + 1), order.copy(checked = !order.checked),
        )) {
            assertFails { SkydiveVoiceOrder.prompt(goal, stale) }
        }
        assertFails { SkydiveVoiceOrder.prompt(goal + "然后再打开相册", order) }
    }

    @Test fun requiresExactFullNameAndStringTypes() {
        assertTrue(SkydiveVoiceOrder.accepts(""" { "action": {"text":"\u4e66架 B", "type":"open_app"} } """, order))
        for (target in listOf("", "书架", "书架 b", "书架  B", "书架 B ", "书架 B\u200B", "书架 B 或 书架 A")) {
            val selected = action(target)
            assertFalse(SkydiveVoiceOrder.accepts("""{"action":$selected}""", order))
        }
        for (value in listOf("true", "42", "null", "[]", "{}", """["书架 B"]""")) {
            assertFalse(SkydiveVoiceOrder.accepts("""{"action":{"type":"open_app","text":$value}}""", order))
        }
    }

    @Test fun rejectsDuplicatesAliasesAndExtraActionsAnywhereInTheReply() {
        val actionFields = launch.dropLast(1)
        for (payload in listOf(
            """{"action":{"type":"need_user"}}""",
            """{"action":{"type":"done"}}""",
            """{"action":{"type":"open_app","target":"书架 B"}}""",
            """{"action":{"type":"open_url","text":"书架 B"}}""",
            """{"action":{"type":"click"},"action":$launch}""",
            """{"\u0061ction":{"type":"click"},"action":$launch}""",
            """{"action":{"type":"click","t\u0079pe":"open_app","text":"书架 B"}}""",
            """{"action":{"text":"其他","text":"书架 B","type":"open_app"}}""",
            """{"action":$actionFields,"submit":true}}""",
            """{"action":$actionFields,"x":32,"y":90}}""",
            """{"action":$launch,"steps":[$launch]}""",
            """{"steps":[$launch,{"type":"click","element":1}]}""",
            """{"action":$launch,"ink":{"kind":"clear"}}""",
            """{"action":$launch,"say":"已经完成"}""",
            """{"action":$launch,"other":null}""",
            """{"action":[$launch]}""",
            launch, "[$complete]", "OK $complete", "$complete extra", complete + complete,
        )) assertFalse(payload, SkydiveVoiceOrder.accepts(payload, order))
    }

    @Test fun partialDocumentsAndTrailingStreamActionsAreNeverApproved() {
        for (end in complete.indices) assertFalse(SkydiveVoiceOrder.accepts(complete.take(end), order))
        fun stream(vararg parts: String): Buffer = Buffer().apply {
            for (part in parts) {
                val delta = JsonPrimitive(part)
                writeUtf8("""data: {"type":"response.output_text.delta","delta":$delta}""" + "\n\n")
            }
        }
        fun read(buffer: Buffer) = MyDotWire.read(buffer, SolProviderGateway.PROTO_OPENAI_RESPONSES)
        fun finished(vararg parts: String): String {
            val text = JsonPrimitive(parts.joinToString(""))
            return read(stream(*parts).writeUtf8(
                """data: {"type":"response.completed","response":{"status":"completed","output_text":$text}}""" + "\n\n"
            ))
        }
        // Even a fully formed object in one delta is provisional until a terminal event.
        assertTrue(runCatching { read(stream(complete)) }.isFailure)
        assertFalse(SkydiveVoiceOrder.accepts(finished(complete, """{"action":{"type":"home"}}"""), order))
        assertTrue(SkydiveVoiceOrder.accepts(finished(complete.take(7), complete.drop(7)), order))
    }

    private fun assertFails(block: () -> Unit) {
        assertTrue(runCatching(block).exceptionOrNull() is IllegalArgumentException)
    }
}
