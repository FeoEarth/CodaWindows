// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.update

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.ResponseBody
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.util.concurrent.TimeUnit

private const val ROOT = "https://api.github.com/repos/FeoEarth/CodaWindows/releases"
private val CDN = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
private val TOKEN_PATTERN = Regex("[a-zA-Z0-9_]{20,255}")
private val ASSET_URL_PATTERN = Regex("${Regex.escape(ROOT)}/assets/[1-9][0-9]*")

internal class UpdateKey(private val path: Path) {
    private val scope = "Coda.Windows/FeoEarth/CodaWindows/releases/v1".toByteArray()
    fun available() = Files.isRegularFile(path)
    fun clear() { Files.deleteIfExists(path) }
    fun save(value: String) {
        ensure(Platform.isWindows(), "请在 Windows 中使用账户保护功能")
        ensure(value.matches(TOKEN_PATTERN), "令牌格式无效")
        val bytes = value.toByteArray()
        val sealed = try { Crypt32Util.cryptProtectData(bytes, scope, 1, "Coda Windows update", null) }
            finally { bytes.fill(0) }
        Files.createDirectories(path.parent)
        val tmp = Files.createTempFile(path.parent, "key-", ".tmp")
        try {
            Files.write(tmp, sealed)
            try { Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(tmp, path, REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(tmp) }
    }
    fun read(): String? {
        if (!available()) return null
        ensure(Platform.isWindows() && Files.size(path) in 1..4096, "当前用户无法读取更新令牌")
        val bytes = Crypt32Util.cryptUnprotectData(Files.readAllBytes(path), scope, 1, null)
        return try { bytes.decodeToString() } finally { bytes.fill(0) }
    }
}

internal fun updateRequest(url: HttpUrl, asset: Boolean, token: String?): Request {
    val api = url.host == "api.github.com"
    ensure(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
        (api && (url.toString() == "$ROOT?per_page=100" && !asset ||
            asset && url.toString().matches(ASSET_URL_PATTERN)) ||
            asset && url.host in CDN), "发布地址不在允许范围内")
    return Request.Builder().url(url)
        .header("Accept", if (asset) "application/octet-stream" else "application/vnd.github+json")
        .header("Accept-Encoding", "identity").header("User-Agent", "Coda-Windows-Updater")
        .apply { if (api && token != null) header("Authorization", "Bearer $token") }.build()
}

internal class GitHub(private val key: UpdateKey) {
    private val dispatcher = okhttp3.Dispatcher()
    private val client by lazy {
        coda.network.publicHttpClient.newBuilder()
            .dispatcher(dispatcher)
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.MINUTES).build()
            .let { coda.system.MusicHttp(it) }
    }
    @Volatile private var cachedFeedEtag: String? = null
    @Volatile private var cachedFeedTokenHash: Int = 0
    @Volatile private var cachedFeedBody: String? = null

    private fun <T> get(asset: Asset?, consume: (ResponseBody) -> T): T {
        val url = if (asset == null) "$ROOT?per_page=100" else "$ROOT/assets/${asset.id}"
        var request = updateRequest(url.toHttpUrl(), asset != null, key.read())
        repeat(4) {
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> {
                        ensure(response.body.contentLength() != 0L, "发布文件为空")
                        return consume(response.body)
                    }
                    301, 302, 303, 307, 308 -> {
                        val next = response.header("Location")?.let { request.url.resolve(it) }
                        ensure(asset != null && next?.host in CDN, "发布文件重定向不受信任")
                        request = updateRequest(requireNotNull(next), true, null)
                    }
                    401, 404 -> throw UpdateError("无法访问发行页或文件。若已保存令牌，请移除后重试，也可使用本地文件", response.code)
                    403, 429 -> throw UpdateError("访问受限，请检查授权或稍后重试", response.code)
                    else -> throw UpdateError("GitHub 请求失败（HTTP ${response.code}）", response.code)
                }
            }
        }
        throw UpdateError("发布文件重定向次数超限")
    }

    fun check(version: Version, preview: Boolean, installed: Boolean): Release? {
        val token = key.read()
        val tokenHash = token?.hashCode() ?: 0
        val etag = if (tokenHash == cachedFeedTokenHash) cachedFeedEtag else null
        val cached = if (tokenHash == cachedFeedTokenHash) cachedFeedBody else null
        val base = updateRequest("$ROOT?per_page=100".toHttpUrl(), false, token)
        val request = if (etag != null && cached != null) base.newBuilder().header("If-None-Match", etag).build() else base
        val feedText = client.newCall(request).execute().use { response ->
            when (response.code) {
                304 -> cached ?: throw UpdateError("发行列表为空")
                200 -> {
                    val limit = 4 * 1024 * 1024
                    val bytes = response.body.byteStream().readNBytes(limit + 1)
                    ensure(bytes.isNotEmpty(), "发行列表为空")
                    ensure(bytes.size <= limit, "发行列表体积超限")
                    val text = bytes.decodeToString()
                    val newEtag = response.header("ETag")
                    if (newEtag != null) {
                        cachedFeedEtag = newEtag
                        cachedFeedTokenHash = tokenHash
                        cachedFeedBody = text
                    }
                    text
                }
                401, 404 -> throw UpdateError("无法访问发行页或文件。若已保存令牌，请移除后重试，也可使用本地文件", response.code)
                403, 429 -> throw UpdateError("访问受限，请检查授权或稍后重试", response.code)
                else -> throw UpdateError("GitHub 请求失败（HTTP ${response.code}）", response.code)
            }
        }
        return latestRelease(feedText, version, preview, installed)
    }

    fun expected(release: Release): String = get(release.sums) { body ->
        val bytes = body.byteStream().readNBytes(MAX_SUMS.toInt() + 1)
        ensure(bytes.size.toLong() == release.sums.size, "校验清单长度异常")
        release.sums.digest?.let { transfer(bytes.inputStream(), java.io.OutputStream.nullOutputStream(), release.sums.size, it) }
        checksum(bytes.decodeToString(), release.payload.name).also {
            ensure(release.payload.digest == null || it == release.payload.digest, "GitHub 与发行方提供的摘要不同")
        }
    }

    fun download(asset: Asset, consume: (ResponseBody) -> Unit) = get(asset, consume)
    fun cancel() = dispatcher.cancelAll()
}
