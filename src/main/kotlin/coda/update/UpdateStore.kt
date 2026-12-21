// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.update

import coda.elapsedSince
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.util.prefs.Preferences

internal data class Verified(val file: Path, val digest: String, val size: Long, val version: Version)
internal data class UpdateState(
    val message: String = "", val busy: Boolean = false, val release: Release? = null,
    val verified: Verified? = null, val progress: Int? = null, val notify: Boolean = false,
    val automatic: Boolean = false, val preview: Boolean = false, val saved: Boolean = false,
)

internal class Packages(val directory: Path, private val installed: Boolean) {
    fun copy(version: Version, hash: String, size: Long, stream: InputStream, progress: (Long) -> Unit = {}): Verified {
        Files.createDirectories(directory)
        val output = directory.resolve(filename(version, installed))
        val tmp = Files.createTempFile(directory, "download-", ".part")
        try {
            Files.newOutputStream(tmp).use { transfer(stream, it, size, hash, progress) }
            try { Files.move(tmp, output, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(tmp, output, REPLACE_EXISTING) }
            return Verified(output, hash, size, version)
        } finally { Files.deleteIfExists(tmp) }
    }

    fun importLocal(input: Path, current: Version): Verified {
        val name = input.fileName.toString()
        val version = Version.parse(name.removePrefix("Coda-").substringBefore("-windows-x64"))
            ?: throw UpdateError("请选择原始文件名的 Windows 发行包")
        ensure(name == filename(version, installed) && version > current, "请选择与当前安装方式一致的较新版本")
        val sums = input.resolveSibling("SHA256SUMS")
        ensure(Files.isRegularFile(sums) && Files.size(sums) in 1..MAX_SUMS, "同目录需要官方 SHA256SUMS 文件")
        val digest = checksum(Files.readString(sums), name)
        return Files.newInputStream(input).use { copy(version, digest, Files.size(input), it) }
    }

    fun recheck(packageFile: Verified) {
        ensure(packageFile.file == directory.resolve(filename(packageFile.version, installed)), "文件名不匹配")
        Files.newInputStream(packageFile.file).use {
            transfer(it, OutputStream.nullOutputStream(), packageFile.size, packageFile.digest)
        }
    }
}

private const val uninstallKey = """Software\Microsoft\Windows\CurrentVersion\Uninstall\FeoEarth.Coda"""

// A copied installation must not update or roll back the registered application.
internal fun installedHome(home: Path, local: Path, location: String?): Boolean {
    val registered = if (location.isNullOrEmpty()) local.resolve("Programs/Coda")
        else runCatching { Path.of(location) }.getOrNull() ?: return false
    return registered.isAbsolute && registered == home && home.fileName?.toString().equals("Coda", true) &&
        home != local.resolve("Coda") && Files.isRegularFile(home.resolve("coda-install.marker"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
}

internal class UpdateStore(
    private val prefs: Preferences, private val log: coda.Diagnostics? = null,
    val version: Version? = Version.parse(UpdateStore::class.java.`package`.implementationVersion.orEmpty()),
    checkRelease: ((Version, Boolean, Boolean) -> Release?)? = null,
) : AutoCloseable {
    private val home = Path.of(System.getProperty("coda.home", ".")).toAbsolutePath().normalize()
    private val local = Path.of(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home")).toAbsolutePath()
    private val marker = "coda-install.marker"
    val installed = Platform.isWindows() && installedHome(home, local, runCatching {
        Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, uninstallKey, "InstallLocation")
    }.getOrNull())
    private val packages = Packages(local.resolve("Coda/updates"), installed)
    private val key = UpdateKey(packages.directory.resolve("github-public.dpapi"))
    private val api = GitHub(key)
    private val lookup = checkRelease ?: api::check
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var cancelled = false
    val state = MutableStateFlow(UpdateState(
        preview = prefs.getBoolean("updates.preview", version?.preview == true),
        automatic = prefs.getBoolean("updates.automatic", false), saved = key.available()
    ))
    val previous = if (!installed) null else runCatching {
        val file = home.resolveSibling("Coda.rollback").resolve(marker)
        ensure(Files.size(file) in 1..100, "回退版本标识异常")
        Version.parse(Files.readString(file).trim())?.takeIf { it != version }
    }.getOrNull()

    fun automatic(value: Boolean) {
        prefs.putBoolean("updates.automatic", value)
        state.update { it.copy(automatic = value) }
    }

    fun preview(value: Boolean) {
        prefs.putBoolean("updates.preview", value)
        state.update { it.copy(preview = value, release = null, verified = null, message = "", notify = false) }
    }

    fun dismiss() = state.update { it.copy(notify = false) }

    private suspend fun perform(event: String, message: String, background: Boolean = false, operation: suspend () -> Unit) {
        if (!lock.tryLock()) {
            if (!background) state.update { it.copy(message = "已有更新任务正在进行，请稍后重试") }
            return
        }
        cancelled = false
        val start = System.nanoTime()
        val id = log?.nextOperation()
        log?.record("$event.started", operation = id)
        state.update { it.copy(busy = true, message = message, notify = false) }
        try {
            withContext(Dispatchers.IO) { operation() }
            log?.record("$event.completed", elapsedMs = elapsedSince(start), operation = id)
        } catch (e: CancellationException) {
            log?.record("$event.cancelled", elapsedMs = elapsedSince(start), operation = id)
            state.update { it.copy(message = "已取消") }
            throw e
        } catch (e: Exception) {
            if (cancelled) log?.record("$event.cancelled", elapsedMs = elapsedSince(start), operation = id)
            else log?.record("$event.failed", e, elapsedSince(start), (e as? UpdateError)?.status, id)
            val reason = if (cancelled) "已取消下载" else (e as? UpdateError)?.message ?: "操作失败，请检查网络连接、可用空间或当前账户权限"
            state.update { it.copy(message = reason) }
        } finally {
            state.update { it.copy(busy = false, progress = null) }
            lock.unlock()
        }
    }

    suspend fun token(value: String?) = perform("update.credentials", "正在更新凭据…") {
        if (value == null) key.clear() else key.save(value.trim())
        state.update { it.copy(saved = key.available(), message = if (value == null) "已删除更新令牌" else "已用 Windows DPAPI 保护令牌") }
    }

    suspend fun check(background: Boolean = false) {
        if (background && (!state.value.automatic || System.currentTimeMillis() - prefs.getLong("updates.checked", 0) in 0L..86_399_999)) return
        perform("update.check", "正在检查 GitHub Releases…", background) {
            state.update { it.copy(release = null, verified = null) }
            val current = version ?: throw UpdateError("开发环境没有可比较的发行版本")
            val found = lookup(current, state.value.preview, installed)
            currentCoroutineContext().ensureActive()
            prefs.putLong("updates.checked", System.currentTimeMillis())
            state.update { it.copy(release = found, notify = background && found != null,
                message = if (found == null) "当前已是该通道的最新版本" else "发现新版本 ${found.version.name}") }
        }
    }

    suspend fun download(release: Release) = perform("update.download", "正在获取校验清单…") {
        state.update { it.copy(verified = null) }
        val expected = api.expected(release)
        state.update { it.copy(message = "下载并验证中…", progress = 0) }
        val job = currentCoroutineContext()
        var lastPercent = -1
        api.download(release.payload) { response ->
            val result = packages.copy(release.version, expected, release.payload.size, response.byteStream()) { bytes ->
                job.ensureActive()
                ensure(!cancelled, "已取消下载")
                val percent = (100L * bytes / release.payload.size).toInt()
                if (percent != lastPercent) {
                    lastPercent = percent
                    state.update { it.copy(progress = percent) }
                }
            }
            state.update { it.copy(verified = result, message = "下载完成，SHA-256 校验通过") }
        }
    }

    fun cancel() { cancelled = true; api.cancel() }

    suspend fun local(file: Path) = perform("update.import", "正在验证本地文件…") {
        state.update { it.copy(release = null, verified = null) }
        val result = packages.importLocal(file, version ?: throw UpdateError("当前开发版本不能执行更新"))
        state.update { it.copy(verified = result, release = null, message = "本地清单校验通过，请确认来源可信") }
    }

    suspend fun launch(rollback: Boolean, quit: () -> Unit) = perform("update.launch", "正在复核安装程序…") {
        ensure(installed && version != null, "免安装版本请解压至新目录")
        val target = if (rollback) {
            ensure(previous != null, "没有可回退的安装")
            val helper = packages.directory.resolve(filename(requireNotNull(version), true))
            val hash = prefs.get("updates.installer.${version.name}", "")
            ensure(hash.isNotBlank() && Files.isRegularFile(helper), "缺少已验证的安装程序，请从发行页获取旧版")
            state.update { it.copy(message = "正在校验上个版本的完整性…") }
            verifyBackup(home.resolveSibling("Coda.rollback"), prefs.get("updates.backup.${version.name}", ""))
            Verified(helper, hash, Files.size(helper), version)
        } else state.value.verified ?: throw UpdateError("请先验证更新包")
        packages.recheck(target)
        if (!rollback) {
            prefs.put("updates.backup.${target.version.name}", manifestHash(home))
            prefs.put("updates.installer.${target.version.name}", target.digest)
            prefs.flush()
        }
        val args = mutableListOf(target.file.toString(), "/INAPP")
        if (rollback) args += "/RESTORE"
        ProcessBuilder(args).directory(packages.directory.toFile()).apply {
            environment().remove("CODA_CWD")
            environment().remove("CODA_INVOKE")
        }.start()
        withContext(NonCancellable + Dispatchers.Main) { quit() }
    }

    fun startToken(value: String?) = scope.launch { token(value) }
    fun startCheck(background: Boolean = false) = scope.launch { check(background) }
    fun startDownload(release: Release) = scope.launch { download(release) }
    fun startLocal(file: Path) = scope.launch { local(file) }
    fun startLaunch(rollback: Boolean, quit: () -> Unit) = scope.launch { launch(rollback, quit) }

    override fun close() {
        cancel()
        scope.cancel()
    }
}
