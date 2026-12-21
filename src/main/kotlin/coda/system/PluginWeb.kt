// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import kotlinx.coroutines.*
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.awt.Desktop
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Owned by one host activation. The plugin cannot supply an account, file root or profile. */
class PluginWeb(
    private val hosts: Set<String>,
    private val script: (String) -> String,
    private val checkAccess: () -> Unit = {},
    private val reserved: (HttpUrl) -> Boolean = { false },
) : AutoCloseable {
    private val stopped = AtomicBoolean()
    private val active = AtomicReference<WebWindow?>()
    private val session = AtomicReference<WebWindow?>()
    private val browser = AtomicReference<Job?>()

    fun cancel() {
        active.getAndSet(null)?.close()
        session.getAndSet(null)?.close()
        browser.getAndSet(null)?.cancel()
    }

    override fun close() {
        stopped.set(true)
        cancel()
    }

    private fun check() {
        if (stopped.get()) closed()
        checkAccess()
    }

    fun call(method: String, args: JSONArray): Any? = try {
        if (stopped.get()) closed()
        if (method != "ui.openExternal") check()
        when (method) {
            "ui.openExternal" -> {
                val raw = args.getString(0)
                WebPolicy(hosts,reserved,JSONObject().put("url",raw))
                browse(raw)
                null
            }
            "ui.webSession" -> login(args.getJSONObject(0))
            "ui.page" -> page(args)
            else -> throw WebFailure("unsupported", "未知网页操作")
        }
    } catch (_: IllegalArgumentException) {
        throw WebFailure("invalid-argument", "网页参数无效")
    } catch (_: org.json.JSONException) {
        throw WebFailure("invalid-argument", "网页参数格式无效")
    } catch (_: CancellationException) {
        closed()
    } catch (_: InterruptedException) {
        cancel()
        Thread.currentThread().interrupt()
        closed()
    }

    private fun browse(raw: String) {
        try { Desktop.getDesktop().browse(URI(raw)) }
        catch (_: Exception) { throw WebFailure("unavailable", "无法启动默认浏览器") }
    }

    private fun login(options: JSONObject): JSONObject {
        val login = LoginDestination(options)
        val policy = WebPolicy(hosts,reserved,options,login)
        if (login.browserTarget?.scheme == "http") {
            return runBlocking {
                val job = currentCoroutineContext().job
                browser.getAndSet(job)?.cancel()
                try {
                    check()
                    val url = receiveLoopback(login.callback,240_000) { check(); browse(login.raw) }
                    check()
                    JSONObject().put("url",url).put("cookies",JSONArray())
                } finally { browser.compareAndSet(job,null) }
            }
        }
        val window = WebWindow(policy,::check)
        session.getAndSet(window)?.close()
        return try {
            check()
            window.open()
            window.result().also { check() }
        } finally {
            session.compareAndSet(window,null)
            window.close()
        }
    }

    private fun page(args: JSONArray): Any? {
        val op = args.getString(0)
        if (op == "open") {
            val window = WebWindow(WebPolicy(hosts,reserved,args.getJSONObject(2)),::check)
            active.getAndSet(window)?.close()
            try {
                check()
                window.open()
                return window.id
            } catch (e: Throwable) {
                active.compareAndSet(window,null)
                window.close()
                throw e
            }
        }
        val current = active.get()?.takeIf { it.id == args.getString(1) }
        if (op == "close") {
            if (current != null && active.compareAndSet(current,null)) current.close()
            return null
        }
        val window = current ?: closed()
        return try {
            when (op) {
                "load" -> { window.load(); null }
                "cookies" -> window.cookies()
                "evaluate" -> window.evaluate(args.getString(2),args.getJSONObject(3),false)
                "script" -> {
                    val path = args.getString(2).removePrefix("./")
                    require(path.endsWith(".js") && path.none { it == '\\' || it == ':' || it.isISOControl() } &&
                        path.split('/').none { it.isEmpty() || it == "." || it == ".." })
                    window.evaluate(script(path),JSONObject(),true)
                    null
                }
                "show" -> { window.show((args.opt(2) as? String)?.safeLabel()); null }
                "hide" -> { window.hide(); null }
                else -> throw WebFailure("unsupported", "未知网页操作")
            }.also { check() }
        } catch (e: WebFailure) {
            if (e.code == "timeout" && active.compareAndSet(window,null)) window.close()
            throw e
        }
    }
}
