// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.skydive.SkydiveQuestion.GENERAL
import ai.sol.next.skydive.SkydiveQuestion.SCREEN
import org.junit.Assert.*
import org.junit.Test

class SkydiveQuestionTest {
    private val prior = SkydiveQuestion.Exchange("过去的问题", "过去的答案")

    @Test fun independentFactsDoNotRequirePunctuationOrAnEmptyDesktop() {
        for (q in listOf("给我讲个笑话", "请用一句话介绍自己", "帮我算一下三加五", "海拔最高的山在哪里请说名字", "行星和恒星有什么区别。", "夏天为啥热", "冬至是哪天", "等于几", "为什么打开应用会很慢",
            "光速是多少", "Who wrote Hamlet?",
            "where is the equator", "What is 3 plus 4?", "12 加 9 等于几？")) {
            assertEquals(q, GENERAL, SkydiveQuestion.route(q))
        }
    }

    @Test fun explanationsAboutAnActionDoNotPerformIt() {
        for (q in listOf("教我怎么打开浏览器", "如何关闭蓝牙", "只回答，点击之后会怎样", "How do I open a tab?",
            "不要操作手机，解释一下上滑的作用", "只解释怎么发送，不要执行")) {
            assertEquals(q, GENERAL, SkydiveQuestion.route(q))
        }
    }

    @Test fun screenQuestionsCanExplainAndPointWithoutInput() {
        for (q in listOf("这个按钮有什么用", "当前页面是什么", "屏幕上写了什么", "页面上这个错误码是什么意思",
            "帮我看看这个按钮是干什么的", "我的手机还有多少电", "屏幕上有什么", "这个选项在哪里", "这个按钮为什么不能点击", "这里怎么关闭提示", "看看这个页面有什么", "What does this button do?", "where is the icon on the screen?")) {
            assertEquals(q, SCREEN, SkydiveQuestion.route(q))
        }
    }

    @Test fun aQuestionMarkDoesNotSwallowExplicitCommands() {
        for (s in listOf("能不能帮我打开计算器？", "请打开时钟，切换到秒表，不要启动计时",
            "打开通讯录，给小李发送去哪儿吃饭？", "帮我输入今天星期几", "打开设置查看电池还剩多少",
            "往上滑一下", "关闭这个弹窗", "请帮我在浏览器搜一下哪里可以买花", "用微信给小李发消息说今天见面吗", "帮我写代码完成这项任务", "帮我写个网页", "查找叫小王的联系人", "点击第三个按钮",
            "搜索明天会不会下雨", "打开清单，逐项勾选所有橙组项目", "Can you open the camera?",
            "Please search for what is new", "能不能打开照相机", "帮我找一下这个人是谁", "检查我的电量", "Swipe up", "返回", "继续")) {
            assertNull(s, SkydiveQuestion.route(s, prior))
        }
    }

    @Test fun aReadOnlyAnswerNeverParsesActionsOrHandOffs() {
        for (type in listOf("click", "codex_handoff", "open_url", "open_app", "type_text", "send", "done")) {
            for (question in SkydiveQuestion.entries) {
                assertNull(question.decode("""{"action":{"type":"$type"},"say":"已完成"}"""))
                assertNull(question.decode("""{"say":"答复","steps":[{"type":"$type"}]}"""))
            }
        }
    }

    @Test fun rejectsMalformedDuplicateAndTruncatedEnvelopes() {
        for (s in listOf("", "42", """{"say":true}""", """{"say":null}""", """{"say":""}""",
            """{"say":"one","s\u0061y":"two"}""", """{"say":"one"}{"say":"two"}""",
            """{"say":"one","action":""", """{"say":"<think>private</think>"}""",
            """{"say":"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"}""")) {
            assertNull(s.take(100), GENERAL.decode(s))
        }
    }

    @Test fun onlyTheScreenRouteCanRequestHighlights() {
        val payload = """{"say":"请看左上角","ink":{"kind":"circle","element":3}}"""
        assertNull(GENERAL.decode(payload))
        assertEquals(3, SCREEN.decode(payload)?.ink?.elementId)
        assertNull(SCREEN.decode("""{"say":"答复","ink":{"kind":"click","element":2}}""")?.ink)
        assertEquals("答复", GENERAL.decode("""{"say":"<think>不用朗读</think>答复"}""")?.text)
    }

    @Test fun unrelatedQuestionOmitsAllHistoryAndScreenData() {
        val current = "今年有多少天"
        val prompt = GENERAL.prompt(current, prior, "旧画面")
        assertTrue(prompt.contains(current))
        assertFalse(prompt.contains("旧画面"))
        assertFalse(prompt.contains("过去"))
        val visible = SCREEN.prompt("这是什么", prior, "新画面")
        assertTrue(visible.contains("新画面"))
        assertFalse(visible.contains("过去"))
    }

    @Test fun anExplicitFollowUpCanReferenceThePrecedingQuestionOnly() {
        assertEquals(GENERAL, SkydiveQuestion.route("那明年呢", prior))
        assertTrue(GENERAL.prompt("那明年呢", prior).contains(prior.answer))
        assertNull(SkydiveQuestion.route("那打开应用看看", prior))
    }
}
