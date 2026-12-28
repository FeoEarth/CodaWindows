// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.system.MusicHttp
import coda.network.publicHttpClient
import coda.Diagnostics
import coda.core.Song
import coda.core.Download
import coda.core.DownloadStatus
import coda.library.GeneratedAsset
import coda.library.StoragePaths
import coda.library.StorageArea
import coda.plugins.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.*
import okhttp3.*
import org.jetbrains.skia.*
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal interface ArtworkSource {
    val artworkGeneration: StateFlow<Long>
    fun artworkFailure(error: Exception)
}

private const val MAX_BYTES = 8_388_608
private const val PREVIEW_BYTES = 1_048_576
private val OFFLINE_PATTERN = Regex("offline-[a-f0-9]{64}\\.jpg")
private val images by lazy {
    publicHttpClient.newBuilder().callTimeout(12, TimeUnit.SECONDS).build().let(::MusicHttp)
}

private class ImageStatus(val status: Int) : IOException()
private class InvalidImage(cause: Exception) : IOException(cause)

// When a square cover uses a smaller tier, prefer JPEG's native half or
// full-size IDCT over a fractional scale. This reduces aliasing on fine
// details without decoding more pixels than the original crop budget.
internal fun jpegEighths(edge: Int, limit: Int, cropLimit: Int): Int {
    val minimum = (limit * 8 + edge - 1) / edge
    if (cropLimit <= limit) return minimum
    val available = (minOf(edge, cropLimit) * 8 + edge - 1) / edge
    return when {
        minimum == 3 && available >= 4 -> 4
        minimum in 5..7 && available == 8 -> 8
        else -> minimum
    }
}

// WebP can decode at the requested dimensions. Other codecs need a full frame.
// The caller owns the returned immutable bitmap (or transfers it to Compose).
internal fun artworkBitmap(bytes: ByteArray, target: Int, maxPixels: Int, cropLimit: Int = 0,
                           maxEdge: Int = 8192, formats: Set<EncodedImageFormat>? = null): Bitmap {
    require(target > 0)
    Data.makeFromBytes(bytes).use { data ->
        Codec.makeFromData(data).use { codec ->
            val w = codec.width
            val h = codec.height
            require(w in 1..maxEdge && h in 1..maxEdge && w.toLong() * h <= maxPixels)
            require(formats == null || codec.encodedImageFormat in formats)
            val edge = maxOf(w, h)
            val limit = minOf(edge, if (w == h) target else maxOf(target, cropLimit))
            val width = maxOf(1, w * limit / edge)
            val height = maxOf(1, h * limit / edge)
            val (dw, dh) = when (codec.encodedImageFormat) {
                EncodedImageFormat.JPEG -> {
                    val eighths = jpegEighths(edge, limit, cropLimit)
                    (w * eighths + 7) / 8 to (h * eighths + 7) / 8
                }
                EncodedImageFormat.WEBP -> width to height
                else -> w to h
            }
            val result = Bitmap()
            try {
                check(result.allocN32Pixels(width, height))
                if (dw == width && dh == height) {
                    codec.readPixels(result)
                } else {
                    decodeBitmaps.scale(codec, dw, dh, result, Rect.makeWH(width.toFloat(), height.toFloat()))
                }
                return result.setImmutable()
            } catch (failure: Throwable) {
                result.close()
                throw failure
            }
        }
    }
}

// Always encode actual JPEG for Windows SMTC, removing metadata and trailing data.
internal fun displayJpeg(bytes: ByteArray): ByteArray = try {
    require(bytes.size in 1..MAX_BYTES)
    artworkBitmap(bytes, 1200, 16_000_000).use { bitmap ->
        Image.makeFromBitmap(bitmap).use { rendered ->
            requireNotNull(rendered.encodeToData(EncodedImageFormat.JPEG,92)).use { it.bytes }
        }
    }
} catch (error: Exception) { throw InvalidImage(error) }

internal fun imageRedirect(url: HttpUrl, location: String?): HttpUrl {
    val next = requireNotNull(location?.let(url::resolve))
    require(next.isHttps && artworkUrl(next.toString()) == next)
    return next
}

