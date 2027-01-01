// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class SpokenReplyTest {
    @Test fun firstSentencePlaysBeforeCompletionAndEachSuffixOnlyOnce() {
        val s = SpokenReply()
        val a = "你的车票是明天的。"
        val b = "可以提前半小时到站。"
        assertTrue(s.update(a,false))
        assertEquals(a,s.poll())
        assertTrue(s.update(a+b,false))
        assertNull(s.poll())
        assertTrue(s.update(a+b,true))
        assertTrue(s.finished)
        assertNull(s.poll())
        s.completed(true)
        assertEquals(b,s.poll())
        s.completed(true)
        assertNull(s.poll())
        assertFalse(s.update(a+b,true))
    }
    @Test fun lateEditsCannotRepeatAlreadyAudibleWords() {
        val s = SpokenReply()
        val text = "这是一段完整的回答。"
        s.update(text,false)
        assertEquals(text,s.poll())
        assertFalse(s.update("改写了。",true))
        assertTrue(s.unsuccessful)
        assertTrue(s.stopped)
        s.completed(true)
        assertNull(s.poll())
    }
    @Test fun lateFinalAndPlayerFailureDoNotRestartAfterBargeIn() {
        for (failed in listOf(true,false)) {
            val s = SpokenReply()
            s.update("Tomorrow at nine.",false)
            assertNotNull(s.poll())
            if (failed) s.completed(false) else s.cancel()
            assertFalse(s.update("Tomorrow at nine. Next.",true))
            s.completed(true)
            assertNull(s.poll())
            assertEquals(failed,s.unsuccessful)
        }
    }
    @Test fun shortFragmentWaitsAndFinalOnlyAnswersStillRead() {
        val s = SpokenReply()
        s.update("北京。",false)
        assertNull(s.poll())
        assertTrue(s.update("北京。",true))
        assertEquals("北京。",s.poll())
        s.completed(true)
        assertNull(s.poll())
        val t = SpokenReply()
        assertTrue(t.update("好",true))
        assertEquals("好",t.poll())
        assertFalse(SpokenReply().update("界".repeat(3501),false))
    }
}
