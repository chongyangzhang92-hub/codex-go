// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.bg.SkydiveReadNavigation
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveVoiceNavigationTest {
    private val goal = "请帮我打开这台手机里的工具箱，切换到历史记录，别编辑它。"
    private val navigation = checkNotNull(SkydiveReadNavigation.parse(goal))
    private val fields = """"type":"open_app","text":"工具箱","page":"历史记录""""
    private val complete = """{"action":{$fields}}"""

    @Test fun modelGetsOnlyTheUtteranceAndMustIndependentlyChooseTheHost() {
        val request = "打开个秒表。"
        val shortcut = checkNotNull(SkydiveReadNavigation.parse(request))
        val prompt = SkydiveVoiceNavigation.prompt(request)
        assertTrue(prompt.endsWith(JsonPrimitive(request).toString()))
        assertFalse(prompt.contains(shortcut.app))
        assertFalse(SkydiveVoiceNavigation.SYSTEM.contains(shortcut.app))
        assertTrue(SkydiveVoiceNavigation.SYSTEM.contains("need_user"))
        assertTrue(SkydiveVoiceNavigation.accepts(
            """{"action":{"type":"open_app","text":"时钟","page":"秒表"}}""", shortcut))
        assertFalse(SkydiveVoiceNavigation.accepts(
            """{"action":{"type":"open_app","text":"秒表"}}""", shortcut))
        assertFalse(SkydiveVoiceNavigation.accepts(
            """{"action":{"type":"open_app","text":"时钟","page":"计时器"}}""", shortcut))
        // Independent agreement alone is insufficient in the presence of a competing launcher.
        assertNull(shortcut.installedTarget(listOf("host" to "时钟", "other" to "秒表")))
    }

    @Test fun launchOnlyRequiresExactlyTheOriginalApplicationAndNoPage() {
        val launch = checkNotNull(SkydiveReadNavigation.parse("在手机上打开阅读助手 B"))
        assertTrue(launch.launchOnly)
        val reply = """{"action":{"type":"open_app","text":"阅读助手 B"}}"""
        assertTrue(SkydiveVoiceNavigation.accepts(reply, launch))
        for (app in listOf("阅读助手", "阅读助手 b", "阅读助手  B", "阅读助手 B ", "阅读助手 B\u200B")) {
            assertFalse(SkydiveVoiceNavigation.accepts(reply.replace("阅读助手 B", app), launch))
        }
        for (page in listOf("null", "false", "\"\"", "\"首页\"")) {
            assertFalse(SkydiveVoiceNavigation.accepts(
                """{"action":{"type":"open_app","text":"阅读助手 B","page":$page}}""", launch))
        }
    }

    @Test fun requiresTheFullRequestedPageAndAllowsOnlyItsKnownAliases() {
        val prompt = SkydiveVoiceNavigation.prompt(goal)
        assertTrue(prompt.endsWith(JsonPrimitive(goal).toString()))
        assertEquals(prompt.indexOf(navigation.app), prompt.lastIndexOf(navigation.app))
        assertTrue(SkydiveVoiceNavigation.accepts(complete, navigation))
        assertTrue(SkydiveVoiceNavigation.accepts(
            """ { "action": { "page":"History","text":"\u5de5具箱","type":"open_app" } } """, navigation))
        for (label in listOf("", "历史", "历史记录 ", "历史记录\n", "历史记录并删除", "历史记录\u200B", "收藏")) {
            val value = JsonPrimitive(label)
            assertFalse(SkydiveVoiceNavigation.accepts(complete.replace("\"历史记录\"", value.toString()), navigation))
        }
        for (value in listOf("null", "true", "1", "[]", "{}", """["历史记录"]""")) {
            assertFalse(SkydiveVoiceNavigation.accepts(complete.replace("\"历史记录\"", value), navigation))
            assertFalse(SkydiveVoiceNavigation.accepts(complete.replace("\"工具箱\"", value), navigation))
        }
        assertFalse(SkydiveVoiceNavigation.accepts(complete.replace("工具箱", "资料库"), navigation))
        assertFalse(SkydiveVoiceNavigation.accepts(
            """{"action":{"type":"open_app","text":"工具箱"}}""", navigation))
    }

    @Test fun observationsAndAdditionalActionsCannotBecomeNavigationReceipts() {
        val observation = "帮我打开时钟，切换到秒表，告诉我读数"
        val read = checkNotNull(SkydiveReadNavigation.parse(observation))
        assertNull(read.receipt)
        assertFalse(SkydiveVoiceNavigation.accepts(
            """{"action":{"type":"open_app","text":"时钟","page":"秒表"}}""", read))
        for (request in listOf(observation, "打开个秒表，启动", "在手机上打开阅读助手并删除", goal + "再把消息发出去")) {
            assertTrue(runCatching { SkydiveVoiceNavigation.prompt(request) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun rejectsPartialExtraDuplicateAndNonActionOutput() {
        for (end in complete.indices) assertFalse(SkydiveVoiceNavigation.accepts(complete.take(end), navigation))
        for (payload in listOf(
            """{"action":{"type":"need_user"}}""",
            """{"action":{"type":"click","text":"工具箱","page":"历史记录"}}""",
            """{"action":{"type":"home"},"\u0061ction":{$fields}}""",
            """{"action":{"text":"其他",$fields}}""",
            """{"action":{"p\u0061ge":"收藏",$fields}}""",
            """{"action":{"type":"click",$fields}}""",
            """{"action":{$fields,"submit":true}}""",
            """{"action":{$fields,"x":10,"y":20}}""",
            """{"action":{$fields},"steps":[{"type":"click"}]}""",
            """{"action":{$fields},"say":"已经打开"}""",
            """{"action":[{$fields}]}""",
            "[$complete]", "OK $complete", "$complete extra", complete + complete, " ".repeat(12_000) + complete,
        )) assertFalse(payload, SkydiveVoiceNavigation.accepts(payload, navigation))
    }
}
