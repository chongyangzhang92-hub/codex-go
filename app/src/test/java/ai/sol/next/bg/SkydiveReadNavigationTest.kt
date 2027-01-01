// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveReadNavigationTest {
    private val timer = "在手机上打开时钟，切换到秒表，告诉我读数。只查看，不启动计时。"
    private val power = "在手机上打开设置，点进电池详情页，告诉我电量百分比和里面有哪些选项。只查看，不改设置。"
    private fun parse(text: String) = requireNotNull(SkydiveReadNavigation.parse(text))
    private fun node(id: Int, label: String, x: Int, y: Int, width: Int, height: Int, button: Boolean = false) =
        UiItem(id, if (button) "btn" else "txt", label, "", "",
            if (button) "android.view.View" else "android.widget.TextView",
            x-width, y-height, x+width, y+height, x, y, x-width, y-height, x+width, y+height,
            button, false, false, false, false, false, false, false)
    private fun screen(vararg nodes: UiItem) = ScreenRead(3, "sample", 1000, 1000,
        nodes.toList(), false, sparse = false, formattedTree = "")

    @Test fun originalSingleReadOnlyRequestAndUniqueLauncherRequired() {
        assertEquals("时钟", parse(timer).app)
        assertEquals("设置", parse(power).app)
        assertEquals("设置", parse("在手机上打开设置，查看电池页面，告诉我当前电量百分比。只查看，不改设置。").app)
        assertEquals("值班表", parse("在虚拟屏上打开值班表，切换到周视图，告诉我今天值班的是谁。只查看。").app)
        assertEquals("My Tools", parse("Open My Tools, switch to the Stopwatch tab, tell me the reading. View only.").app)
        assertEquals("a", parse(timer).installedTarget(listOf("a" to "时钟", "b" to "时钟工具"))?.first)
        assertEquals("a", parse(timer).installedTarget(listOf("a" to "Clock", "b" to "Alarm Clock"))?.first)
        assertEquals("s", parse(power).installedTarget(listOf("s" to "Settings", "t" to "Quick Settings"))?.first)
        assertNull(parse(timer).installedTarget(listOf("a" to "Clock", "b" to "时钟")))
        assertNull(parse(power).installedTarget(listOf("s" to "Settings", "t" to "SETTINGS")))
        assertEquals("tools.settings", parse(power.replace("打开设置", "打开tools.settings"))
            .installedTarget(listOf("tools.settings" to "自定义", "t" to "Settings"))?.first)
        assertNull(parse(timer).installedTarget(listOf("a" to "时钟", "b" to "时钟")))
        assertNull(parse(timer).installedTarget(listOf("a" to "时钟工具")))
        for (text in listOf("请解释$timer", timer.replace("只查看，", ""), timer.replace("不启动", "并启动"),
            timer + "然后打开笔记", timer.replace("秒表", "秒表并开始"), power.replace("电池详情页", "删除"),
            power.replace("设置，", "设置或时钟，"), "Open Tools, switch to Timer, click start. View only.")) {
            assertNull(text, SkydiveReadNavigation.parse(text))
        }
    }

    @Test fun duplicatePassiveTabCaptionIsNotAnotherClickableTarget() {
        val original = node(1, "Alarm", 120, 40, 80, 20)
        val parent = node(2, "Stopwatch", 700, 950, 90, 47, true)
        val child = node(3, "Stopwatch", 700, 975, 72, 15)
        val nav = parse(timer)
        val page = screen(original, parent, child)
        assertEquals(parent, nav.target(page))
        assertFalse(nav.arrived(page))
        assertNull(nav.target(screen(original, parent, child.copy(leftPx = 100))))
        assertNull(nav.target(screen(original, parent, child.copy(clickable = true))))
        assertNull(nav.target(screen(original, parent, child, node(4,"秒表",250,400,100,20,true))))
        assertNull(nav.target(page.copy(hasWebView = true)))
        assertNull(nav.target(page.copy(translatedRoot = true)))
        assertNull(nav.target(page.copy(hasCanvasSurface = true)))
        for (changed in listOf(parent.copy(checkable = true), parent.copy(selected = true),
            parent.copy(editable = true), parent.copy(enabled = false),
            parent.copy(role = "ocr"), parent.copy(isPassword = true), parent.copy(resId = "start_timer"))) {
            assertNull(nav.target(screen(original, changed, child)))
        }
        val active = screen(original.copy(label = "Stopwatch"), parent.copy(role = "txt", clickable = false),
            child, node(4, "00:00",500,450,120,60))
        assertTrue(nav.arrived(active))
        assertNull(nav.target(active))
        assertFalse(nav.arrived(screen(original.copy(label = "Stopwatch"), parent, child)))
    }

    @Test fun declaredLanguageDoesNotDependOnTheAppOrScreenCoordinates() {
        val nav = parse("Open Tools, view Battery, read only.")
        val wrapper = node(1, "", 400, 500, 370, 50, true).copy(className = "android.widget.LinearLayout")
        val label = node(2, "电池", 200, 480, 100, 12)
        val value = node(3, "100%", 200, 520, 100, 12)
        val raw = screen(wrapper, label, value)
        assertEquals(wrapper.copy(label = "电池"), nav.target(raw))
        assertEquals("Battery · 100%", parse(power).target(screen(wrapper.copy(label = "Battery · 100%")))?.label)
        assertNull(nav.target(screen(wrapper, label, value.copy(label = "确认"))))
        assertNull(nav.target(screen(wrapper, label, value, node(4,"",620,500,50,28,true).copy(checkable = true))))
        assertNull(nav.target(screen(wrapper.copy(label = "电池优化"))))
        assertFalse(nav.arrived(raw))
        assertFalse(nav.arrived(screen(node(5, "电池", 250, 430, 100, 20), value)))
        assertTrue(nav.arrived(screen(node(5, "电池", 250, 160, 100, 20), value)))
    }

    @Test fun normalAppRequestsNeedNoModeOrSpecialSuffix() {
        for (text in listOf("打开时钟切到秒表", "打开时钟的秒表", "帮我打开时钟，切换到秒表，告诉我读数"))
            assertEquals(text, "时钟", parse(text).app)
        assertEquals("设置",parse("打开设置里的存储空间").app)
        assertEquals("My Tasks",parse("Open My Tasks, go to overview").app)
        for (text in listOf("说一下怎么打开时钟的秒表", "打开时钟的秒表并开始", "打开设置，查看电池，然后修改设置",
            "打开另一个App付款", "打开时钟，切到秒表，告诉我读数并把消息发出去"))
            assertNull(text, SkydiveReadNavigation.parse(text))
    }

    @Test fun spokenObservationAndAnExplicitLimitStillNeedAnObservedAnswer() {
        for ((app, request) in listOf(
            "时钟" to "帮我在虚拟屏打开时钟，找到秒表，看看现在显示的时间，别启动它。",
            "工具箱" to "请帮我在手机虚拟屏上打开工具箱，找到统计页面，读出当前显示的读数，请勿修改它。",
            "独立面板" to "在虚拟屏打开独立面板找到概览，别编辑它，告诉我当前的版本号。",
            "资料库" to "打开资料库，找到历史记录，看一下现在的日期，禁止操作。",
            "My Tools" to "Open My Tools, find the overview page, read the version, do not edit it.",
            "播放器" to "在手机上打开播放器，切换到收藏，告诉我有几首。只查看，不播放音乐。",
        )) {
            val nav = parse(request)
            assertEquals(request, app, nav.app)
            assertFalse(request, nav.launchOnly)
            assertNull(request, nav.receipt)
            assertNull(request, nav.installedTarget(listOf("one" to app, "two" to app)))
        }
    }

    @Test fun spokenLocationAndSingleLimitKeepNativePageProof() {
        for ((request, name) in listOf(
            "打开手机上的时钟，切换到秒表页面，不要启动计时。" to "时钟",
            "打开手机上的时钟，切换到闹钟页面不修改。" to "时钟",
            "打开手机上的工具箱切到统计页面别修改它。" to "工具箱",
            "打开手机上的设置切换到电池页面，不做修改。" to "设置",
            "请帮我打开这台手机里的工具箱，切换到历史记录，别编辑它。" to "工具箱",
            "打开虚拟屏上的设置，点进电池详情页，不改设置。" to "设置",
            "打开手机虚拟屏上的播放器，切到收藏，不播放音乐。" to "播放器",
            "帮我打开个计时器，不开始计时。" to "时钟",
        )) {
            val nav = parse(request)
            assertEquals(request, name, nav.app)
            assertFalse(nav.launchOnly)
            assertNotNull(nav.receipt)
            assertNull(nav.installedTarget(listOf("one" to name, "two" to name)))
        }
        assertNull(parse("打开手机上的工具箱，查看统计，不改设置。").receipt)
        assertEquals("手机银行", parse("在手机上打开手机银行").app)
        assertEquals("阅读助手", parse("打开手机里的阅读助手").app)
        for (request in listOf(
            "请介绍打开手机上的时钟，切到计时器，不启动计时。",
            "打开手机上的时钟，切换到秒表页面，启动计时。",
            "打开手机里的设置，切换到显示，不改设置然后打开蓝牙。",
            "打开手机上的时钟，切换到秒表，不操作。",
            "打开手机上的时钟，切换到秒表不操作。",
            "打开手机里的工具箱切到概览页面别修改它然后发给张三。",
            "打开手机上的设置，切换到电池页面不要修改蓝牙。",
            "打开手机上的浏览器，切到历史记录，别编辑它，删除第一项。",
            "打开计时器，不重置，开始。",
        )) assertNull(request, SkydiveReadNavigation.parse(request))
    }

    @Test fun anObservationNeverAbsorbsAnotherActionInAnyClause() {
        val first = "在虚拟屏打开工具箱"
        val page = "找到概览"
        val read = "看看现在显示的时间"
        val limit = "别启动它"
        for (action in listOf("发消息", "发一条短信", "发送邮件", "发给同事", "发 消 息", "付款",
            "转账", "下单", "支付", "编辑", "修改", "删除", "保存", "上传", "点击确认", "新增",
            "录入", "登录", "授权", "打电话", "send", "ＰＡＹ", "edit")) {
            for (text in listOf(
                "$first$action，$page，$read，$limit",
                "$first，$page$action，$read，$limit",
                "$first，$page，$read$action，$limit",
                "$first，$page，$read，$limit$action",
                "$first，$page，$read，$limit，$action",
                "$first，$page，告诉我${action}的是谁，只查看",
                "在手机上打开工具箱$action",
            )) assertNull(text, SkydiveReadNavigation.parse(text))
        }
        for (text in listOf(
            "$first，$page，$limit", "$first，$page，$read，开始", "$first，$page，$read，不能不启动它",
            "$first，$page，$read，$limit，别修改它", "$first，找到新建，$read，$limit",
            "解释如何$first，$page，$read，$limit", "$first，$page，$read，$limit\n另发消息",
            "Open Tools, find overview, tell me the time and send a message, view only.",
        )) assertNull(text, SkydiveReadNavigation.parse(text))
    }

    @Test fun naturalFindStillRequiresOneSafeNativeControl() {
        val nav = parse("请在虚拟屏打开资料库，找到历史记录，读取当前显示的日期，别编辑它")
        val target = node(1, "历史记录", 470, 410, 210, 35, true)
        assertEquals(target, nav.target(screen(target)))
        assertNull(nav.target(screen(target, target.copy(id = 2))))
        assertNull(nav.target(screen(target.copy(checkable = true))))
        assertNull(nav.target(screen(target.copy(label = "历史记录并发送"))))
        assertNull(nav.target(screen(target.copy(resId = "share_history"))))
        assertNull(nav.target(screen(target.copy(resId = "edit_history"))))
    }

    @Test fun directLaunchAndShortcutsStopBeforeAnySecondaryAction() {
        val shortcut = parse("打开个秒表")
        assertEquals("时钟", shortcut.app)
        assertEquals("已打开秒表。", shortcut.receipt)
        assertFalse(shortcut.launchOnly)
        assertNull(shortcut.installedTarget(listOf("clock" to "Clock", "other" to "秒表")))
        assertEquals("clock", shortcut.installedTarget(listOf("clock" to "Clock"))?.first)
        assertEquals("设置", parse("打开存储空间").app)
        val launch = parse("帮我在手机上打开阅读助手")
        assertTrue(launch.launchOnly)
        assertEquals("已打开阅读助手。", launch.receipt)
        assertNull(launch.installedTarget(listOf("1" to "阅读助手", "2" to "阅读助手")))
        assertNull(launch.installedTarget(listOf("1" to "阅读助手极速版")))
        assertNull(parse(timer).receipt)
        assertNull(parse(power).receipt)
        for (input in listOf("打开个秒表开始计时", "打开个秒表，启动", "在手机上打开支付宝付款",
            "在手机上打开设置然后授权", "打开README.md", "在手机上打开阅读助手并删除"))
            assertNull(input, SkydiveReadNavigation.parse(input))
    }
}
