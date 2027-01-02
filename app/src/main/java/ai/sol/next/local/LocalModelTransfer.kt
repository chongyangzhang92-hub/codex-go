/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

enum class DownloadPhase { AVAILABLE, DOWNLOADING, PAUSED, VERIFYING, READY, ERROR }

// Only canonical, public names may enter UI state. Never expose redirect URLs or host names.
enum class DownloadSite(val title: String) {
    HUGGING_FACE("Hugging Face"), MODEL_SCOPE("ModelScope")
}

data class ModelDownloadState(
    val phase: DownloadPhase,
    val bytes: Long = 0,
    val error: String? = null,
    val queued: Boolean = false,
    val waitingForNetwork: Boolean = false,
    val comparingBytes: Long? = null,
    val site: DownloadSite? = null,
    val bytesPerSecond: Long? = null,
) {
    internal fun routeLine(importing: Boolean): String? {
        if (phase != DownloadPhase.DOWNLOADING || queued || importing || waitingForNetwork ||
            comparingBytes != null || site == null) return null
        val rate = bytesPerSecond?.takeIf { it > 0L } ?: return site.title
        val speed = when {
            rate >= 1_000_000L -> String.format(Locale.ROOT, "%.2f MB/s", rate / 1_000_000.0)
            rate < 100L -> "<0.1 KB/s"
            else -> String.format(Locale.ROOT, "%.1f KB/s", rate / 1_000.0)
        }
        return "${site.title} · $speed"
    }

    internal val activeTransfer: Boolean
        get() = !queued && (phase == DownloadPhase.DOWNLOADING || phase == DownloadPhase.VERIFYING)

    // While replaying a full response, report how much of the saved prefix
    // has been checked. The durable byte count always remains unchanged.
    internal fun fraction(total: Long): Float {
        val target = if (comparingBytes != null) bytes else total
        if (target <= 0L) return 0f
        return (comparingBytes ?: bytes).coerceIn(0L, target).toFloat() / target
    }

    internal fun percent(total: Long): Int {
        val target = if (comparingBytes != null) bytes else total
        if (target <= 0L) return 0
        return ((comparingBytes ?: bytes).coerceIn(0L, target) * 100 / target).toInt()
    }
}

/** Monotonic byte deltas from the actual download only. Range pages on the same
 * connection keep their history, retries and network handovers get a fresh meter. */
internal class DownloadRate(private val site: DownloadSite, private var position: Long, private var sampledAt: Long) {
    private var smoothed: Double? = null

    fun restart(bytes: Long, now: Long) {
        smoothed = null
        position = bytes
        sampledAt = now
    }

    fun progress(bytes: Long, now: Long): ModelDownloadState {
        val elapsed = now - sampledAt
        if (bytes < position || elapsed < 0L) {
            restart(bytes, now)
        } else if (elapsed >= 500_000_000L) {
            val current = (bytes - position) * 1e9 / elapsed
            val prior = smoothed
            // A two-second time constant smooths subsecond bursts. Do not carry a stale
            // estimate over a stall or report a start-up spike from the first packet.
            smoothed = if (prior == null || elapsed >= 5_000_000_000L || current == 0.0) current
                else prior + (current - prior) * (elapsed / (elapsed + 2e9))
            position = bytes
            sampledAt = now
        }
        return ModelDownloadState(DownloadPhase.DOWNLOADING, bytes, site = site,
            bytesPerSecond = smoothed?.toLong()?.takeIf { it > 0L })
    }
}

