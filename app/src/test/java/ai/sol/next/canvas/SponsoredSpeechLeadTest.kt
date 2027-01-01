// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.assist.SpokenReader
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolTtsProvider
import ai.sol.next.voice.SolVoiceEngineMode
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SponsoredSpeechLeadTest {
    @Test fun selectedVoiceMustBeInstalledOfflineAndMatchTheWarmLanguage() {
        val target = Locale.forLanguageTag("zh-Hans-CN")
        fun valid(
            configured: String = "zh_CN",
            selected: Locale? = target,
            network: Boolean? = false,
            features: Set<String>? = emptySet(),
        ) = SpokenReader.verifiedOfflineVoice(target, configured, selected, network, features)
        assertTrue(valid())
        assertTrue(valid(selected = Locale.CHINA))
        assertFalse(valid(configured = ""))
        assertFalse(valid(configured = "en_US"))
        assertFalse(valid(selected = Locale.US))
        assertFalse(valid(selected = Locale.forLanguageTag("zh-Hant-TW")))
        assertFalse(valid(selected = null))
        assertFalse(valid(network = true))
        assertFalse(valid(network = null))
        assertFalse(valid(features = setOf("notInstalled")))
        assertFalse(valid(features = null))
    }

    @Test fun explicitVoiceSettingsNeverUseTheShortDeadline() {
        val normal = SolRealtimeVoiceConfig()
        assertTrue(SponsoredSpeechLead.builtIn(normal))
        for (other in listOf(
            normal.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY),
            normal.copy(engineMode = SolVoiceEngineMode.CUSTOM_REALTIME_API),
            normal.copy(freeCloudVoiceEnabled = false),
            normal.copy(cloudTtsEnabled = true),
            normal.copy(cloudTtsProvider = SolTtsProvider.OPENAI_COMPAT_TTS),
            normal.copy(cloudTtsProvider = SolTtsProvider.DOUBAO_TTS),
            normal.copy(wsEndpoint = "wss://voice.invalid", apiKey = "test-only"),
        )) assertFalse(SponsoredSpeechLead.builtIn(other))
    }

    @Test fun stalledPreparationSharesTheFirstDeadlineAndNeverStartsLate() = runTest {
        for (synthesis in listOf(280L, 1499L)) {
            val before = testScheduler.currentTime
            val lead = SponsoredSpeechLead({ testScheduler.currentTime }) { true }
            val playback = MobileSpeechPlayback()
            lateinit var player: MobileSpeechPlayback.Part
            lead.synthesize { delay(synthesis); byteArrayOf(1) }
            assertFalse(playback.play({ true }, { player = it }, { error("must not start") }, lead = lead))
            assertEquals(maxOf(1_500L, synthesis + 250L), testScheduler.currentTime - before)
            assertTrue(lead.timedOut && lead.permitsFallback())
            assertTrue(playback.claimFallback { true })
            player.prepared()
            assertFalse(playback.claimFallback { true })
        }
    }

    @Test fun missingOfflineVoiceAndSubsequentPartsKeepTheWholePreparationWindow() = runTest {
        for (losesVoice in listOf(true, false)) {
            var warm = true
            val lead = SponsoredSpeechLead({ testScheduler.currentTime }) { warm }
            val playback = MobileSpeechPlayback()
            var starts = 0
            lead.synthesize { byteArrayOf(1) }
            if (losesVoice) warm = false else {
                assertTrue(playback.play({ true }, { it.prepared() }, { starts++ }, { it.complete(true) }, lead))
                lead.synthesize { byteArrayOf(2) }
            }
            assertTrue(playback.play({ true }, { part -> launch { delay(2_000); part.prepared() } },
                { starts++ }, { it.complete(true) }, lead))
            assertEquals(if (losesVoice) 1 else 2, starts)
            assertFalse(lead.timedOut)
            assertFalse(playback.claimFallback { true })
        }
    }

    @Test fun aPreparedCallbackDuringFallbackVerificationWins() = runTest {
        var ready: MobileSpeechPlayback.Part? = null
        val lead = SponsoredSpeechLead({ testScheduler.currentTime }) {
            ready?.prepared()
            true
        }
        val playback = MobileSpeechPlayback()
        lead.synthesize { byteArrayOf(1) }
        var starts = 0
        assertTrue(playback.play({ true }, { ready = it }, { starts++ }, { it.complete(true) }, lead))
        assertFalse(lead.timedOut)
        assertEquals(1, starts)
        assertFalse(playback.claimFallback { true })
    }

    @Test fun cloudWinsEvenJustBeforeDeadlineAndPlaybackCanContinue() = runTest {
        val lead = SponsoredSpeechLead { true }
        var sent = 0
        val playback = MobileSpeechPlayback()
        val ok = MobileSpeechQueue.read(
            listOf("first"), { true },
            synthesize = {
                lead.synthesize {
                    sent++
                    delay(SponsoredSpeechLead.TIMEOUT_MS - 1)
                    byteArrayOf(1)
                }
            },
            play = { _, _ ->
                playback.play({ true }, { it.prepared() }, {}, { part ->
                    launch { delay(5_000); part.complete(true) }
                })
            },
        )
        assertTrue(ok)
        assertEquals(1, sent)
        assertFalse(lead.timedOut)
        assertFalse(playback.claimFallback { true })
    }

    @Test fun stalledLeadCancelsOneRequestAndAllowsOnlyOneOfflineRead() = runTest {
        val lead = SponsoredSpeechLead { true }
        val playback = MobileSpeechPlayback()
        var sends = 0
        var cancelled = false
        val result = async {
            MobileSpeechQueue.read(
                listOf("first", "next"), { true },
                synthesize = {
                    lead.synthesize {
                        sends++
                        try { awaitCancellation() } finally { cancelled = true }
                    }
                },
                play = { _, _ -> error("no cloud audio") },
            )
        }
        advanceTimeBy(SponsoredSpeechLead.TIMEOUT_MS - 1)
        assertFalse(result.isCompleted)
        assertFalse(cancelled)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(result.isCompleted)
        assertFalse(result.await())
        assertTrue(cancelled)
        assertEquals(1, sends)
        assertTrue(lead.timedOut)
        assertTrue(lead.permitsFallback() && playback.claimFallback { true })
        assertFalse(playback.claimFallback { true })
    }

    @Test fun unverifiedReaderOrOtherRouteKeepsOriginalRequestAndDuration() = runTest {
        val lead = SponsoredSpeechLead { false }
        var sends = 0
        val received = lead.synthesize { sends++; delay(31_000); byteArrayOf(7) }
        assertArrayEquals(byteArrayOf(7), received)
        assertEquals(31_000L, testScheduler.currentTime)
        assertEquals(1, sends)
        assertFalse(lead.timedOut)
    }

    @Test fun laterSynthesisIsUnboundedAndAnAudibleClipCannotBeRepeated() = runTest {
        val lead = SponsoredSpeechLead { true }
        val playback = MobileSpeechPlayback()
        var sent = 0
        val ok = MobileSpeechQueue.read(
            listOf("one", "two"), { true },
            synthesize = {
                lead.synthesize {
                    sent++
                    if (sent == 2) delay(20_000)
                    byteArrayOf(3)
                }
            },
            play = { _, _ ->
                playback.play({ true }, { it.prepared() }, {}, { it.complete(sent == 1) })
            },
        )
        assertFalse(ok)
        assertEquals(2, sent)
        assertFalse(lead.timedOut)
        assertFalse(playback.claimFallback { true })
    }

    @Test fun authorizationDenialIsTerminalAndNeverRetried() = runTest {
        for (status in listOf(401, 403, 503)) {
            val lead = SponsoredSpeechLead { true }
            var calls = 0
            val failure = runCatching {
                lead.synthesize { calls++; throw SpeechServiceError(status) }
            }.exceptionOrNull()
            assertEquals(status, (failure as SpeechServiceError).status)
            assertEquals(1, calls)
            assertEquals(status == 503, lead.permitsFallback())
            assertFalse(lead.timedOut)
        }
    }

    @Test fun revokedEligibilityWhileWaitingBlocksOfflinePlayback() = runTest {
        var eligible = true
        val lead = SponsoredSpeechLead { eligible }
        val result = async { lead.synthesize { awaitCancellation() } }
        runCurrent()
        eligible = false
        assertTrue(result.await().isEmpty())
        assertTrue(lead.timedOut)
        assertFalse(lead.permitsFallback())
    }

    @Test fun cancellationOfParentIsNeverConvertedToATimeoutOrFallback() = runTest {
        val lead = SponsoredSpeechLead { true }
        val playback = MobileSpeechPlayback()
        val result = async { lead.synthesize { awaitCancellation() } }
        runCurrent()
        playback.cancel()
        result.cancelAndJoin()
        assertTrue(result.isCancelled)
        assertFalse(lead.timedOut)
        assertFalse(playback.claimFallback { true })
    }
}
