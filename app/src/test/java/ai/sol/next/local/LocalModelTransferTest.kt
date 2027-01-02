/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalModelTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = ByteArray(64 * 1024) { (it * 17 + it / 5).toByte() }
    private val source = "https://huggingface.co/test/resolve/revision/gemma.litertlm"
    private val mirror = "https://modelscope.cn/models/test/resolve/revision/gemma.litertlm"
    private val paired get() = model.copy(urls = listOf(source, mirror))
    private val traffic = ConcurrentLinkedQueue<RecordedRequest>()
    private val RecordedRequest.sample get() = getHeader("Range")?.matches(Regex("bytes=[0-9]+-[0-9]+")) == true
    private val RecordedRequest.fromMirror get() = path.orEmpty().startsWith("/models/")
    private val RecordedRequest.offset get() = getHeader("Range")?.substringAfter("=")?.substringBefore("-")?.toInt() ?: 0
    private val realRequests get() = traffic.filterNot { it.sample }

    private fun routes(respond: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                traffic.add(request)
                return respond(request)
            }
        }
    }

    private fun sample(r: RecordedRequest) = range(r.offset, r.getHeader("Range")!!.substringAfter("-").toInt())
    private fun status(code: Int) = MockResponse().setResponseCode(code)
    private fun redirect(url: String) = status(302).setHeader("Location", url)

    private val server = MockWebServer()
    private lateinit var client: OkHttpClient
    private lateinit var model: ModelArtifact
    private val emitted = mutableListOf<ModelDownloadState>()

    @Before fun setUp() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        // Keep the production HTTPS allowlist intact. Only this test transport
        // rewrites requests to a real loopback server, before DNS resolution.
        client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val query = request.url.encodedQuery?.let { "?$it" }.orEmpty()
            val local = server.url(request.url.encodedPath + query)
            chain.proceed(request.newBuilder().url(local).build())
        }.readTimeout(3, TimeUnit.SECONDS).build()
        model = ModelArtifact(File(folder.root, "test.litertlm"), listOf(source), bytes.size.toLong(), digest(bytes))
    }

    @After fun close() {
        client.connectionPool.evictAll()
        server.shutdown()
    }

    private fun digest(data: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun downloader(available: Long = Long.MAX_VALUE, connected: Boolean = true) =
        LocalModelTransfer(client, available = { available }, online = { connected }, retryDelayMs = 0, networkWaitMs = 40)

    private fun payload(data: ByteArray = bytes) = MockResponse().setBody(Buffer().write(data))
    private fun range(start: Int, end: Int = bytes.lastIndex) =
        payload(bytes.copyOfRange(start, end + 1)).setResponseCode(206)
            .setHeader("Content-Range", "bytes $start-$end/${bytes.size}")

    private fun runDownload(artifact: ModelArtifact = model) = downloader().download(artifact) { emitted.add(it) }

    private fun failDownload(artifact: ModelArtifact = model, transfer: LocalModelTransfer = downloader()): String {
        val ex = assertThrows(ModelTransferFailure::class.java) { transfer.download(artifact) { emitted.add(it) } }
        assertFalse(artifact.file.exists())
        assertFalse(artifact.receipt.exists())
        assertFalse(emitted.any { it.phase == DownloadPhase.READY })
        assertFalse(ex.message.orEmpty().contains("http"))
        return ex.message.orEmpty()
    }

    private fun request() = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))

    private fun ready() {
        assertArrayEquals(bytes, model.file.readBytes())
        assertFalse(model.partial.exists())
        assertTrue(model.installed())
        assertEquals(ModelDownloadState(DownloadPhase.READY, model.bytes), emitted.last())
        assertTrue(emitted.any { it.phase == DownloadPhase.VERIFYING })
    }

    @Test fun resumesExactOffsetThroughRedirectsAndPublishesOnlyAfterVerification() {
        val n = 12345
        model.partial.writeBytes(bytes.copyOf(n))
        assertEquals(ModelDownloadState(DownloadPhase.PAUSED, n.toLong()), downloader().restore(model) {})
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://us.aws.cdn.hf.co/file?sig=test"))
        server.enqueue(range(n))
        downloader().download(model) {
            if (it.phase != DownloadPhase.READY) assertFalse(model.file.exists())
            emitted.add(it)
        }
        ready()
        repeat(2) {
            val r = request()
            assertEquals("bytes=$n-", r.getHeader("Range"))
            assertEquals("identity", r.getHeader("Accept-Encoding"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun supportsShortRangeSegmentsWithConsistentTotal() {
        server.enqueue(range(0, 4095))
        server.enqueue(range(4096))
        runDownload()
        ready()
        assertNull(request().getHeader("Range"))
        assertEquals("bytes=4096-", request().getHeader("Range"))
    }

    @Test fun unreachableIpv6UsesAnotherResolvedAddressForTheSameHost() {
        val routed = client.newBuilder().apply {
            interceptors().clear()
            proxy(Proxy.NO_PROXY)
            dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    assertEquals("fixture.invalid", hostname)
                    return listOf(InetAddress.getByName("::1"), InetAddress.getByName("127.0.0.1"))
                }
            })
            addInterceptor { chain ->
                val local = server.url("/model").newBuilder().host("fixture.invalid").build()
                chain.proceed(chain.request().newBuilder().url(local).build())
            }
        }.build()
        server.enqueue(payload())
        LocalModelTransfer(routed, retryDelayMs = 0).download(model) { emitted.add(it) }
        ready()
        assertEquals(1, server.requestCount)
    }

    @Test fun temporaryNetworkHandoverKeepsRangeAndCompletesInPlace() {
        var checks = 0
        val transfer = LocalModelTransfer(client, online = { ++checks != 2 }, retryDelayMs = 0)
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes.copyOf(2048)), 500))
        server.enqueue(range(2048))
        transfer.download(model) { emitted.add(it) }
        ready()
        assertEquals(3, checks)
        assertNull(request().getHeader("Range"))
        assertEquals("bytes=2048-", request().getHeader("Range"))
    }

    @Test fun persistentNetworkLossStopsWithResumableBytes() {
        var checks = 0
        val transfer = LocalModelTransfer(client, online = { ++checks == 1 }, retryDelayMs = 0, networkWaitMs = 75)
        server.enqueue(range(0, 1023))
        assertTrue(failDownload(transfer = transfer).contains("网络"))
        assertEquals(1, server.requestCount)
        assertArrayEquals(bytes.copyOf(1024), model.partial.readBytes())
        assertEquals(ModelDownloadState(DownloadPhase.PAUSED, 1024L), downloader().restore(model) {})
        server.enqueue(range(1024))
        runDownload()
        ready()
    }

    @Test fun serverIgnoringRangeRestartsWithoutAppendingWholeFile() {
        model.partial.writeBytes(bytes.copyOf(8888))
        server.enqueue(payload())
        runDownload()
        ready()
        assertEquals("bytes=8888-", request().getHeader("Range"))
    }

    @Test fun unsatisfiableRangeRetriesFullRequestOnce() {
        model.partial.writeBytes(bytes.copyOf(333))
        server.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${model.bytes}"))
        server.enqueue(payload())
        runDownload()
        ready()
        assertEquals("bytes=333-", request().getHeader("Range"))
        assertNull(request().getHeader("Range"))
    }

    @Test fun wrongRangeLengthEncodingOrTotalCannotModifyPrefix() {
        val prefix = bytes.copyOf(200)
        model.partial.writeBytes(prefix)
        for (bad in listOf(
            range(201),
            range(200).setHeader("Content-Range", "bytes 200-65535/65537"),
            range(200).setHeader("Content-Range", "bytes 200-65536/65536"),
            range(200).removeHeader("Content-Range"),
            range(200).setHeader("Content-Encoding", "gzip"),
            payload(bytes.copyOf(10)),
            payload().setHeader("Content-Range", "bytes 0-65535/65536"),
            MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */65537"),
        )) {
            server.enqueue(bad)
            failDownload()
            assertArrayEquals(prefix, model.partial.readBytes())
        }
        assertEquals(8, server.requestCount)
    }

    @Test fun rejectsRepeated416WithoutErasingPartial() {
        model.partial.writeBytes(bytes.copyOf(200))
        repeat(2) { server.enqueue(MockResponse().setResponseCode(416)) }
        failDownload()
        assertEquals(2, server.requestCount)
        assertEquals(200L, model.partial.length())
    }

    @Test fun fullPartAfterDeathVerifiesWithoutNetworkOrFreeSpace() {
        model.partial.writeBytes(bytes)
        downloader(available = 0L, connected = false).download(model) { emitted.add(it) }
        ready()
        assertEquals(0, server.requestCount)
        assertEquals(DownloadPhase.READY, downloader().restore(model) { fail("unnecessary scan") }.phase)
    }

    @Test fun shortChunkedResponseResumesAndOversizedOneNeverPublishes() {
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes + byteArrayOf(1)), 4096))
        failDownload()
        assertEquals(0L, model.progress())
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes.copyOf(4096)), 1024))
        server.enqueue(range(4096))
        runDownload()
        ready()
        repeat(2) { request() }
        assertEquals("bytes=4096-", request().getHeader("Range"))
    }

    @Test fun hashMismatchRemovesUnusablePartAndNeverPublishes() {
        server.enqueue(payload(bytes.reversedArray()))
        assertTrue(failDownload().contains("校验"))
        assertFalse(model.partial.exists())
        assertEquals(1, server.requestCount)
    }

    @Test fun changedFileAndRevisedDigestRequireRevalidation() {
        server.enqueue(payload())
        runDownload()
        ready()
        val changed = model.copy(sha256 = "0".repeat(64))
        assertFalse(changed.installed())
        assertThrows(ModelTransferFailure::class.java) { downloader().restore(changed) {} }
        model.file.writeBytes(bytes.reversedArray())
        assertTrue(model.file.setLastModified(model.file.lastModified() - 60_000))
        assertThrows(ModelTransferFailure::class.java) { downloader().restore(model) {} }
        assertEquals(1, server.requestCount)
    }

    @Test fun replacedFileWithSameSizeAndTimestampInvalidatesUnixReceipt() {
        org.junit.Assume.assumeTrue(Files.getFileStore(folder.root.toPath()).supportsFileAttributeView("unix"))
        server.enqueue(payload())
        runDownload()
        ready()
        val mtime = model.file.lastModified()
        val replacement = File(folder.root, "replacement").apply { writeBytes(bytes.reversedArray()) }
        Files.move(replacement.toPath(), model.file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertTrue(model.file.setLastModified(mtime))
        assertFalse(model.installed())
        assertThrows(ModelTransferFailure::class.java) { downloader().restore(model) {} }
    }

    @Test fun interruptedInstallRecoversVerifiedFileBeforeObsoleteNetworkPart() {
        model.file.writeBytes(bytes)
        model.partial.writeBytes(bytes.copyOf(123))
        val ready = downloader(connected = false).restore(model) { emitted.add(it) }
        assertEquals(ModelDownloadState(DownloadPhase.READY, model.bytes), ready)
        assertEquals(DownloadPhase.VERIFYING, emitted.single().phase)
        assertTrue(model.installed())
        assertFalse(model.partial.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun unwritableReceiptRetainsVerifiedWeightsAndRetriesOffline() {
        server.enqueue(payload())
        assertTrue(model.receipt.mkdir())
        val err = assertThrows(ModelTransferFailure::class.java) { runDownload() }
        assertEquals("无法写入模型文件，请检查手机存储空间", err.message)
        assertArrayEquals(bytes, model.file.readBytes())
        assertFalse(model.installed())
        assertFalse(emitted.any { it.phase == DownloadPhase.READY })
        val offline = downloader(available = 0, connected = false)
        assertThrows(ModelTransferFailure::class.java) { offline.restore(model) { emitted.add(it) } }
        assertFalse(emitted.any { it.phase == DownloadPhase.READY })
        assertTrue(model.receipt.delete())
        offline.download(model) { emitted.add(it) }
        ready()
        assertEquals(1, server.requestCount)
    }

    @Test fun capacityIsLongAndOfflineOrInsufficientSpaceMakesNoRequest() {
        val big = model.copy(bytes = 5_000_000_000L)
        assertTrue(failDownload(big, downloader(available = 4_999_999_999L)).contains("空间"))
        assertTrue(failDownload(transfer = downloader(connected = false)).contains("网络"))
        assertEquals(0, server.requestCount)
    }

    @Test fun pauseDuringVerificationRetainsCompletePartAndResumeNeedsNoNetwork() {
        val transfer = downloader()
        server.enqueue(payload())
        assertThrows(CancellationException::class.java) {
            transfer.download(model) { if (it.phase == DownloadPhase.VERIFYING) transfer.cancel() }
        }
        assertFalse(model.file.exists())
        assertArrayEquals(bytes, model.partial.readBytes())
        runDownload()
        ready()
        assertEquals(1, server.requestCount)
    }

    @Test fun pauseWhileStreamingKeepsBytesForNextExplicitResume() {
        val transfer = downloader()
        server.enqueue(payload().throttleBody(4096, 60, TimeUnit.MILLISECONDS))
        assertThrows(CancellationException::class.java) {
            transfer.download(model) { if (it.phase == DownloadPhase.DOWNLOADING) transfer.cancel() }
        }
        val retained = model.partial.length().toInt()
        assertTrue(retained in 1 until bytes.size)
        assertArrayEquals(bytes.copyOf(retained), model.partial.readBytes())
        server.enqueue(range(retained))
        runDownload()
        ready()
        request()
        assertEquals("bytes=$retained-", request().getHeader("Range"))
    }

    @Test fun expiredTemporaryLinkRefetchesCanonicalResolverAndKeepsRange() {
        model.partial.writeBytes(bytes.copyOf(555))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://xethub.hf.co/expired"))
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "https://us.aws.cdn.hf.co/fresh"))
        server.enqueue(range(555))
        runDownload()
        ready()
        val requests = List(4) { request() }
        assertTrue(requests[2].path.orEmpty().startsWith("/test/resolve/"))
        assertTrue(requests[2].path.orEmpty().endsWith("?download=true"))
        assertTrue(requests.all { it.getHeader("Range") == "bytes=555-" })
    }

    @Test fun boundedRetriesAndFallbackOnlyForSameArtifact() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
        failDownload()
        assertEquals(3, server.requestCount)
        repeat(3) { request() }
        model.partial.writeBytes(bytes.copyOf(200))
        routes { r ->
            when {
                r.sample && !r.fromMirror -> sample(r)
                r.sample || !r.fromMirror -> status(503)
                else -> range(200)
            }
        }
        runDownload(paired)
        ready()
        assertEquals(listOf(false, true), realRequests.map { it.fromMirror })
        assertTrue(realRequests.all { it.getHeader("Range") == "bytes=200-" })
    }

    @Test fun onlyTrustedHttpsOriginsAndBoundedRedirectsAreAllowed() {
        for (bad in listOf("http://hf.co/file", "https://untrustedhf.co/file",
            "https://hf.co.example.org/file", "https://hf.co:8080/file", "https://a:b@hf.co/file")) {
            failDownload(model.copy(urls = listOf(bad)))
        }
        assertEquals(0,server.requestCount)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://hf.co/clear"))
        failDownload()
        repeat(6) { server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/again")) }
        failDownload()
        assertEquals(7,server.requestCount)
    }

    @Test fun importsRenamedDocumentWithUnknownLengthAndNoNetwork() {
        val chosen = File(folder.root, "test (1).litertlm").apply { writeBytes(bytes) }
        val prefix = bytes.copyOf(200)
        model.partial.writeBytes(prefix)
        chosen.inputStream().use { input ->
            downloader(connected = false).importFile(model, input, -1L) {
                if (it.phase != DownloadPhase.READY) {
                    assertFalse(model.file.exists())
                    assertArrayEquals(prefix, model.partial.readBytes())
                }
                emitted.add(it)
            }
        }
        ready()
        assertArrayEquals(bytes,chosen.readBytes())
        assertFalse(model.incoming.exists())
        assertEquals(0,server.requestCount)
    }

    @Test fun badImportLengthHashAndCapacityLeaveResumableNetworkDataUntouched() {
        val prefix = bytes.copyOf(200)
        model.partial.writeBytes(prefix)
        for ((data, size) in listOf(
            bytes to model.bytes + 1L,
            bytes.copyOf(bytes.size - 1) to -1L,
            bytes.reversedArray() to model.bytes,
            (bytes + 7.toByte()) to -1L,
        )) {
            assertThrows(ModelTransferFailure::class.java) {
                downloader().importFile(model, data.inputStream(), size) { emitted.add(it) }
            }
            assertArrayEquals(prefix, model.partial.readBytes())
            assertFalse(model.file.exists())
            assertFalse(model.incoming.exists())
            assertFalse(model.receipt.exists())
        }
        assertThrows(ModelTransferFailure::class.java) {
            downloader(available = 0L).importFile(model, bytes.inputStream(), model.bytes) {}
        }
        assertEquals(0,server.requestCount)
        server.enqueue(range(prefix.size))
        runDownload()
        ready()
        assertEquals("bytes=200-", request().getHeader("Range"))
    }

    @Test fun cancelledImportAndStaleProviderCopyRestoreOriginalNetworkProgress() {
        val prefix = bytes.copyOf(50)
        model.partial.writeBytes(prefix)
        val transfer = downloader()
        assertThrows(CancellationException::class.java) {
            transfer.importFile(model, bytes.inputStream(), model.bytes) {
                if (it.phase == DownloadPhase.VERIFYING) transfer.cancel()
            }
        }
        assertFalse(model.file.exists())
        assertFalse(model.incoming.exists())
        model.incoming.writeBytes(bytes.copyOf(1024))
        assertEquals(ModelDownloadState(DownloadPhase.PAUSED, prefix.size.toLong()), downloader().restore(model) {})
        assertFalse(model.incoming.exists())
        assertArrayEquals(prefix,model.partial.readBytes())
        assertEquals(0,server.requestCount)
    }

    @Test fun importProviderFailureDoesNotPublishUriOrDiscardPreviousBytes() {
        val prefix = bytes.copyOf(55)
        model.partial.writeBytes(prefix)
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("content://documents/private-name")
        }
        val failure = assertThrows(ModelTransferFailure::class.java) {
            downloader().importFile(model, input, -1L) {}
        }
        assertFalse(failure.message.orEmpty().contains("documents"))
        assertArrayEquals(prefix, model.partial.readBytes())
        assertFalse(model.incoming.exists())
        assertFalse(model.file.exists())
        assertEquals(0,server.requestCount)
    }

    @Test fun stoppingImportCanDeferSlowProviderCloseOffTheUiThread() {
        val transfer = downloader()
        var scheduled: (() -> Unit)? = null
        var closed = false
        val input = object : java.io.InputStream() {
            override fun read(): Int = error("unexpected single byte read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                transfer.cancel { scheduled = it }
                return 1
            }
            override fun close() { closed = true }
        }
        assertThrows(CancellationException::class.java) {
            transfer.importFile(model, input, -1L) {}
        }
        assertFalse(closed)
        checkNotNull(scheduled).invoke()
        assertTrue(closed)
        assertFalse(model.incoming.exists())
        assertFalse(model.file.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun deletingOneModelClearsOnlyItsFiles() {
        server.enqueue(payload())
        runDownload()
        ready()
        model.partial.writeBytes(bytes.copyOf(200))
        model.incoming.writeBytes(bytes.copyOf(100))
        val otherModel = File(folder.root, "other.litertlm").apply { writeText("keep") }
        model.delete()
        assertFalse(model.file.exists())
        assertFalse(model.receipt.exists())
        assertFalse(model.partial.exists())
        assertFalse(model.incoming.exists())
        assertEquals("keep", otherModel.readText())
        assertEquals(DownloadPhase.AVAILABLE, downloader().restore(model) {}.phase)
    }

    @Test fun parallelSamplesAtTheSavedOffsetPickTheFirstCompleteBodyNotFirstHeaders() {
        val n = 2113
        val both = CountDownLatch(2)
        val cancelled = CountDownLatch(1)
        val tested = client.newBuilder().eventListener(object : EventListener() {
            override fun canceled(call: Call) {
                if (call.request().url.host == "huggingface.co") cancelled.countDown()
            }
        }).build()
        model.partial.writeBytes(bytes.copyOf(n))
        routes { r ->
            when {
                !r.sample -> range(n)
                else -> {
                    both.countDown()
                    if (!both.await(2, TimeUnit.SECONDS)) status(403)
                    else if (r.fromMirror) sample(r)
                    else sample(r).setBodyDelay(1, TimeUnit.SECONDS)
                }
            }
        }
        LocalModelTransfer(tested, retryDelayMs = 0).download(paired) { emitted.add(it) }
        ready()
        val samples = traffic.filter { it.sample }
        assertEquals(2, samples.size)
        assertTrue(samples.all { it.getHeader("Range") == "bytes=$n-${bytes.lastIndex}" })
        assertTrue(realRequests.single().fromMirror)
        assertEquals("bytes=$n-", realRequests.single().getHeader("Range"))
        assertTrue(cancelled.await(2, TimeUnit.SECONDS))
        assertTrue(traffic.all { it.method == "GET" && it.getHeader("Authorization") == null &&
            it.getHeader("Cookie") == null && it.getHeader("Accept-Encoding") == "identity" })
    }

    @Test fun oneBoundedSamplePerOriginAndOnlyOneUnboundedGet() {
        val data = ByteArray(211_000) { (it * 13).toByte() }
        model = model.copy(bytes = data.size.toLong(), sha256 = digest(data))
        val both = CountDownLatch(2)
        routes { r ->
            if (!r.sample) payload(data) else {
                both.countDown()
                both.await(2, TimeUnit.SECONDS)
                payload(data.copyOf(65536)).setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-65535/${data.size}")
            }
        }
        runDownload(paired)
        assertArrayEquals(data, model.file.readBytes())
        assertTrue(model.installed())
        assertEquals(2, traffic.count { it.getHeader("Range") == "bytes=0-65535" })
        assertNull(realRequests.single().getHeader("Range"))
    }

    @Test fun stallsInBothSamplesDoNotHoldTheDownloadAndLateResponsesCannotWrite() {
        val blocked = CountDownLatch(1)
        val timedOut = AtomicBoolean()
        routes { r ->
            if (r.sample) {
                if (!blocked.await(3, TimeUnit.SECONDS)) timedOut.set(true)
                sample(r)
            } else {
                blocked.countDown()
                payload()
            }
        }
        try {
            LocalModelTransfer(client, retryDelayMs = 0, probeTimeoutMs = 250).download(paired) { emitted.add(it) }
            ready()
            assertFalse(timedOut.get())
            assertFalse(realRequests.single().fromMirror)
        } finally {
            blocked.countDown()
        }
    }

    @Test fun pauseWhileBothProbesAreOpenCancelsThemAndDoesNotRequestAFullFile() {
        val both = CountDownLatch(2)
        val stopped = CountDownLatch(2)
        val pending = CountDownLatch(1)
        val observed = client.newBuilder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { stopped.countDown() }
        }).build()
        val initial = bytes.copyOf(9876)
        model.partial.writeBytes(initial)
        routes { r ->
            both.countDown()
            pending.await(4, TimeUnit.SECONDS)
            if (r.sample) sample(r) else payload()
        }
        val transfer = LocalModelTransfer(observed, retryDelayMs = 0)
        val thread = Executors.newSingleThreadExecutor()
        try {
            val future = thread.submit<Boolean> {
                try {
                    transfer.download(paired) { emitted.add(it) }
                    false
                } catch (_: CancellationException) { true }
            }
            assertTrue(both.await(2, TimeUnit.SECONDS))
            transfer.cancel()
            assertTrue(future.get(2, TimeUnit.SECONDS))
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            assertTrue(realRequests.isEmpty())
            assertArrayEquals(initial, model.partial.readBytes())
            assertFalse(model.file.exists())
            assertTrue(emitted.isEmpty())
        } finally {
            pending.countDown()
            thread.shutdownNow()
        }
    }

    @Test fun lossOfNetworkDuringSelectionStopsBeforeTheRealGetAndRetainsPrefix() {
        val initial = bytes.copyOf(4888)
        model.partial.writeBytes(initial)
        val online = AtomicBoolean(true)
        routes { r ->
            online.set(false)
            if (r.sample) sample(r) else status(500)
        }
        assertTrue(failDownload(paired, LocalModelTransfer(client, online = online::get, retryDelayMs = 0, networkWaitMs = 75)).contains("网络"))
        assertTrue(realRequests.isEmpty())
        assertArrayEquals(initial, model.partial.readBytes())
    }

    @Test fun offlineLowStorageCompletePartAndSingleUniqueSourceSkipTheRace() {
        assertTrue(failDownload(paired, downloader(available = 0)).contains("空间"))
        assertTrue(failDownload(paired, downloader(connected = false)).contains("网络"))
        model.partial.writeBytes(bytes)
        downloader(connected = false).download(paired) { emitted.add(it) }
        ready()
        assertEquals(0, server.requestCount)
        model.delete()
        server.enqueue(payload())
        runDownload(model.copy(urls = listOf(source, source)))
        ready()
        assertEquals(1, server.requestCount)
        assertNull(request().getHeader("Range"))
    }

    @Test fun partialResponseSwitchesToTheOtherResolverAtTheWrittenOffset() {
        routes { r ->
            when {
                r.sample && !r.fromMirror -> sample(r)
                r.sample -> status(403)
                !r.fromMirror -> MockResponse().setChunkedBody(Buffer().write(bytes.copyOf(4096)), 777)
                else -> range(4096)
            }
        }
        runDownload(paired)
        ready()
        assertEquals(listOf(false, true), realRequests.map { it.fromMirror })
        assertEquals(listOf(null, "bytes=4096-"), realRequests.map { it.getHeader("Range") })
    }

    @Test fun serverRejectsRangeThenFullBodyIsInterruptedResumeUsesNewOffset() {
        model.partial.writeBytes(bytes.copyOf(200))
        server.enqueue(status(416))
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes.copyOf(4096)), 777))
        server.enqueue(range(4096))
        runDownload()
        ready()
        assertEquals(listOf("bytes=200-", null, "bytes=4096-"), List(3) { request().getHeader("Range") })
    }

    @Test fun slowTricklingBodyYieldsOnceToAnotherSourceWithoutDiscardingBytes() {
        routes { r ->
            when {
                r.sample && !r.fromMirror -> sample(r)
                r.sample -> status(403)
                !r.fromMirror -> payload().throttleBody(512, 40, TimeUnit.MILLISECONDS)
                else -> range(r.offset)
            }
        }
        LocalModelTransfer(client, retryDelayMs = 0, slowWindowMs = 350).download(paired) { emitted.add(it) }
        ready()
        assertEquals(listOf(false, true), realRequests.map { it.fromMirror })
        assertTrue(realRequests.last().offset in 1 until bytes.size)
    }

    @Test fun ignoredOrMalformedRangeNeverClobbersSavedBytesBeforeTryingTheAlternate() {
        val prefix = bytes.copyOf(555)
        for (bad in listOf(
            payload(bytes.reversedArray()), status(416), range(556),
            range(555).setHeader("Content-Range", "bytes 555-65535/65537"),
            range(555).setHeader("Content-Length", bytes.size),
            range(555).setHeader("Content-Encoding", "gzip"),
            redirect("https://modelscope.cn/cross-family"),
        )) {
            traffic.clear()
            model.partial.writeBytes(prefix)
            val preserved = AtomicBoolean()
            routes { r ->
                when {
                    r.sample && !r.fromMirror -> sample(r)
                    r.sample -> status(404)
                    !r.fromMirror -> bad
                    else -> {
                        preserved.set(model.partial.readBytes().contentEquals(prefix))
                        range(555)
                    }
                }
            }
            runDownload(paired)
            ready()
            assertTrue(preserved.get())
            assertEquals(listOf(false, true), realRequests.map { it.fromMirror })
            assertTrue(realRequests.all { it.getHeader("Range") == "bytes=555-" })
            model.delete()
        }
    }

    @Test fun corruptedCombinedFileStopsAfterHashFailureWithoutRefetchingSeveralGb() {
        model.partial.writeBytes(ByteArray(200) { 3 })
        routes { r -> if (r.sample) sample(r) else range(200) }
        assertTrue(failDownload(paired).contains("校验"))
        assertFalse(model.partial.exists())
        assertEquals(1, realRequests.size)
        assertEquals(1, emitted.count { it.phase == DownloadPhase.VERIFYING })
        val failedRoute = realRequests.single().fromMirror
        routes { payload() }
        runDownload(paired)
        ready()
        assertEquals(!failedRoute, realRequests.last().fromMirror)
        assertEquals(2, realRequests.size)
    }

    @Test fun modelScopeOnlyFollowsApprovedCdnHostsAndDoesNotForwardToHuggingFace() {
        val ms = model.copy(urls = listOf(mirror))
        for (bad in listOf(
            "https://huggingface.co/resolver", "https://cdn.hf.co/download",
            "https://user:pass@modelscope.cn/file", "https://modelscope.cn:8443/file",
            "https://cdn-lfs-cn-1.modelscope.cn.invalid/file", "https://random.modelscope.cn/file",
            "https://cdn-lfs-cn-x.modelscope.cn/file", "http://cdn-lfs-cn-1.modelscope.cn/file",
        )) {
            server.enqueue(redirect(bad))
            assertTrue(failDownload(ms).contains("信任"))
            request()
        }
        server.enqueue(redirect(mirror))
        assertTrue(failDownload().contains("信任"))
        request()
        model.partial.writeBytes(bytes.copyOf(500))
        server.enqueue(redirect("https://cdn-lfs-cn-1.modelscope.cn/download?temporary=1"))
        server.enqueue(redirect("https://cdn-lfs-cn-27.modelscope.cn/download2"))
        server.enqueue(range(500))
        runDownload(ms)
        ready()
        val steps = List(3) { request() }
        assertEquals(listOf("/models/test/resolve/revision/gemma.litertlm", "/download?temporary=1", "/download2"),
            steps.map { it.path })
        assertTrue(steps.all { it.getHeader("Range") == "bytes=500-" })
    }
    @Test fun manualRetryPrefersTheAlternateButCanStillUseTheOriginalAfterAMixedHashFailure() {
        model.partial.writeBytes(ByteArray(200) { 42 })
        routes { r -> when {
            r.fromMirror -> status(503)
            r.sample -> sample(r)
            else -> range(200)
        } }
        assertTrue(failDownload(paired).contains("校验"))
        assertEquals(listOf(false), realRequests.map { it.fromMirror })
        assertFalse(model.partial.exists())
        routes { r -> if (r.fromMirror) status(503) else payload() }
        runDownload(paired)
        ready()
        assertEquals(listOf(false, true, false), realRequests.map { it.fromMirror })
        assertTrue(realRequests.drop(1).all { it.getHeader("Range") == null })
    }

    @Test fun cancellingAnActualTransferNeverStartsAnAutomaticRetryOrTouchesTheOtherResolver() {
        val transfer = downloader()
        routes { r -> when {
            r.sample && r.fromMirror -> status(405)
            r.sample -> sample(r)
            else -> range(0, 4095)
        } }
        assertThrows(CancellationException::class.java) {
            transfer.download(paired) {
                if (it.phase == DownloadPhase.DOWNLOADING) transfer.cancel()
                emitted.add(it)
            }
        }
        assertEquals(listOf(false), realRequests.map { it.fromMirror })
        assertArrayEquals(bytes.copyOf(4096), model.partial.readBytes())
        assertFalse(model.file.exists())
        routes { r -> if (r.sample) sample(r) else range(4096) }
        runDownload(paired)
        ready()
        assertEquals(2, realRequests.size)
    }

    @Test fun resumesLargeTransferAfterMultipleSeparateHandoffs() {
        // Each gateway serves a valid MiB but terminates the chunked body before the promised end.
        val chunk = 1024 * 1024
        val data = ByteArray(4 * chunk + 513) { ((it * 7) xor (it shr 20)).toByte() }
        val large = paired.copy(bytes = data.size.toLong(), sha256 = digest(data))
        routes { r ->
            val start = r.offset
            val end = if (r.sample) r.getHeader("Range")!!.substringAfter('-').toInt() else data.lastIndex
            val length = minOf(chunk, end - start + 1)
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes $start-$end/${data.size}")
                .setChunkedBody(Buffer().write(data, start, length), 16384)
        }
        runDownload(large)
        assertEquals((0..4).map { it * chunk }, realRequests.map { it.offset })
        assertArrayEquals(data, large.file.readBytes())
        assertTrue(large.installed())
        assertEquals(1, emitted.count { it.phase == DownloadPhase.READY })
    }

    @Test fun aTrickleDoesNotGrantUnlimitedRetries() {
        routes { r ->
            if (r.sample) sample(r)
            else MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes ${r.offset}-${bytes.lastIndex}/${bytes.size}")
                .setChunkedBody(Buffer().write(bytes, r.offset, 1), 1)
        }
        failDownload(paired)
        assertEquals(listOf(0, 1, 2), realRequests.map { it.offset })
        assertArrayEquals(bytes.copyOf(3), model.partial.readBytes())
    }


    @Test fun dualOutageStopsAtThreeFailedRealRequestsAndPreservesTheExactPart() {
        val prefix = bytes.copyOf(80)
        model.partial.writeBytes(prefix)
        routes { status(503) }
        failDownload(paired)
        assertEquals(listOf(false, true, false), realRequests.map { it.fromMirror })
        assertTrue(realRequests.all { it.getHeader("Range") == "bytes=80-" })
        assertArrayEquals(prefix, model.partial.readBytes())
        assertEquals(5, server.requestCount)
    }

    @Test fun noRepeatedFullRestartsWhenBothResolversIgnoreRange() {
        model.partial.writeBytes(bytes.copyOf(100))
        val requests = AtomicInteger()
        routes { r -> when {
            r.sample -> status(403)
            requests.incrementAndGet() == 2 -> MockResponse().setChunkedBody(Buffer().write(bytes.copyOf(1024)), 500)
            else -> payload()
        } }
        failDownload(paired)
        assertEquals(listOf("bytes=100-", "bytes=100-", "bytes=1024-"), realRequests.map { it.getHeader("Range") })
        assertArrayEquals(bytes.copyOf(1024), model.partial.readBytes())
    }

    @Test fun badProbeHeadersOrShortSamplesCannotWinAndDoNotAlterLocalBytes() {
        val n = 1500
        val prefix = bytes.copyOf(n)
        for (bad in listOf(
            payload(), range(n + 1), range(n, n + 3),
            range(n).setHeader("Content-Encoding", "gzip"),
            range(n).setHeader("Content-Range", "bytes 1500-65535/65537"),
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 1500-65535/65536")
                .setChunkedBody(Buffer().write(bytes.copyOf(34)), 17),
        )) {
            model.partial.writeBytes(prefix)
            traffic.clear()
            val badStarted = CountDownLatch(1)
            val untouched = AtomicBoolean()
            routes { r ->
                if (!r.sample) {
                    untouched.set(model.partial.readBytes().contentEquals(prefix))
                    range(n)
                } else if (r.fromMirror) {
                    badStarted.await(2, TimeUnit.SECONDS)
                    sample(r).setBodyDelay(50, TimeUnit.MILLISECONDS)
                } else {
                    badStarted.countDown()
                    bad
                }
            }
            runDownload(paired)
            ready()
            assertTrue(untouched.get())
            assertTrue(realRequests.single().fromMirror)
            model.delete()
        }
    }

    @Test fun aLocalWriteFailureDoesNotRetryFromAnotherOrigin() {
        assertTrue(model.partial.mkdir())
        routes { r -> if (r.sample) sample(r) else range(r.offset) }
        assertTrue(failDownload(paired).contains("写入"))
        assertEquals(1, realRequests.size)
    }

    @Test fun slowButUsableSourceCanFinishWhenTheBackupIsUnavailable() {
        val used = AtomicInteger()
        routes { r ->
            when {
                r.fromMirror -> status(503)
                r.sample -> sample(r)
                used.getAndIncrement() == 0 -> payload().throttleBody(512, 40, TimeUnit.MILLISECONDS)
                else -> range(r.offset)
            }
        }
        LocalModelTransfer(client, retryDelayMs = 0, slowWindowMs = 350).download(paired) { emitted.add(it) }
        ready()
        assertEquals(listOf(false, true, false), realRequests.map { it.fromMirror })
        assertTrue(realRequests.last().offset in 1 until bytes.size)
        assertEquals(realRequests[1].offset, realRequests[2].offset)
    }

    @Test fun fullOnlySourceRemainsUsableOnceAfterTheOtherCannotResume() {
        for (code in listOf(200, 416)) {
            model.partial.writeBytes(bytes.copyOf(2400))
            traffic.clear()
            routes { r ->
                when {
                    r.fromMirror -> status(503)
                    r.sample -> sample(r)
                    r.offset > 0 && code == 416 -> status(416)
                    else -> payload()
                }
            }
            runDownload(paired)
            ready()
            assertEquals(listOf(false, true, false), realRequests.map { it.fromMirror })
            assertEquals(listOf("bytes=2400-", "bytes=2400-", null), realRequests.map { it.getHeader("Range") })
            model.delete()
        }
    }

    @Test fun pauseInterruptsTheRetryDelayAndDoesNotLaunchAnotherRequest() {
        val backingOff = CountDownLatch(1)
        val observed = client.newBuilder().eventListener(object : EventListener() {
            override fun callEnd(call: Call) {
                if (call.request().header("Range") == null && realRequests.size == 2) backingOff.countDown()
            }
        }).build()
        routes { status(503) }
        val thread = Executors.newSingleThreadExecutor()
        val transfer = LocalModelTransfer(observed, retryDelayMs = 15_000)
        try {
            val task = thread.submit<Boolean> {
                try {
                    transfer.download(paired) { emitted.add(it) }
                    false
                } catch (_: CancellationException) { true }
            }
            assertTrue(backingOff.await(2, TimeUnit.SECONDS))
            transfer.cancel()
            assertTrue(task.get(2, TimeUnit.SECONDS))
            assertEquals(2, realRequests.size)
        } finally {
            transfer.cancel()
            thread.shutdownNow()
        }
    }

    @Test fun largeTotalsAndModelScopeRedirectsKeepExactRangesAndNeverReuseAProbeSignature() {
        val total = 3_486_040_064L
        val saved = bytes.copyOf(3150)
        val n = saved.size
        model = model.copy(bytes = total)
        model.partial.writeBytes(saved)
        val transfer = downloader()
        routes { r ->
            when {
                r.fromMirror -> redirect("https://cdn-lfs-cn-1.modelscope.cn/pinned?step=" +
                    if (r.sample) "probe" else "transfer")
                r.path.orEmpty().startsWith("/pinned?") -> payload().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $n-${n + bytes.lastIndex}/$total")
                else -> status(404)
            }
        }
        assertThrows(CancellationException::class.java) {
            transfer.download(paired) {
                if (it.phase == DownloadPhase.DOWNLOADING) transfer.cancel()
            }
        }
        val ms = traffic.filter { it.fromMirror || it.path.orEmpty().startsWith("/pinned?") }
        assertEquals(listOf("/models/test/resolve/revision/gemma.litertlm", "/pinned?step=probe",
            "/models/test/resolve/revision/gemma.litertlm", "/pinned?step=transfer"), ms.map { it.path })
        assertTrue(ms.take(2).all { it.getHeader("Range") == "bytes=$n-${n + bytes.lastIndex}" })
        assertTrue(ms.takeLast(2).all { it.getHeader("Range") == "bytes=$n-" })
        assertArrayEquals(saved + bytes, model.partial.readBytes())
        assertFalse(model.file.exists())
    }

    @Test fun allOriginsAreValidatedBeforeAnyWorkAndNoUnboundedFanOutIsPossible() {
        for (urls in listOf(
            listOf(source, "https://untrusted.invalid/object"),
            listOf(mirror, "http://huggingface.co/test"),
            listOf(mirror, source, "https://files.hf.co/test"),
        )) failDownload(model.copy(urls = urls))
        assertEquals(0, server.requestCount)
    }

    @Test fun fullFallbackComparesAMultiBufferPrefixInPlaceAndAppendsOnlyTheTail() {
        val data = ByteArray(1_340_123) { (it * 29).toByte() }
        val saved = data.copyOf(1_148_288)
        model = model.copy(bytes = data.size.toLong(), sha256 = digest(data))
        model.partial.writeBytes(saved)
        server.enqueue(payload(data))
        downloader().download(model) {
            if (it.comparingBytes != null) {
                assertEquals(saved.size.toLong(), it.bytes)
                assertArrayEquals(saved, model.partial.readBytes())
                assertFalse(model.incoming.exists())
            }
            assertTrue(it.bytes >= saved.size)
            emitted.add(it)
        }
        assertTrue(emitted.any { it.comparingBytes != null })
        assertTrue(model.installed())
        assertArrayEquals(data, model.file.readBytes())
        assertEquals(1, server.requestCount)
    }

    @Test fun interruptedFullReplayAfterBothSitesIgnoreRangeCannotShrinkTheOldPart() {
        val before = bytes.copyOf(57_001)
        model.partial.writeBytes(before)
        val steps = AtomicInteger()
        routes { r ->
            when {
                r.sample -> status(403)
                steps.incrementAndGet() == 1 -> payload()
                else -> MockResponse().setChunkedBody(Buffer().write(bytes.copyOf(3500)), 133)
            }
        }
        failDownload(paired)
        assertArrayEquals(before, model.partial.readBytes())
        assertTrue(realRequests.size <= 3)
        assertTrue(emitted.all { it.bytes >= before.size })
        assertEquals(ModelDownloadState(DownloadPhase.PAUSED, before.size.toLong()), downloader().restore(model) {})
        routes { r -> if (r.sample) sample(r) else range(before.size) }
        runDownload(paired)
        ready()
    }

    @Test fun shortZeroBased206After416NeverReplacesTheOriginalResumePosition() {
        val before = bytes.copyOf(50_000)
        model.partial.writeBytes(before)
        server.enqueue(status(416))
        server.enqueue(range(0, 123))
        failDownload()
        assertArrayEquals(before, model.partial.readBytes())
        assertEquals(listOf("bytes=50000-", null), List(2) { request().getHeader("Range") })
        assertEquals(2, server.requestCount)
    }

    @Test fun prefixDisagreementKeepsOriginalBytesAndAnExplicitRetryCanUseTheOtherSite() {
        val original = bytes.copyOf(33_678)
        model.partial.writeBytes(original)
        val bad = bytes.clone().also { it[original.lastIndex]++ }
        routes { r -> when {
            r.sample && !r.fromMirror -> sample(r)
            r.sample -> status(503)
            !r.fromMirror -> status(404)
            else -> payload(bad)
        } }
        assertEquals(LocalModelTransfer.PREFIX_CONFLICT, failDownload(paired))
        assertArrayEquals(original, model.partial.readBytes())
        assertEquals(3, realRequests.size)
        routes { r -> if (r.fromMirror) status(503) else range(original.size) }
        runDownload(paired)
        ready()
        assertFalse(realRequests.last().fromMirror)
        assertEquals("bytes=33678-", realRequests.last().getHeader("Range"))
    }

    @Test fun anOverlongFullReplayRollsBackOnlyItsNewBytes() {
        val before = bytes.copyOf(25_891)
        model.partial.writeBytes(before)
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(bytes + 11.toByte()), 200))
        failDownload()
        assertArrayEquals(before, model.partial.readBytes())
        assertEquals(1, server.requestCount)
    }

    @Test fun pauseWhileComparingPreservesTheExistingPartAfterRestart() {
        val before = bytes.copyOf(44_444)
        model.partial.writeBytes(before)
        val transfer = downloader()
        server.enqueue(payload().throttleBody(1024, 20, TimeUnit.MILLISECONDS))
        assertThrows(CancellationException::class.java) {
            transfer.download(model) {
                emitted.add(it)
                if ((it.comparingBytes ?: 0L) > 0L) transfer.cancel()
            }
        }
        assertTrue(emitted.any { (it.comparingBytes ?: 0L) > 0L })
        assertArrayEquals(before, model.partial.readBytes())
        assertEquals(ModelDownloadState(DownloadPhase.PAUSED, before.size.toLong()), downloader().restore(model) {})
        assertEquals(1, server.requestCount)
    }

    @Test fun networkWaitSurvivesMoreThanThreeOfflinePollsWithoutConsumingRequestRetries() {
        val before = bytes.copyOf(1000)
        model.partial.writeBytes(before)
        var checks = 0
        val transfer = LocalModelTransfer(client, retryDelayMs = 0, networkWaitMs = 6_000, online = {
            ++checks !in 2..5
        })
        server.enqueue(status(503))
        server.enqueue(status(503))
        server.enqueue(range(before.size))
        transfer.download(model) {
            if (it.waitingForNetwork) {
                assertEquals(before.size.toLong(), it.bytes)
                assertEquals(DownloadPhase.DOWNLOADING, it.phase)
                assertEquals(1, server.requestCount)
            }
            emitted.add(it)
        }
        ready()
        val waiting = emitted.indexOfFirst { it.waitingForNetwork }
        assertTrue(waiting >= 0)
        assertEquals(ModelDownloadState(DownloadPhase.DOWNLOADING, before.size.toLong()), emitted[waiting + 1])
        assertEquals(3, server.requestCount)
        repeat(3) { assertEquals("bytes=1000-", request().getHeader("Range")) }
    }

    @Test fun pauseInterruptsTheWholeOfflineGraceImmediatelyWithoutAnyRequests() {
        val blocked = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val transfer = LocalModelTransfer(client, online = { false })
        val before = bytes.copyOf(1024)
        model.partial.writeBytes(before)
        try {
            val task = worker.submit<Boolean> {
                try {
                    transfer.download(paired) {
                        if (it.waitingForNetwork) blocked.countDown()
                    }
                    false
                } catch (_: CancellationException) { true }
            }
            assertTrue(blocked.await(2, TimeUnit.SECONDS))
            transfer.cancel()
            assertTrue(task.get(2, TimeUnit.SECONDS))
            assertEquals(0, server.requestCount)
            assertArrayEquals(before, model.partial.readBytes())
        } finally {
            transfer.cancel()
            worker.shutdownNow()
        }
    }

    @Test fun timeoutLeavesThePrefixAtRestAndNoDeferredRequestIsScheduled() {
        val before = bytes.copyOf(2011)
        model.partial.writeBytes(before)
        val online = AtomicBoolean(false)
        val transfer = LocalModelTransfer(client, online = online::get, networkWaitMs = 100)
        assertTrue(failDownload(paired, transfer).contains("网络"))
        assertTrue(emitted.single().waitingForNetwork)
        online.set(true)
        assertEquals(0, server.requestCount)
        assertArrayEquals(before, model.partial.readBytes())
        assertEquals(ModelDownloadState(DownloadPhase.PAUSED, before.size.toLong()), downloader().restore(model) {})
    }

    @Test fun durableAndComparisonProgressDoNotConfuseSavedBytesWithCheckedBytes() {
        val normal = ModelDownloadState(DownloadPhase.DOWNLOADING, bytes = 1_743_020_032L)
        val full = 3_486_040_064L
        assertEquals(50, normal.percent(full))
        assertEquals(50, normal.copy(waitingForNetwork = true).percent(full))
        assertEquals(50, normal.copy(queued = true).percent(full))
        val check = normal.copy(comparingBytes = 435_755_008L)
        assertEquals(25, check.percent(full))
        assertEquals(0.25f, check.fraction(full), 0.00001f)
        assertEquals(normal.bytes, check.bytes)
        assertEquals(100, check.copy(comparingBytes = Long.MAX_VALUE).percent(full))
        assertEquals(0, check.copy(bytes = 0).percent(full))
        assertEquals(0, normal.copy(bytes = -5L).percent(full))
    }

    @Test fun useAValidFullResponseWhenTheOtherRouteJustFailedAtThisOffset() {
        model.partial.writeBytes(bytes.copyOf(3191))
        routes { r -> when {
            r.sample && !r.fromMirror -> sample(r)
            r.sample -> status(503)
            !r.fromMirror -> status(404)
            else -> payload()
        } }
        runDownload(paired)
        ready()
        assertEquals(listOf(false, true), realRequests.map { it.fromMirror })
        assertTrue(realRequests.all { it.getHeader("Range") == "bytes=3191-" })
    }

    @Test fun queuedPausedAndFinishedTasksAreNeverShownAsTheActiveNotification() {
        val state = ModelDownloadState(DownloadPhase.DOWNLOADING, 2056)
        assertFalse(state.copy(queued = true).activeTransfer)
        assertTrue(state.activeTransfer)
        assertTrue(state.copy(comparingBytes = 0).activeTransfer)
        assertTrue(state.copy(waitingForNetwork = true).activeTransfer)
        assertTrue(state.copy(phase = DownloadPhase.VERIFYING).activeTransfer)
        for (phase in listOf(DownloadPhase.AVAILABLE, DownloadPhase.PAUSED, DownloadPhase.ERROR, DownloadPhase.READY)) {
            assertFalse(state.copy(phase = phase).activeTransfer)
        }
    }

    @Test fun recentRateUsesOnlyDeltasSmoothsBurstsAndRestartsAfterStallsOrPositionChanges() {
        val meter = DownloadRate(DownloadSite.HUGGING_FACE, 200_000, 0L)
        val startup = meter.progress(300_000, 250_000_000L)
        assertNull(startup.bytesPerSecond)
        assertEquals("Hugging Face", startup.routeLine(false))
        val steady = meter.progress(1_200_000, 500_000_000L)
        assertEquals(2_000_000L, steady.bytesPerSecond)
        assertEquals("Hugging Face · 2.00 MB/s", steady.routeLine(false))
        val drop = meter.progress(1_700_000, 1_000_000_000L)
        assertEquals(1_800_000L, drop.bytesPerSecond)
        assertEquals(drop.bytesPerSecond, meter.progress(1_720_000, 1_100_000_000L).bytesPerSecond)
        val later = meter.progress(2_200_000, 6_000_000_000L)
        assertEquals("Hugging Face · 100.0 KB/s", later.routeLine(false))
        assertNull(meter.progress(2_200_000, 6_500_000_000L).bytesPerSecond)
        assertNull(meter.progress(15, 7_000_000_000L).bytesPerSecond)
        meter.restart(3_000_000_000L, 30_000_000_000L)
        assertNull(meter.progress(3_000_000_000L, 30_000_000_001L).bytesPerSecond)
        assertEquals("Hugging Face · 1.00 MB/s",
            meter.progress(3_001_000_000L, 31_000_000_000L).routeLine(false))
    }

    @Test fun networkOnlyDetailCannotLeakIntoWaitImportVerificationOrTerminalStates() {
        val active = ModelDownloadState(DownloadPhase.DOWNLOADING, 780, site = DownloadSite.MODEL_SCOPE,
            bytesPerSecond = 13_500L)
        assertEquals("ModelScope · 13.5 KB/s", active.routeLine(false))
        assertNull(active.routeLine(true))
        assertNull(active.copy(site = null).routeLine(false))
        assertNull(active.copy(waitingForNetwork = true).routeLine(false))
        assertNull(active.copy(queued = true).routeLine(false))
        assertNull(active.copy(comparingBytes = 20).routeLine(false))
        for (phase in DownloadPhase.entries.filter { it != DownloadPhase.DOWNLOADING }) {
            assertNull(active.copy(phase = phase).routeLine(false))
        }
        assertEquals("ModelScope", active.copy(bytesPerSecond = 0L).routeLine(false))
        assertEquals("ModelScope · <0.1 KB/s", active.copy(bytesPerSecond = 92L).routeLine(false))
        downloader(connected = false).importFile(model, bytes.inputStream(), model.bytes) { emitted.add(it) }
        ready()
        assertTrue(emitted.all { it.site == null && it.bytesPerSecond == null && it.routeLine(false) == null })
    }

    @Test fun afterARealRouteChangeNoBytesOrSpeedFromTheOldSiteAreCountedAgain() {
        routes { r -> when {
            r.sample && !r.fromMirror -> sample(r)
            r.sample -> status(403)
            !r.fromMirror -> MockResponse().setChunkedBody(Buffer().write(bytes.copyOf(24576)), 4096)
                .throttleBody(1024, 40, TimeUnit.MILLISECONDS)
            else -> range(r.offset)
        } }
        runDownload(paired)
        ready()
        val first = emitted.indexOfLast { it.site == DownloadSite.HUGGING_FACE }
        val second = emitted.indexOfFirst { it.site == DownloadSite.MODEL_SCOPE }
        assertTrue(first >= 0 && second > first)
        assertTrue(emitted[first].bytesPerSecond!! > 0)
        assertTrue(emitted.subList(first + 1, second).any { it.site == null && it.bytesPerSecond == null })
        assertNull(emitted[second].bytesPerSecond)
        assertEquals(24576, realRequests.last().offset)
        assertTrue(emitted.takeLast(2).all { it.site == null && it.bytesPerSecond == null })
    }

    @Test fun progressExposesOnlyTheFixedPublicSiteNameAndNeverSignedRedirects() {
        server.enqueue(redirect("https://cdn-lfs-cn-1.modelscope.cn/object?signature=synthetic"))
        server.enqueue(payload())
        runDownload(model.copy(urls = listOf(mirror)))
        ready()
        assertEquals(listOf("ModelScope"), emitted.mapNotNull { it.routeLine(false) }.distinct())
        assertTrue(emitted.none { "synthetic" in it.toString() || "cdn-lfs" in it.toString() || "http" in it.toString() })
    }

    private fun largeRange(total: Long, offset: Int, size: Int) =
        payload(ByteArray(size)).setResponseCode(206)
            .setHeader("Content-Range", "bytes $offset-${offset + size - 1}/$total")

    @Test fun sustainedModerateSlownessRequiresOneConfirmedFasterSampleBeforeChangingSites() {
        val total = 3_486_040_064L
        routes { r -> when {
            r.sample && r.offset == 0 && r.fromMirror -> status(403)
            r.sample -> largeRange(total, r.offset, 65536)
            !r.fromMirror -> largeRange(total, r.offset, 196608).throttleBody(2048, 25, TimeUnit.MILLISECONDS)
            else -> largeRange(total, r.offset, 32768)
        } }
        val transfer = LocalModelTransfer(client, retryDelayMs = 0, slowWindowMs = 400)
        assertThrows(CancellationException::class.java) {
            transfer.download(paired.copy(bytes = total)) {
                emitted.add(it)
                if (it.site == DownloadSite.MODEL_SCOPE || it.bytes >= 196608L) transfer.cancel()
            }
        }
        assertEquals(listOf(false, true), realRequests.map { it.fromMirror })
        val probe = traffic.single { it.sample && it.offset > 0 }
        assertTrue(probe.fromMirror)
        assertTrue(realRequests.last().offset >= probe.offset)
        assertEquals(65536, probe.getHeader("Range")!!.substringAfter("-").toInt() - probe.offset + 1)
        assertEquals(realRequests.last().offset + 32768L, model.partial.length())
        assertNull(emitted.first { it.site == DownloadSite.MODEL_SCOPE }.bytesPerSecond)
    }

    @Test fun twoSlowSitesDoNotCausePingPongOrPauseTheMainDownload() {
        val total = 2_481_831_936L
        routes { r -> when {
            r.sample && r.offset == 0 && r.fromMirror -> status(403)
            r.sample && r.offset > 0 -> largeRange(total, r.offset, 65536).throttleBody(4096, 60, TimeUnit.MILLISECONDS)
            r.sample -> largeRange(total, r.offset, 65536)
            else -> largeRange(total, r.offset, 196608).throttleBody(2048, 25, TimeUnit.MILLISECONDS)
        } }
        val transfer = LocalModelTransfer(client, retryDelayMs = 0, slowWindowMs = 400)
        assertThrows(CancellationException::class.java) {
            transfer.download(paired.copy(bytes = total)) {
                emitted.add(it)
                if (it.bytes >= 150_000L) transfer.cancel()
            }
        }
        assertEquals(1, traffic.count { it.sample && it.offset > 0 })
        assertFalse(realRequests.single().fromMirror)
        assertTrue(emitted.any { it.bytesPerSecond != null })
        assertTrue(emitted.none { it.site == DownloadSite.MODEL_SCOPE })
        assertTrue(model.partial.length() in 150000L..196608L)
    }

    @Test fun aHealthyDownloadOrSmallRemainingFileDoesNotLaunchAdditionalChecks() {
        routes { r -> when {
            r.sample && !r.fromMirror -> sample(r)
            r.sample -> status(403)
            else -> payload().throttleBody(2048, 20, TimeUnit.MILLISECONDS)
        } }
        LocalModelTransfer(client, retryDelayMs = 0, slowWindowMs = 300).download(paired) { emitted.add(it) }
        ready()
        assertFalse(realRequests.single().fromMirror)
        assertTrue(traffic.none { it.sample && it.offset > 0 })
    }

    @Test fun pauseDuringTheOneOffBackupSampleCancelsBothCallsAndKeepsMainBytes() {
        val total = 3_486_040_064L
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mainCancelled = CountDownLatch(1)
        val sampleCancelled = CountDownLatch(1)
        val observed = client.newBuilder().eventListener(object : EventListener() {
            override fun canceled(call: Call) {
                val range = call.request().header("Range")
                if (range == null) mainCancelled.countDown()
                else if (!range.startsWith("bytes=0-")) sampleCancelled.countDown()
            }
        }).build()
        routes { r -> when {
            r.sample && r.offset == 0 && r.fromMirror -> status(403)
            r.sample && r.offset > 0 -> {
                started.countDown()
                release.await(4, TimeUnit.SECONDS)
                largeRange(total, r.offset, 65536)
            }
            r.sample -> largeRange(total, 0, 65536)
            else -> largeRange(total, r.offset, 196608).throttleBody(2048, 25, TimeUnit.MILLISECONDS)
        } }
        val transfer = LocalModelTransfer(observed, slowWindowMs = 400)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val task = worker.submit<Boolean> {
                try {
                    transfer.download(paired.copy(bytes = total)) { emitted.add(it) }
                    false
                } catch (_: CancellationException) { true }
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            transfer.cancel()
            assertTrue(task.get(2, TimeUnit.SECONDS))
            assertTrue(mainCancelled.await(1, TimeUnit.SECONDS))
            assertTrue(sampleCancelled.await(1, TimeUnit.SECONDS))
            assertFalse(realRequests.single().fromMirror)
            assertTrue(model.partial.length() in 1L until 196608L)
            assertTrue(emitted.none { it.site == DownloadSite.MODEL_SCOPE })
        } finally {
            transfer.cancel()
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun anInvalidOrLateBackupCannotInterruptTheCurrentRoute() {
        val total = 3_486_040_064L
        routes { r -> when {
            r.sample && r.offset == 0 && r.fromMirror -> status(403)
            r.sample && r.offset > 0 -> largeRange(total, r.offset + 1, 65536)
            r.sample -> largeRange(total, 0, 65536)
            else -> largeRange(total, r.offset, 196608).throttleBody(2048, 25, TimeUnit.MILLISECONDS)
        } }
        val transfer = LocalModelTransfer(client, slowWindowMs = 400)
        assertThrows(CancellationException::class.java) {
            transfer.download(paired.copy(bytes = total)) {
                emitted.add(it)
                if (it.bytes >= 112_000L) transfer.cancel()
            }
        }
        assertEquals(1, traffic.count { it.sample && it.offset > 0 })
        assertFalse(realRequests.single().fromMirror)
        assertTrue(model.partial.length() >= 112_000L)
        assertTrue(emitted.none { it.site == DownloadSite.MODEL_SCOPE })
    }
}
