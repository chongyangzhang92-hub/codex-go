// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.JsonObject

/** Fixed local diagnostics. No upstream prompt, message, or exception reaches the UI. */
internal enum class NativeStreamFailure(val code: String, val reason: String) {
    MISSING("upstream_missing_end", "模型回复在结束标记前中断。请核对已收到的内容后继续，未自动重发。"),
    DISCONNECTED("upstream_disconnected", "模型连接在结束标记前中断。请核对任务进度，未自动重发。"),
    TIMEOUT("upstream_timeout", "等待模型回复超时。请核对任务进度，未自动重发。"),
    CANCELLED("upstream_cancelled", "模型服务已取消本次回复。请核对任务进度，未自动重发。"),
    OVERSIZE("upstream_frame_limit", "模型返回的单条事件过大。请核对进度后缩小输出范围，未自动重发。"),
    INVALID("upstream_format", "模型服务返回的数据无法解析。请核对接口协议，本次请求未自动重发。"),
    TOOL("invalid_tool_choice", "已拦截本轮不允许的工具调用。请核对任务进度，未自动重发。"),
    SERVICE("upstream_error", "模型服务返回了错误。请核对进度后继续，未自动重发。"),
    AUTH("chat_auth", "身份验证失败，请检查模型设置中的账号和密钥。"),
    QUOTA("chat_quota", "模型服务可用额度不足，请检查服务余额或切换模型。"),
    LIMIT("chat_rate_limit", "模型服务触发限流，请稍后再试。"),
    MODEL("chat_model", "模型服务未开放当前模型，请检查所选模型。"),
    SIZE("chat_size", "本次输入过长，请缩小附件或分段发送。"),
    REGION("chat_region", "当前地区不可用。请查看模型服务的开放地区或切换模型。"),
    POLICY("chat_policy", "模型服务的访问或内容策略拒绝了本次请求。请检查服务规则。"),
    CHANNEL("chat_channel", "当前模型暂无可用通道。请稍后再试或切换模型。");

    companion object {
        fun provider(event: JsonObject): NativeStreamFailure = when (ResponsesRelayPolicy.diagnosticRefusal(event)) {
            ResponsesRelayPolicy.Refusal.AUTH -> AUTH
            ResponsesRelayPolicy.Refusal.QUOTA -> QUOTA
            ResponsesRelayPolicy.Refusal.LIMIT -> LIMIT
            ResponsesRelayPolicy.Refusal.MODEL -> MODEL
            ResponsesRelayPolicy.Refusal.SIZE -> SIZE
            ResponsesRelayPolicy.Refusal.REGION -> REGION
            ResponsesRelayPolicy.Refusal.POLICY -> POLICY
            ResponsesRelayPolicy.Refusal.CHANNEL -> CHANNEL
            null -> SERVICE
        }
    }
}
