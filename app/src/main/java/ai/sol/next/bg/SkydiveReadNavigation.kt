// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem

/** A literal user-requested page, never a second action inferred from the UI.
 * A matching tab or list entry is a candidate only. The caller verifies the
 * display lease, window, fresh native tree and the resulting page separately. */
internal class SkydiveReadNavigation private constructor(
    val app: String,
    private val labels: Set<String>,
    val receipt: String? = null,
    private val implied: Boolean = false,
) {
    val launchOnly get() = labels.isEmpty()
    fun matchesPageLabel(label: String): Boolean = !launchOnly && matches(label)

    fun installedTarget(installed: List<Pair<String, String>>): Pair<String, String>? {
        // An explicit package is exact. For launcher names, a localized
        // collision is ambiguous even when one of them uses the user's locale.
        val names = launchNames.singleOrNull { app.lowercase() in it } ?: setOf(app.lowercase())
        // No default host if the short feature name could denote a standalone app.
        if (implied && installed.any { (_, label) -> matches(label) }) return null
        return installed.singleOrNull { (pkg, label) ->
            pkg.isNotBlank() && (pkg == app || label.trim().lowercase() in names)
        }
    }

    private fun matches(text: String) = text.trim().lowercase() in labels

    private fun valid(read: ScreenRead): Boolean =
        read.displayId > 0 && read.pkg.isNotBlank() && !read.hasCanvasSurface && !read.hasWebView &&
            !read.translatedRoot && read.items.isNotEmpty() && read.items.none {
                it.isPassword || it.isWebView || it.role == "ocr" || it.visual != null || it.editable && it.focused
            } && !SkydiveFeedback.offsetControls(read.items) && !SkydiveFeedback.clippedLaunch(read.items)

    private fun UiItem.caption() = !clickable && !scrollable && !editable && !checkable &&
        enabled && role in setOf("txt", "view") && label.isNotBlank()

    private fun UiItem.contains(child: UiItem) =
        child.leftPx >= leftPx && child.rightPx <= rightPx && child.topPx >= topPx && child.bottomPx <= bottomPx

    // A tab can retain an unclickable caption after selection. A button left
    // visible in its old state or a body mention alone cannot certify arrival.
    fun arrived(read: ScreenRead): Boolean {
        if (!valid(read)) return false
        val title = read.items.singleOrNull { it.caption() && it.ny < 260 && matches(it.label) } ?: return false
        return read.items.none { item ->
            item.clickable && (matches(item.label.substringBefore(" · ")) ||
                read.items.any { it.caption() && matches(it.label) && item.contains(it) })
        } && read.items.any { it !== title && it.ny > title.ny && it.label.isNotBlank() && !matches(it.label) }
    }

    /** Additional evidence for the exceptional case of a non-modal hint.
     * A resource name can establish membership but never select a destination. */
    fun bottomTabs(read: ScreenRead, arrived: Boolean, proof: NativeHintTab.Proof? = null): List<UiItem>? {
        if (receipt == null || launchOnly || !valid(read) || read.shellWindowId != null) return null
        val row = read.items.filter { it.resId.startsWith("tab_") }.sortedBy { it.leftPx }
        if (row.size !in 3..10 || row.map { it.resId }.distinct().size != row.size ||
            row.map { it.label.lowercase() }.distinct().size != row.size) return null
        val selected = row.singleOrNull { it.selected } ?: return null
        val exact = row.singleOrNull { matches(it.label) } ?: return null
        if (exact.selected != arrived || row.first().leftPx != 0 || row.last().rightPx != read.width ||
            row.zipWithNext().any { (a, b) -> a.rightPx != b.leftPx }) return null
        for (item in row) {
            if (proof?.clear(item) == false) return null
            if (item.className != "android.widget.FrameLayout" || item.role != (if (item.selected) "view" else "item") ||
                item.resId.length !in 5..39 || unsafe.containsMatchIn(item.resId) ||
                item.label.isBlank() || item.label.length >= 96 || item.hint.isNotEmpty() ||
                item.clickable == item.selected || !item.enabled || item.editable || item.checkable || item.checked ||
                item.scrollable || item.topPx < read.height * 3 / 4 || item.topPx != exact.topPx ||
                item.bottomPx != read.height || item.bottomPx - item.topPx < 6 ||
                kotlin.math.abs(item.rightPx - item.leftPx - read.width / row.size) > 1) return null
        }
        val title = read.items.singleOrNull { it.caption() && it.ny < 260 &&
            (it.resId == "title" || it.resId.endsWith("_title")) } ?: return null
        val tip = proof?.hint?.window?.box
        if (tip != null && tip.b > read.height / 3 && title.bottomPx > tip.t) return null
        if (title.label != selected.label || title.className != "android.widget.TextView" ||
            read.items.none { it.topPx >= title.bottomPx && it.bottomPx <= exact.topPx &&
                it.label.isNotBlank() && !matches(it.label) }) return null
        if (arrived) {
            if (!this.arrived(read) || read.items.any { it !== title && it !== exact &&
                    matches(it.label.substringBefore(" · ")) }) return null
        } else if (target(read) != exact) return null
        // State and traversal order may change after switching, identities cannot.
        return row.map { it.copy(id = 0, selected = false, clickable = false, role = "view", focused = false) }
    }

    /** Inspect unmerged nodes. Duplicate labels are allowed only for the
     * passive caption contained by the single matching native button itself.
     * A wrapper can also contain a numeric status such as a percentage. */
    fun target(read: ScreenRead): UiItem? {
        if (!valid(read)) return null
        val mentions = read.items.filter { matches(it.label.substringBefore(" · ")) }
        if (mentions.isEmpty()) return null
        val item = read.items.singleOrNull { node ->
            node.clickable && mentions.all { it === node || it.caption() && node.contains(it) }
        } ?: return null
        if (item.role !in setOf("btn", "item", "link") || !item.enabled || item.selected || item.checkable || item.checked ||
            item.editable || item.scrollable || item.hint.isNotBlank() || item.leftPx < 0 || item.topPx < 0 ||
            item.rightPx > read.width || item.bottomPx > read.height || item.bottomPx - item.topPx > read.height / 3 ||
            item.className.substringAfterLast('.') !in controls || unsafe.containsMatchIn(item.resId)) return null
        val captions = read.items.filter { it !== item && item.contains(it) && it.label.isNotBlank() }
        if (captions.any { !it.caption() || it.selected || it.hint.isNotBlank() || unsafe.containsMatchIn(it.resId) } ||
            captions.count { matches(it.label) } > 1 || captions.any { !matches(it.label) && !status.matches(it.label) }) return null
        val label = if (item.label.isBlank()) captions.singleOrNull { matches(it.label) }?.label ?: return null
            else item.label.trim()
        if (!matches(label.substringBefore(" · ")) ||
            " · " in label && !status.matches(label.substringAfter(" · "))) return null
        // A nested toggle or another touch target can consume even a correctly
        // identified row. Never press a row just because its prefix matches.
        if (read.items.any { it !== item && (it.clickable || it.editable || it.checkable ||
                it.scrollable && !it.contains(item)) && it.leftPx < item.rightPx && it.rightPx > item.leftPx &&
                it.topPx < item.bottomPx && it.bottomPx > item.topPx }) return null
        val candidate = item.copy(label = label)
        val controls = read.items.filter { it !== item && it !in captions } + candidate
        return SkydiveVirtualCore.exactTextTap(controls, label)
    }

    companion object {
        private val controls = setOf("Button", "MaterialButton", "AppCompatButton", "TextView", "View",
            "LinearLayout", "FrameLayout", "RelativeLayout", "ConstraintLayout", "TabView")
        private val status = Regex("""(?:100|[1-9]?\d) *[%％]""")
        private val unsafe = Regex("""toggle|switch|checkbox|action_|submit|start_|stop_|play_|delete|add_|login|sign_in|enable|disable|reset|confirm|permission|allow|grant|purchase|send|save|edit|payment|pay_now|transfer|publish|share_""", RegexOption.IGNORE_CASE)
        // Page names, not applications or package identifiers. Match entire
        // captions in either language. Do not translate arbitrary user data.
        private val launchNames = listOf(
            "时钟|時鐘|clock", "设置|設定|設置|settings", "日历|日曆|calendar",
            "计算器|計算機|calculator", "天气|天氣|weather", "相册|相簿|gallery",
            "照片|photos", "文件|檔案|files", "通讯录|聯絡人|contacts",
        ).map { it.split('|').toSet() }
        private val pages = listOf(
            "秒表|碼錶|stopwatch", "电池|電池|battery", "电量|電量|battery level",
            "计时器|計時器|timer|timers", "闹钟|鬧鐘|alarm|alarms", "时钟|時鐘|clock",
            "存储|存储空间|儲存空間|storage", "显示|顯示|display", "通知|notifications",
            "关于手机|關於手機|about phone", "关于|關於|about", "概览|概覽|overview",
            "周视图|週視圖|week|week view", "月视图|月視圖|month|month view", "日视图|日視圖|day|day view",
            "日历|日曆|calendar", "收藏|收藏夹|收藏夾|favorites|favourites", "历史记录|歷史記錄|history",
            "统计|統計|statistics", "详情|詳情|details", "首页|首頁|home", "设置|設定|settings",
        ).map { it.split('|').toSet() }
        private const val location = """在(?:手机上|(?:手机)?虚拟屏上?)"""
        // Spoken location before the application is a modifier, not part of
        // its launcher label. Require the full marker (手机银行 is a name).
        private val spokenLocation = Regex(
            """^((?:请)?(?:帮我)?)(打开|进入|启动) *((?:(?:这部|这台)?手机[上里]|(?:手机)?虚拟屏上?)的) *(?=[\p{L}\p{N}])""",
        )
        internal fun normalizeLocation(text: String) = spokenLocation.replaceFirst(text, "$1在手机上$2")
        private val open = Regex("""(?:(?:请)?(?:帮我)?(?:$location)?(?:打开|进入|启动) *|(?:please +)?(?:open|launch) +)([\p{L}\p{N}][\p{L}\p{N} ._-]{0,47})""", RegexOption.IGNORE_CASE)
        private val invalidApp = Regex("""打开|进入|启动|不要|以及|然后|并|或|和|与|切换|查看|\b(?:and|or|then|open|launch|switch|not)\b""", RegexOption.IGNORE_CASE)
        private val navigate = Regex("""(?:切换到|切到|看看|看下|查看|找到|点进|进入|转到|(?:switch to|go to|view|show|inspect|find) +(?:the +)?)(.+)""", RegexOption.IGNORE_CASE)
        private val suffix = Regex("""(?:详情页面|详情页|页面|页签|标签页|视图|选项卡|页| (?:tab|page|screen|view))$""", RegexOption.IGNORE_CASE)
        private val readOnly = Regex("""(?:仅|只)(?:查看|看|读)|read[ -]only|view only""", RegexOption.IGNORE_CASE)
        private val restriction = Regex("""(?:不要|不|别|勿)(?:启动计时|开始计时|播放音乐|播放|操作|改设置|更改设置|修改设置|修改|做修改|点击其他按钮)|(?:don't|do not) (?:start (?:the )?timer|change (?:any )?settings|play music)""", RegexOption.IGNORE_CASE)
        // A prohibition can only qualify a read. Never strip negation or consume arbitrary
        // trailing text as its object, even when a separate clause says "read only".
        private val directRestriction = Regex("""(?:请)?(?:不要|不|别|勿|禁止)(?:启动|开始|开启|播放|操作|修改|更改|编辑)(?:它)?|(?:don't|do not) (?:start|play|edit|change) it""", RegexOption.IGNORE_CASE)
        private fun isRestriction(clause: String) = restriction.matches(clause) || directRestriction.matches(clause)
        // An explicit limit may stand alone after a page selection. A blanket
        // ban on interaction cannot authorize navigating to that page.
        private fun pageLimit(clause: String) = isRestriction(clause) && !clause.contains("操作")
        private val trailingLimit = Regex("""(?:请)?(?:不要|不|别|勿|禁止)[\p{L}]{1,10}$""")
        private val question = Regex("""(?:请)?(?:告诉我|读出|读取|报告|显示|看看)[\p{L}\p{N} %％]{0,48}(?:是谁|是什么|是多少|有多少|有哪些(?:选项|项目|内容)?|有几[\p{IsHan}]{1,2})""")
        private val extra = Regex("""打开|进入|操作|切换|然后|并|不要|禁止|\b(?:open|launch|switch|then|never|not)\b""", RegexOption.IGNORE_CASE)
        // Only launcher labels and the subject of an explicit question are free text.
        // Check those slots too, including compact speech and spaced-out action words.
        private val sideEffect = Regex(
            """发|發|回复|分享|转帐|转钱|打款|付钱|付费|编辑|編輯|改|设为|设置为|写入|输入|填入|录入|保存|新增|添加|勾选|打勾|""" +
                """同意|安装|登录|退出|上传|下载|启动|开始|停止|开启|关闭|重置|点击|执行|拨打|打电话|播放(?!器)|""" +
                """(?<![a-z])(?:reply|share|forward|edit|write|type|save|set|change|install|upload|start|stop|play|tap|click)(?![a-z])""",
            RegexOption.IGNORE_CASE,
        )
        private fun hasSideEffect(text: String): Boolean {
            val normal = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
            val compact = normal.replace(" ", "")
            return !SkydiveActionPolicy.allowsReplay(compact, toggle = false, password = false) ||
                sideEffect.containsMatchIn(normal) || (compact != normal && sideEffect.containsMatchIn(compact))
        }
        private val separator = Regex(""" *[，,。；;] *|\. +| +and +(?=switch to |go to |view |tell me |report |read )""", RegexOption.IGNORE_CASE)

        // A bare page request needs no command syntax or mode switch. Only complete
        // page names are eligible. Leave every unrecognized clause to the ordinary CLI.
        private val joinedPage = Regex("""^((?:请)?(?:帮我)?(?:$location)?打开[\p{L}\p{N}._-]{1,40}?)(切换到|切到|点进|进入|转到|找到|查看|里的|的)([\p{L}\p{N}]{1,24})$""")
        private val simpleReading = Regex("""(?:请)?(?:告诉我|读出|读取|看看|看下|看一下|查看|显示|报告)(?:当前|现在|此刻)?(?:显示|显示着)?的?(?:读数|电量|电量百分比|剩余空间|可用空间|亮度|有哪些选项|页面内容|版本号|时间|日期)(?:是多少|是什么)?|(?:tell me|read|report|show me) (?:the )?(?:reading|time|level|percentage|version|options)""",RegexOption.IGNORE_CASE)
        private fun readQuestion(clause: String) = simpleReading.matches(clause) ||
            question.matches(clause) && !extra.containsMatchIn(clause) && !hasSideEffect(clause)

        // Offline language aliases only. Neither package names nor input coordinates
        // come from this dictionary. An unknown phrase stays with the full CLI.
        private val features = mapOf("秒表" to "时钟", "计时器" to "时钟", "闹钟" to "时钟",
            "电池" to "设置", "存储空间" to "设置", "关于手机" to "设置")
        private val shortPage = Regex("""(?:请)?(?:帮我)?(?:在(?:手机|虚拟屏|手机虚拟屏)上)?打开 *(?:一个|个)? *([\p{L}]{2,12})""")
        private val explicitApp = Regex("""(?:请)?(?:帮我)?$location(?:打开|启动) *([\p{L}\p{N}][\p{L}\p{N} ._-]{0,47})""")
        private val unrelated = Regex("""搜索|看看|读取|告诉我|切到|转到|的|点击|支付|付款|发给|下单|开始|先|再|取消|禁止|关闭|停止|允许|授权|执行|安装|删除|登录|截图|上传|下载|打开|启动|进入|修改|发送|[一]?个|\b(?:run|send|show|search|click|start|stop|buy)\b""", RegexOption.IGNORE_CASE)

        private fun singleTarget(text: String): SkydiveReadNavigation? {
            val feature = shortPage.matchEntire(text)?.groupValues?.get(1)
            val host = features[feature]
            if (host != null && feature != null) {
                val labels = pages.single { feature in it }
                return SkydiveReadNavigation(host, labels, "已打开$feature。", implied = true)
            }
            // Arbitrary app labels require an explicit phone request. A desktop file
            // or project command must not become an Android launch.
            val name = explicitApp.matchEntire(text)?.groupValues?.get(1)?.trim()
                ?: open.matchEntire(text)?.groupValues?.get(1)?.trim()?.takeIf { label ->
                    text.contains("打开") && launchNames.any { label.lowercase() in it }
                } ?: return null
            if (invalidApp.containsMatchIn(name) || unrelated.containsMatchIn(name) || hasSideEffect(name) || name.endsWith(".")) return null
            return SkydiveReadNavigation(name, emptySet(), "已打开$name。")
        }

        fun parse(text: String?): SkydiveReadNavigation? {
            val original = text?.trim()?.trimEnd('。', '.', '!', '！') ?: return null
            if (original.length !in 3..384 || original.any(Char::isISOControl)) return null
            val clean = normalizeLocation(original)
            val segments = clean.split(separator)
            val joined = joinedPage.matchEntire(segments.first())
            if (joined == null && segments.size == 2 && pageLimit(segments.last())) {
                return singleTarget(segments.first())?.takeIf { it.implied }
            }
            val rawParts = if (joined == null) segments else {
                val verb = joined.groupValues[2].let { if (it == "的" || it == "里的") "查看" else it }
                listOf(joined.groupValues[1], verb + joined.groupValues[3]) + segments.drop(1)
            }
            // Spoken punctuation can disappear between a page label and its restriction.
            // Reconstruct only a complete known final clause. The page still has to match exactly.
            val limit = if (rawParts.size == 2) trailingLimit.find(rawParts[1])?.takeIf {
                it.range.first > 0 && pageLimit(it.value)
            } else null
            val parts = if (limit == null) rawParts else
                listOf(rawParts[0], rawParts[1].substring(0, limit.range.first).trimEnd(), limit.value)
            if (parts.size == 1) return singleTarget(clean)
            if (parts.size !in 2..5) return null
            val app = open.matchEntire(parts[0])?.groupValues?.get(1)?.trim() ?: return null
            if (invalidApp.containsMatchIn(app) || hasSideEffect(app) || app.endsWith(".")) return null
            val page = navigate.matchEntire(parts[1])?.groupValues?.get(1)?.trim()?.lowercase() ?: return null
            val labels = pages.singleOrNull { page in it } ?: pages.singleOrNull { page.replace(suffix, "") in it } ?: return null
            val rest = parts.drop(2)
            // Locating an entry does not grant permission to open it under a negative qualifier.
            val locating = parts[1].startsWith("找到") || parts[1].startsWith("find ", ignoreCase = true)
            val justNavigate = rest.isEmpty() || !locating && rest.size == 1 && pageLimit(rest.single())
            // "Open A's B page" requests a destination. Only an explicit
            // observation clause needs the follow-up image/model response.
            val destination = joined?.groupValues?.get(2) in setOf("的", "里的")
            if (justNavigate && clean.contains("打开") && (destination || !parts[1].startsWith("查看") &&
                !parts[1].startsWith("看看") && !parts[1].startsWith("看下")))
                return SkydiveReadNavigation(app, labels, "已打开$app，已进入$page。")
            if (justNavigate || rest.size == 1 && simpleReading.matches(rest.single()) ||
                rest.size == 2 && rest.any(simpleReading::matches) && rest.any(directRestriction::matches))
                return SkydiveReadNavigation(app, labels)
            if (rest.count(readOnly::matches) != 1 || rest.count(::isRestriction) > 1 ||
                rest.count(::readQuestion) > 1 || !rest.all {
                    readOnly.matches(it) || isRestriction(it) || readQuestion(it)
                }) return null
            return SkydiveReadNavigation(app, labels)
        }
    }
}
