// SPDX-License-Identifier: AGPL-3.0-or-later
// The Android rclone-derived session speaks JSON over private pipes on Windows.
package coda.cloud

import coda.library.*
import coda.plugins.PluginCipher
import coda.plugins.atomicWrite
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.io.*
import java.util.Base64
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal fun validDrivePath(path: String) = path.length < 2048 &&
    (path == "/" || path.startsWith("/") && path.substring(1).split("/").all { it.syncComponent() })

internal enum class DriveState { SIGNED_OUT, SAVED, CODE, ACTIVE }

/** There is only one live Apple session. Ending it invalidates every storage reference. */
internal class DriveSession(
    private val directory: File, private val executable: File,
    private val launch: (ProcessBuilder) -> Process = ProcessBuilder::start,
) : AutoCloseable {
    private val file = File(directory,"icloud.session")
    @Volatile var identity = ""
        private set
    private val vault = PluginCipher()
    private val epoch = AtomicLong()
    private val mutable = MutableStateFlow(if (file.isFile) DriveState.SAVED else DriveState.SIGNED_OUT)
    val state = mutable.asStateFlow()
    private val alarm = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r,"Drive timeout").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val lock = Any()
    @Volatile private var process: Process? = null
    private var input: InputStream? = null
    private val pipeBuffer = ByteArray(65536)
    private var pipeOffset = 0
    private var pipeLimit = 0

    private fun start(): Process {
        check(executable.isFile) { "未找到 Windows iCloud 组件" }
        val next = launch(ProcessBuilder(executable.absolutePath).redirectError(ProcessBuilder.Redirect.DISCARD))
        input = next.inputStream
        pipeOffset = 0
        pipeLimit = 0
        process = next
        return next
    }

    private fun readResponseJson(pipe: InputStream): JSONObject {
        var total = 0
        var line: ByteArrayOutputStream? = null
        while (true) {
            if (pipeOffset >= pipeLimit) {
                pipeOffset = 0
                pipeLimit = pipe.read(pipeBuffer)
                if (pipeLimit < 0) throw EOFException()
            }
            var nl = -1
            for (i in pipeOffset until pipeLimit) {
                if (pipeBuffer[i] == 10.toByte()) {
                    nl = i
                    break
                }
            }
            if (nl >= 0) {
                val chunkLen = nl - pipeOffset
                total += chunkLen
                require(total <= 35 shl 20)
                val text = if (line == null) {
                    String(pipeBuffer, pipeOffset, chunkLen, Charsets.UTF_8)
                } else {
                    line.write(pipeBuffer, pipeOffset, chunkLen)
                    line.toString(Charsets.UTF_8)
                }
                pipeOffset = nl + 1
                return JSONObject(text)
            }
            val chunkLen = pipeLimit - pipeOffset
            total += chunkLen
            require(total <= 35 shl 20)
            val out = line ?: ByteArrayOutputStream(maxOf(1024, chunkLen * 2)).also { line = it }
            out.write(pipeBuffer, pipeOffset, chunkLen)
            pipeOffset = pipeLimit
        }
    }

    private fun call(command: JSONObject, version: Long): JSONObject = synchronized(lock) {
        check(version == epoch.get()) { "iCloud 会话已失效" }
        when (command.getString("op")) {
            "login" -> {
                val key = command.getBoolean("china").toString() + "|" + command.getString("user").trim().lowercase()
                identity = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()))
            }
            "restore" -> identity = command.getJSONObject("session").getString("scope")
        }
        val child = process?.takeIf { it.isAlive } ?: start()
        val timeout = alarm.schedule({ child.destroyForcibly() },370,TimeUnit.SECONDS)
        val response = try {
            val request = command.toString().toByteArray()
            require(request.size <= 34 shl 20)
            child.outputStream.apply { write(request); write(10); flush() }
            readResponseJson(requireNotNull(input))
        } catch (ex: Exception) {
            // destroyForcibly can return while isAlive is still true. Detach both ends under lock.
            runCatching { child.destroyForcibly() }.onFailure(ex::addSuppressed)
            process = null
            input = null
            pipeOffset = 0
            pipeLimit = 0
            mutable.value = if (file.isFile) DriveState.SAVED else DriveState.SIGNED_OUT
            throw IOException("iCloud 连接已断开，请重试", ex)
        } finally { timeout.cancel(false) }
        check(version == epoch.get()) { "iCloud 连接已结束" }
        if (!response.optBoolean("ok")) {
            when (response.optString("error")) {
                "two_factor" -> { mutable.value = DriveState.CODE; return@synchronized response }
                "expired" -> { mutable.value = DriveState.SIGNED_OUT; error("Apple 会话过期，请重新登录") }
                "conflict" -> error("远端版本已变化，请重新同步")
                "auth" -> error("请检查 Apple 账号、密码或验证码")
                "limits" -> error("同步文件超出上限")
                "missing" -> error("iCloud 文件尚不可用，未将其视为删除")
                else -> error("iCloud 请求失败，请检查网络与网页版数据访问设置")
            }
        }
        response.optJSONObject("session")?.let {
            atomicWrite(file,vault.sealPlugin("icloud",it.put("scope",identity)))
        }
        response
    }
    private suspend fun authenticate(message: JSONObject) = withContext(Dispatchers.IO) {
        val generation = epoch.incrementAndGet()
        val result = call(message,generation)
        if (generation == epoch.get() && result.optBoolean("ok")) mutable.value = DriveState.ACTIVE
    }
    suspend fun login(user: String, password: String, china: Boolean) {
        require(user.isNotBlank() && password.isNotEmpty())
        authenticate(JSONObject().put("op","login").put("user",user).put("password",password).put("china",china))
    }
    suspend fun verify(code: String) = authenticate(JSONObject().put("op","verify").put("code",code))
    suspend fun restore() = withContext(Dispatchers.IO) {
        require(file.length() in 1..1_048_576)
        authenticate(JSONObject().put("op","restore").put("session",vault.openPlugin("icloud",file.readBytes())))
    }
    suspend fun logout() = withContext(Dispatchers.IO) {
        epoch.incrementAndGet()
        process?.destroyForcibly()
        synchronized(lock) {
            identity = ""
            process = null
            input = null
            java.nio.file.Files.deleteIfExists(file.toPath())
            mutable.value = DriveState.SIGNED_OUT
        }
    }
    fun storage(path: String): SyncStorage {
        val v = epoch.get()
        check(mutable.value == DriveState.ACTIVE) { "请先恢复 iCloud 会话" }
        require(validDrivePath(path)) { "请填写以 / 开头的 iCloud 目录，例如 /Documents" }
        return DriveStorage(path) { request -> call(request,v) }
    }
    override fun close() {
        epoch.incrementAndGet()
        process?.destroyForcibly()
        alarm.shutdownNow()
    }
}

