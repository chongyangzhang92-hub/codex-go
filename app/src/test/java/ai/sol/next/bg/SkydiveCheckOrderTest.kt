// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SkydiveCheckOrderTest {
    private fun expect(text: String, app: String, prefix: String, count: Int, checked: Boolean = true, ordered: Boolean = false) {
        assertEquals(text, SkydiveCheckOrder(app, prefix, count, checked, ordered), SkydiveCheckOrder.parse(text))
    }

    private fun reject(vararg requests: String) {
        for (text in requests) assertNull(text, SkydiveCheckOrder.parse(text))
    }

    @Test fun spokenRequestsCanPutTheActionFirstOrLast() {
        expect("打开盘点清单，逐项勾选全部360个蓝组项目，不要动其他项目。", "盘点清单", "蓝组", 360)
        expect("打开离线分拣，把三百六十个待归档卡片逐个勾选。", "离线分拣", "待归档", 360)
        expect("请帮我在手机虚拟屏上打开收件箱逐个勾选三百零九个紫色条目不要动其它项目", "收件箱", "紫色", 309)
        expect("在工单簿里，将两百四十个「南区」任务逐一取消勾选！", "工单簿", "南区", 240, false)
        expect("在工单簿里把十一个南区任务逐项选中", "工单簿", "南区", 11)
        expect("打开「仓库 B」，只逐项勾选所有 23 个名称以“到货”开头的复选框。", "仓库 B", "到货", 23)
        expect("请打开工具箱。依次取消选中一百一十个前缀为甲组的选项。", "工具箱", "甲组", 110, checked = false, ordered = true)
    }

    @Test fun englishOrdersPreserveLiteralLabels() {
        expect("Open My Catalog and check all 120 Blue Team items one by one.", "My Catalog", "Blue Team", 120)
        expect("In Warehouse, uncheck the four checkboxes starting with 'Green' one at a time.", "Warehouse", "Green", 4, false)
        expect("Please open My Tray, individually select three hundred and sixty Pending cards.", "My Tray", "Pending", 360)
        expect("Open My Tray, deselect twenty-one rows with the prefix \"Block A\" separately, leave other rows alone.",
            "My Tray", "Block A", 21, false)
        expect("On the virtual screen, open Work List, tick five hundred Project-X tasks one by one.", "Work List", "Project-X", 500)
    }

    @Test fun explicitTotalOrSpacedSpeechCannotChangeTheSelector() {
        expect("打开收件箱，逐个勾选所有待处理卡片，一共一百零一个，其他项目不要动。", "收件箱", "待处理", 101)
        expect("请帮我打开货架， 把 ３６０ 个 甲组 项目 逐个 勾选 ，其余保持不变。", "货架", "甲组", 360)
        expect("打开仓储，逐一勾选全部绿色项目，共 12 个。", "仓储", "绿色", 12)
        expect("Open Pick List, check １２ Green items one at a time.", "Pick List", "Green", 12)
        reject("打开仓储，逐一勾选全部2个绿色项目，共3个。", "打开货架，勾选所有绿色项目，总数12个",
            "打开货架，逐一勾选全部绿色项目，一共约12个", "打开货架，逐个勾选12个三个棕色项目",
            "Open Pick List, check 12 three Green items individually.", "Open Pick List, check 3 Green items one at a time and delete them.")
    }

    @Test fun exactCountsOnly() {
        for ((number, value) in mapOf("1" to 1, "十" to 10, "十二" to 12, "五十" to 50, "九十九" to 99,
            "一百" to 100, "两百零二" to 202, "三六零" to 360, "四百九十九" to 499, "五百" to 500, "500" to 500,
            "501" to 501, "五百零一" to 501, "七〇二" to 702, "八百一十三" to 813, "九百九十九" to 999)) {
            expect("打开配件单，逐个勾选${number}个入库项目", "配件单", "入库", value)
        }
        for (n in listOf("", "全部", "0", "零", "1000", "一千零一", "千", "九百九", "九百多", "001", "零三", "两三", "三百六",
            "三百多", "一百十", "十十", "二百零", "二百零十", "十几", "一到二", "1-2", "1.2", "约3", "3或4")) {
            reject("打开配件单，逐项选中${n}个入库项目")
        }
        expect("Open Warehouse, check five hundred and one Blue items one by one.", "Warehouse", "Blue", 501)
        expect("Open Warehouse, check nine hundred and ninety-nine Blue items one by one.", "Warehouse", "Blue", 999)
        reject("Open Warehouse, check all Blue items one by one.", "Open Warehouse, check one thousand Blue items one by one.",
            "Open Warehouse, check about two Blue items one by one.", "Open Warehouse, check two or three Blue items one by one.")
    }

    @Test fun allBoundedDecimalCountsAndAllBareNouns() {
        for (count in 1..999) {
            expect("打开货架，逐个勾选${count}个绿组项目", "货架", "绿组", count)
            expect("Open Depot, uncheck $count New cards one by one.", "Depot", "New", count, false)
        }
        for (noun in listOf("复选框", "勾选框", "可勾选项", "选项", "条目", "项目", "卡片", "记录", "任务", "格子", "方框", "项")) {
            reject("打开货架，逐个勾选3个$noun", "打开货架，逐项勾选所有${noun}，共五个")
        }
    }

    @Test fun everyClauseMustBelongToOneBoundedOrder() {
        assertNull(SkydiveCheckOrder.parse(null))
        reject("", "逐项勾选两个蓝组项目", "打开目录，勾选两个蓝组项目", "打开目录，逐项选中两个项目",
            "打开目录，逐项勾选三个蓝组", "打开目录，逐项勾选前两个蓝组项目",
            "打开目录，逐项勾选2个蓝组或绿组项目", "打开目录，逐项勾选2个蓝组和绿组项目",
            "打开目录，逐项勾选2个「蓝组”项目", "打开目录，逐个勾选2个其他项目",
            "打开目录和相册，逐项勾选两个蓝组项目", "打开目录，逐项勾选2个蓝组项目和3个紫组项目",
            "打开目录，逐项勾选2个蓝组项目，不要动蓝组项目", "打开目录，别逐项勾选2个蓝组项目",
            "请解释如何打开目录，逐项勾选两个蓝组项目", "打开目录，逐项勾选两个蓝组项目？",
            "打开目录，逐项勾选两个蓝组项目\n", "打开目录，逐项勾选两个蓝\u200B组项目",
            "打开目录，逐项勾选两个蓝组项目" + " ".repeat(384),
            "Open Boxes, check 3 Green cards", "Open Boxes, check 3 items one by one.",
            "Open Boxes, check all 3 Green or Yellow cards one by one.",
            "Open Boxes, check 3 Blue cards one by one and 2 Green cards one by one.")
    }

    @Test fun dangerousLabelsAndAdditionalCommandsAreNeverAnOrder() {
        for (unsafe in listOf("设置", "系统权限", "自动续费", "免密支付", "同意条款", "允许定位", "账号", "购买", "批量删除",
            "勾选并提交", "发送消息", "发 送", "打款", "权限开关", "切换账号", "更改密码", "授权登录", "转账", "订阅")) {
            reject("打开$unsafe，逐个勾选十个星标项目", "打开收集册，逐个勾选十个「$unsafe」项目")
        }
        reject("打开收集册，逐个勾选十个星标项目并提交", "打开收集册，逐个勾选十个星标项目，然后发送消息。",
            "打开收集册，逐个勾选十个星标项目，不要动其他项目，付款", "打开收集册，先修改再逐个勾选十个星标项目",
            "Open Settings, check 2 Bluetooth options one by one.",
            "Open Settings, check 2 Bluetooth checkboxes one by one.",
            "Open Boxes, check 2 'allow access' checkboxes one by one.",
            "Open Boxes, check 2 S e n d items one by one.",
            "Open Boxes, check 2 Blue items one by one, then pay.")
    }

    @Test fun onlyOneExactInstalledLauncherLabelMayMatch() {
        val order = requireNotNull(SkydiveCheckOrder.parse("Open Boxes, check 12 Green items one by one."))
        val app = "example.box" to "Boxes"
        assertEquals(app, order.installedTarget(listOf(app, "example.other" to "Boxes Plus")))
        assertNull(order.installedTarget(listOf("example.other" to "Boxes Plus")))
        assertNull(order.installedTarget(listOf(app, "example.duplicate" to "BOXES")))
        assertNull(order.installedTarget(listOf("Boxes" to "Unrelated")))
        assertNull(order.installedTarget(listOf(" " to "Boxes")))
        assertNull(order.installedTarget(listOf("example.settings" to "Boxes")))
    }
}
