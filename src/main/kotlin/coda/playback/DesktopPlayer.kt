// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.Diagnostics
import coda.core.*
import coda.system.BackgroundRecovery
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

private const val MAX_FAILED_PROVIDERS = 3
private const val MAX_FAILED_SLOTS = 5
private const val RADIO_LIMIT = 2000
private const val VOLUME_SAVE_DELAY_MS = 250L

/**
 * Single writer for transport, audible timeline, queue and native endpoint. There is no
 * asynchronous callback capable of publishing a song. Only accepted, drained PCM can
 * advance a transition. All IO, inference and persistence run outside this thread.
 */
class DesktopPlayer internal constructor(
    data: File, bin: File, private val resolver: Resolver, private val outputFactory: (() -> Output)?,
    private val exclusiveFactory: (String?, OutputMode, PcmFormat) -> ExclusiveOutput,
) : PlaybackControls {
    internal constructor(data: File, bin: File, resolver: Resolver, outputFactory: (() -> Output)?) :
        this(data, bin, resolver, outputFactory, ::openExclusive)

    constructor(data: File, bin: File, resolver: Resolver) : this(data, bin, resolver, null)

    private val file = PlaybackFile(data)
    private var restoreFailure: Exception? = null
    @Volatile internal var diagnostic: ((String, Throwable?) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) restoreFailure?.let {
                restoreFailure = null
                report("playback.queue.restore.failed", it)
            }
        }

    @Volatile internal var diagnostics: Diagnostics? = null
        set(value) {
            field = value
            diagnostic = value?.let { it::event }
        }
    @Volatile private var activeTrace: PlaybackTrace? = null
    internal fun operationFor(slot: String) = activeTrace?.takeIf { it.slot == slot }?.operation

    private fun report(event: String, failure: Throwable? = null) {
        val trace = activeTrace
        if (trace != null && !event.startsWith("playback.queue.")) trace.event(event, failure)
        else runCatching { diagnostic?.invoke(event, failure) }
    }

    private var p: Playback
    private var ordered: List<QueueItem>
    // The priority run is in both queue orders, from the current slot through
    // this inclusive boundary. No second collection of tracks to reconcile.
    private var priorityEnd: String?
    private val options: MutableStateFlow<MixOptions>
    private val selected: MutableStateFlow<String?>
    private val route: MutableStateFlow<AudioRoute>
    private val direct get() = route.value.mode == OutputMode.Direct
    // Retain the actual default across seeks and rate changes, only for
    // uninterrupted direct playback. Never save it as a routing preference.
    private var directEndpoint: String? = null
    init {
        val saved = file.load { restoreFailure = it }
        p = saved.player
        ordered = saved.ordered
        priorityEnd = saved.priorityEnd
        options = MutableStateFlow(saved.options)
        selected = MutableStateFlow(saved.endpoint)
        route = MutableStateFlow(AudioRoute(saved.mode))
    }

    private val updates = PlaybackUpdates(p)
    private val feedback = MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val notices = feedback.asSharedFlow()
    override val state = updates.state
    override val contentChanges = updates.contentChanges
    override val mixOptions = options.asStateFlow()

    override val endpoint = selected.asStateFlow()
    override val audioRoute = route.asStateFlow()
    private val spectrum: PlaybackSpectrumSource = PlaybackSpectrumSource(::retireMeter)
    @Volatile private var meter: PlaybackSpectrum? = null
    private var meterRetirement: Job? = null

    // Start the FFT worker on the first visual subscription, never in the audio pump.
    override fun openSpectrum(): SpectrumReader = synchronized(spectrum) {
        meterRetirement?.cancel()
        spectrum.openReader().also { refreshMeter() }
    }

    private fun refreshMeter() = synchronized(spectrum) {
        if (direct || !spectrum.hasReaders || closed.get()) {
            meter?.close()
            meter = null
            spectrumBuffers.clear()
        } else if (meter == null) {
            spectrumBuffers.prepare(RENDER_BLOCKS)
            meter = PlaybackSpectrum(spectrum)
        }
    }

    private fun retireMeter() = synchronized(spectrum) {
        if (meter != null && !spectrum.hasReaders && !closed.get()) {
            meterRetirement?.cancel()
            meterRetirement = scope.launch {
                delay(5_000)
                refreshMeter()
            }
        }
    }

    private val owner = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "Coda audio").apply {
            isDaemon = true
            // Fallback when Windows multimedia scheduling isn't available.
            // WASAPI enrolls this thread only while the endpoint is running.
            if (windows) priority = Thread.NORM_PRIORITY + 1
        }
    }.apply {
        // Idle deadlines can be a minute away. A control gesture should
        // immediately release every timer it supersedes.
        removeOnCancelPolicy = true
    }
    private val closed = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class SaveRequest(val state: Saved, val periodic: Boolean)
    private val saves = Channel<SaveRequest>(Channel.CONFLATED)
    private val writer = scope.launch(start = CoroutineStart.LAZY) {
        for ((snapshot, periodic) in saves) {
            try { file.save(snapshot, periodic) }
            catch (failure: Exception) {
                ensureActive()
                report("playback.queue.save.failed", failure)
                // A normal submit would schedule another save, looping on persistent IO errors.
                submit(save = false) {
                    p = p.copy(accessHelp = null, error = "无法保存播放队列")
                }
            }
        }
    }
    private val decoder = Decoder(bin)
    override val quality: QualityService? = (resolver as? QualityResolver)?.also { it.inspect = ::inspect }
    private val analysis = lazy { Analysis(decoder) }

    // Use the exact playback decoder, including its protocol and demuxer allowlists.
    // Wait for decoded PCM and the input diagnostics, then tear down the silent deck.
    private suspend fun inspect(stream: Stream): QualityFacts = withTimeout(30_000) {
        val probe = Deck(QueueItem(Song("probe","probe","")), Selection(), 0L, false, decoder, this, ::report) { stream }
        try {
            while (!probe.ready || probe.input == null) {
                if (probe.failed || probe.exhausted) {
                    if (probe.timedOut) throw StreamReadFailure(StreamProblem.Timeout)
                    error("音频无法验证")
                }
                delay(15)
            }
            val input = requireNotNull(probe.input)
            QualityFacts(probe.actualQuality, input.label, input.durationMs)
        } finally { probe.cancel() }
    }
    private var mixer: Mixer? = null
    @Volatile internal var standbyReady = false
        private set

    internal fun upcomingSource(): String? = if (resolver.isDisconnected()) null
        else state.value.upcomingSource(options.value, standbyReady, System.currentTimeMillis(), direct)
    private var candidate: Deck? = null
    private var readySince = 0L
    private var output: Output? = null
    private var submitted = 0L
    private val spectrumBuffers = PcmBlockPool(QUANTUM * 2, RENDER_BLOCKS)
    private val timeline = ArrayDeque<Rendered>(RENDER_BLOCKS)
    private var running = false
        set(value) {
            if (!value) {
                advancingSince = null
                pacing.reset()
                warmGate.reset()
            }
            field = value
        }
    private var lastSave = 0L
    private var lastPublish = 0L
    private var volumeSave: ScheduledFuture<*>? = null
    // Owned by the audio thread. load/stop also publish when reached from the
    // pump, but a submitted command already saves its final state on return.
    private var saveOnCommandExit = false
    private val audible = AudibleClock()
    private var deviceRetry = false
    private var pausedAt = 0L
    @Volatile private var lastAdvance = 0L
    @Volatile private var advancingSince: Long? = null
    // Short devices never qualify for the 8 ms pump. Check actual device
    // consumption, independently of the current polling interval.
    internal val outputAdvancingSince get() = advancingSince?.takeIf {
        System.nanoTime() - lastAdvance in 0L..500_000_000L
    }
    @Volatile internal var backgroundRecovery: BackgroundRecovery? = null
    @Volatile internal var underruns = 0L
        private set
    @Volatile private var nearUnderruns = 0L
    override val outputWarnings get() = underruns + nearUnderruns
    @Volatile internal var outputBuffer = OutputBuffer.Interactive
        set(value) {
            if (value == field) return
            field = value
            when (value) {
                OutputBuffer.Background -> decoder.buffers.retain(8)
                OutputBuffer.Quiet -> decoder.buffers.retain(16)
                else -> decoder.buffers.retain()
            }
            if (!state.value.playing) submit(save = false) { }
        }
    private val pauseGraceMs get() = if (outputBuffer == OutputBuffer.Background) 12_000L else 60_000L
    private val pacing = OutputPacing()
    private val warmGate = WorkerWarmup()

    // Search typing may prepare the same empty bridge. An actual search
    // never consults this hint and can always start its worker on demand.
    internal fun canWarmSearch() = state.value.let {
        !it.loading && !it.switching && (!it.playing ||
            outputAdvancingSince != null && warmGate.ready(System.nanoTime()) && backgroundRecovery?.allowed != false)
    }

    private val reserve = OutputReserve()
    private val prime = OutputPrime()
    private var heard = 0L
    private var drained = false
    private val failedSlots = mutableSetOf<String>()

    private var pumpFuture: ScheduledFuture<*>? = null
    @Volatile private var pumpIntervalMs = 0L

    // Read from the background memory monitor. A stopped endpoint or a
    // delayed pump must never be mistaken for a well-filled device queue.
    internal val backgroundBuffered get() = outputBuffer == OutputBuffer.Background &&
        pumpIntervalMs == BACKGROUND_POLL_MS && System.nanoTime() - lastAdvance in 0L..20_000_000L

    private val pumpStep: () -> Unit = {
        pump()
        updatePumpSchedule()
    }

    private fun runPump() = guard("playback.pump.failed", pumpStep)

    private fun updatePumpSchedule() {
        if (closed.get()) {
            pumpFuture?.cancel(false)
            pumpFuture = null
            pumpIntervalMs = 0L
            return
        }
        val needActive = p.playing && !waitingForRadio && offlineScan == null || candidate != null
        if (needActive) {
            val sink = output
            val interval = if (running && !p.loading && candidate == null && sink != null)
                outputBuffer.pollMs(submitted - heard, sink.capacity, (sink as? ExclusiveOutput)?.format?.rate ?: RATE,
                    recovering = pacing.quick || backgroundRecovery?.allowed == false)
            else 4L
            if (interval != pumpIntervalMs || pumpFuture?.isDone != false) {
                val first = if (running && pumpFuture?.isDone == false && pumpIntervalMs != 0L) interval else 0L
                pumpFuture?.cancel(false)
                pumpFuture = owner.scheduleWithFixedDelay(::runPump, first, interval, TimeUnit.MILLISECONDS)
                pumpIntervalMs = interval
            }
            return
        }
        if (pumpIntervalMs != 0L) {
            pumpFuture?.cancel(false)
            pumpFuture = null
            pumpIntervalMs = 0L
        }
        val nextIdleDelayMs = minOf(
            if (mixer != null) maxOf(1L, pauseGraceMs - (System.nanoTime() - pausedAt) / 1_000_000L + 50L) else Long.MAX_VALUE,
            p.sleepUntilMs?.let { maxOf(1L, it - System.currentTimeMillis() + 10L) } ?: Long.MAX_VALUE,
        )
        pumpFuture?.cancel(false)
        pumpFuture = if (nextIdleDelayMs == Long.MAX_VALUE) null
        else owner.schedule(::runPump, nextIdleDelayMs, TimeUnit.MILLISECONDS)
    }

    private fun publish(force: Boolean = true) {
        val now = System.nanoTime()
        val emit = force || now - lastPublish >= 33_000_000L
        val persist = force || p.playing && now - lastSave >= 5_000_000_000L
        // Fold the latest drained block only when something will observe it.
        if (emit || persist) p = audible.take(p)
        if (emit) {
            if (!p.playing || !direct || selected.value != null) directEndpoint = null
            if (p.radioSource != null || radioTail != null) planRadio()
            updates.publish(p)
            lastPublish = now
        }
        if (persist && !saveOnCommandExit) {
            volumeSave?.cancel(false)
            volumeSave = null
            writer.start()
            saves.trySend(SaveRequest(Saved(p, ordered, options.value, selected.value, priorityEnd, route.value.mode), periodic = !force))
            lastSave = now
        }
    }

    private fun submit(save: Boolean = true, action: () -> Unit) {
        if (closed.get()) return
        try {
            owner.execute {
                guard("playback.command.failed") {
                    p = audible.take(p)
                    saveOnCommandExit = save
                    try {
                        action()
                    } finally {
                        saveOnCommandExit = false
                    }
                    if (save) publish() else updates.publish(p)
                    updatePumpSchedule()
                }
            }
        } catch (_: RejectedExecutionException) { check(closed.get()) }
    }

    private class OutputFailure(val event: String, cause: Exception) : Exception(cause)

    private inline fun <T> outputCall(event: String, action: () -> T): T = try {
        action()
    } catch (failure: Exception) {
        throw OutputFailure(event, failure)
    }

    private fun guard(event: String, action: () -> Unit) {
        try { action() }
        catch (failure: LinkageError) {
            report("playback.native.failed", failure)
            stop("音频组件不可用，请检查安装文件")
        }
        catch (failure: Exception) {
            if (failure is OutputFailure) report(failure.event, failure.cause) else report(event, failure)
            val unsupported = (failure.cause as? UnsupportedAudio) ?: (failure as? UnsupportedAudio)
            if (unsupported != null) stop(unsupported.hint)
            // Do not route full-scale samples to a different default endpoint
            // after a disconnect. Let the listener check its physical gain.
            else if (direct && failure is OutputFailure && selected.value == null)
                stop("直通输出中断，请确认默认设备并调低设备音量后重新播放")
            else if (selected.value == null && output != null && p.playing && !deviceRetry) {
                report("playback.output.retry")
                deviceRetry = true
                restart()
            } else stop(if (selected.value == null) "音频输出中断，请检查默认播放设备后重试"
                else "指定播放设备不可用，请重新连接或在设置中切换输出设备")
        }
    }

    // A manual source belongs to the audible slot, including after a seek.
    private val downloadSlots = mutableMapOf<String,Selection>()
    private fun selectionFor(item: QueueItem) = if (item.id == p.currentId)
        p.selection.takeIf { resolver.allowsAudio(item.song,it.provider) } ?: Selection()
        else downloadSlots[item.id] ?: Selection()

    private fun deck(item: QueueItem, at: Long, stream: Stream? = null,
                     selection: Selection = selectionFor(item), refresh: Boolean = false, ahead: Boolean = false,
                     switching: Boolean = false, excluded: Set<String> = emptySet()): Deck {
        val trace = diagnostics?.takeIf { it.observing }?.let { PlaybackTrace(it, item.id, ahead, switching) }
        val onFailure: (String, Throwable?) -> Unit = { name, error ->
            when {
                trace?.speculative == true -> trace.event("playback.candidate.unavailable")
                trace != null -> trace.event(name, error)
                diagnostics == null -> report(name, error)
                !ahead && !switching -> diagnostics?.event(name, error)
            }
        }
        return Deck(item, selection, at, refresh, decoder, scope, onFailure, trace, excluded, preloaded = ahead, direct = direct) {
            stream?.takeIf { resolver.allowsAudio(item.song,it.provider) && it.expiresAtMs > System.currentTimeMillis() + 2000 && !refresh &&
                (selection.pin.isEmpty() || selection.pin == it.pin) }
                ?: when {
                    ahead -> resolver.preload(item.song,selection)
                    refresh && stream != null -> resolver.recover(item.song,stream,excluded)
                    else -> resolver.resolve(item.song,selection,refresh)
                }
        }
    }

    private fun attach(a: Deck) {
        activeTrace = a.trace
        a.trace?.speculative = false
        mixer = Mixer(a, { item, at, stream -> deck(item, at, stream, ahead = true) }, scope, analysis, ::report)
    }

    private var eligibility: Job? = null
    private var warmup: Job? = null
    private var checking: QueueItem? = null
    private var deniedAt: Long? = null

    private fun clearEligibility() {
        warmup?.cancel()
        warmup = null
        warmGate.reset()
        eligibility?.cancel()
        eligibility = null
        checking = null
        deniedAt = null
    }

    // A single in-flight check or short denial belongs to the current successor.
    // Streams.preload revalidates permissions on the decoder worker before resolving.
    private fun checkNext(m: Mixer, opts: MixOptions?) {
        if (p.sleepAtEnd || eligibility != null) return
        val step = m.preloadStep(opts, p.sleepUntilMs)
        if (step != PreloadStep.Decode) {
            if (step == PreloadStep.Warm && warmup == null && resolver is SourceWarmup) {
                if (!warmGate.ready(System.nanoTime())) return
                val item = p.nextItem(m.primary.item.id, true) ?: return
                val selection = selectionFor(item)
                if (item.song.sourceId != "local" && selection.provider != "local" && !pacing.prepareWorker(heard)) return
                warmup = scope.launch {
                    try { runInterruptible { resolver.prepareWorker(item.song, selection) } }
                    catch (failure: Exception) {
                        ensureActive()
                        report("playback.preload.warm.failed", failure)
                    }
                }
            }
            return
        }
        deniedAt?.let {
            // Long AutoMix windows can otherwise poll a denied provider
            // hundreds of times. Policy changes still replan immediately.
            val far = m.primary.durationMs - m.primary.position > NORMAL_LEAD_SECONDS * 1_000L
            if (System.nanoTime() - it < (if (far) 2_000_000_000L else 500_000_000L)) return
        }
        val item = p.nextItem(m.primary.item.id, true) ?: return
        val selection = selectionFor(item)
        checking = item
        eligibility = scope.launch {
            val request = coroutineContext.job
            val allowed = try {
                runInterruptible { resolver.canPreload(item.song, selection) }
            } catch (failure: Exception) {
                ensureActive()
                report("playback.preload.check.failed", failure)
                false
            }
            submit(save = false) {
                if (eligibility !== request) return@submit
                eligibility = null
                if (!allowed) deniedAt = System.nanoTime()
                else {
                    clearEligibility()
                    if (mixer === m && p.playing && !p.sleepAtEnd && m.preloadStep(opts, p.sleepUntilMs) == PreloadStep.Decode &&
                        p.nextItem(m.primary.item.id, true) == item && selectionFor(item) == selection)
                        m.prepare(item, opts)
                }
            }
        }
    }

    private fun dispose(cancel: Boolean = true) {
        cancelOfflineScan()
        waitingForRadio = false
        clearEligibility()
        if (cancel) activeTrace?.cancel()
        candidate?.trace?.cancel()
        candidate?.cancel()
        candidate = null
        mixer?.cancel()
        mixer = null
        standbyReady = false
        runCatching { output?.close() }.onFailure { report("playback.output.close.failed", it) }
        output = null
        if (route.value.deviceFormat != null) route.value = AudioRoute(route.value.mode)
        activeTrace = null
        // The drained sample belongs to this timeline. Drop it before a replacement
        // playback is published, or the outgoing song is written back over the next one.
        audible.clear()
        while (timeline.isNotEmpty()) timeline.removeFirst().samples?.let(spectrumBuffers::release)
        spectrum.selectTrack(null)
        submitted = 0
        prime.reset()
        heard = 0
        drained = false
        running = false
        p = p.copy(loading = false, switching = false, mixPercent = null, mixTarget = null, mixStatus = "")
    }

    private fun stop(reason: String? = null, help: AccessHelp? = null) {
        if (reason != null) report("playback.error")
        dispose(cancel = false)
        p = p.copy(playing = false, error = reason, accessHelp = help)
        publish()
    }

    private fun load(item: QueueItem, at: Long = 0, play: Boolean = true, refresh: Boolean = false,
                     useNext: Boolean = false, afterFailure: Boolean = false) {
        if (!refresh && !afterFailure) failedSlots.clear()
        enteredSlot(item.id)
        val existing = if (useNext) mixer?.takeNext(item) else null
        val previous = mixer?.primary?.takeIf { it.item == item }
        val stream = previous?.takeIf {
            // Renew an interrupted network stream once. If the renewed stream
            // also breaks, exclude it at the last drained position. A damaged
            // downloaded copy cannot be renewed by reopening the same file.
            if (refresh) it.failed && it.selection == Selection() &&
                (it.position == it.start || it.refresh || it.source?.provider == "local")
            else !it.failed
        }?.source
        val excluded = if (refresh && stream != null) previous.excluded + stream.provider else emptySet()
        dispose(cancel = !refresh)
        // The audible clock may already have corrected the catalog duration.
        // Keep that timeline across repeated seeks, including while paused.
        val duration = p.durationMs.takeIf { item.id == p.currentId && it > 0 }
            ?: stream?.durationMs?.takeIf { it > 0 } ?: item.song.durationMs
        p = p.copy(currentId = item.id, selection = selectionFor(item), positionMs = at, durationMs = duration,
            playing = play, loading = play, format = "", resolvedProvider = "", resolvedQuality = "", resolvedPin = "", decodedDurationMs = 0, preview = false, error = null, accessHelp = null)
        if (play) attach(existing ?: deck(item, at, stream, refresh = refresh, excluded = excluded))
        else existing?.cancel()
        publish()
    }

    private fun restart(refresh: Boolean = false) {
        if (waitingForRadio || offlineScan != null) return
        p = audible.take(p)
        val current = p.current ?: return
        load(current, p.positionMs, p.playing, refresh)
    }

    private fun replan() {
        clearEligibility()
        val m = mixer ?: return
        if (m.mixing || p.mixPercent != null || p.currentId != m.primary.item.id) restart()
        else {
            m.reset()
            standbyReady = false
            p = p.copy(mixStatus = "")
        }
    }

    /** Only revoke a speculative deck. An overlap already submitted to the device is audible work. */
    internal fun preloadPolicyChanged(downloaded: Song? = null, modeChanged: Boolean = false) = submit(save = modeChanged) {
        if (modeChanged && !waitingForRadio && offlineScan == null) {
            p = audible.take(p)
            val item = p.current
            if (item != null && item.song.sourceId != "local") {
                val current = mixer?.primary
                val providers = listOfNotNull(p.selection.provider, p.resolvedProvider, current?.source?.provider,
                    candidate?.selection?.provider, candidate?.source?.provider)
                if (providers.any { !resolver.allowsAudio(item.song,it) } ||
                    current != null && current.source == null || candidate != null) {
                    // Reopen at the audible time. Offsets and pins belong to the old resource.
                    load(item,p.positionMs,p.playing)
                    return@submit
                }
            }
        }
        if (!resolver.isDisconnected() && offlineScan != null) {
            cancelOfflineScan()
            resumeOnlineAdvance()
            return@submit
        }
        if (resolver.isDisconnected() && (waitingForRadio || radioTail != null)) {
            if (waitingForRadio) stop("当前已离线，无法获取私人 FM 新歌")
            else planRadio()
        }
        val m = mixer ?: return@submit
        if (m.mixing || p.mixPercent != null || p.currentId != m.primary.item.id) return@submit
        val song = (m.next ?: checking ?: p.nextItem(p.currentId, true))?.song ?: return@submit
        if (song.sourceId == "local" || m.nextProvider == "local") return@submit
        if (downloaded != null && (!song.sameIdentity(downloaded) || song.installation != downloaded.installation)) return@submit
        replan()
    }

    override fun play(songs: List<Song>, index: Int) = start(songs,index,null)

    override fun radio(songs: List<Song>, index: Int) {
        val source = songs.firstOrNull()?.sourceId ?: return
        val first = songs.first()
        if (songs.any { it.sourceId != source || it.accountId != first.accountId || it.installation != first.installation }) return
        start(songs, index, source)
    }
    override fun endRadio() = submit {
        if (p.radioSource == null) return@submit
        if (waitingForRadio) setPlaying(false)
        val radioNext = p.nextItem(p.currentId, true)
        p = p.copy(radioSource = null)
        if (p.autoMix || radioNext != p.nextItem(p.currentId, true)) replan()
    }
    override fun appendScene(tail: String, songs: List<Song>) = submit {
        if (p.radioSource == null && p.queue.lastOrNull()?.id == tail) append(songs,false)
    }
    @Volatile internal var radioLoader: (suspend (Song, Set<String>) -> List<Song>)? = null
    private var radioJob: Job? = null
    private var radioTail: String? = null
    private var waitingForRadio = false

    // One request per tail, shared by speculative refill, Next and natural drain.
    // A paused, replaced or revoked session can never start a late result.
    private fun planRadio() {
        val source = p.radioSource
        val loader = radioLoader
        val queue = p.queue
        val tail = queue.lastOrNull()
        if (source == null || !p.playing || p.sleepAtEnd || tail?.id != radioTail || resolver.isDisconnected()) {
            radioJob?.cancel()
            radioJob = null
            radioTail = null
        }
        if (loader == null || source == null || !p.playing || p.sleepAtEnd || tail == null || resolver.isDisconnected() ||
            queue.size >= RADIO_LIMIT || radioTail != null || p.loading && !waitingForRadio ||
            p.currentId != tail.id && p.currentId != queue.getOrNull(queue.size - 2)?.id) return
        radioTail = tail.id
        val immediate = waitingForRadio
        radioJob = scope.launch {
            val request = coroutineContext.job
            if (!immediate) delay(500)
            val songs = try {
                val recent = queue.takeLast(40).mapTo(hashSetOf()) { it.song.key }
                withTimeout(45_000) { loader(tail.song, recent) }.take(RADIO_LIMIT - queue.size)
            } catch (failure: Exception) {
                ensureActive()
                report("radio.failed", failure)
                emptyList()
            }
            ensureActive()
            submit {
                if (radioJob !== request || p.radioSource != source || resolver.isDisconnected() ||
                    p.queue.lastOrNull()?.id != tail.id) return@submit
                radioJob = null
                if (songs.isNotEmpty()) {
                    append(songs, false, radio = source)
                    if (waitingForRadio) advance()
                } else if (waitingForRadio) stop("私人 FM 获取失败，请重试下一首")
            }
        }
    }

    private fun awaitRadio(): Boolean {
        if (p.radioSource == null || radioLoader == null || p.sleepAtEnd || resolver.isDisconnected() ||
            p.queue.size >= RADIO_LIMIT) return false
        if (waitingForRadio) return true
        if (radioTail != null && radioJob == null) {
            stop("私人 FM 暂无新歌，请重试下一首")
            return true
        }
        dispose()
        waitingForRadio = true
        p = p.copy(playing = true, loading = true, error = null, accessHelp = null)
        publish()
        return true
    }
    override fun playDownloads(rows: List<Download>, append: Boolean) {
        val valid = rows.filter { it.status == DownloadStatus.COMPLETE }
        if (valid.isEmpty()) return
        if (!append) start(valid.map { it.song },0,null,valid)
        else submit { append(valid.map { it.song }, false, valid) }
    }

    private fun entries(songs: List<Song>, downloads: List<Download>) = songs.mapIndexed { index,song ->
        QueueItem(song).also { item ->
            downloads.getOrNull(index)?.let { downloadSlots[item.id] = downloadChoice(it.id) }
        }
    }

    private fun start(songs: List<Song>, index: Int, radio: String?, downloads: List<Download> = emptyList()) = submit {
        if (index !in songs.indices) return@submit
        priorityEnd = null
        downloadSlots.clear()
        ordered = entries(songs,downloads)
        val start = ordered[index]
        val queue = if (radio == null && p.shuffle) ordered.toMutableList().apply {
            this[index] = first()
            this[0] = start
            subList(1, size).shuffle()
        } else ordered
        p = p.copy(queue = queue,radioSource = radio)
        load(start)
    }

    /** Handoff is one transport operation, including duplicate slots and a paused position. */
    fun restore(playback: Playback) = submit {
        val item = playback.current
        val queue = playback.queue.toList()
        val slots = HashSet.newHashSet<String>(queue.size)
        if (item == null || queue.any { !slots.add(it.id) }) {
            report("playback.queue.invalid")
            p = p.copy(accessHelp = null, error = "无法接续无效播放队列")
            return@submit
        }
        downloadSlots.clear()
        priorityEnd = null
        ordered = queue
        p = p.copy(queue = queue, radioSource = null, selection = Selection(), shuffle = playback.shuffle, repeat = playback.repeat, sleepUntilMs = null, sleepAtEnd = false)
        val limit = item.song.durationMs.takeIf { it > 0 }?.minus(1) ?: Long.MAX_VALUE
        load(item, playback.positionMs.coerceIn(0L, limit), playback.playing)
    }

    override fun enqueue(songs: List<Song>, next: Boolean) = submit {
        append(songs, next)
    }
    // After the audible midpoint p.currentId already names B, while the renderer
    // still owns A -> B. Only a change to that edge invalidates the overlap.
    private fun replaceQueue(queue: List<QueueItem>, radio: String? = p.radioSource) {
        val from = mixer?.primary?.item?.id ?: p.currentId
        val previous = p.nextItem(from, true)
        val audibleNext = p.nextItem(p.currentId, true)
        p = p.copy(queue = queue, radioSource = radio)
        if (previous != p.nextItem(from, true) ||
            (from != p.currentId && mixer?.mixing != true && audibleNext != p.nextItem(p.currentId, true))) replan()
    }

    private fun enteredSlot(id: String) {
        val end = priorityEnd ?: return
        if (id == p.currentId) return
        val current = p.queue.slotOf(p.currentId)
        val target = p.queue.slotOf(id)
        if (target <= current || target >= p.queue.slotOf(end)) priorityEnd = null
    }

    private fun append(songs: List<Song>, next: Boolean, downloads: List<Download> = emptyList(), radio: String? = null) {
        if (songs.isEmpty()) return
        if (radio == null && waitingForRadio) setPlaying(false)
        val additions = entries(songs,downloads)
        val anchor = priorityEnd ?: p.currentId
        fun insert(queue: List<QueueItem>) = ArrayList<QueueItem>(queue.size + additions.size).apply {
            addAll(queue)
            addAll(if (next) slotOf(anchor) + 1 else size, additions)
        }
        // Outside shuffle the two orders normally share an immutable snapshot.
        // Copy it only once, including when queuing a whole album.
        val queue = insert(p.queue)
        ordered = if (ordered === p.queue) queue else insert(ordered)
        replaceQueue(queue, radio)
        if (next) priorityEnd = additions.last().id
        if (p.currentId == null) load(additions.first(), play = next)
        else if (next) feedback.tryEmit("已添加到下一首播放")
    }

    override fun editQueue(displayed: Playback, edit: QueueEdit) = submit {
        // Between pointer release and this command, the audible clock can move
        // the incoming song from "up next" to "now playing".
        if (p.radioSource != null || displayed.radioSource != null ||
            p.currentId != displayed.currentId || p.queue != displayed.queue) {
            feedback.tryEmit("播放队列已变化，请重试")
            return@submit
        }
        when (edit) {
            is QueueEdit.Move -> if (edit.id != p.currentId) moveSlot(edit.id, edit.to)
            is QueueEdit.Remove -> if (edit.id != p.currentId) removeSlot(edit.id)
            QueueEdit.RemoveCurrent -> p.currentId?.let(::removeSlot)
            is QueueEdit.Select -> if (edit.id != p.currentId) selectSlot(edit.id)
            QueueEdit.Clear -> emptyQueue()
        }
    }

    override fun remove(id: String) = submit { removeSlot(id) }

    private fun removeSlot(id: String) {
        val i = p.queue.indexOfFirst { it.id == id }
        if (i < 0) return
        if (id == priorityEnd) priorityEnd = p.queue.getOrNull(i - 1)?.id?.takeUnless { it == p.currentId }
        downloadSlots.remove(id)
        val q = p.queue.toMutableList().apply { removeAt(i) }
        ordered = if (ordered === p.queue) q else ordered.filterNot { it.id == id }
        when {
            q.isEmpty() -> emptyQueue()
            id == p.currentId -> {
                // Follow the manual Next edge even in Repeat One. At a
                // non-looping tail, keep the nearest remaining slot paused.
                val successor = p.nextItem(id, automatic = false)
                p = p.copy(queue = q)
                load(successor ?: q.last(), play = p.playing && successor != null, useNext = successor != null)
            }
            else -> replaceQueue(q)
        }
    }

    override fun select(id: String) = submit { selectSlot(id) }

    private fun selectSlot(id: String) {
        p.queue.firstOrNull { it.id == id }?.let { load(it, useNext = true) }
    }

    override fun move(id: String, toIndex: Int) = submit { moveSlot(id, toIndex) }

    private fun moveSlot(id: String, toIndex: Int) {
        val q = p.queue.toMutableList()
        val i = q.indexOfFirst { it.id == id }
        if (i < 0 || toIndex !in q.indices || i == toIndex) return
        q.add(toIndex, q.removeAt(i))
        // An explicit future reorder commits the displayed sequence as ordinary slots.
        if (maxOf(i, toIndex) >= p.queue.slotOf(p.currentId)) priorityEnd = null
        if (!p.shuffle) ordered = q
        replaceQueue(q)
    }

    private fun emptyQueue() {
        dispose()
        failedSlots.clear()
        priorityEnd = null
        downloadSlots.clear()
        ordered = emptyList()
        p = p.copy(queue = ordered, radioSource = null, currentId = null, positionMs = 0, durationMs = 0,
            playing = false, selection = Selection(), format = "", resolvedProvider = "", resolvedQuality = "", resolvedPin = "", decodedDurationMs = 0, preview = false, sleepUntilMs = null, sleepAtEnd = false, error = null, accessHelp = null)
    }
    override fun clear() = submit { emptyQueue() }

    override fun previous() = submit {
        if (p.radioSource != null) return@submit
        val index = p.queue.slotOf(p.currentId)
        when {
            index > 0 -> load(p.queue[index - 1])
            index == 0 && p.repeat == Repeat.ALL && p.queue.size > 1 -> load(p.queue.last())
            index == 0 -> feedback.tryEmit("已经是第一首了")
        }
    }
    override fun advanceRadio(expected: String) = submit {
        if (p.radioSource != null && p.currentId == expected) advance()
    }
    private fun advance() {
        if (offlineScan != null) return
        val next = p.nextItem(p.currentId, false)
        if (next != null && resolver.isDisconnected()) advanceOffline()
        else if (next != null) load(next, useNext = true)
        else if (p.radioSource != null) {
            if (!awaitRadio()) setPlaying(false)
        }
        else if (p.currentId != null) feedback.tryEmit("已经是最后一首了")
    }
    override fun next() = submit { advance() }

    private var offlineScan: Job? = null

    private fun cancelOfflineScan() {
        offlineScan?.cancel()
        offlineScan = null
    }

    private fun resumeOnlineAdvance() {
        val next = p.nextItem(p.currentId, false)
        if (next == null || next.id in failedSlots) stop()
        else load(next, afterFailure = failedSlots.isNotEmpty())
    }

    private fun advanceOffline(afterFailure: Boolean = false) {
        if (!afterFailure) failedSlots.clear()
        dispose()
        p = p.copy(playing = true, loading = true, error = null, accessHelp = null)
        val snapshot = p
        val selections = downloadSlots.toMap()
        val failed = if (afterFailure) failedSlots.toSet() else emptySet()
        offlineScan = scope.launch {
            val request = coroutineContext.job
            val found = try {
                snapshot.nextStored(selections,failed,resolver::availableOffline)
            } catch (failure: Exception) {
                ensureActive()
                report("playback.queue.offline.failed", failure)
                null
            }
            ensureActive()
            submit {
                if (offlineScan !== request) return@submit
                offlineScan = null
                // The selection is only a hint. The resolver checks the file,
                // account and authorization again when the decoder opens it.
                when {
                    !resolver.isDisconnected() -> resumeOnlineAdvance()
                    p.queue !== snapshot.queue || p.radioSource != snapshot.radioSource ||
                        p.repeat != snapshot.repeat -> advanceOffline(afterFailure)
                    found == null -> stop("当前已离线，队列中没有可在本机播放的歌曲")
                    else -> {
                        if (found.skipped > 0) feedback.tryEmit("当前离线，已跳过 ${found.skipped} 首不可用歌曲")
                        load(found.item, afterFailure = afterFailure)
                    }
                }
            }
        }
        publish()
    }

    override fun seek(positionMs: Long) = seekTo(null, positionMs)
    override fun seekFor(itemId: String, positionMs: Long) = seekTo(itemId, positionMs)

    private fun seekTo(itemId: String?, positionMs: Long) = submit {
        // An already queued Next or an audible handoff can overtake a UI gesture.
        if (itemId != null && p.currentId != itemId) return@submit
        val limit = if (p.durationMs > 0) p.durationMs - 1 else Long.MAX_VALUE
        p.current?.let { load(it, positionMs.coerceIn(0, limit), p.playing) }
    }

    private fun setPlaying(play: Boolean) {
        val item = p.current ?: return
        if (play == p.playing) return
        if (!play) {
            cancelOfflineScan()
            waitingForRadio = false
            p = p.copy(playing = false, loading = false)
            pausedAt = System.nanoTime()
            activeTrace?.pause()
            spectrum.invalidate()
            if (route.value.mode.exclusive && candidate == null) dispose()
            else outputCall("playback.output.pause.failed") { output?.play(false) }
            running = false
        } else if (mixer == null && candidate == null) {
            load(item, if (p.durationMs > 0 && p.positionMs >= p.durationMs) 0 else p.positionMs)
        } else {
            activeTrace?.event("playback.resume", debug = true)
            p = p.copy(playing = true, loading = true, error = null, accessHelp = null)
        }
    }

    override fun pause() = submit { setPlaying(false) }
    override fun resume() = submit { setPlaying(true) }
    override fun toggle() = submit { setPlaying(!p.playing) }
    override fun volume(value: Float) = submit(save = false) {
        if (direct || !value.isFinite()) return@submit
        val level = value.coerceIn(0f, 1f)
        if (p.volume == level) return@submit
        p = p.copy(volume = level)
        // The mixer and UI see each step immediately. Coalesce only the disk
        // write. Any intervening command, checkpoint or close also saves it.
        volumeSave?.cancel(false)
        volumeSave = owner.schedule({
            volumeSave = null
            if (!closed.get()) guard("playback.command.failed") { publish() }
        }, VOLUME_SAVE_DELAY_MS, TimeUnit.MILLISECONDS)
    }
    override fun repeat(mode: Repeat) = submit {
        if (p.radioSource == null && mode != p.repeat) { p = p.copy(repeat = mode); replan() }
    }
    override fun shuffle(enabled: Boolean) = submit {
        if (p.radioSource == null && enabled != p.shuffle) {
            val current = p.current
            val queue = if (enabled && current != null) {
                val start = ordered.slotOf(current.id)
                val end = maxOf(start, ordered.slotOf(priorityEnd))
                ArrayList<QueueItem>(ordered.size).apply {
                    addAll(ordered.subList(start, end + 1))
                    addAll(ordered.subList(0, start))
                    addAll(ordered.subList(end + 1, ordered.size))
                    subList(end - start + 1, size).shuffle()
                }
            } else ordered
            p = p.copy(shuffle = enabled, queue = queue)
            replan()
        }
    }

    override fun autoMix(enabled: Boolean) = submit {
        if (!direct && enabled != p.autoMix) { p = p.copy(autoMix = enabled); replan() }
    }
    override fun normalize(enabled: Boolean) = submit { if (!direct) p = p.copy(normalized = enabled) }
    override fun configure(options: MixOptions) = submit {
        val checked = options.checked()
        if (this.options.value != checked) {
            this.options.value = checked
            replan()
        }
    }
    override fun sleep(minutes: Int) = submit {
        val untilEnd = minutes == -1 && p.currentId != null
        if (untilEnd && (waitingForRadio || offlineScan != null)) setPlaying(false)
        if (p.sleepAtEnd != untilEnd) replan()
        p = p.copy(sleepAtEnd = untilEnd,
            sleepUntilMs = if (minutes > 0) System.currentTimeMillis() + minutes * 60000L else null)
    }

    override fun chooseEndpoint(id: String?) = submit {
        if (selected.value != id && (id == null || id.length in 1..2048)) {
            // Do not publish a new routing preference while the old endpoint is still audible.
            // restart() disposes the old sink synchronously. pump() opens its replacement
            // on this same serial thread, after the preference has changed.
            if (direct && p.playing) stop("已暂停直通，请确认新设备音量后继续播放")
            else restart()
            report("playback.output.changed")
            selected.value = id
            deviceRetry = false
        }
    }
    override fun chooseOutputMode(mode: OutputMode) = submit {
        if (mode == route.value.mode) return@submit
        // A candidate and both decks are tied to the old PCM contract. Keep
        // the audible position and saved DSP controls, never queued samples.
        val item = p.current
        if (item != null && !waitingForRadio && offlineScan == null) {
            val stream = mixer?.primary?.takeIf { it.item == item && !it.failed }?.source
            dispose()
            route.value = AudioRoute(mode)
            p = p.copy(loading = p.playing, error = null, accessHelp = null)
            if (p.playing) attach(deck(item, p.positionMs, stream))
        } else route.value = AudioRoute(mode)
        scope.launch { refreshMeter() }
        deviceRetry = false
        report("playback.output.changed")
    }
    override fun deviceChanged() = submit {
        if (selected.value == null) {
            if (direct && p.playing) stop("已暂停直通，请确认默认设备音量后继续播放")
            else restart()
        }
    }
    override fun invalidate(sourceId: String) = submit {
        if (p.radioSource == sourceId) {
            if (waitingForRadio) setPlaying(false)
            p = p.copy(radioSource = null)
        }
        if (p.song?.sourceId == sourceId && p.resolvedProvider != "local" || p.selection.provider == sourceId || p.resolvedProvider == sourceId ||
            mixer?.primary?.source?.provider == sourceId ||
            candidate?.selection?.provider == sourceId) stop("音源已变更，请重新播放")
        else if (checking?.song?.sourceId == sourceId || mixer?.next?.song?.sourceId == sourceId || mixer?.nextProvider == sourceId) replan()
    }

    override fun switch(selection: Selection) = change(null,selection)
    override fun switchFor(itemId: String, selection: Selection) = change(itemId,selection)
    override fun cancelSwitch(itemId: String) = submit {
        if (p.currentId != itemId || candidate == null) return@submit
        candidate?.trace?.cancel()
        candidate?.cancel()
        candidate = null
        p = p.copy(loading = p.playing && !drained, switching = false)
        if (mixer == null && p.playing) p.current?.let { attach(deck(it,p.positionMs)) }
    }

    private fun change(itemId: String?, selection: Selection) = submit {
        if (waitingForRadio || offlineScan != null) return@submit
        // A click delivered after overlap begins must not tear down either deck.
        if (itemId != null && (p.currentId != itemId || p.mixPercent != null || mixer?.mixing == true)) return@submit
        candidate?.trace?.cancel()
        candidate?.cancel()
        candidate = null
        val item = p.current
        if (item != null && !resolver.allowsAudio(item.song,selection.provider)) {
            p = p.copy(switching = false,error = "所选音源不符合当前音源模式")
            return@submit
        }
        if (item == null || itemId == null && selection == p.selection) {
            p = p.copy(selection = selection, loading = p.playing && !drained, switching = false)
            if (p.playing && item != null && mixer == null) attach(deck(item, p.positionMs))
            return@submit
        }
        replan()
        if (route.value.mode.exclusive && output != null) dispose()
        else outputCall("playback.output.pause.failed") { output?.play(false) }
        running = false
        readySince = 0L
        candidate = deck(item, p.positionMs, selection = selection, switching = true)
        p = p.copy(loading = true, switching = true, error = null, accessHelp = null)
    }

    private fun switching(d: Deck) {
        if (d.failed || d.exhausted) {
            candidate = null
            d.cancel()
            d.trace?.event("playback.switch.rollback") ?: report("playback.switch.rollback")
            p = p.copy(loading = p.playing && !drained, switching = false, error = "切换失败，已保留原音源和音质",
                accessHelp = d.accessHelp)
            if (mixer == null && p.playing) attach(deck(d.item, p.positionMs))
            publish()
        } else if (d.ready) {
            // FFmpeg reports input format on a separate pipe. A paused replacement has
            // no subsequent clock tick to publish late diagnostics.
            if (d.input == null) {
                if (readySince == 0L) readySince = System.nanoTime()
                if (System.nanoTime() - readySince < 350_000_000L) return
            }
            candidate = null
            dispose()
            attach(d)
            report("playback.switch.accepted")
            pausedAt = System.nanoTime()
            p = p.copy(selection = d.selection, format = d.format, loading = p.playing,
                durationMs = d.durationMs, decodedDurationMs = d.input?.durationMs ?: 0, resolvedPin = d.source?.pin.orEmpty(), preview = d.source?.preview == true,
                resolvedProvider = d.source?.provider.orEmpty(), resolvedQuality = d.actualQuality)
            publish()
        }
    }

    private fun advanceClock(padding: Int) {
        val consumed = submitted - padding
        if (heard != consumed || !running || padding == 0) {
            val now = System.nanoTime()
            if (!running || p.loading || padding == 0) advancingSince = null
            else if (advancingSince == null || now - lastAdvance > 500_000_000L) advancingSince = now
            heard = consumed
            lastAdvance = now
            if (consumed > 0) deviceRetry = false
        } else check(System.nanoTime() - lastAdvance < 3_000_000_000L)
        var mixActive = p.mixPercent != null
        while (timeline.isNotEmpty() && timeline.first().through <= consumed) {
            val block = timeline.removeFirst()
            if (!drained) {
                drained = true
                failedSlots.clear()
            }
            val trace = block.deck.trace
            if (trace !== activeTrace) activeTrace = trace
            if (trace != null && !trace.audible) trace.firstAudio()
            val nextMixActive = block.mixPercent != null
            if (nextMixActive != mixActive) {
                trace?.event(if (nextMixActive) "playback.mix.begin" else "playback.mix.end", debug = true)
                mixActive = nextMixActive
            }
            val item = block.deck.item
            val changed = item.id != p.currentId
            if (changed || spectrum.trackId != item.id) spectrum.selectTrack(item.id)
            block.samples?.let {
                meter?.accept(it)
                spectrumBuffers.release(it)
            }
            if (changed) {
                enteredSlot(item.id)
                audible.offer(block)
                p = audible.apply(p)
                publish()
            } else if (timeline.isEmpty() || timeline.first().through > consumed) {
                // As before only the last drained sample needs publishing.
                audible.offer(block)
            }
            block.deck.recycle(block)
        }
    }

    private fun canRecover(deck: Deck): Boolean {
        if (resolver.isDisconnected() || deck.item.song.sourceId == "local" || deck.selection.pin.isNotEmpty()) return false
        val stream = deck.source ?: return !deck.refresh && resolver.retryResolution()
        if (!deck.refresh) return true
        // A renewed URL may break after decoding some valid audio. Bound the
        // remaining attempts by provider, regardless of how much was heard.
        return deck.selection == Selection() && stream.provider.isNotBlank() &&
            stream.provider !in deck.excluded && deck.excluded.size < MAX_FAILED_PROVIDERS
    }

    // Coda PlayerService.handleUnplayable. A failure is not a natural repeat.
    // Bound an all-broken playlist by both the original slots and the five-song limit.
    private fun skipFailed(deck: Deck): Boolean {
        // Missing grants, a missing catalog or a timeout can affect the entire queue.
        if (!p.playing || p.sleepAtEnd || deck.selection != Selection() || deck.keepCurrentSlot) return false
        failedSlots.add(deck.item.id)
        if (failedSlots.size >= MAX_FAILED_SLOTS) return false
        val next = p.nextItem(deck.item.id, automatic = false) ?: return false
        if (resolver.isDisconnected()) {
            advanceOffline(afterFailure = true)
            return true
        }
        if (next.id in failedSlots) return false
        report("playback.queue.skipped")
        feedback.tryEmit("已跳过《${deck.item.song.title.take(60)}》 · ${deck.failureHint}")
        load(next, useNext = true, afterFailure = true)
        return true
    }

    private fun finish(m: Mixer) {
        p = audible.take(p)
        val a = m.primary
        // The final HTTP/decoder status can arrive after all PCM was delivered.
        // Renewing at EOF would fail and incorrectly advance a single-track loop.
        val repeatAtEnd = p.repeat == Repeat.ONE && p.radioSource == null && !p.sleepAtEnd &&
            a.directFailure == null && a.reachedMeasuredEnd
        if (a.failed && !repeatAtEnd) {
            if (a.directFailure != null) stop(a.directFailure)
            else if (a.selection.pin.isNotEmpty()) {
                p = p.copy(selection = Selection(),resolvedPin = "",resolvedProvider = "",resolvedQuality = "",format = "")
                stop("手动音源失效或播放失败，请重新选择音源")
            } else if (resolver.isDisconnected() && a.source == null) {
                stop("当前已离线，这首歌没有可用的本机副本，可按下一首查找")
            } else if (a.preloaded && a.source == null && a.item.song.sourceId != "local" && a.selection == Selection()) {
                // The previous item drained while its successor was still
                // resolving. A speculative lookup can only try the original
                // platform. Give this slot its first normal search, just as
                // when the same miss arrives before the handoff.
                report("playback.preload.fallback")
                load(a.item, a.position, afterFailure = true)
            } else if (canRecover(a)) {
                report("playback.source.refresh")
                load(a.item, a.position, refresh = true)
            } else if (!skipFailed(a)) stop(a.failureHint, a.accessHelp)
            return
        }
        val next = if (p.sleepAtEnd) null else p.nextItem(a.item.id, true)
        if (next != null && resolver.isDisconnected() && next.id != a.item.id &&
            !(m.next == next && m.nextProvider == "local" && m.standbyReady)) advanceOffline()
        else if (next != null) load(next, useNext = true)
        else if (!awaitRadio()) {
            p = p.copy(sleepAtEnd = false, positionMs = p.durationMs.takeIf { it > 0 } ?: 0L)
            stop()
        }
    }

    override fun prepareForWindowChange(firstPlayer: Boolean) {
        if (outputBuffer == OutputBuffer.Interactive && state.value.playing) reserve.prepareForWindowChange(firstPlayer)
    }

    override fun prepareForFirstPlayback() {
        if (outputBuffer == OutputBuffer.Interactive && state.value.let { it.playing && !it.loading })
            reserve.prepareForFirstPlayback()
    }

    // A late refill can precede a burst of scheduling delays. Count a late
    // pump only when the device consumed more than 20 ms from a healthy queue.
    private fun refillTarget(capacity: Int, padding: Int, deck: Deck, rate: Int): Int {
        val mode = outputBuffer
        val active = running && !p.loading
        val queued = submitted - heard
        val elapsed = queued - padding
        // A healthy 50 ms target can leave just over 40 ms between writes.
        val late = queued >= (if (pacing.trimmed) rate / 25 else rate / 20) && elapsed > rate / 50
        val ready = active && (padding == 0 || late) && deck.buffered
        // Let Windows lift the temporary working-set limit before a second
        // stall drains the device. Never call memory-management APIs here.
        if (ready && (padding == 0 || mode == OutputBuffer.Background && padding * 4L <= queued)) {
            if (padding == 0) underruns++ else nearUnderruns++
            if (mode == OutputBuffer.Background) backgroundRecovery?.warn(empty = padding == 0)
        }
        val consumed = submitted - padding
        val target = reserve.target(mode, active, consumed, if (late && ready) elapsed else 0L,
            emptied = padding == 0, rate = rate)
        val minimum = if (mode == OutputBuffer.Background) rate * 12L / 100 else rate / 25L
        val healthy = active && padding > 0 && queued >= minimum && backgroundRecovery?.allowed != false
        return pacing.target(mode, target, capacity, rate, consumed, elapsed, healthy)
    }

    private fun openOutput(deck: Deck): Output {
        val mode = route.value.mode
        val requested = if (direct) checkNotNull(deck.raw).format else PcmFormat.mixer
        val sink = if (!mode.exclusive) {
            outputFactory?.invoke() ?: if (windows) WindowsOutput(selected.value) else JavaSoundOutput()
        } else exclusiveFactory(selected.value, mode, requested)
        try {
            if (mode.exclusive) {
                val actual = (sink as ExclusiveOutput).format
                if (actual.rate != requested.rate || actual.channels != requested.channels ||
                    actual.mask != requested.mask || actual.encoding !in requested.encodings(mode))
                    throw UnsupportedAudio("设备返回的格式无法匹配所选模式，请更换设备或切换模式")
                if (direct && selected.value == null) {
                    val endpoint = sink.activeEndpoint
                    if (directEndpoint != null && directEndpoint != endpoint)
                        throw UnsupportedAudio("默认设备已更换，已暂停直通，请确认设备音量后继续播放")
                    directEndpoint = endpoint
                }
            }
            check(sink.capacity > 0)
            val format = when (sink) {
                is ExclusiveOutput -> sink.format.label
                is JavaSoundOutput -> "48 kHz · PCM 16 bit · 2 声道"
                else -> requested.label
            }
            route.value = AudioRoute(mode, format)
            return sink
        } catch (failure: Exception) {
            sink.close()
            throw failure
        }
    }

    private fun pump() {
        if ((p.sleepUntilMs ?: Long.MAX_VALUE) <= System.currentTimeMillis()) {
            p = p.copy(sleepUntilMs = null, sleepAtEnd = false)
            setPlaying(false)
            publish()
        }
        candidate?.let { switching(it); return }
        val m = mixer ?: return
        if (!p.playing) {
            if (System.nanoTime() - pausedAt >= pauseGraceMs * 1_000_000L) { dispose(); publish() }
            return
        }
        if (output == null && !m.primary.ready) {
            if (m.primary.exhausted) finish(m)
            return
        }
        val sink = output ?: outputCall("playback.output.open.failed") {
            openOutput(m.primary)
        }.also { output = it }
        val raw = if (direct) sink as ExclusiveOutput else null
        val rate = raw?.format?.rate ?: RATE
        val quantum = rate / 100
        var padding = outputCall("playback.output.pending.failed") { sink.pending() }
        val capacity = refillTarget(sink.capacity, padding, m.primary, rate)
        outputCall("playback.output.clock.failed") { advanceClock(padding) }
        val opts = if (raw == null) p.activeMix(options.value) else null
        while (capacity - padding >= minOf(quantum, capacity)) {
            val limit = minOf(quantum, capacity - padding)
            val chunk = if (raw != null) {
                outputCall("playback.output.write.failed") { m.writeDirect(raw, limit) } ?: break
            } else {
                val rendered = m.render(limit, opts, p.volume, p.normalized) ?: break
                outputCall("playback.output.write.failed") { sink.write(m.pcm, rendered.frames) }
                rendered
            }
            submitted += chunk.frames
            if (raw == null && spectrum.hasReaders) {
                val samples = spectrumBuffers.acquire(chunk.frames * 2)
                m.pcm.copyInto(samples, endIndex = samples.size)
                chunk.samples = samples
            }
            chunk.through = submitted
            timeline.addLast(chunk)
            padding += chunk.frames
        }
        if (padding == 0 && m.primary.exhausted) {
            finish(m)
            return
        }
        if (padding > 0 && !running) {
            if (!drained &&
                !prime.ready(padding, capacity, rate, m.primary.exhausted, System.nanoTime())) return
            outputCall("playback.output.start.failed") { sink.play(true) }
            running = true
            lastAdvance = System.nanoTime()
        }
        // Refill and start the endpoint before waking a plugin or a second decoder.
        warmGate.sample(System.nanoTime(), padding, capacity, rate,
            stressed = !running || pacing.quick || backgroundRecovery?.allowed == false)
        checkNext(m, opts)
        standbyReady = m.standbyReady
        // The first write only queues samples. Wait for the device clock before
        // publishing a playback start to history, notifications and reporters.
        val loading = !drained || padding == 0
        if (p.loading != loading) activeTrace?.buffering(loading)
        if (p.loading != loading || p.mixStatus != m.status)
            p = p.copy(loading = loading, mixStatus = m.status)
        publish(false)
    }

    // Drop only unowned scratch buffers. Readers and FFT teardown are
    // serialized with openSpectrum. A new subscription can start immediately.
    internal fun releaseIdleResources(pressure: Boolean = false) {
        decoder.buffers.clear()
        refreshMeter()
        if (pressure && !state.value.playing) submit(save = false) {
            if (!p.playing && !p.switching && mixer != null && candidate == null) dispose()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            owner.submit {
                try {
                    updatePumpSchedule()
                    dispose()
                    p = p.copy(playing = false)
                    publish()
                } finally {
                    synchronized(spectrum) {
                        meter?.close()
                        meter = null
                    }
                }
            }.get(5, TimeUnit.SECONDS)
        } finally {
            // Let a delayed owner finish releasing its native endpoint on its own thread.
            owner.shutdown()
            saves.close()
            try {
                runBlocking { withTimeoutOrNull(5000) { writer.join() } }
            } finally {
                scope.cancel()
                runBlocking { withTimeoutOrNull(2000) { scope.coroutineContext.job.join() } }
            }
        }
    }
}

internal fun InputFormat.quality(reported: String) =
    measuredQuality(codec,bits,rate,kbps.takeUnless { estimated },reported)