/** Adapted from Coda Android SyncStorage.ICloudStorage. No Drive data is used as a local path. */
internal class DriveStorage(folder: String, private val request: (JSONObject) -> JSONObject) : SyncStorage {
    override val root = SyncEntry(folder.substringAfterLast('/'), true, folder)
    private fun path(parent: SyncEntry, name: String): String {
        require(parent.directory && name.syncComponent())
        return parent.key.trimEnd('/') + "/" + name
    }
    private fun call(op: String, path: String, etag: String? = null, data: ByteArray? = null): JSONObject {
        val body = JSONObject().put("op",op).put("path",path).put("etag",etag)
        if (op == "list" && path == root.key) body.put("fresh",true)
        if (data != null) body.put("data",Base64.getEncoder().encodeToString(data))
        return request(body)
    }
    override fun list(parent: SyncEntry): List<SyncEntry> {
        val entries = call("list",parent.key).getJSONArray("items")
        require(entries.length() <= 50_000)
        return buildList {
            repeat(entries.length()) {
                val item = entries.getJSONObject(it)
                val name = item.getString("name")
                if (name.syncComponent()) add(SyncEntry(name,item.getBoolean("dir"),path(parent,name),
                    item.optString("etag"),item.optLong("size",0),item.optLong("modified",0)))
            }
        }
    }
    override fun mkdir(parent: SyncEntry, name: String): SyncEntry {
        val target = path(parent,name)
        call("mkdir",target)
        return SyncEntry(name,true,target)
    }
    override fun read(entry: SyncEntry, limit: Int): ByteArray {
        require(!entry.directory && entry.size in 0..limit.toLong() && entry.stamp.isNotEmpty())
        val encoded = call("read",entry.key,entry.stamp).getString("data")
        require(encoded.length <= (limit + 2) / 3 * 4)
        return Base64.getDecoder().decode(encoded).also { require(it.size <= limit && it.size.toLong() == entry.size) }
    }
    override fun replace(parent: SyncEntry, name: String, expected: SyncEntry?, data: ByteArray) {
        require(expected == null || expected.stamp.isNotBlank())
        call("write",path(parent,name),expected?.stamp.orEmpty(),data)
    }
    override fun delete(entry: SyncEntry) {
        require(!entry.directory && entry.stamp.isNotBlank())
        call("delete",entry.key,entry.stamp)
    }
}
