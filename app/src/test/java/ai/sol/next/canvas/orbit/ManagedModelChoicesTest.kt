// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.ModelServiceModel
import ai.sol.next.auth.SolModelServiceProtocol
import org.junit.Assert.*
import org.junit.Test

class ManagedModelChoicesTest {
    private val legacy = ModelServiceModel(
        SolModelServiceProtocol.MODEL, "Original", recommended = false, available = true,
    )
    private val standard = ModelServiceModel(
        "go-alpha", "Alpha Standard", recommended = false, available = true,
        inputUsdPerMillion = "10", outputUsdPerMillion = "0.02", cachedUsdPerMillion = "0.003",
    )
    private val recommended = ModelServiceModel(
        "go-beta", "Beta Pro", recommended = true, available = true,
        inputUsdPerMillion = "2", outputUsdPerMillion = "0.2",
    )
    private val offline = recommended.copy(id = "go-pause", displayName = "Paused", available = false)
    private val models = listOf(offline, legacy, standard, recommended)

    @Test fun recommendationIsPreviewOnlyAndCannotDisplaceActiveOrExplicitModel() {
        assertEquals(recommended, models.previewModel(null, null))
        assertEquals(legacy, models.previewModel(null, legacy.id))
        assertEquals(standard, models.previewModel(standard.id, legacy.id))
        assertEquals(offline, models.previewModel(null, offline.id))
        assertFalse(offline.canChoose)
        assertNull(models.previewModel(null, "removed"))
        assertNull(models.previewModel("removed", legacy.id))
        assertNull(emptyList<ModelServiceModel>().previewModel(null, null))
        assertNull(listOf(offline).previewModel(null, null))
    }

    @Test fun noSilentFallbackOrConsentToChangedPricesAfterActivation() {
        assertTrue(models.reversed().stillOffers(standard))
        assertTrue(models.stillOffers(standard.copy(recommended = true)))
        assertFalse(models.stillOffers(standard.copy(displayName = "Replacement")))
        assertFalse(models.stillOffers(standard.copy(inputUsdPerMillion = "11")))
        assertFalse(models.stillOffers(standard.copy(outputUsdPerMillion = "0.05")))
        assertFalse(models.stillOffers(standard.copy(cachedUsdPerMillion = null)))
        assertFalse(models.stillOffers(offline))
        assertFalse(listOf(standard.copy(available = false)).stillOffers(standard))
        assertFalse((models - standard).stillOffers(standard))
        assertFalse((models + standard).stillOffers(standard))
    }

    @Test fun onlyLegacyCanOmitTheRateAndNeverImpliesFree() {
        assertTrue(legacy.canChoose)
        assertFalse(legacy.hasRates)
        assertNull(legacy.exampleUsd())
        assertFalse(standard.copy(inputUsdPerMillion = null).canChoose)
        assertFalse(standard.copy(outputUsdPerMillion = null).canChoose)
        val paused = offline.copy(inputUsdPerMillion = "0", outputUsdPerMillion = "0",
            officialInputUsdPerMillion = "1", officialOutputUsdPerMillion = "1")
        assertNull(paused.exampleUsd())
        assertNull(paused.rateComparison())
    }

    @Test fun exampleUsesTenThousandUncachedInputAndTwoThousandOutputTokens() {
        assertEquals("0.10004", standard.exampleUsd())
        assertEquals("0.0204", recommended.exampleUsd())
        assertEquals("0", standard.copy(inputUsdPerMillion = "0", outputUsdPerMillion = "0").exampleUsd())
        assertEquals("0.000000000001", standard.copy(inputUsdPerMillion = "0.0000000001", outputUsdPerMillion = "0").exampleUsd())
    }

    @Test fun pricesSortNumericallyWithUnavailableOptionsLast() {
        assertEquals(listOf(recommended, standard, legacy, offline), models.modelResults("", ManagedModelOrder.INPUT))
        assertEquals(listOf(standard, recommended, legacy, offline), models.modelResults("", ManagedModelOrder.OUTPUT))
        assertEquals(listOf(recommended, legacy, standard, offline), models.modelResults("", ManagedModelOrder.RECOMMENDED))
        assertEquals(listOf(standard), models.modelResults("  GO-ALPHA   standard ", ManagedModelOrder.INPUT))
        assertEquals(listOf(recommended), models.modelResults("pro", ManagedModelOrder.OUTPUT))
        assertTrue(models.modelResults("zzz", ManagedModelOrder.INPUT).isEmpty())
    }

    @Test fun eachFeaturedFamilyGetsOneUsableModelBeforeTheRest() {
        val gpt = standard.copy(id = "go-1", displayName = "GPT Alpha")
        val first = recommended.copy(id = "go-2", displayName = "GPT Beta")
        val claude = standard.copy(id = "go-3", displayName = "Claude Mini")
        val grok = standard.copy(id = "go-4", displayName = "Grok")
        val paused = offline.copy(displayName = "Claude Paused")
        val menu = listOf(paused, recommended, grok, gpt, claude, first)
        assertEquals(listOf(first, claude, grok, gpt, recommended, paused),
            menu.modelResults("", ManagedModelOrder.RECOMMENDED))
        assertEquals(first, menu.previewModel(null, null))
        assertEquals(gpt, menu.previewModel(null, gpt.id))
        assertEquals(grok, menu.previewModel(grok.id, gpt.id))
        assertEquals(listOf(first), menu.modelResults("beta", ManagedModelOrder.INPUT, ManagedFamily.GPT))
        assertEquals(listOf(claude, paused), menu.modelResults("", ManagedModelOrder.OUTPUT, ManagedFamily.CLAUDE))
        assertEquals(listOf(recommended), menu.modelResults("", ManagedModelOrder.RECOMMENDED, ManagedFamily.OTHER))
    }

    @Test fun savingsUseExactDecimalsAndNeverRoundUp() {
        val offer = recommended.copy(inputUsdPerMillion = "1", outputUsdPerMillion = "2",
            officialInputUsdPerMillion = "3", officialOutputUsdPerMillion = "6")
        val delta = ManagedRateDelta(1, "66.6")
        assertEquals(ManagedRateComparison(delta, delta), offer.rateComparison())
        val split = offer.copy(inputUsdPerMillion = "1.50", outputUsdPerMillion = "4.500001")
        assertEquals(ManagedRateComparison(ManagedRateDelta(1, "50"), ManagedRateDelta(1, "24.9")), split.rateComparison())
        assertFalse(listOf(offer).stillOffers(offer.copy(officialInputUsdPerMillion = "7")))
        assertFalse(listOf(offer).stillOffers(offer.copy(officialOutputUsdPerMillion = "4")))
    }

    @Test fun compareOnlyCompleteRatesAndNeverClaimSavingsOnAHighOrEqualPrice() {
        val offer = recommended.copy(officialInputUsdPerMillion = "1", officialOutputUsdPerMillion = "0.20")
        assertEquals(ManagedRateComparison(ManagedRateDelta(-1, "100"), ManagedRateDelta(0, "0")), offer.rateComparison())
        assertNull(offer.copy(officialInputUsdPerMillion = null).rateComparison())
        assertNull(offer.copy(officialOutputUsdPerMillion = "0").rateComparison())
        assertNull(offer.copy(officialInputUsdPerMillion = "abc").rateComparison())
        assertNull(offer.copy(inputUsdPerMillion = "-1").rateComparison())
        assertEquals(ManagedRateDelta(1, "0"), offer.copy(inputUsdPerMillion = "0.9999").rateComparison()?.input)
        assertNull(legacy.rateComparison())
    }
}
