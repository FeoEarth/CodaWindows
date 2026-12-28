// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.core.AccessIssue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.EventQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture

/** Dialog inputs never contain service tokens, stored account secrets or external URL queries.
 * A request belongs to exactly one caller. Dismissing an obsolete sheet cannot resolve its successor. */
internal sealed class PluginInteraction<T> {
    internal val result = CompletableFuture<T>()
    fun accept(answer: T) { result.complete(answer) }
    fun dismiss() { result.cancel(false) }
    fun await(): T = pluginInteractions.await(this)
}

internal class PackageReview @JvmOverloads constructor(
    pages: List<PackageReviewInfo>,
    val guide: AccessIssue? = null,
) : PluginInteraction<Map<String, PackageDecision>>() {
    val pages = pages.toList()
}

internal class ServiceReview(
    val id: String, val description: String, val address: String, val anonymous: Boolean,
    val accounts: Map<String,String>, val allowed: Set<String>, val active: String?,
    val savingToken: Boolean, val hasToken: Boolean, val bundled: Boolean = false,
    val challenges: Map<String?,Boolean> = emptyMap(), val canGrant: Boolean = true,
) : PluginInteraction<ServiceChoice>()

internal class ServiceChoice(val anonymous: Boolean, val accounts: Set<String>, val clear: Boolean,
                             val replacement: PluginSecret? = null)

internal class PluginIndexReview(
    val title: String, val sourceLabel: String, val offers: List<coda.core.Offer>,
    val installed: Map<String,String>, val linked: Set<String>, val limit: Int,
) : PluginInteraction<List<String>>()

internal enum class LxAccessMode { Strict, Public, Offline }
internal enum class HttpMode { Blocked, Ask, Public }
internal enum class AddressChoice { Deny, Allow, PublicHttp, PublicHttps }
internal enum class AddressUse { Lx, PluginRequest, PluginAudio }
internal class AddressReview(
    val name: String, val origin: String, val use: AddressUse = AddressUse.Lx,
) : PluginInteraction<AddressChoice>()
internal class HttpImportReview(origins: List<String>) : PluginInteraction<Unit>() {
    val addresses = origins.groupingBy { it }.eachCount()
    val count = origins.size
    init {
        require(count in 1..PLUGIN_BATCH_LIMIT)
        require(addresses.keys.all { it.startsWith("http://") && lxOrigin(manualImportUrl(it)) == it })
    }
}
internal data class LxChoice(
    val hosts: Set<String>, val keepOrigin: Boolean, val automatic: Boolean = false,
    val mode: LxAccessMode = LxAccessMode.Strict, val resetDenied: Boolean = false, val resetApproved: Boolean = false,
    val offlineStartup: Boolean = false, val httpMode: HttpMode = HttpMode.Blocked,
    val forget: Set<String> = emptySet(),
    val allowListedHttp: Boolean? = null, // Unchanged preserves partial grants.
)
internal class LxReview(
    val text: String, val hosts: Set<String>, val origin: String?, val keepOrigin: Boolean, val automatic: Boolean,
    val suggestions: List<String> = emptyList(), val mode: LxAccessMode = LxAccessMode.Strict,
    val editing: Boolean = false, val denied: Set<String> = emptySet(), val approved: Set<String> = emptySet(),
    val offlineStartup: Boolean = false, val httpMode: HttpMode = HttpMode.Blocked,
    val httpOrigins: Set<String> = emptySet(),
    val enabled: Boolean = true,
    val firstImport: Boolean = false,
) : PluginInteraction<LxChoice>() {
    fun validate(raw: String): Set<String> = LxDomainInput(raw).validate()
}

// The interaction only holds redacted descriptions. A decision identifies one
// entry in this snapshot, never a mutable index into the live script registry.
internal class LxBatchReview(pages: List<LxReview>) : PluginInteraction<Map<Int, LxChoice>>() {
    val pages = pages.toList()
    init {
        require(pages.size in 2..CustomSourceScript.MAX_SAVED)
        require(pages.all { it.editing == pages.first().editing })
    }
}

internal class BrowserReview(val name:String,val origin:String) : PluginInteraction<Unit>()
internal class TakeoverReview(val details:String) : PluginInteraction<Unit>()
internal class InstallSummary(val installed:List<String>, val errors:List<String>) : PluginInteraction<Unit>()

internal val pluginInteractions = InteractionQueue()

/** Only the calling IO worker waits. Never block the Compose dispatcher or the IPC reader.
 * Permission revocation interrupts the worker and cancels its own pending approval, including
 * a request that is still queued behind another plugin's sheet. */
internal class InteractionQueue {
    private val waiting = ArrayDeque<PluginInteraction<*>>()
    private val head = MutableStateFlow<PluginInteraction<*>?>(null)
    val current = head.asStateFlow()
    private var stopped = false
    @Volatile var mounted = false
        private set

    @Synchronized fun start() { stopped = false; mounted = true }

    @Synchronized fun stop() {
        mounted = false
        stopped = true
        waiting.forEach { it.dismiss() }
        waiting.clear()
        head.value = null
    }

    fun <T> await(request: PluginInteraction<T>): T {
        check(!EventQueue.isDispatchThread()) { "插件交互需要后台线程" }
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        synchronized(this) {
            if (stopped || request.result.isDone) throw CancellationException("已取消操作")
            check(waiting.size < 32 && request !in waiting) { "待处理的插件请求过多" }
            waiting.addLast(request)
            head.value = waiting.first()
        }
        try {
            return CodaHostJob.attach(request::dismiss).use {
                val future = request.result
                val answer = if (request is AddressReview) {
                    try { future.get(90, java.util.concurrent.TimeUnit.SECONDS) }
                    catch (_: java.util.concurrent.TimeoutException) { throw LxRequestTimeout() }
                } else request.result.get()
                if (Thread.currentThread().isInterrupted || CodaHostJob.cancellationReason() != null)
                    throw InterruptedException()
                answer
            }
        } finally {
            request.dismiss()
            synchronized(this) {
                waiting.remove(request)
                head.value = waiting.firstOrNull()
            }
        }
    }
}
