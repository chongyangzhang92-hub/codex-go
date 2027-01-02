// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.os.GroundedClickSafety
import java.text.Normalizer

/** A bounded change of checkbox state. Only parse the original, committed user instruction.
 * The caller must independently verify every numbered native checkbox and its resulting state. */
internal data class SkydiveCheckOrder(
    val app: String,
    val prefix: String,
    val count: Int,
    val checked: Boolean,
    val preserveOrder: Boolean = false,
) {
    // No alias, partial match, or preferred package may disambiguate a whole batch.
    fun installedTarget(installed: List<Pair<String, String>>): Pair<String, String>? =
        installed.singleOrNull { (_, label) -> label.trim().equals(app, ignoreCase = true) }
            ?.takeIf { (pkg, _) -> pkg.isNotBlank() && !protectedPackage.containsMatchIn(pkg) }

    companion object {
        private const val zhEach = "(?:逐个|逐一|逐项|逐条|逐张|挨个|一个个|一个一个|一项一项|依次|分别)(?:地)?"
        private const val zhVerb = "(取消勾选|取消选中|勾选|选中)"
        private const val zhItem = "(?:复选框|勾选框|可勾选项|选项|条目|项目|卡片|记录|任务|格子|方框|项)"
        private const val decimal = "[1-9１-９][0-9０-９]{0,2}"
        private const val zhCount = "(?:$decimal|[一二两三四五六七八九十百零〇]{1,5})"
        private const val classifier = "(?:个|条|张|项|行|枚|件)"
        private const val enItem = "(?:check ?box(?:es)?|items?|entries|entry|cards?|records?|tasks?|rows?)"
        private const val enEach = "(?:one by one|one at a time|individually|separately|in order)"
        private val zhOpen = Regex(
            """(?:请|麻烦)?(?:帮我|替我)?(?:(?:在|用)(?:手机)?虚拟屏(?:幕)?上?[，,]? *)?(打开|启动|进入|使用|在) *""" +
                """(.{1,50}?)(?: *[，,。；;] *| *(?=请|帮我|只|仅|把|将|$zhEach|里(?:面)?(?:把|将|$zhEach)|中(?:把|将|$zhEach)))(.+)"""
        )
        private val enOpen = Regex(
            """(?:please )?(?:on (?:the )?virtual screen,? )?(?:open|launch|use|in) (.{1,50}?)(?: *, *| (?:and )?(?=only |individually |check |uncheck |select |deselect |tick |untick ))(.+)""",
            RegexOption.IGNORE_CASE,
        )
        private const val others = "(?:其他|其它|其余|别的)的?$zhItem?"
        private const val leave = "(?:不要|别|勿)(?:动|碰|操作|改动|更改|勾选|选中)"
        private val zhLimit = Regex("""(?: *[，,。；;] *)?(?:请)?(?:$leave$others|$others(?:$leave|保持不变))$""")
        private val enLimit = Regex(
            """(?: *, *| )(?:leave (?:the )?other $enItem (?:alone|unchanged)|(?:do not|don't) (?:touch|change) (?:the )?other $enItem)$""",
            RegexOption.IGNORE_CASE,
        )
        private val zhAction = Regex(
            """(?:请 *)?(?:帮我 *)?(?:仅|只)? *(?:$zhEach *$zhVerb *(.+)|(?:把|将)? *(.+?) *(?:都)?$zhEach *$zhVerb)"""
        )
        // Capture an empty name for a bare noun and reject it below. Requiring a character
        // here would reinterpret the first half of a noun as the user's prefix.
        private val zhTarget = Regex("""(?:(?:全部|所有)的?)? *($zhCount) *$classifier *(.*?) *$zhItem""")
        private val zhTotal = Regex("""(?:全部|所有)的? *(.*?) *$zhItem *[，,]? *(?:一?共|合计) *($zhCount) *$classifier""")
        private val zhPrefix = Regex("""(?:(?:名称|名字)?以 *(.+?) *开头的|(?:名称)?前缀(?:为|是) *(.+?) *的)""")
        private val enAction = Regex(
            """(?:and )?(?:please )?(?:only )?($enEach )?(uncheck|deselect|untick|check|select|tick) (.+?)( $enEach)?""",
            RegexOption.IGNORE_CASE,
        )
        private val enPrefix = Regex(
            """(?:$enItem (?:starting with|beginning with|with (?:the )?prefix) (.+)|(.+) $enItem)""",
            RegexOption.IGNORE_CASE,
        )

        private const val digits = "零一二三四五六七八九"
        private const val digit = "([一二三四五六七八九])"
        // Require a zero or explicit tens after a hundred. A bare final digit is ambiguous.
        private val chinese = Regex("""(?:${digit}百(?:零$digit|${digit}十$digit?)?|$digit?十$digit?)""")
        private val small = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(' ')
        private val tens = "zero ten twenty thirty forty fifty sixty seventy eighty ninety".split(' ')
        private val enTarget = run {
            val units = small.slice(1..9).joinToString("|")
            val pair = "(?:${tens.drop(2).joinToString("|")})(?:[ -](?:$units))?|${small.drop(1).joinToString("|")}"
            val hundreds = "(?:${small.slice(1..9).joinToString("|")}) hundred"
            Regex("""(?:all )?(?:the )?($decimal|$hundreds(?:(?: and)? (?:$pair))?|$pair) (.+)""", RegexOption.IGNORE_CASE)
        }

        private fun quantity(raw: String): Int? {
            raw.toIntOrNull()?.let { return it }
            if (raw.first() in 'a'..'z' || raw.first() in 'A'..'Z') {
                val words = raw.lowercase().split(' ', '-')
                val base = if ("hundred" in words) small.indexOf(words.first()) * 100 else 0
                val rest = if (base > 0) words.drop(2).dropWhile { it == "and" } else words
                return base + rest.sumOf { maxOf(small.indexOf(it), tens.indexOf(it) * 10) }
            }
            val text = raw.replace('两', '二').replace('〇', '零')
            if (text.all { it in digits }) {
                // Accept digit-by-digit ASR for three digits. Two adjacent digits often mean a range.
                if (text.length != 1 && text.length != 3 || text.startsWith('零') || text.length > 1 && '两' in raw) return null
                return text.fold(0) { number, ch -> 10 * number + digits.indexOf(ch) }
            }
            val (hundreds, tail, upper, lower, tens, units) = chinese.matchEntire(text)?.destructured ?: return null
            fun digit(s: String) = if (s.isEmpty()) 0 else digits.indexOf(s[0])
            return if (hundreds.isEmpty()) (if (tens.isEmpty()) 1 else digit(tens)) * 10 + digit(units)
                else digit(hundreds) * 100 + digit(tail) + digit(upper) * 10 + digit(lower)
        }

        private val label = Regex("""[\p{IsHan}A-Za-z][\p{IsHan}A-Za-z0-9 _.-]{0,47}""")
        private val quotes = mapOf('「' to '」', '“' to '”', '‘' to '’', '"' to '"', '\'' to '\'')
        private val protectedPackage = Regex(
            """(?:^|[._])(?:settings|permissioncontroller|packageinstaller|devicepolicy|systemui|keychain|authenticator|wallet|banking|payment)(?:[._]|$)""",
            RegexOption.IGNORE_CASE,
        )
        // The app and prefix are the only free-text slots. Reject commands, negations,
        // alternatives and sensitive controls even when quoted or split up by spaces.
        private val unsafe = Regex(
            """设置|设定|配置|权限|允许|许可|开关|启用|停用|开启|关闭|隐私|安全|密码|登录|账号|账户|验证|通知|定位|访问|授权|协议|条款|同意|接受|订阅|""" +
                """切换|连接|密钥|共享|导出|绑定|续订|注册|交易|分期|贷款|签署|签约|通话|短信|联系人|通讯录|摄像头|麦克风|无障碍|""" +
                """安装|支付|付款|付费|转帐|转钱|打款|扣费|购买|银行|钱包|订单|发|分享|回复|拨打|呼叫|上传|下载|编辑|改|保存|输入|添加|清除|移除|重置|投票|关注|点赞|""" +
                """启动|打开|进入|执行|点击|勾选|选中|取消|全选|所有|全部|其他|其它|其余|任意|任选|大约|至少|最多|左右|除了|开头|前缀|然后|或者|以及|并|或|和|与|再|不|别|勿|禁止|""" +
                """(?<![a-z])(?:settings?|preferences?|configure|permissions?|grant|allow|enable|disable|switch|toggle|privacy|security|""" +
                """password|login|sign in|accounts?|notifications?|access|consent|agree|accept|terms|subscribe|install|bank|wallet|billing|""" +
                """contacts?|messages?|sms|location|microphone|camera|accessibility|share|reply|forward|call|upload|download|edit|change|""" +
                """save|type|write|add|reset|vote|follow|like|open|launch|click|tap|check|select|uncheck|deselect|all|any|other|remaining|""" +
                """except|only|also|then|and|or|not|never|no|cancel|stop|about|around|hundred|thousand)(?![a-z])""",
            RegexOption.IGNORE_CASE,
        )
        private val compactName = Regex("""[ ._-]""")
        private fun safeName(raw: String): String? {
            val text = raw.trim()
            val closing = quotes[text.firstOrNull()]
            val name = if (closing == null) text else {
                if (text.length < 3 || text.last() != closing) return null
                text.drop(1).dropLast(1)
            }
            if (!label.matches(name) || !name.last().isLetterOrDigit()) return null
            val normal = Normalizer.normalize(name, Normalizer.Form.NFKC)
            val compact = normal.replace(compactName, "")
            // Use the shared irreversible-label veto only. No toggle may ever be replayed.
            if (unsafe.containsMatchIn(normal) || unsafe.containsMatchIn(compact) ||
                !GroundedClickSafety.shouldEscalateSilentClick(compact, isToggle = false, longPress = false, changed = false)) return null
            return name
        }

        private val spaces = Regex("""[ 　]+""")
        private val locationEnd = Regex("""(?:里面|里|中)$""")
        private val locationStart = Regex("""^(?:里面|里|中)""")
        private val extraCount = Regex(
            """$zhCount *$classifier|(?:^|[ _-])(?:[0-9]+|${(small + tens).distinct().joinToString("|")})(?:$|[ _-])""",
            RegexOption.IGNORE_CASE,
        )
        internal fun safePrefix(raw: String): String? {
            val prefix = safeName(raw) ?: return null
            if (prefix.length > 32 || prefix.first() in "第约" || extraCount.containsMatchIn(prefix) ||
                prefix.all { it in digits || it in "十百两〇" }) return null
            return prefix
        }

        fun parse(order: String?): SkydiveCheckOrder? {
            if (order == null || order.length !in 1..384 || order.any { it.isISOControl() }) return null
            val text = order.trim().replace(spaces, " ").trimEnd('。', '.', '！', '!').trimEnd()
            val zh = zhOpen.matchEntire(text)
            val app: String
            val verb: String
            val amount: String
            val target: String
            val preserveOrder: Boolean
            if (zh != null) {
                val (open, name, body) = zh.destructured
                app = if (open == "在") name.trim().replace(locationEnd, "") else name
                val command = body.replace(zhLimit, "").trim().let {
                    if (open == "在") it.replace(locationStart, "").trimStart() else it
                }
                preserveOrder = command.contains("依次")
                val (first, after, before, last) = zhAction.matchEntire(command)?.destructured ?: return null
                verb = first.ifEmpty { last }
                val phrase = after.ifEmpty { before }.trim()
                val leading = zhTarget.matchEntire(phrase)
                val match = leading ?: zhTotal.matchEntire(phrase) ?: return null
                amount = match.groupValues[if (leading != null) 1 else 2]
                val requested = match.groupValues[if (leading != null) 2 else 1]
                target = zhPrefix.matchEntire(requested)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() } ?: requested
            } else {
                val (name, body) = enOpen.matchEntire(text)?.destructured ?: return null
                app = name
                val (before, action, requested, after) = enAction.matchEntire(body.replace(enLimit, "").trim())?.destructured ?: return null
                if (before.isBlank() == after.isBlank()) return null
                preserveOrder = (before + after).trim().equals("in order", ignoreCase = true)
                verb = action.lowercase()
                val (count, description) = enTarget.matchEntire(requested)?.destructured ?: return null
                amount = count
                val (explicit, direct) = enPrefix.matchEntire(description)?.destructured ?: return null
                target = explicit.ifEmpty { direct }
            }
            // All three-digit counts use the same strictly bounded, receipt-checked runner.
            val count = quantity(amount)?.takeIf { it in 1..999 } ?: return null
            val prefix = safePrefix(target) ?: return null
            return SkydiveCheckOrder(safeName(app) ?: return null, prefix, count,
                verb in setOf("勾选", "选中", "check", "select", "tick"), preserveOrder)
        }
    }
}
