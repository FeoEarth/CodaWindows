// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import coda.system.MusicHttp
import coda.network.publicHttpClient
import kotlinx.coroutines.*
import okhttp3.Request
import java.nio.file.*
import java.nio.channels.FileChannel
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

private val client by lazy {
    publicHttpClient.newBuilder().followRedirects(false).readTimeout(45, TimeUnit.SECONDS).build().let(::MusicHttp)
}
private val refreshStatusCodes = setOf(401, 403, 410, 416)
private val transientStatusCodes = setOf(408, 429, 502, 503, 504)
private val downloadHex = HexFormat.of()
internal class NetworkDeferred : java.io.IOException()
internal class TransientResponse : java.io.IOException()

internal fun Exception.isOfflineFailure() = generateSequence<Throwable>(this) { it.cause }.take(8).any {
    it is java.net.UnknownHostException || it is java.net.SocketException ||
        it is java.net.SocketTimeoutException || it is TransientResponse
}

private const val MAX_BYTES = 4L * 1024 * 1024 * 1024

// If-Range requires a complete strong entity tag. A torn sidecar must fall
// back to a full response instead of authorizing an append.
private fun String.strongTag() = length in 2..4000 && first() == '"' && last() == '"' &&
    (1 until lastIndex).all { this[it] == '!' || this[it] in '#'..'~' }

internal fun Task.part() = Path.of(directory, ".coda-${job.id}.part")
internal fun Task.tag() = Path.of(directory, ".coda-${job.id}.etag")
// The user can remove a disk while the resolver or the network is busy.
internal fun Task.verifyDirectory(storage: StoragePaths?) {
    if (storageId != null && storage?.offline(storageId) != Path.of(directory)) throw OfflineStorageUnavailable()
}

internal fun Task.cleanup() {
    Files.deleteIfExists(part())
    Files.deleteIfExists(tag())
}

internal fun Task.target(extension: String): Path {
    val title = (job.song.title + " - " + job.song.artist).map {
        if (it.isISOControl() || it in "<>:\"/\\|?*") '_' else it
    }.joinToString("").take(100).trimEnd(' ', '.')
    return Path.of(directory, "Coda - $title [${job.id.take(8)}].$extension")
}

internal suspend fun Task.transfer(
    resolver: Resolver,
    publish: (suspend (Stream, String?) -> Unit)? = null,
    storage: StoragePaths? = null,
    progress: suspend (Long, Long) -> Unit,
): Stream {
    if (storageId == null) Files.createDirectories(Path.of(directory)) else verifyDirectory(storage)
    val part = part()
    val tag = tag()
    val resume = Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(tag, LinkOption.NOFOLLOW_LINKS)
    val size = if (resume) Files.size(part) else 0
    val stored = if (resume && Files.size(tag) <= 4096) {
        try { Files.readString(tag) } catch (_: java.nio.charset.CharacterCodingException) { "" }
    } else ""
    for (refresh in listOf(false, true)) {
        val stream = resolver.resolve(job.song, selection, refresh)
        // A new grant must not retroactively authorize an existing device-only fragment.
        val policy = if (stream.exportable) "export:" else "device:"
        val validator = stored.removePrefix(policy).takeIf { stored.startsWith(policy) }.orEmpty()
        val request = Request.Builder().url(stream.url)
        stream.headers.forEach { (k, v) -> request.header(k, v) }
        // The flag is for the per-process loopback proxy only. Never add it to
        // an external URL, a persisted resource, or a provider request.
        val target = request.build().url
        val guarded = job.waitForUnmetered && target.host == "127.0.0.1"
        if (guarded) request.header("X-Coda-Unmetered","1")
        request.header("Accept-Encoding", "identity")
        val range = !refresh && size in 1 until MAX_BYTES && validator.strongTag()
        if (range) request.header("Range", "bytes=$size-").header("If-Range", validator)
        val call = client.newCall(request.build())
        val hold = stream.hold?.invoke()
        // The worker cannot complete while execute()/read() is blocked. A child
        // with no running body receives cancellation immediately, closing the call.
        val lifetime = Job(currentCoroutineContext()[Job])
        lifetime.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            currentCoroutineContext().ensureActive()
            val response = call.execute()
            if (!refresh && response.code in refreshStatusCodes) {
                response.close()
                continue
            }
            response.use {
                if (guarded && it.code == 412 && it.header("X-Coda-Deferred") == "1") throw NetworkDeferred()
                if (it.code in transientStatusCodes) throw TransientResponse()
                require(it.code == 200 || (range && it.code == 206))
                val etag = it.header("ETag")?.takeIf { value -> value.strongTag() }.orEmpty()
                val offset = if (it.code == 206) size else 0
                val body = it.body
                val total = if (offset > 0) {
                    require(etag == validator)
                    val header = it.header("Content-Range").orEmpty()
                    val end = header.substringAfterLast('/').toLong()
                    require(end > size && header == "bytes $size-${end - 1}/$end")
                    require(body.contentLength() < 0 || body.contentLength() == end - size)
                    end
                } else body.contentLength().coerceAtLeast(0)
                require(total in 0..MAX_BYTES)
                // progress() suspends. Another download can run on the same thread.
                val md = if (publish != null && offset == 0L) MessageDigest.getInstance("SHA-256") else null
                verifyDirectory(storage)
                FileChannel.open(part, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { output ->
                    if (offset == 0L) output.truncate(0) else require(output.size() == offset)
                    output.position(offset)
                    val nextTag = policy + etag
                    if (offset == 0L || nextTag != stored) tag.atomicWrite(nextTag.toByteArray())
                    val source = body.byteStream()
                    val buffer = ByteArray(65536)
                    var done = offset
                    var last = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        done += count
                        require(done <= MAX_BYTES && (total == 0L || done <= total))
                        md?.update(buffer, 0, count)
                        val block = ByteBuffer.wrap(buffer, 0, count)
                        while (block.hasRemaining()) output.write(block)
                        val now = System.nanoTime()
                        if (now - last > 250_000_000) {
                            progress(done, total)
                            last = now
                        }
                    }
                    require(done > 0 && (total == 0L || done == total))
                    output.force(true)
                }
                verifyDirectory(storage)
                try {
                    requireClearDownload(part.toFile())
                } catch (failure: Exception) {
                    verifyDirectory(storage)
                    cleanup()
                    throw failure
                }
                currentCoroutineContext().ensureActive()
                publish?.invoke(stream, md?.let { hash -> downloadHex.formatHex(hash.digest()) })
            }
            return stream
        } catch (failure: java.io.IOException) {
            currentCoroutineContext().ensureActive()
            throw failure
        } finally {
            lifetime.complete()
            hold?.close()
        }
    }
    error("下载凭据已失效")
}
