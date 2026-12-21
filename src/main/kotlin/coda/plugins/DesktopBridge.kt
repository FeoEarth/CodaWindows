// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.originKey
import coda.system.PluginWeb
import coda.system.WebFailure
import org.json.JSONArray
import coda.system.pickFiles
import java.awt.KeyboardFocusManager
import java.awt.EventQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class DesktopBridge(
    private val record: PluginRecord,
    private val access: PluginAccess,
    private val login: Boolean,
    private val verifying: Boolean,
    private val toast: (String) -> Unit,
    script: (String) -> String,
    private val event: (String) -> Unit,
    private val onChanged: () -> Unit,
) : CodaBridge {
    override val deviceId = record.installation
    private val network = PluginNetwork(access, login)
    private val prompting = AtomicBoolean()
    private var lastToast: Long? = null
    private val web = lazy {
        PluginWeb(access.hosts, script, access::requireLoginPage,
            reserved = { url -> access.manifest.services.any { it.reserves(url) } })
    }

    override fun changed(source: String) = onChanged()

    /** Keep user prompts off the IPC reader. Cancellation can happen before the EDT
     * constructs a dialog, while its modal loop runs, or as a selection returns. */
    private fun <T> prompt(show: (AtomicReference<() -> Unit>) -> T): T {
        if (!CodaHostJob.stillAwaited()) denyPlugin("后台脚本不能请求交互")
        if (!prompting.compareAndSet(false, true)) throw PluginFailure("busy", "请先完成当前操作")
        val dismiss = AtomicReference<() -> Unit>()
        val result = FutureTask {
            access.check()
            show(dismiss)
        }
        try {
            return CodaHostJob.attach {
                if (result.cancel(false)) EventQueue.invokeLater { dismiss.get()?.invoke() }
            }.use {
                EventQueue.invokeLater(result)
                result.get().also {
                    access.check()
                    if (!CodaHostJob.stillAwaited()) denyPlugin("交互请求已结束")
                }
            }
        } finally {
            if (!result.isDone && result.cancel(false)) EventQueue.invokeLater { dismiss.get()?.invoke() }
            prompting.set(false)
        }
    }

    private fun approveExternal(url: String) {
        val target = PluginNetworkPolicy.url(url, access::allowsHost, access.hosts, access.grants)
        if (!target.isHttps || access.manifest.services.any { it.reserves(target) }) denyPlugin("不能打开此地址")
        if (!CodaHostJob.stillAwaited()) denyPlugin("后台脚本不能请求交互")
        if (!prompting.compareAndSet(false,true)) throw PluginFailure("busy", "请先完成当前操作")
        try {
            BrowserReview(record.manifest.name.take(80),target.originKey()).await()
            access.check()
            if (!CodaHostJob.stillAwaited()) denyPlugin("交互请求已结束")
        } catch (_: java.util.concurrent.CancellationException) {
            throw PluginFailure("cancelled", "已取消打开网页")
        } finally { prompting.set(false) }
    }

    override fun callAsync(capability: String?, member: String?, method: String, args: JSONArray,
                           progress: (Long, Long) -> Unit): Any? {
        access.check()
        if (verifying && (method.startsWith("ui.") || method.startsWith("files.") || method == "net.upload"))
            denyPlugin("验证导入的账号时不能进行交互或上传")
        if (method in setOf("ui.page", "ui.webSession", "ui.openExternal")) {
            access.requirePermission("net")
            access.requirePermission("ui.web")
            if (method == "ui.openExternal") approveExternal(args.getString(0))
            else {
                if (!login || capability != "auth@1" || member !in setOf(
                    "webLogin", "sendSmsCode", "smsLogin", "createQr", "checkLogin", "cancelLogin", "cancelQr"))
                    denyPlugin("只能在用户发起的登录流程中打开网页")
                access.requireLoginPage()
            }
            val browser = web.value
            return CodaHostJob.attach { browser.cancel() }.use {
                access.check()
                try { browser.call(method, args).also { access.check() } }
                catch (error: WebFailure) { throw PluginFailure(error.code, error.message ?: "网页交互失败") }
            }
        }
        if (method == "files.pick") {
            if (capability == null || !CodaHostJob.stillAwaited()) denyPlugin("后台脚本不能请求文件")
            access.requirePermission("files.pick")
            val selected = prompt { dismiss ->
                val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                pickFiles(owner, "向 ${record.manifest.name.take(80)} 提供文件",
                    onCancelReady = { close -> dismiss.set(close) }).firstOrNull()
            }
            return selected?.let { access.handles.register(it) }
        }
        return call(method, args, progress)
    }

    override fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? {
        access.check()
        return when (method.substringBefore('.')) {
            "net", "cookies" -> {
                var milestone = -1
                val result = network.call(method, args) { sent, total ->
                    progress(sent, total)
                    val next = if (total > 0) (sent.toDouble() / total * 10).toInt() else 10
                    if (next > milestone) {
                        milestone = next
                        event("上传 • 已发送 ${next * 10}%")
                    }
                }
                if (method.startsWith("net.") && result is org.json.JSONObject)
                    event("网络请求 · HTTP ${result.optInt("status")}")
                result
            }
            "storage", "secrets" -> access.stored(method, args)
            "log" -> {
                val level = when (args.optString(0)) {
                    "debug" -> "调试"
                    "warn" -> "警告"
                    "error" -> "错误"
                    else -> "信息"
                }
                event("脚本$level · 为保护账号，已隐藏原文")
                null
            }
            else -> when (method) {
                "ui.toast" -> {
                    if (verifying) return null
                    val now = System.nanoTime()
                    if (lastToast?.let { now - it < 1_000_000_000L } == true) return null
                    lastToast = now
                    val label = "${record.manifest.name.take(80)} · ${args.getString(0).take(150)}"
                    EventQueue.invokeLater { runCatching { access.check(); toast(label) } }
                    null
                }
                "files.read" -> access.file(args.getString(0)).readSlice(args.getLong(1), args.getLong(2), access::check)
                "files.describe" -> {
                    access.requirePermission("files.pick")
                    access.handles.describe(args.getString(0), access::check)
                }
                else -> throw PluginFailure("unsupported", "不支持的宿主调用")
            }
        }.also { access.check() }
    }

    override fun cancel() {
        access.close()
        network.cancel()
        if (web.isInitialized()) web.value.close()
    }
}
