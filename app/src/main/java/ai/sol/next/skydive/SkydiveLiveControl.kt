// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import java.util.Locale

/** Exact session commands only. "Stop the timer" is still an application goal. */
internal object SkydiveLiveControl {
    private val stops = setOf(
        "停", "停下", "停止", "暂停", "别动", "取消", "先停一下", "停一下", "停止任务", "停止当前任务",
        "暂停操作", "停止操作", "stop", "pause", "cancel", "stop task", "stop the task", "stop working",
    )
    private val inputs = setOf(
        "open_app", "open_url", "click", "tap", "double_tap", "long_press", "swipe", "path_drag", "drag",
        "scroll", "pinch", "type_text", "press_key", "press", "back", "home", "recents", "spotlight",
    )
    fun isStop(text: String): Boolean =
        text.trim().trimEnd('。', '！', '？', '.', '!', '?', '，', ',').trimEnd().lowercase(Locale.ROOT) in stops

    fun paced(type: String): Boolean = type in inputs
}
