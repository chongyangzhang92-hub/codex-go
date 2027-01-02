/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import com.google.ai.edge.litertlm.BenchmarkInfo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LocalModelSpeedTest {
    private val stats = BenchmarkInfo(
        initTimeInSecond = 3.0, timeToFirstTokenInSecond = 0.125,
        lastPrefillTokenCount = 512, lastDecodeTokenCount = 42,
        lastPrefillTokensPerSecond = 150.5, lastDecodeTokensPerSecond = 13.75,
        markDurationsInSecond = mapOf("PRIVATE_MARK" to 0.001),
        maxNumTokens = 8192, initToFirstTokenTimeInSecond = 912.0,
    )

    private fun sample(
        data: BenchmarkInfo? = stats, model: LocalModel = LocalModel.E4B, image: Boolean = true,
        tools: Boolean = false, cold: Boolean = true, threads: Int = 4, first: Long? = 3_710_000_000L,
    ) = LocalModelSpeed.from(model, data, image, tools, cold, threads, first)

    @Test fun nativeThroughputAndWorkerTextTimingStayDistinct() {
        val t = requireNotNull(sample())
        assertEquals(LocalModel.E4B, t.model)
        assertEquals(42, t.decodeTokens)
        assertEquals(13.75, t.decodeTokensPerSecond, 0.0)
        assertEquals(512, t.prefillTokens)
        assertEquals(150.5, t.prefillTokensPerSecond!!, 0.0)
        assertEquals(0.125, t.ttftSeconds!!, 0.0)
        assertEquals(3.71, t.firstTextSeconds!!, 1e-9)
        assertEquals(8192, t.maxTokens)
        assertEquals(4, t.threads)
        assertTrue(t.coldStart && t.hasImage)
        assertFalse(t.shortSample || t.hasTools)
        assertTrue(t.timestampMillis in 1..System.currentTimeMillis())
        val warm = requireNotNull(sample(tools = true, cold = false, first = null))
        assertFalse(warm.coldStart)
        assertTrue(warm.hasTools)
        assertNull(warm.firstTextSeconds)
        assertEquals(t.ttftSeconds, warm.ttftSeconds)
    }

    @Test fun shortSamplesAreFlaggedAndMissingOptionalCountersAreNeverFabricated() {
        val short = requireNotNull(sample(stats.copy(
            timeToFirstTokenInSecond = 0.0, lastPrefillTokenCount = 0, lastPrefillTokensPerSecond = 0.0,
            lastDecodeTokenCount = 1, maxNumTokens = 0,
        ), model = LocalModel.E2B, image = false, cold = false))
        assertTrue(short.shortSample)
        assertNull(short.ttftSeconds)
        assertNull(short.maxTokens)
        assertNull(short.prefillTokensPerSecond)
        assertTrue(short.copy(decodeTokens = 31).shortSample)
        assertFalse(short.copy(decodeTokens = 32).shortSample)
    }

    @Test fun rejectsInvalidRuntimeMeasurementsInsteadOfOverwritingTheLastGoodResult() {
        assertNull(sample(null))
        assertNull(sample(model = LocalModel.E2B, image = true))
        for (n in listOf(-1, 0, 5, Int.MAX_VALUE)) assertNull(sample(threads = n))
        for (n in listOf(-1L, 0L, Long.MAX_VALUE)) assertNull(sample(first = n))
        for (n in listOf(-1, 0, LocalModel.OUTPUT_TOKENS + 1)) {
            assertNull(sample(stats.copy(lastDecodeTokenCount = n)))
        }
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0, 1e12)) {
            assertNull(sample(stats.copy(lastDecodeTokensPerSecond = value)))
            assertNull(sample(stats.copy(lastPrefillTokensPerSecond = value)))
            assertNull(sample(stats.copy(timeToFirstTokenInSecond = value)))
        }
        assertNull(sample(stats.copy(lastDecodeTokensPerSecond = 0.0)))
        assertNull(sample(stats.copy(lastPrefillTokenCount = -1)))
        assertNull(sample(stats.copy(lastPrefillTokenCount = 9000)))
        assertNull(sample(stats.copy(maxNumTokens = -1)))
        assertNull(sample(stats.copy(maxNumTokens = 1)))
    }

    @Test fun onlyApprovedValuesSurviveSerializationAndModelsCannotShareSamples() {
        val allowed = setOf("model", "decodeTokens", "decodeTokensPerSecond", "prefillTokens",
            "prefillTokensPerSecond", "ttftSeconds", "firstTextSeconds", "hasImage", "hasTools",
            "coldStart", "threads", "timestampMillis", "maxTokens")
        for (model in LocalModel.entries) {
            val t = requireNotNull(sample(model = model, image = false))
            val text = Json.encodeToString(t)
            assertEquals(allowed, Json.parseToJsonElement(text).jsonObject.keys)
            assertFalse("PRIVATE_MARK" in text || "912.0" in text || model.url in text)
            assertEquals(t, LocalModelSpeed.decode(text.toByteArray(), model))
            assertNull(LocalModelSpeed.decode(text.toByteArray(), LocalModel.entries.single { it != model }))
        }
    }

    @Test fun speedChecksUseNoChatOrToolsAndTheirSamplesStayOnTheRightHardware() {
        val check = LocalChatPrompt.speedCheck()
        assertTrue(check.speedCheck && check.tools.isEmpty() && check.messages.size == 1)
        assertTrue(!check.required && !check.stream && check.image == null && check.maxTokens == 64)
        val saved = requireNotNull(sample(image = false)).copy(speedCheck = true, hasTools = false, ramMiB = 8040)
        val bytes = Json.encodeToString(saved).toByteArray()
        assertEquals(saved, LocalModelSpeed.decode(bytes, saved.model))
        assertTrue(saved.matchesMemory(8033))
        assertFalse(saved.matchesMemory(10200))
        assertFalse(saved.matchesMemory(0))
        assertFalse(saved.copy(ramMiB = 0L).matchesMemory(0L))
        assertTrue(runCatching { saved.copy(hasTools = true) }.isFailure)
        assertTrue(runCatching { check.copy(stream = true) }.isFailure)
    }

    @Test fun benchmarksYieldToChatAndNeverStartDuringInferenceOrRemoval() {
        val requests = LocalModelRequests()
        val m = LocalModel.E4B
        assertTrue(requests.start(1, m, speedCheck = true))
        assertTrue(requests.checking(1))
        assertFalse(requests.start(2, LocalModel.E2B, speedCheck = true))
        assertFalse(requests.beginRemoval(m))
        assertTrue(requests.start(3, LocalModel.E2B))
        assertFalse(requests.checking(1))
        assertTrue(requests.finish(1))
        assertFalse(requests.start(4, m, speedCheck = true))
        assertTrue(requests.finish(3))
        assertTrue(requests.beginRemoval(m))
        assertFalse(requests.start(5, m, speedCheck = true))
        requests.endRemoval(m)
        assertTrue(requests.start(6, m, speedCheck = true))
        assertTrue(requests.finish(6))
        assertFalse(requests.checking(6))
    }

    @Test fun rejectCorruptTruncatedOversizedOrFutureRecords() {
        val sample = requireNotNull(sample())
        val model = sample.model
        val text = Json.encodeToString(sample)
        for (invalid in listOf("", "{}", text.dropLast(2), text + "x", text + " ".repeat(2048),
            text.dropLast(1) + ""","extra":"unexpected"}""", text.replace("13.75", "-1.0"),
            text.replace("13.75", "1e600"), text.replace("E4B", "other"),
            text.replace(sample.timestampMillis.toString(), "0"),
            text.replace(sample.timestampMillis.toString(), Long.MAX_VALUE.toString()))) {
            assertNull(LocalModelSpeed.decode(invalid.toByteArray(), model))
        }
        assertNull(LocalModelSpeed.decode(byteArrayOf(0xc0.toByte()), model))
    }
}