// A slow CDN must not occupy a decoder. Hold the transfer slot through decode
// so at most four compressed responses and two decoded bitmaps can be in flight.
internal class ArtworkRequests(
    private val client: Call.Factory = images,
    private val encode: (ByteArray) -> ByteArray = ::displayJpeg,
) {
    private val transfers = Semaphore(4)
    private val decoders = Semaphore(2)

    suspend fun fetch(url: HttpUrl, verify: (HttpUrl) -> Unit): ByteArray = transfers.withPermit {
        // Closing the OkHttp call also wakes a TLS socket blocked in read().
        val lifetime = Job(currentCoroutineContext()[Job])
        val bytes = try {
            runInterruptible(Dispatchers.IO) { readImage(url, verify, client, lifetime) }
        } catch (error: IOException) {
            // When cancel() wakes execute(), OkHttp may win the race against
            // thread interruption and report a socket failure.
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            lifetime.complete()
        }
        decoders.withPermit {
            currentCoroutineContext().ensureActive()
            encode(bytes)
        }
    }
}

private fun readImage(url: HttpUrl, verify: (HttpUrl) -> Unit, client: Call.Factory, lifetime: Job): ByteArray {
    var target = url
    repeat(5) {
        lifetime.ensureActive()
        verify(target)
        val request = Request.Builder().url(target)
            .header("Accept","image/jpeg,image/png,image/webp,image/gif")
            .header("User-Agent", coda.core.Product.mediaUserAgent).build()
        val call = client.newCall(request)
        lifetime.invokeOnCompletion { if (it != null) call.cancel() }
        call.execute().use { response ->
            if (response.isRedirect) {
                target = imageRedirect(target,response.header("Location"))
            } else {
                if (response.code != 200) throw ImageStatus(response.code)
                val body = response.body
                require(body.contentLength() <= MAX_BYTES)
                val bytes = body.byteStream().readNBytes(MAX_BYTES + 1)
                lifetime.ensureActive()
                verify(target)
                return bytes
            }
        }
    }
    error("图片重定向过多")
}

internal fun artworkCacheKey(owner: PluginRecord, song: Song, enabled: Boolean) =
    Hashing.sha256Hex(JSONArray(listOf(owner.installation, owner.digest, owner.revision,
        song.key, song.cover ?: song.raw, enabled)).toString())

// Credential renewals and persisted metadata scrubbing must not strand downloaded art.
// Song.key includes provider, kind and account. Installation changes on an untrusted update.
internal fun offlineArtworkName(installation: String, song: Song) =
    "offline-" + Hashing.sha256Hex(JSONArray(listOf(installation,song.key)).toString()) + ".jpg"

