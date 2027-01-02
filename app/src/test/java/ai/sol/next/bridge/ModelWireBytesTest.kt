// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import java.util.Random
import java.util.concurrent.Executors

class ModelWireBytesTest {
    private fun equalToLegacy(value: JsonElement) {
        val expected = value.toString().toByteArray(Charsets.UTF_8)
        val bytes = ModelWireBytes.encode(value)
        assertEquals(expected.size, bytes.size)
        assertArrayEquals(expected, bytes.toByteArray())
    }

    @Test fun preservesWireSpellingKeysEscapesAndNestedOrder() {
        val original = """{"z":1.00,"coefficient":1e+02,"a":[-0,null,true,false,{},[],9223372036854775808,1.2e-9999]}"""
        val json = Json.parseToJsonElement(original)
        assertEquals(original, ModelWireBytes.encode(json).utf8())
        val controls = (0..127).joinToString("") { it.toChar().toString() }
        for (text in listOf("", controls, "中文☃️😀\t\n\r\u0000", "\u2028\u2029", "x\"\\☁", "\uD800", "\uDC00", "a".repeat(8190) + "🌿")) {
            equalToLegacy(JsonPrimitive(text))
            equalToLegacy(buildJsonObject {
                put(text, text)
                put("nested" + text, buildJsonArray { add(json); add(text); add(JsonNull) })
            })
        }
    }

    @Test fun allCodeUnitsAndEscapesMatchJsonAndBudget() {
        val unicode = CharArray(65536) { it.toChar() }.concatToString()
        val edges = listOf(
            unicode, unicode.reversed(), "\uD800\n\uDC00", "\uD800\uDC00",
            "汉".repeat(2729) + "\"\n👋\t", ("\\\"\r\n\u0000\u001f").repeat(8193),
        )
        for (text in edges) {
            val value = buildJsonObject { put(text, text) }
            equalToLegacy(value)
            assertEquals(ManagedContextBudget.encodedSize(value), ModelWireBytes.encode(value).size.toLong())
        }
    }

    @Test fun everyInputPrimitiveIsPreserved() {
        equalToLegacy(JsonNull)
        equalToLegacy(buildJsonArray { })
        equalToLegacy(buildJsonObject { })
        equalToLegacy(buildJsonArray { add(false); add(0); add(-0.0); add(Long.MIN_VALUE); add(Double.MAX_VALUE) })
        val random = Random(17071)
        repeat(128) {
            val part = CharArray(1 + random.nextInt(180)) { random.nextInt(65536).toChar() }.concatToString()
            equalToLegacy(buildJsonObject {
                put(part, buildJsonArray {
                    add(part)
                    add(buildJsonObject { put("图片", part.repeat(3)) })
                })
            })
        }
    }

    @Test fun imagesKeepOrderAndExactlyTheSameBytesAtSegmentBoundaries() {
        val random = Random(273)
        val values = listOf(0, 1, 2047, 8191, 8192, 8193, 131072, 411111)
        val frames = buildJsonArray {
            for (size in values) {
                val encoded = Base64.getEncoder().encodeToString(ByteArray(size).also(random::nextBytes))
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", "c$size")
                    put("output", buildJsonArray {
                        add(buildJsonObject { put("type", "input_text"); put("text", "VIRTUAL_SCREEN frame=$size image=attached") })
                        add(buildJsonObject { put("type", "input_image"); put("image_url", "data:image/jpeg;base64,$encoded") })
                    })
                })
            }
        }
        val req = buildJsonObject { put("input", frames); put("store", false); put("stream", true) }
        equalToLegacy(req)
        val expected = req.toString().toByteArray(Charsets.UTF_8)
        for (oneShot in listOf(false, true)) {
            val map = req.toMutableMap()
            val body = SolEmbeddedAgentRuntime.modelRequestBody(JsonObject(map), oneShot)
            map.clear()
            assertEquals(oneShot, body.isOneShot())
            assertEquals(oneShot, body is MobileInferenceTransport.RepeatableOneShotBody)
            assertEquals("application/json; charset=utf-8", body.contentType().toString())
            assertEquals(expected.size.toLong(), body.contentLength())
            repeat(2) { assertArrayEquals(expected, Buffer().also(body::writeTo).readByteArray()) }
        }
    }

    @Test fun unrelatedThreadsCannotShareRequestBuffers() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val results = List(32) { n -> pool.submit {
                val value = buildJsonObject {
                    put("id", n)
                    put("payload", ("x" + n).repeat(12500))
                }
                equalToLegacy(value)
            } }
            results.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
