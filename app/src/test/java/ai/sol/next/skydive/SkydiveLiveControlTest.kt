// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveLiveControlTest {
    @Test fun stopIsUnambiguousAndIndependentOfInputMode() {
        listOf("暂停。", "停一下！", " Stop!  ", "停止当前任务", "STOP THE TASK").forEach {
            assertTrue(it, SkydiveLiveControl.isStop(it))
        }
        listOf("停止计时", "不要停", "停止后继续", "stopwatch", "cancel the meeting", "关闭语音").forEach {
            assertFalse(it, SkydiveLiveControl.isStop(it))
        }
    }

    @Test fun actionPaceNeverDelaysAReadOrCancellation() {
        listOf("tap", "open_app", "type_text", "press_key", "swipe", "back", "click").forEach {
            assertTrue(it, SkydiveLiveControl.paced(it))
        }
        listOf("read_screen", "watch", "wait", "stop", "cancel", "status", "do_steps").forEach {
            assertFalse(it, SkydiveLiveControl.paced(it))
        }
    }
}
