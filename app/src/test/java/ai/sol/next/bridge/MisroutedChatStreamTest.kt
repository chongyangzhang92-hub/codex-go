// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.IOException
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class MisroutedChatStreamTest {
    private val chunk = """{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"好😀"},"finish_reason":null}]}"""
    private fun frame(body: String = chunk) = "data: $body\n\n"
    private fun matches(body: String) = MisroutedChatStream.matches(Buffer().writeUtf8(body))

    /** Throw if the probe would wait for another packet. Peeking must not close the owner. */
    private fun bounded(bytes: ByteArray, expected: Boolean, step: Long = 1L) {
        val incoming = Buffer().write(bytes)
        val stream = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() { error("closed upstream") }
            override fun read(sink: Buffer, byteCount: Long): Long {
                check(!incoming.exhausted()) { "waited past classification" }
                return incoming.read(sink, minOf(step, byteCount))
            }
        }.buffer()
        assertEquals(expected, MisroutedChatStream.matches(stream))
        assertEquals(expected, MisroutedChatStream.matches(stream))
        assertArrayEquals(bytes, stream.readByteArray(bytes.size.toLong()))
    }

    @Test fun fragmentedFirstFrameLeavesTheWholeUpstreamIntact() {
        for (end in listOf("\n", "\r", "\r\n")) for (label in listOf("", "message", "delta", "chat.completion.chunk")) {
            val head = "\uFEFF" + if (label.isEmpty()) "" else "event: $label$end"
            val data = "data:" + chunk.replace("\"choices\"", end + "data: \"choices\"") + end + end
            bounded((head + data).toByteArray(), true)
        }
        bounded((frame() + "data: [DONE]\n\n").toByteArray(), true, step = 8192)
    }

    @Test fun acceptsKnownAssistantReasoningAndToolOpenings() {
        val tool = """{"index":0,"id":"call_1","type":"function","function":{"name":"lookup","arguments":""}}"""
        for (delta in listOf(
            """{"role":"assistant","content":"","refusal":null}""",
            """{"reasoning_content":"thinking","content":null}""",
            """{"content":"response.created, error, [DONE]"}""",
            """{"tool_calls":[$tool]}""",
        )) {
            val doc = """{"id":"c1","created":123,"model":"m","usage":null,"object":"chat.completion.chunk","choices":[{"delta":$delta,"index":0,"logprobs":null}]}"""
            assertTrue(matches(frame(doc)))
        }
        assertTrue(matches(frame(chunk.replace("null", "\"stop\""))))
    }

    @Test fun nativeAndHeartbeatPrefixesReturnWithoutWaitingForAnotherPacket() {
        for (prefix in listOf(
            ":", ": keep-alive\n\n", "\r", "id: 1\n", "retry: 100\n", "event: response.created",
            "event: ping", "event: heartbeat\n", "event: error\n", "data: [DONE]",
            """data: {"type":"response.created","response":{""",
            "data: {\"sequence_number\"",
            "event: message\r\ndata: { \"sequence_number\":0,\"type\":\"response.created\"}\n",
            """data: { "error": """, """data: {"response":""", """data: {"type":"ping"}""",
        )) {
            bounded(prefix.toByteArray(), false)
            assertFalse(matches(prefix + "\n\n" + frame()))
        }
    }

    @Test fun neverSearchesInsideResponsesOrAcrossMixedEvents() {
        for (body in listOf(
            """{"type":"response.output_item.done","item":$chunk}""",
            """{"response":$chunk}""", """{"choices":[$chunk]}""",
            chunk.replaceFirst("{", """{"type":"response.created","""),
            chunk.replaceFirst("{", """{"error":null,"""),
            chunk.replaceFirst("{", """{"response":{},"""),
            chunk.replaceFirst("{", """{"usage":{"error":{}},"""),
            chunk.replace("chat.completion.chunk", "chat.completion"),
            chunk.replace(""""object":"chat.completion.chunk",""", ""),
            chunk.replaceFirst("{", """{"object":"response","""),
            chunk.replaceFirst("{", """{"cho\u0069ces":[],"""),
            chunk.replace("\"content\"", """"content":0,"content""""),
            chunk.replace("\"index\"", """"error":{},"index""""),
            chunk.replace("\"content\"", """"type":"event","content""""),
            chunk.dropLast(1),
        )) assertFalse(matches(frame(body) + frame()))
        for (prefix in listOf("event: response.completed\n", "event: message\nevent: delta\n",
            "event: chat.completion.chunk.extra\n", "data: [DONE]\n", "data: {}\n")) {
            assertFalse(matches(prefix + frame()))
        }
        assertFalse(matches(frame().trimEnd()))
        assertFalse(matches(frame().dropLast(1)))
        assertFalse(matches(frame().dropLast(1) + "event: error\n\n"))
    }

    @Test fun ambiguousOrMalformedChoicesAreNotEvidence() {
        val chosen = """{"delta":{"role":"assistant"}}"""
        for (choices in listOf(
            "[]", "null", "{}", "[1]", "[$chosen,$chosen]", "[{}]",
            """[{"index":1,"delta":{"role":"assistant"}}]""",
            """[{"index":"0","delta":{"role":"assistant"}}]""",
            """[{"message":{"content":"x"}}]""",
            """[{"delta":{},"finish_reason":"stop"}]""",
            """[{"delta":{"role":"user"}}]""",
            """[{"delta":{"content":{}}}]""",
            """[{"delta":{"content":"x","error":{}}}]""",
            """[{"delta":{"tool_calls":[{"type":"function"}]}}]""",
            """[{"delta":{"role":"assistant"},"finish_reason":"tool_calls"}]""",
        )) assertFalse(matches(frame("""{"object":"chat.completion.chunk","choices":$choices}""")))
    }

    @Test fun byteLimitMalformedUtf8AndReadFailureDoNotConsumeThePrefix() {
        bounded(("data: {" + " ".repeat(16_384 - 7)).toByteArray(), false, step = 8192)
        val corrupted = frame().toByteArray()
        corrupted[corrupted.indexOfFirst { it < 0 }] = 0xff.toByte()
        bounded(corrupted, false)
        val prefix = "data: {"
        val bytes = Buffer().writeUtf8(prefix)
        val stream = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (bytes.exhausted()) throw IOException("interrupted")
                return bytes.read(sink, byteCount)
            }
        }.buffer()
        assertThrows(IOException::class.java) { MisroutedChatStream.matches(stream) }
        assertEquals(prefix, stream.readUtf8(prefix.length.toLong()))
    }
}