internal class Artwork(
    private val directory: File, private val gate: Gateway, private val log: Diagnostics,
    private val anonymous: () -> Boolean, private val generation: () -> Long,
    private val downloaded: (Song) -> Boolean,
    private val storage: StoragePaths? = null,
) {
    private val permanent = storage?.data?.resolve("pictures")?.toFile() ?: directory
    private val managed = storage?.managed(StorageArea.Covers)
    private class KeyLock {
        val mutex = Mutex()
        val refs = AtomicInteger()
    }
    private val keyLocks = ConcurrentHashMap<String, KeyLock>()
    private val diskBudget = ArtworkDiskBudget(directory, evict = ::evictIfIdle)
    private val requests by lazy { ArtworkRequests() }
    private val unavailable = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) = size > 256
    }

    // Serialize removal with reader registration for this name only. A
    // containsKey check followed by delete could race a new cache hit.
    private fun evictIfIdle(path: Path): Boolean {
        var removed = false
        keyLocks.compute(path.fileName.toString()) { _, active ->
            if (active == null) removed = path.toFile().delete()
            active
        }
        return removed
    }

    private suspend inline fun <T> withKeyLock(key: String, crossinline block: suspend () -> T): T {
        val holder = keyLocks.compute(key) { _, existing ->
            (existing ?: KeyLock()).also { it.refs.incrementAndGet() }
        }!!
        return try {
            holder.mutex.withLock { block() }
        } finally {
            if (holder.refs.decrementAndGet() == 0) {
                keyLocks.computeIfPresent(key) { _, existing ->
                    if (existing === holder && existing.refs.get() == 0) null else existing
                }
            }
        }
    }

    private suspend fun resolve(song: Song, owner: PluginRecord): HttpUrl? {
        val bound = song.installation == owner.installation
        if (bound && !song.cover.isNullOrBlank()) return requireNotNull(artworkUrl(song.cover))
        val item = song.wire()
        if (bound) artworkUrl(item.art())?.let { return it }
        else if (song.kind != "song") return null
        val source = song.sourceId
        val members = gate.source(source).members
        suspend fun read(name: String, value: Any) =
            gate.call(source,name,value,account = song.accountId, expected = owner)
        val result = when {
            song.kind == "PLAYLIST" && "getPlaylistCover" in members -> read("getPlaylistCover",item) as? String
            song.kind == "song" && "getSongs" in members ->
                read("getSongs",JSONArray().put(item)).array().rows().firstOrNull { it.text("id") == song.id }?.art()
            else -> null
        }
        return artworkUrl(result)
    }

    fun pruneOffline(jobs: Collection<Download>) {
        val root = permanent.toPath()
        if (Files.notExists(root, NOFOLLOW_LINKS)) return
        try { GeneratedAsset.Cover.checkDirectory(root) }
        catch (failure: Exception) {
            log.event("artwork.cache.cleanup", failure)
            return
        }
        val records = gate.host.list()
        val keep = jobs.asSequence().filter { it.status == DownloadStatus.COMPLETE && (it.file == null || downloaded(it.song)) }
            .flatMap { job -> records.asSequence().filter { job.song.sourceId in it.modes }
                .map { offlineArtworkName(it.installation,job.song) } }.toHashSet()
        permanent.listFiles()?.forEach { file ->
            if (OFFLINE_PATTERN.matches(file.name) && file.name !in keep &&
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && !file.delete()) log.event("artwork.cache.cleanup")
        }
    }

    private fun validJpegBytes(bytes: ByteArray): Boolean = bytes.size in 4..MAX_BYTES &&
        (bytes[0].toInt() and 255) == 255 && (bytes[1].toInt() and 255) == 216 &&
        (bytes[bytes.size - 2].toInt() and 255) == 255 && (bytes[bytes.size - 1].toInt() and 255) == 217

    suspend fun load(song: Song): File? = loadInternal(song, wantBytes = false)?.first

    suspend fun loadBytes(song: Song): ByteArray? = loadInternal(song, wantBytes = true)?.second

    // A restore preview may only use an already authorized local file.
    // Never resolve a URL, update the disk LRU or repair a cache miss here.
    suspend fun preview(song: Song) = loadInternal(song, wantBytes = true, cachedOnly = true)?.second

    private fun previewFile(file: File): Pair<File, ByteArray>? {
        val path = file.toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || file.length() !in 4..PREVIEW_BYTES.toLong()) return null
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(PREVIEW_BYTES + 1) }
        return if (bytes.size <= PREVIEW_BYTES && validJpegBytes(bytes)) file to bytes else null
    }

    private suspend fun loadInternal(song: Song, wantBytes: Boolean, cachedOnly: Boolean = false): Pair<File, ByteArray?>? {
        if (song.sourceId == "local") {
            val file = song.cover?.let { File(it).canonicalFile } ?: return null
            require(file.parentFile == permanent.parentFile.resolve("library/covers").canonicalFile ||
                storage?.localCover(file.toPath()) == true)
            if (cachedOnly) return previewFile(file)
            val len = file.length()
            if (len !in 1..MAX_BYTES) return null
            return file to if (wantBytes) file.readBytes() else null
        }
        val offline = downloaded(song)
        val folder = if (offline) permanent else managed?.checked()?.toFile() ?: directory
        require(Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) { "封面缓存目录不可用" }
        val epoch = generation()
        val owner = gate.owner(song.sourceId)
        require(song.installation.isBlank() || song.installation == owner.installation) { "封面来源已更换" }
        val enabled = anonymous()
        val scope = currentCoroutineContext()
        fun fresh() {
            scope.ensureActive()
            check(epoch == generation() && owner === gate.owner(song.sourceId) &&
                owner.active(song.sourceId).orEmpty() == song.accountId && enabled == anonymous() &&
                (!offline || downloaded(song)))
        }
        fresh()
        val transient = artworkCacheKey(owner,song,enabled) + ".jpg"
        val key = if (offline) offlineArtworkName(owner.installation,song) else transient
        val dest = folder.resolve(key)
        return withKeyLock(key) {
            fresh()
            if (cachedOnly) return@withKeyLock previewFile(dest).also { fresh() }
            if (offline && !dest.exists()) {
                val prior = directory.resolve(transient)
                withKeyLock(transient) {
                    fresh()
                    if (managed?.matches(directory.toPath()) != false &&
                        Files.isRegularFile(prior.toPath(), NOFOLLOW_LINKS) && prior.length() in 4..MAX_BYTES) {
                        atomicWrite(dest,prior.readBytes())
                    }
                }
            }
            if (Files.isRegularFile(dest.toPath(), NOFOLLOW_LINKS)) {
                val cachedBytes = if (wantBytes && dest.length() in 4..MAX_BYTES) dest.readBytes() else null
                val valid = if (cachedBytes != null) {
                    validJpegBytes(cachedBytes)
                } else {
                    dest.length() in 4..MAX_BYTES && dest.inputStream().use {
                        it.read() == 255 && it.read() == 216 && it.skip(dest.length() - 4) == dest.length() - 4 &&
                            it.read() == 255 && it.read() == 217
                    }
                }
                if (valid) {
                    fresh()
                    if (!offline) diskBudget.hit(key)
                    return@withKeyLock dest to cachedBytes
                }
                log.event("artwork.cache.corrupt")
                dest.delete()
            }
            if (synchronized(unavailable) { (unavailable[key] ?: 0) > System.currentTimeMillis() }) return@withKeyLock null
            val url = resolve(song, owner)
            if (url == null) {
                synchronized(unavailable) { unavailable[key] = System.currentTimeMillis() + 60_000 }
                return@withKeyLock null
            }
            fun verify(target: HttpUrl) {
                fresh()
                if (enabled && displayOrigin(owner.digest,song.sourceId,owner.grants,target)) {
                    check(!gate.host.paused(owner.id) && owner.manifest.services.none { it.reserves(target) })
                    PluginNetworkPolicy.url(target.toString(), { it == target.host }, grants = owner.grants, dynamicHttp = false)
                } else gate.host.checkUrl(song.sourceId,target.toString(),false)
            }
            val first = url.sizedArtwork()
            val bytes = try {
                requests.fetch(first,::verify)
            } catch (error: IOException) {
                // Moving to another shelf cancels in-flight image IO. Avoid a
                // spurious retry or a second DNS failure for the very same host.
                scope.ensureActive()
                if (error is java.net.UnknownHostException) throw error
                if (error is PluginFailure || error is ImageStatus && (error.status == 429 || error.status in 400..499 && first == url) ||
                    error is InvalidImage && first == url) throw error
                log.event("artwork.retry",error)
                delay(350)
                requests.fetch(url,::verify)
            }
            fresh()
            if (offline) atomicWrite(dest,bytes) else {
                managed?.checked()
                diskBudget.write(dest,bytes)
            }
            fresh()
            dest to if (wantBytes) bytes else null
        }
    }
}

internal fun Diagnostics.artworkError(error: Exception) = record(when (error) {
    is PluginFailure -> if (error.code == "permission-denied") "artwork.denied" else "artwork.plugin"
    is InvalidImage -> "artwork.decode"
    is ImageStatus -> when (error.status) {
        401,403 -> "artwork.http.denied"
        404 -> "artwork.http.missing"
        429 -> "artwork.http.throttled"
        else -> "artwork.http.error"
    }
    is IOException -> "artwork.io"
    is IllegalArgumentException -> "artwork.invalid"
    else -> "artwork.unavailable"
},error, httpStatus = (error as? ImageStatus)?.status)
