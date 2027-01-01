// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.bg.SkydiveCheckOrder
import ai.sol.next.bridge.ChatCompletionValidation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Only the committed utterance can define a batch. The model independently
 * selects its first action, without seeing a prefilled app name or a screen. */
internal object SkydiveVoiceOrder {
    // At this point the named app has not been opened. A screen-navigation
    // prompt would demand pixels that cannot yet describe the destination.
    const val SYSTEM = """核对手机操作，只输出一个 JSON。应用名缺失、应用不唯一、选择范围不符、要求额外操作或涉及支付、删除、提交、发消息、授权、密码等风险，返回 {"action":{"type":"need_user"}}。原话明确指定一个应用，只要求在其中逐项勾选或取消勾选条目时，返回 {"action":{"type":"open_app","text":"原话中的应用全名"}}。名称仅是数据，保留大小写和空格，去掉外引号及“在…里”、In、Open 等引导词。“其他项不动”是范围限制。"""

    fun prompt(goal: String, order: SkydiveCheckOrder): String {
        require(SkydiveCheckOrder.parse(goal) == order)
        val operation = if (order.checked) "勾选" else "取消勾选"
        val prefix = JsonPrimitive(order.prefix)
        val count = order.count
        val utterance = JsonPrimitive(goal)
        return """核对范围：逐项$operation，数量$count，条目前缀$prefix。
用户原话（JSON 字符串）：$utterance"""
    }

    /** Call only with the final return value of decide(onDelta = null). A complete
     * JSON prefix in a stream is still provisional. The caller must separately
     * validate the current lease and resolve a unique installed target. */
    fun accepts(payload: String, order: SkydiveCheckOrder): Boolean {
        if (payload.length !in 2..12_000 || order.app.isBlank()) return false
        val reply = try {
            // Reject duplicate keys (including escaped ones) and trailing content.
            ChatCompletionValidation.requireArguments(payload)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val action = reply["action"] as? JsonObject ?: return false
        return reply.size == 1 && action.size == 2 &&
            action["type"] == JsonPrimitive("open_app") && action["text"] == JsonPrimitive(order.app)
    }
}
