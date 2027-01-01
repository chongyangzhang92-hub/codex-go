// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SolSkydiveLiveInputTest {
    private class Session(sendLive: ((String, Long, () -> Boolean) -> Unit)? = null) {
        val sent = mutableListOf<JSONObject>()
        val actions = mutableListOf<String>()
        val inputs = mutableListOf<Pair<Long, SolLiveInputEvent>>()
        val timers = mutableListOf<() -> Unit>()
        var activated = 0
        var listening = true
        var seq = 0L
        var dispatch: (String, (Boolean) -> Unit) -> Unit = { _, done -> done(true) }
        val engine = SolSkydiveProtocolEngine(
            send = { sent.add(JSONObject(it)) },
            activate = { activated++ },
            end = { error("Session ended unexpectedly $it") },
            dispatch = { method, _, done -> actions.add(method); dispatch(method, done) },
            scheduleDelay = { _, block ->
                timers.add(block)
                val cancel: () -> Unit = { timers.remove(block) }
                cancel
            },
            liveInput = { order, event -> inputs.add(order to event) },
            listening = { listening },
            sendLive = sendLive,
        )

        suspend fun connect(task: String = "") {
            engine.start("session", task, true)
            event("session.created", JSONObject().put("session", JSONObject().put("id", "session")))
            if (task.isNotEmpty()) accept(sent.single())
            frame(10L)
        }

        fun frame(stamp: Long) = engine.onFrame(7L, stamp, stamp, 540, 900)

        suspend fun event(type: String, data: JSONObject = JSONObject()) =
            engine.onDataChannelMessage(data.put("type", type).toString())

        suspend fun accept(input: JSONObject) = event("input.accepted", JSONObject()
            .put("client_event_id", input.getString("event_id"))
            .put("submission_id", input.getString("submission_id"))
            .put("delivery", "inference_transport"))

        suspend fun batch(vararg commands: JSONObject, stamp: Long? = 10L) {
            val updates = JSONArray()
            commands.forEachIndexed { i, command ->
                updates.put(JSONObject().put("command_id", "$seq-$i").put("op", "ready").put("command", command)
                    .apply { if (stamp != null) put("input_video_capture_ntp_ms", stamp) })
            }
            event("computer.commands", JSONObject().put("batch_seq", seq++).put("updates", updates))
        }

        fun submissions() = sent.filter { it.optString("type") == "input.text.append" }
        fun outcomes() = sent.mapNotNull { it.optJSONArray("results")?.getJSONObject(0)?.getString("status") }
    }

    private fun typing() = JSONObject().put("type", "computer.text").put("text", "新内容")
    private fun move() = JSONObject("""{"type":"computer.move","x":{"absolute":50},"y":{"absolute":140}}""")

    @Test fun textCorrectionUsesTheEstablishedChannelAndOnlyMatchingReceiptCanResume() = runTest {
        val s = Session()
        s.connect()
        s.engine.submitLiveText("改成蓝色", 1L)
        val submitted = s.submissions().single()
        assertEquals("改成蓝色", submitted.getString("text"))
        assertEquals("typed", submitted.getString("source"))
        assertNotEquals(submitted.getString("event_id"), submitted.getString("submission_id"))
        s.frame(11L)
        s.batch(typing(), stamp = 11L)
        s.event("input.accepted", JSONObject().put("client_event_id", "another")
            .put("delivery", "inference_transport"))
        assertTrue(s.actions.isEmpty())
        assertTrue(s.inputs.isEmpty())
        s.accept(submitted)
        assertEquals(listOf(1L to SolLiveInputEvent.ACCEPTED), s.inputs)
        s.batch(typing(), stamp = 11L)
        s.frame(12L)
        s.batch(typing(), stamp = null)
        s.frame(13L)
        s.batch(typing(), stamp = 13L)
        assertEquals(listOf("type_text"), s.actions)
        assertEquals(listOf("skipped", "skipped", "skipped", "succeeded"), s.outcomes())
        assertEquals(1, s.activated)
        assertEquals(1, s.submissions().size)
        assertTrue(s.timers.isEmpty())
    }

    @Test fun stopRevokesDelayedReceiptAndNeverDispatchesQueuedInputOrClosesThePeer() = runTest {
        val s = Session()
        s.connect("初始任务")
        s.engine.submitLiveText("第二个任务", 1L)
        val old = s.submissions().last()
        s.engine.stopCurrentTask(2L)
        s.accept(old)
        s.frame(11L)
        s.batch(typing(), stamp = 11L)
        assertTrue(s.inputs.isEmpty())
        assertTrue(s.actions.isEmpty())
        s.engine.submitLiveText("新的任务", 3L)
        s.accept(old)
        assertTrue(s.inputs.isEmpty())
        s.accept(s.submissions().last())
        s.frame(12L)
        s.batch(typing(), stamp = 12L)
        assertEquals(listOf(3L to SolLiveInputEvent.ACCEPTED), s.inputs)
        assertEquals(listOf("type_text"), s.actions)
        assertEquals(1, s.activated)
        assertTrue(s.sent.none { it.getString("type") == "session.close" })
    }

    @Test fun interruptionCancelsHeldDragAndSpeechCannotResumeWhileMuted() = runTest {
        val s = Session()
        s.connect()
        s.batch(move(), JSONObject().put("type", "computer.drag"))
        s.engine.stopCurrentTask(1L)
        assertEquals(listOf("skydive_cursor", "drag", "cancel_drag"), s.actions)
        assertTrue(s.timers.isEmpty())
        s.listening = false
        s.event("input_audio_buffer.speech_started")
        s.frame(11L)
        s.batch(typing(), stamp = 11L)
        assertTrue(s.inputs.isEmpty())
        s.listening = true
        s.event("input_audio_buffer.speech_started")
        s.frame(12L)
        s.batch(typing(), stamp = 12L)
        assertEquals(listOf(1L to SolLiveInputEvent.SPEECH), s.inputs)
        assertEquals(1, s.actions.count { it == "type_text" })
    }

    @Test fun timeoutAndSafetyHoldNeverAuthorizeAutomaticResubmission() = runTest {
        val s = Session()
        s.connect()
        s.engine.submitLiveText("未确认任务", 1L)
        s.timers.single().invoke()
        s.accept(s.submissions().single())
        s.frame(11L)
        s.batch(typing(), stamp = 11L)
        assertEquals(listOf(1L to SolLiveInputEvent.UNCONFIRMED), s.inputs)
        s.event("computer.safety.started", JSONObject().put("check_id", "check"))
        s.engine.submitLiveText("安全检查期间", 2L)
        s.event("computer.safety.finished", JSONObject().put("check_id", "check").put("outcome", "allowed"))
        s.frame(12L)
        s.batch(typing(), stamp = 12L)
        assertEquals(1, s.submissions().size)
        assertTrue(s.actions.isEmpty())
        assertEquals(2L to SolLiveInputEvent.UNCONFIRMED, s.inputs.last())
    }

    @Test fun stoppingInterruptsASleepAndAnInFlightReadbackWithoutWaitingOrClaimingSuccess() = runTest {
        val s = Session()
        s.connect()
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            s.batch(JSONObject().put("type", "computer.sleep").put("ms", 9000), typing())
        }
        s.engine.stopCurrentTask(1L)
        waiting.join()
        assertEquals(0L, testScheduler.currentTime)
        assertTrue(s.actions.isEmpty())
        s.event("input_audio_buffer.speech_started")
        s.frame(11L)
        var late: ((Boolean) -> Unit)? = null
        s.dispatch = { _, done -> late = done }
        val busy = launch(start = CoroutineStart.UNDISPATCHED) { s.batch(typing(), typing(), stamp = 11L) }
        s.engine.stopCurrentTask(2L)
        busy.join()
        requireNotNull(late)(true)
        assertEquals(listOf("type_text"), s.actions)
        assertEquals(List(4) { "skipped" }, s.outcomes())
    }

    @Test fun protocolStopLeavesATextSessionAvailableForFurtherInput() = runTest {
        val s = Session()
        s.connect("打开设置")
        s.batch(JSONObject().put("type", "computer.stop"))
        assertEquals(SolLiveInputEvent.STOPPED, s.inputs.single().second)
        s.engine.submitLiveText("继续", 1L)
        s.accept(s.submissions().last())
        assertEquals(SolLiveInputEvent.ACCEPTED, s.inputs.last().second)
        assertEquals(1, s.activated)
    }

    @Test fun stopRevokesTextStillQueuedInTheTransportWorker() = runTest {
        val checks = mutableListOf<() -> Boolean>()
        val s = Session { _, _, current -> checks.add(current) }
        s.connect()
        s.engine.submitLiveText("先等一下", 1L)
        assertTrue(checks.single().invoke())
        s.engine.stopCurrentTask(2L)
        assertFalse(checks.single().invoke())
        s.engine.submitLiveText("新任务", 3L)
        assertFalse(checks.first().invoke())
        assertTrue(checks.last().invoke())
        s.engine.close()
        assertFalse(checks.last().invoke())
    }

    @Test fun userSpeechInterruptsPlaybackButOldSpeechEndDoesNotRearmAStoppedTask() = runTest {
        val s = Session()
        s.connect()
        s.event("output_audio_buffer.started")
        s.event("input_audio_buffer.speech_started")
        assertEquals(SolLiveInputEvent.SPEECH, s.inputs.single().second)
        s.event("input_audio_buffer.speech_stopped")
        assertEquals(SolLiveInputEvent.RESUME_AUDIO, s.inputs.last().second)
        s.event("output_audio_buffer.started")
        s.event("input_audio_buffer.speech_started")
        s.engine.stopCurrentTask(1L)
        s.event("input_audio_buffer.speech_stopped")
        s.event("output_audio_buffer.started")
        assertEquals(SolLiveInputEvent.SPEECH, s.inputs.last().second)
        s.frame(12L)
        s.batch(typing(), stamp = 12L)
        assertTrue(s.actions.isEmpty())
    }
}
