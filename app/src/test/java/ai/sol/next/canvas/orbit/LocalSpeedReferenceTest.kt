// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import org.junit.Assert.*
import org.junit.Test

class LocalSpeedReferenceTest {
    @Test fun unknownSpeedIsNotZeroAndLongNumbersAreReadable() {
        listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY).forEach {
            assertEquals("—", localRate(it))
        }
        assertEquals("47", localRate(47.0))
        assertEquals("4.79", localRate(4.79))
        assertEquals("<0.01", localRate(.002))
    }

    @Test fun marketedMemoryAndKernelAvailableMemoryAreDistinct() {
        assertEquals("8 GiB", formatLocalRam(8L shl 30, 7_512_000_000L))
        assertEquals("8 GB", formatLocalRam(8_000_000_000L, 7_512_000_000L))
        assertEquals("7 GiB", formatLocalRam(0, 7_512_000_000L))
        assertEquals("—", formatLocalRam(0L, 0L))
        assertEquals(8, localCpuReferences.single { it.device == "Galaxy Tab A9+" }.ramGb)
        assertNull(localCpuReferences.single { it.device == "Galaxy S26 Ultra" }.ramGb)
    }

    @Test fun aMismatchedHardwareProfileCannotSupplyAMadeUpRamVariantOrSpeed() {
        assertEquals(0L, reportedRam(16_000_000_000L, 8_430_000_000L, false))
        assertEquals(0L, reportedRam(16_000_000_000L, 15_600_000_000L, true))
        assertEquals(0L, reportedRam(8_000_000_000L, 15_600_000_000L, false))
        assertEquals(12_000_000_000L, reportedRam(12_000_000_000L, 11_030_000_000L, false))
        assertEquals("7.85 GiB", formatLocalRam(0, 8_231_712L * 1024))
        assertEquals("Tensor G5", localProcessor("unknown", "Pixel 10 Pro XL", "board"))
        assertEquals("MT6989", localProcessor("MT6989", "Example", "board"))
        val test = LocalHardware(localProcessor("SM8650-AC", "Phone", "board"),
            12_000_000_000L, 11_030_000_000L, false, ai.sol.next.local.LocalModel.entries.toList(), 4)
        assertNull(test.matchingReference()?.e4b)
        assertEquals("12.55–17", test.matchingReference()?.e2b)
        assertEquals("28.18–47", mainReferenceRows.single { it.chip == "Snapdragon 8 Elite Gen 5" && it.ramGb == null }.e2b)
        assertEquals(17.0, localCpuReferences.single { it.device == "Galaxy S24 Ultra" }.e2b?.decode)
        assertEquals(1, mainReferenceRows.count { it.chip == test.chip && it.ramGb == 12 })
        assertEquals(2, localCpuReferences.count { it.chip == test.chip && it.ramGb == 12 })
        assertNull(test.copy(marketed = 0L).matchingReference())
        assertNull(test.copy(marketed = 8L shl 30).matchingReference())
        assertNull(test.copy(chip = "Snapdragon 8 Elite Gen 5").matchingReference())
        val exact = test.copy(chip = "Snapdragon 8 Elite Gen 5", marketed = 16L shl 30).matchingReference()
        assertEquals("11.61", exact?.e4b)
        assertEquals("26.72", exact?.e2b)
        assertEquals("Snapdragon 6s Gen 3", localProcessor("Qualcomm SM6375-AC", "", ""))
        assertEquals("Snapdragon 6s Gen 3", localProcessor("SM6370", "", ""))
        assertEquals("Snapdragon 695", localProcessor("SM6375", "", ""))
        assertEquals("Snapdragon 8 Elite Extreme Gen 6", localProcessor("SM8975-AB", "", ""))
        assertEquals("Snapdragon 8 Elite Gen 6", localProcessor("SM8950", "", ""))
        assertNull(test.copy(compatible = emptyList()).matchingReference())
        assertNull(test.copy(emulator = true).matchingReference())
    }

    @Test fun allSamplesAreAttributedAndUnsupportedCellsAreEmpty() {
        assertEquals(localCpuReferences.size, localCpuReferences.distinctBy { it.device }.size)
        for (row in localCpuReferences) {
            assertTrue(row.url.startsWith("https://") && row.chip.isNotBlank() && row.source.isNotBlank())
            assertTrue(row.e4b != null || row.e2b != null)
            for (sample in listOfNotNull(row.e2b, row.e4b)) {
                assertTrue(sample.decode.isFinite() && sample.decode > 0)
                assertTrue(sample.firstSeconds == null || sample.firstSeconds.isFinite() && sample.firstSeconds > 0)
            }
        }
        val google = localCpuReferences.single { it.device == "Galaxy S26 Ultra" }
        assertEquals(LocalCpuResult(18.0, 5.3), google.e4b)
        assertEquals(LocalCpuResult(47.0, 1.8), google.e2b)
        assertNull(localCpuReferences.single { it.device == "Galaxy Tab A9+" }.e4b)
    }
}