/** All files are siblings under noBackupFilesDir. Only a verified file gets the final name. */
internal data class ModelArtifact(
    val file: File,
    val urls: List<String>,
    val bytes: Long,
    val sha256: String,
) {
    val partial = File(file.parentFile, file.name + ".part")
    val receipt = File(file.parentFile, file.name + ".verified")
    val incoming = File(file.parentFile, file.name + ".importing")

    init {
        require(bytes > 0 && sha256.matches(Regex("[a-fA-F0-9]{64}")) && urls.isNotEmpty())
    }

    fun progress(): Long = partial.length().takeIf { it in 0..bytes } ?: 0L

    fun delete() {
        for (path in listOf(file, partial, receipt, incoming)) Files.deleteIfExists(path.toPath())
    }

    // Do not hash several GB on every screen opening. A changed file, expected
    // digest, or missing receipt forces a fresh hash before it can be reused.
    private fun stamp(): String {
        // Android's Linux provider also records inode changes and writes that
        // preserve the original mtime. Other providers may expose only mtime.
        val identity = runCatching {
            val attrs = Files.readAttributes(file.toPath(), "unix:ino,ctime", LinkOption.NOFOLLOW_LINKS)
            " ${attrs["ino"]} ${attrs["ctime"]}"
        }.getOrDefault("")
        return "$sha256 $bytes ${file.lastModified()}$identity"
    }

    fun installed(): Boolean = file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == bytes &&
        receipt.isFile && !Files.isSymbolicLink(receipt.toPath()) && receipt.length() in 1..256 &&
        runCatching { receipt.readText() == stamp() }.getOrDefault(false)

    fun remember(): Boolean = runCatching {
        // Activation requires a readable receipt. Keep the verified weights if the
        // receipt cannot be written; a later offline retry can hash them in place.
        val path = receipt.toPath()
        if (Files.isSymbolicLink(path)) return false
        Files.write(path, stamp().toByteArray(), LinkOption.NOFOLLOW_LINKS,
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
            java.nio.file.StandardOpenOption.WRITE)
        installed()
    }.getOrDefault(false)
}

internal open class ModelTransferFailure(message: String) : IOException(message)

/** One cancellable transfer. All blocking work, including hashing, runs on the IO dispatcher. */
internal class LocalModelTransfer(
    client: OkHttpClient? = null,
    private val available: (File) -> Long = { it.usableSpace },
    private val online: () -> Boolean = { true },
    private val retryDelayMs: Long = 750,
    private val probeTimeoutMs: Long = 3_500,
    private val slowWindowMs: Long = 15_000,
    private val networkWaitMs: Long = 45_000,
) {
    private val httpClient by lazy {
        // Allow OkHttp to try another IP of the same host (e.g. broken IPv6).
        // All HTTP redirects still pass through the explicit HTTPS checks below.
        (client ?: http).newBuilder()
            .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(true).build()
    }
    private val responsiveClient by lazy {
        fun bounded(timeout: Int) = minOf(timeout.takeIf { it > 0 }?.toLong() ?: Long.MAX_VALUE, slowWindowMs)
        httpClient.newBuilder()
            .connectTimeout(bounded(httpClient.connectTimeoutMillis), TimeUnit.MILLISECONDS)
            .readTimeout(bounded(httpClient.readTimeoutMillis), TimeUnit.MILLISECONDS)
            .build()
    }
    private open class SourceFailure(message: String = BAD_RESPONSE) : ModelTransferFailure(message)
    private class PrefixMismatch : SourceFailure(PREFIX_CONFLICT)
    private class SlowSource : IOException()
    private val importing = AtomicReference<InputStream?>()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val probing = AtomicReference<Probe?>()
    private val stopped = CountDownLatch(1)

    fun cancel(scheduleClose: (() -> Unit) -> Unit = { it() }) {
        stopped.countDown()
        probing.get()?.done?.countDown()
        val input = importing.getAndSet(null)
        if (calls.isNotEmpty() || input != null) scheduleClose {
            calls.forEach { it.cancel() }
            runCatching { input?.close() }
        }
    }

    private fun active() {
        if (stopped.count == 0L || Thread.currentThread().isInterrupted) throw CancellationException()
    }

    fun restore(a: ModelArtifact, emit: (ModelDownloadState) -> Unit): ModelDownloadState {
        active()
        // An interrupted SAF copy has no persistent permission. It is distinct
        // from the resumable network part and can be safely discarded.
        Files.deleteIfExists(a.incoming.toPath())
        if (recoverInstalled(a, emit)) return ModelDownloadState(DownloadPhase.READY, a.bytes)
        if (a.partial.length() > a.bytes) throw ModelTransferFailure("模型校验失败，请重新下载")
        val count = a.progress()
        if (count > 0) return ModelDownloadState(DownloadPhase.PAUSED, count)
        if (!a.file.exists()) return ModelDownloadState(DownloadPhase.AVAILABLE)
        throw ModelTransferFailure("模型文件已损坏，请重新下载")
    }

    private fun recoverInstalled(a: ModelArtifact, emit: (ModelDownloadState) -> Unit): Boolean {
        if (!a.installed()) {
            if (!a.file.isFile || !verify(a, a.file, emit)) return false
            if (!a.remember()) throw ModelTransferFailure(STORAGE_ERROR)
        }
        // A process may have died between the successful import's atomic move
        // and removal of the superseded network part.
        runCatching { Files.deleteIfExists(a.partial.toPath()) }
        return true
    }

    fun download(a: ModelArtifact, emit: (ModelDownloadState) -> Unit) {
        active()
        val dir = a.file.parentFile ?: throw ModelTransferFailure(STORAGE_ERROR)
        if (!dir.isDirectory && !dir.mkdirs()) throw ModelTransferFailure(STORAGE_ERROR)
        Files.deleteIfExists(a.incoming.toPath())
        if (recoverInstalled(a, emit)) return emit(ModelDownloadState(DownloadPhase.READY, a.bytes))
        active()
        if (a.partial.length() > a.bytes) Files.delete(a.partial.toPath())
        val fetched = if (a.partial.length() < a.bytes) fetch(a, dir, emit) else null
        active()
        if (!verify(a, a.partial, emit)) {
            // A full corrupt prefix must never cause an endless resume/416 loop.
            Files.deleteIfExists(a.partial.toPath())
            // A mixed prefix may be at fault. Try the other resolver first on the next
            // user-initiated retry, but never silently redownload gigabytes or ban a source.
            if (fetched != null) preferAlternateNextTime(a, fetched)
            throw ModelTransferFailure("模型校验失败，请重新下载")
        }
        install(a, a.partial, emit)
    }

    /** Never derive a destination from the provider's display name. Duplicate
     * filenames like "model (1).litertlm" are accepted by exact bytes and SHA. */
    fun importFile(a: ModelArtifact, stream: InputStream, length: Long, emit: (ModelDownloadState) -> Unit) {
        active()
        if (length >= 0 && length != a.bytes) throw ModelTransferFailure(WRONG_IMPORT)
        val dir = a.file.parentFile ?: throw ModelTransferFailure(STORAGE_ERROR)
        if (!dir.isDirectory && !dir.mkdirs()) throw ModelTransferFailure(STORAGE_ERROR)
        Files.deleteIfExists(a.incoming.toPath())
        capacity(dir, a.bytes)
        importing.set(stream)
        try {
            active()
            RandomAccessFile(a.incoming, "rw").use { out ->
                val buffer = ByteArray(BUFFER)
                var copied = 0L
                var lastEmission = System.nanoTime()
                var nextCheck = CHECK_EVERY
                while (copied < a.bytes) {
                    active()
                    val n = stream.read(buffer, 0, minOf(buffer.size.toLong(), a.bytes - copied).toInt())
                    if (n <= 0) throw ModelTransferFailure(WRONG_IMPORT)
                    active()
                    out.write(buffer, 0, n)
                    copied += n
                    if (copied >= nextCheck) {
                        capacity(dir, a.bytes - copied)
                        nextCheck = copied + CHECK_EVERY
                    }
                    val now = System.nanoTime()
                    if (copied == a.bytes || now - lastEmission >= 250_000_000L) {
                        emit(ModelDownloadState(DownloadPhase.DOWNLOADING, copied))
                        lastEmission = now
                    }
                }
                active()
                if (stream.read() != -1) throw ModelTransferFailure(WRONG_IMPORT)
                out.fd.sync()
            }
            if (!verify(a, a.incoming, emit)) throw ModelTransferFailure("所选文件校验失败，请确认模型和文件版本")
            install(a, a.incoming, emit)
        } catch (error: IOException) {
            active()
            if (error is ModelTransferFailure) throw error
            capacity(dir, a.bytes - a.incoming.length())
            throw ModelTransferFailure("无法读取所选文件，请重新选择")
        } finally {
            importing.compareAndSet(stream, null)
            Files.deleteIfExists(a.incoming.toPath())
        }
    }

    private fun install(a: ModelArtifact, source: File, emit: (ModelDownloadState) -> Unit) {
        active()
        Files.move(source.toPath(), a.file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        if (!a.remember()) throw ModelTransferFailure(STORAGE_ERROR)
        if (source == a.incoming) runCatching { Files.deleteIfExists(a.partial.toPath()) }
        emit(ModelDownloadState(DownloadPhase.READY, a.bytes))
    }

    private fun verify(a: ModelArtifact, file: File, emit: (ModelDownloadState) -> Unit): Boolean {
        if (file.length() != a.bytes) return false
        emit(ModelDownloadState(DownloadPhase.VERIFYING, a.bytes))
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        file.inputStream().use { input ->
            while (true) {
                active()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        active()
        return file.length() == a.bytes &&
            hash.digest().joinToString("") { "%02x".format(it) }.equals(a.sha256, ignoreCase = true)
    }

    private fun capacity(dir: File, remaining: Long) {
        if (available(dir) - HEADROOM < remaining) {
            throw ModelTransferFailure("手机存储空间不足，请清理空间后继续")
        }
    }

    /** Only probes race. They never write to disk or pass on a temporary redirect.
     * One correctly framed sample wins immediately, even if the other DNS lookup stalls. */
    private class Probe(val last: Long, val deadline: Long? = null) {
        val done = CountDownLatch(1)
        val calls = ConcurrentHashMap.newKeySet<Call>()
        @Volatile var speed = 0L

        fun stop() {
            done.countDown()
            // In particular, a failed speed probe must not cancel the healthy download.
            calls.forEach { it.cancel() }
        }
    }

    private fun sample(source: HttpUrl, a: ModelArtifact, offset: Long, probe: Probe): Boolean = try {
        transfer(source, offset, probe = probe) { response ->
            if (response.code != 206 || limit(response, a, offset) != probe.last + 1) throw SourceFailure()
            val body = response.body?.source() ?: throw SourceFailure()
            body.readFully(ByteArray((probe.last - offset + 1L).toInt()))
            if (!body.exhausted()) throw SourceFailure()
        }
        true
    } catch (_: IOException) {
        false // Servers that reject bounded ranges can still serve the normal GET.
    } catch (_: CancellationException) {
        false
    }

    // At most one additional bounded sample per transfer. Keep streaming while it runs.
    private fun checkBackup(source: HttpUrl, a: ModelArtifact, offset: Long): Probe {
        val started = System.nanoTime()
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(probeTimeoutMs)
        val probe = Probe(offset + SAMPLE_BYTES - 1, deadline)
        httpClient.dispatcher.executorService.execute {
            if (sample(source, a, offset, probe)) {
                val finished = System.nanoTime()
                if (finished > started && finished <= deadline) {
                    probe.speed = SAMPLE_BYTES * 1_000_000_000L / (finished - started)
                }
            }
        }
        return probe
    }

    private fun preferAlternateNextTime(a: ModelArtifact, source: HttpUrl) {
        if (a.urls.size < 2) return
        synchronized(previousFailures) {
            previousFailures[a.sha256] = source.host
            if (previousFailures.size > 2) previousFailures.remove(previousFailures.keys.first())
        }
    }

    private fun preferFastest(sources: MutableList<HttpUrl>, a: ModelArtifact, offset: Long) {
        val previous = synchronized(previousFailures) { previousFailures.remove(a.sha256) }
        if (previous != null && sources.any { it.host == previous }) {
            sources.sortBy { it.host == previous }
            return
        }
        val size = minOf(SAMPLE_BYTES.toLong(), a.bytes - offset).toInt()
        val race = Probe(offset + (size - 1))
        val remaining = AtomicInteger(sources.size)
        val winner = AtomicReference<HttpUrl?>()
        probing.set(race)
        try {
            active()
            for (source in sources) {
                httpClient.dispatcher.executorService.execute {
                    try {
                        if (sample(source, a, offset, race) && winner.compareAndSet(null, source)) {
                            race.done.countDown()
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) race.done.countDown()
                    }
                }
            }
            race.done.await(probeTimeoutMs, TimeUnit.MILLISECONDS)
            active()
            winner.get()?.let { sources.remove(it); sources.add(0, it) }
        } finally {
            race.stop()
            probing.compareAndSet(race, null)
        }
    }

    // Short, cancellable handover grace inside the user-started foreground job.
    // Waiting for a default Android network never spends an HTTP retry or starts a new job.
    private fun awaitNetwork(stored: Long, emit: (ModelDownloadState) -> Unit) {
        val started = System.nanoTime()
        val budget = TimeUnit.MILLISECONDS.toNanos(networkWaitMs)
        emit(ModelDownloadState(DownloadPhase.DOWNLOADING, stored, waitingForNetwork = true))
        while (true) {
            active()
            val remaining = budget - (System.nanoTime() - started)
            if (remaining <= 0L) throw ModelTransferFailure("当前网络不可用或需要登录，请联网后继续")
            stopped.await(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(750)), TimeUnit.NANOSECONDS)
            active()
            if (online()) {
                active()
                emit(ModelDownloadState(DownloadPhase.DOWNLOADING, stored))
                return
            }
        }
    }

    private fun fetch(a: ModelArtifact, dir: File, emit: (ModelDownloadState) -> Unit): HttpUrl? {
        var fetched: HttpUrl? = null
        val sources = a.urls.map { checked(it.toHttpUrlOrNull()) }.distinct().toMutableList()
        if (sources.size > MAX_SOURCES) throw ModelTransferFailure(BAD_RESPONSE)
        var failures = 0
        var interruptions = 0
        var progressCheckpoint = a.progress()
        var fullOnly: HttpUrl? = null
        var switchedForSpeed = false
        var checkedBackup = false
        var meter: DownloadRate? = null
        var restarted = false
        var pages = 0
        var selected = false
        var conflict: HttpUrl? = null
        var lastFailedOffset = -1L
        while (a.partial.length() < a.bytes) {
            active()
            val stored = a.progress()
            capacity(dir, a.bytes - stored)
            if (!online()) {
                meter = null
                awaitNetwork(stored, emit)
            }
            if (!selected) {
                selected = true
                if (sources.size > 1) {
                    preferFastest(sources, a, stored)
                    continue // Recheck cancellation, network and disk before the single real request.
                }
            }
            val canonical = sources.first()
            val alternative = sources.size > 1 && sources.last() != fullOnly
            // If the alternate just failed at this same offset, keep the current
            // full response instead of spending the remaining retries going back.
            val tryAnotherRange = alternative && lastFailedOffset != stored
            val offset = if (canonical == fullOnly && !restarted) {
                restarted = true
                fullOnly = null
                0L
            } else stored
            try {
                val url = if (failures > 0 && canonical.host == "huggingface.co" && "/resolve/" in canonical.encodedPath) {
                    // Ask the resolver for a fresh signed URL after expiry. Never persist a redirect URL.
                    canonical.newBuilder().setQueryParameter("download", "true").build()
                } else canonical
                transfer(url, offset, if (alternative) responsiveClient else httpClient) { response ->
                    when (response.code) {
                        200, 206 -> {
                            if (++pages > MAX_SEGMENTS) throw ModelTransferFailure(BAD_RESPONSE)
                            // Prefer a range-capable alternate. Never repeatedly spend a full
                            // model's worth of data when a server keeps ignoring Range.
                            if (offset > 0L && response.code == 200) {
                                if (restarted) throw SourceFailure()
                                if (tryAnotherRange) {
                                    limit(response, a, offset)
                                    fullOnly = canonical
                                    throw IOException("Range ignored")
                                }
                                restarted = true
                            }
                            val site = if (canonical.host == "modelscope.cn") DownloadSite.MODEL_SCOPE
                                else DownloadSite.HUGGING_FACE
                            val rate = meter ?: DownloadRate(site, stored, System.nanoTime()).also { meter = it }
                            var pending: Probe? = null
                            try {
                                val canCompare = alternative && !switchedForSpeed && !checkedBackup
                                copy(response, a, offset, dir, canCompare, rate, emit) { position ->
                                    if (checkedBackup || failures > 0 || restarted || !online()) null
                                    else {
                                        checkedBackup = true
                                        checkBackup(sources.last(), a, position).also { pending = it }
                                    }
                                }
                            } finally {
                                pending?.stop()
                            }
                            fetched = canonical
                        }
                        416 -> {
                            val ranges = response.headers("Content-Range")
                            if (offset == 0L || restarted ||
                                (ranges.isNotEmpty() && !ranges.singleOrNull().equals("bytes */${a.bytes}", true))) {
                                throw SourceFailure()
                            }
                            // Keep this resolver as a last resort if nobody can resume.
                            fullOnly = canonical
                            if (tryAnotherRange) throw IOException("Range unavailable")
                        }
                        401, 403, 404, 408, 410, 429, in 500..599 -> throw IOException("Temporary HTTP status")
                        else -> throw SourceFailure("当前下载地址不可用，请稍后重试")
                    }
                }
            } catch (failure: IOException) {
                active()
                if (failure is ModelTransferFailure && failure !is SourceFailure) throw failure
                if (meter != null) {
                    meter = null
                    emit(ModelDownloadState(DownloadPhase.DOWNLOADING, a.progress()))
                }
                capacity(dir, a.bytes - a.progress())
                // A slow route is still usable if its alternate is offline.
                if (failure is SlowSource) switchedForSpeed = true
                if (failure is PrefixMismatch) conflict = canonical
                lastFailedOffset = stored
                sources.removeAt(0)
                if (failure !is SourceFailure) sources.add(canonical)
                // Count consecutive stalls, not all connection changes over several GiB.
                // Tiny fragments cannot renew retries. Keep a second, absolute job bound.
                val saved = a.progress()
                if (saved - progressCheckpoint >= RETRY_PROGRESS) {
                    progressCheckpoint = saved
                    failures = 0
                }
                interruptions++
                if (sources.isEmpty() || ++failures >= MAX_ATTEMPTS || interruptions >= MAX_INTERRUPTS) {
                    conflict?.let {
                        preferAlternateNextTime(a, it)
                        throw ModelTransferFailure(PREFIX_CONFLICT)
                    }
                    if (failure is SourceFailure) throw failure
                    throw ModelTransferFailure(INTERRUPTED)
                }
                // Try the alternate immediately once. Back off for retries, including signed-link refreshes.
                if (failures == 1 && canonical != sources.first()) continue
                if (stopped.await(retryDelayMs * failures, TimeUnit.MILLISECONDS)) active()
            }
        }
        return fetched
    }

    private fun transfer(
        source: HttpUrl,
        offset: Long,
        client: OkHttpClient = httpClient,
        probe: Probe? = null,
        consume: (Response) -> Unit,
    ) {
        var url = source
        repeat(MAX_REDIRECTS + 1) {
            active()
            val request = Request.Builder().url(url)
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-cache, no-store")
                .apply {
                    if (probe != null) header("Range", "bytes=$offset-${probe.last}")
                    else if (offset > 0L) header("Range", "bytes=$offset-")
                }
                .build()
            val call = client.newCall(request)
            calls.add(call)
            probe?.calls?.add(call)
            try {
                active()
                probe?.deadline?.let { call.timeout().deadlineNanoTime(it) }
                if (probe?.done?.count == 0L) throw CancellationException()
                call.execute().use { response ->
                    if (response.code !in REDIRECTS) {
                        try {
                            consume(response)
                        } catch (failure: IOException) {
                            // Don't drain a potentially multi-GB 200 when the probe asked for a small range.
                            call.cancel()
                            throw failure
                        }
                        return
                    }
                    url = checked(response.header("Location")?.let(url::resolve), source)
                }
            } finally {
                probe?.calls?.remove(call)
                calls.remove(call)
            }
        }
        throw SourceFailure("下载地址跳转过多，请稍后再试")
    }

    /** Exclusive end, validated before reading sample data or modifying a saved prefix. */
    private fun limit(response: Response, a: ModelArtifact, requested: Long): Long {
        if (response.headers("Content-Encoding").any { !it.equals("identity", true) }) throw SourceFailure()
        val ranges = response.headers("Content-Range")
        val start: Long
        val limit: Long
        if (response.code == 206) {
            val match = RANGE.matchEntire(ranges.singleOrNull().orEmpty()) ?: throw SourceFailure()
            start = match.groupValues[1].toLongOrNull() ?: throw SourceFailure()
            val end = match.groupValues[2].toLongOrNull() ?: throw SourceFailure()
            if (start != requested || end !in start until a.bytes || match.groupValues[3].toLongOrNull() != a.bytes) {
                throw SourceFailure()
            }
            limit = end + 1L
        } else {
            if (response.code != 200 || ranges.isNotEmpty()) throw SourceFailure()
            start = 0L
            limit = a.bytes
        }
        val lengths = response.headers("Content-Length")
        if (lengths.isNotEmpty() && (response.header("Transfer-Encoding") != null ||
                lengths.singleOrNull()?.toLongOrNull() != limit - start)) throw SourceFailure()
        return limit
    }

    private inline fun <T> writeFile(block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        throw ModelTransferFailure(STORAGE_ERROR)
    }

    private fun comparePrefix(
        input: InputStream, saved: RandomAccessFile, buffer: ByteArray, stored: Long,
        emit: (ModelDownloadState) -> Unit,
    ) {
        val previous = ByteArray(buffer.size)
        var checked = 0L
        var lastEmission = System.nanoTime()
        emit(ModelDownloadState(DownloadPhase.DOWNLOADING, stored, comparingBytes = 0L))
        while (checked < stored) {
            active()
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), stored - checked).toInt())
            if (n <= 0) throw EOFException()
            active()
            writeFile { saved.readFully(previous, 0, n) }
            for (index in 0 until n) if (previous[index] != buffer[index]) throw PrefixMismatch()
            checked += n
            val now = System.nanoTime()
            if (now - lastEmission >= 250_000_000L) {
                emit(ModelDownloadState(DownloadPhase.DOWNLOADING, stored, comparingBytes = checked))
                lastEmission = now
            }
        }
        active()
        emit(ModelDownloadState(DownloadPhase.DOWNLOADING, stored))
    }

    private fun copy(
        response: Response,
        a: ModelArtifact,
        requested: Long,
        dir: File,
        alternative: Boolean,
        rate: DownloadRate,
        emit: (ModelDownloadState) -> Unit,
        check: (Long) -> Probe?,
    ) {
        val body = response.body ?: throw SourceFailure()
        val start = if (response.code == 206) requested else 0L
        val limit = limit(response, a, requested)
        val buffer = ByteArray(BUFFER)
        val input = body.byteStream()
        writeFile { RandomAccessFile(a.partial, "rw") }.use { output ->
            val stored = writeFile { output.length() }
            if (start != 0L && stored != start) throw ModelTransferFailure(BAD_RESPONSE)
            if (limit <= stored) throw SourceFailure()
            if (start == 0L && stored > 0L) {
                // A server may ignore Range. Re-read the existing prefix alongside the
                // response, then append only new bytes. Never truncate on short reads,
                // mismatches, pauses or process death. No second multi-GB file is needed.
                comparePrefix(input, output, buffer, stored, emit)
                rate.restart(stored, System.nanoTime())
            } else {
                writeFile { output.seek(start) }
            }
            var position = stored
            var lastEmission = System.nanoTime()
            var windowStarted = lastEmission
            var windowPosition = stored
            var baseline = 0L
            var backup: Probe? = null
            var compared = false
            var nextCheck = stored + CHECK_EVERY
            while (position < limit) {
                active()
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - position).toInt())
                if (n < 0) throw EOFException()
                active()
                writeFile { output.write(buffer, 0, n) }
                position += n
                if (position >= nextCheck) {
                    capacity(dir, a.bytes - position)
                    nextCheck = position + CHECK_EVERY
                }
                val now = System.nanoTime()
                if (alternative && !compared && position < limit &&
                    now - windowStarted >= TimeUnit.MILLISECONDS.toNanos(slowWindowMs)) {
                    val speed = ((position - windowPosition) * 1e9 / (now - windowStarted)).toLong()
                    if (speed < MIN_BYTES_PER_SECOND) throw SlowSource()
                    if (speed < CHECK_BYTES_PER_SECOND && a.bytes - position >= MIN_BACKUP_REMAINING) {
                        baseline = speed
                        backup = check(position)
                        compared = backup != null
                    }
                    windowStarted = now
                    windowPosition = position
                }
                if (position == limit || now - lastEmission >= 250_000_000L) {
                    val next = rate.progress(position, now)
                    val candidate = backup
                    if (candidate != null && candidate.speed > 0L) {
                        // Judge a single fresh sample against the window and the smoothed rate.
                        // Once the current route recovers, never switch on this stale sample.
                        backup = null
                        if (position < limit && now <= (candidate.deadline ?: 0L) &&
                            candidate.speed / 2 >= maxOf(baseline, next.bytesPerSecond ?: 0L)) throw SlowSource()
                    }
                    emit(next)
                    lastEmission = now
                }
            }
            active()
            if (input.read() != -1) {
                writeFile { output.setLength(stored) }
                throw SourceFailure()
            }
            writeFile { output.fd.sync() }
        }
    }

    companion object {
        internal const val PREFIX_CONFLICT = "已下载内容与下载源不一致，请换源重试，或删除后重新下载"
        private const val WRONG_IMPORT = "请选择此模型对应的原版权重文件"
        private const val BAD_RESPONSE = "服务器返回的模型文件不符，请稍后重试"
        private const val STORAGE_ERROR = "无法写入模型文件，请检查手机存储空间"
        private const val MAX_SOURCES = 2
        private const val SAMPLE_BYTES = 64 * 1024
        private const val MIN_BYTES_PER_SECOND = 32L * 1024
        private const val CHECK_BYTES_PER_SECOND = 256L * 1024
        private const val MIN_BACKUP_REMAINING = 8L * 1024 * 1024
        private const val INTERRUPTED = "下载中断或链接已失效，请检查网络后继续"
        private const val BUFFER = 256 * 1024
        private const val HEADROOM = 64L * 1024 * 1024
        private const val CHECK_EVERY = 16L * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_PROGRESS = 1024L * 1024
        private const val MAX_INTERRUPTS = 48
        private const val MAX_SEGMENTS = 4096
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        private val http by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS).build()
        }

        // Only the two public model digests and canonical host names, never links or user state.
        private val previousFailures = linkedMapOf<String, String>()
        private val MODEL_SCOPE_CDN = Regex("cdn-lfs-cn-[0-9]+[.]modelscope[.]cn")

        private fun checked(url: HttpUrl?, source: HttpUrl? = null): HttpUrl {
            fun huggingFace(host: String) = host == "huggingface.co" || host.endsWith(".huggingface.co") ||
                host == "hf.co" || host.endsWith(".hf.co")
            val rejected = "下载地址未获信任，请检查应用版本"
            if (url == null || !url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                throw SourceFailure(rejected)
            }
            val trusted = when {
                source == null -> huggingFace(url.host) || url.host == "modelscope.cn"
                huggingFace(source.host) -> huggingFace(url.host)
                else -> url.host == source.host || MODEL_SCOPE_CDN.matches(url.host)
            }
            if (!trusted) throw SourceFailure(rejected)
            return url
        }
    }
}
