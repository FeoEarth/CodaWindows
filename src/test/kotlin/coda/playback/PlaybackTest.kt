// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import coda.diagnosticReason
import coda.online.MediaCache
import coda.system.BackgroundRecovery
import com.sun.net.httpserver.HttpServer
import java.io.*
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.io.path.createTempDirectory
import kotlin.math.*
import kotlinx.coroutines.*
import okhttp3.Dns
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private val temp = createTempDirectory("coda-player").toFile()
    @org.junit.After fun cleanup() { temp.deleteRecursively() }

    private fun tone(id: String, ms: Int = 4000): Song {
        val frames = ms * 48
        val bytes = ByteBuffer.allocate(frames * 2 + 44).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(bytes.capacity() - 8)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(48000).putInt(96000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { bytes.putShort((15000 * sin(it * PI * .02)).toInt().toShort()) }
        val path = temp.resolve("$id.wav").apply { writeBytes(bytes.array()) }
        return Song("local", id, id, durationMs = ms.toLong(), path = path.absolutePath)
    }

    private fun waitFor(description: String = "", seconds: Long = 6, check: () -> Boolean) {
        val until = System.nanoTime() + seconds * 1_000_000_000
        while (!check()) {
            if (System.nanoTime() > until) fail("Timed out $description")
            Thread.sleep(5)
        }
    }

    private class Audio(private val buffer: Int = QUANTUM * 4) {
        val step = AtomicInteger(0)
        val bursts = ConcurrentLinkedQueue<Int>()
        val accepted = AtomicLong()
        val opens = AtomicInteger()
        val invalid = AtomicBoolean()
        val active = AtomicBoolean()
        fun open() = object : Output {
            init { opens.incrementAndGet() }
            override val capacity = buffer
            var held = 0
            override fun pending(): Int {
                check(!invalid.getAndSet(false))
                if (active.get()) held = max(0, held - (bursts.poll() ?: step.get()))
                return held
            }
            override fun write(pcm: FloatArray, frames: Int) {
                check((0 until frames * 2).all { abs(pcm[it]) < .9f })
                require(held + frames <= capacity)
                held += frames
                accepted.addAndGet(frames.toLong())
            }
            override fun play(run: Boolean) { active.set(run) }
            override fun close() { active.set(false) }
        }
    }

    private val local = Resolver { song, _, _ -> Stream(song.path!!, format = "WAV") }
    private val bin = System.getenv("CODA_TEST_WINDOWS_HOME")?.let { File(it, "bin") } ?: temp
    private fun player(audio: Audio = Audio(), source: Resolver = local) =
        DesktopPlayer(temp, bin, source, audio::open)

    private class OfflineResolver(private val inspect: (Song) -> Boolean = { it.path != null }) : Resolver {
        @Volatile var disconnected = true
        override fun isDisconnected() = disconnected
        val resolved = ConcurrentLinkedQueue<String>()
        override fun availableOffline(song: Song, selection: Selection) = inspect(song)
        override suspend fun resolve(song: Song, selection: Selection, refresh: Boolean): Stream {
            resolved.add(song.id)
            return Stream(checkNotNull(song.path), provider = "local")
        }
    }

    @Test fun offlineNextSkipsAMissingRunWithoutResolvingItOrReorderingTheQueue() {
        val first = tone("first")
        val last = tone("last")
        val absent = (1..9).map { Song("remote", "$it", "awaiting download") }
        val songs = listOf(first) + absent + last
        val resolver = OfflineResolver()
        player(source = resolver).use { d ->
            d.enqueue(songs)
            d.next()
            waitFor("offline successor") { d.state.value.song == last && d.state.value.playing }
            assertEquals(songs, d.state.value.queue.map { it.song })
            assertTrue(resolver.resolved.all { it == last.id })
            d.repeat(Repeat.ALL)
            d.next()
            waitFor("offline repeat") { d.state.value.song == first && d.state.value.playing }
        }
    }

    @Test fun offlineDrainPlaysTheNextStoredSongButAnExplicitMissingChoiceStaysSelected() {
        val first = tone("first", 180)
        val last = tone("last", 10_000)
        val absent = (1..8).map { Song("remote", "$it", "not available") }
        val audio = Audio().apply { step.set(QUANTUM * 2) }
        val resolver = OfflineResolver()
        player(audio, resolver).use { d ->
            d.play(listOf(first) + absent + last)
            waitFor("offline natural successor") { d.state.value.song == last }
            assertTrue(resolver.resolved.none { id -> absent.any { it.id == id } })
            d.play(absent + last)
            waitFor("explicit missing song") { !d.state.value.playing && d.state.value.error != null }
            assertEquals(absent.first(), d.state.value.song)
            assertTrue("离线" in d.state.value.error.orEmpty())
        }
    }

    @Test fun anOfflineMissStopsAtTheCurrentSlotAndDoesNotTryAnyNetworkSong() {
        val first = tone("before")
        val resolver = OfflineResolver()
        player(source = resolver).use { d ->
            d.enqueue(listOf(first, Song("remote","absent","absent")))
            d.next()
            waitFor("offline empty") { !d.state.value.playing && d.state.value.error != null }
            assertEquals(first, d.state.value.song)
            assertTrue("离线" in d.state.value.error.orEmpty())
            assertTrue(resolver.resolved.isEmpty())
        }
    }

    @Test fun pauseAndQueueReplacementSupersedeOfflineScansWithoutBlockingThePlayer() {
        val entered = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val resolver = OfflineResolver {
            entered.countDown()
            ready.await(8, TimeUnit.SECONDS)
            true
        }
        val replacement = tone("replacement")
        player(source = resolver).use { d ->
            try {
                d.enqueue(listOf(tone("first"), tone("later")))
                d.next()
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                d.pause()
                d.volume(.36f)
                waitFor(seconds = 2) { d.state.value.volume == .36f && !d.state.value.playing }
                assertEquals("first", d.state.value.song?.id)
                d.play(listOf(replacement))
                waitFor { d.state.value.song == replacement }
            } finally { ready.countDown() }
            d.volume(.37f)
            waitFor { d.state.value.volume == .37f }
            assertEquals(replacement, d.state.value.song)
            assertFalse("later" in resolver.resolved)
        }
    }

    @Test fun offlineScanChecksTheEditedOrderBeforePlayingALateHit() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val resolver = OfflineResolver { song ->
            if (song.id == "removed") {
                entered.countDown()
                proceed.await(8, TimeUnit.SECONDS)
            }
            true
        }
        player(source = resolver).use { d ->
            try {
                d.enqueue(listOf(tone("current"), tone("removed"), tone("remaining")))
                d.next()
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                d.remove(d.state.value.queue[1].id)
                waitFor { d.state.value.queue.size == 2 }
                proceed.countDown()
                waitFor { d.state.value.song?.id == "remaining" }
                assertFalse("removed" in resolver.resolved)
            } finally { proceed.countDown() }
        }
    }

    @Test fun reconnectInterruptsTheOfflineLookupAndResumesTheImmediateSuccessor() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val resolver = OfflineResolver {
            entered.countDown()
            proceed.await(8, TimeUnit.SECONDS)
            false
        }
        player(source = resolver).use { d ->
            try {
                d.enqueue(listOf(tone("current"), tone("reachable")))
                d.next()
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                resolver.disconnected = false
                d.preloadPolicyChanged()
                waitFor(seconds = 2) { d.state.value.song?.id == "reachable" && d.state.value.playing }
            } finally { proceed.countDown() }
        }
    }

    @Test fun lateScrubOrLyricClickCannotSeekTheNextOccurrenceOfTheSameSong() {
        val song = tone("repeated")
        player().use { d ->
            d.enqueue(listOf(song, song))
            waitFor { d.state.value.queue.size == 2 }
            val first = d.state.value.queue.first()
            val next = d.state.value.queue.last()
            d.next()
            d.pause()
            // The UI validated the old slot before these commands reached the output thread.
            d.seekFor(first.id, 2500)
            d.volume(.31f)
            waitFor { d.state.value.volume == .31f }
            assertEquals(next.id, d.state.value.currentId)
            assertEquals(0L, d.state.value.positionMs)
            d.seekFor(next.id, 750)
            waitFor { d.state.value.positionMs == 750L }
            assertFalse(d.state.value.playing)
            assertNotEquals(first.id, next.id)
        }
    }

    @Test fun seekingToTheRoundedEndWithoutAnotherPcmFrameFinishesNormally() {
        // FFmpeg describes a 4056 ms file as 00:00:04.06. Seeking to the
        // last millisecond of the displayed duration succeeds with no PCM.
        val song = tone("rounded", 4056).copy(durationMs = 4060)
        val audio = Audio().apply { step.set(120) }
        val events = CopyOnWriteArrayList<String>()
        player(audio).use { d ->
            d.diagnostic = { name, _ -> events += name }
            d.play(listOf(song))
            waitFor { d.state.value.positionMs > 0 }
            d.seekFor(d.state.value.currentId!!, 4060L)
            waitFor("end of queue") { !d.state.value.playing }
            assertNull(d.state.value.error)
            assertEquals(4060L, d.state.value.positionMs)
            assertFalse("playback.decode.failed" in events)
        }
    }

    @Test fun anEmptyDecodeStillFailsWhenOnlyTheCatalogSuggestsAnEnd() {
        val song = tone("short", 500).copy(durationMs = 4000)
        player().use { d ->
            d.enqueue(listOf(song))
            d.seek(3999L)
            d.resume()
            waitFor("unexpected end") { d.state.value.error != null }
            assertFalse(d.state.value.playing)
        }
    }

    @Test fun transportWrapsOnlyWithRepeatAllAndPreservesAPausedBoundary() {
        val songs = listOf(tone("first"), tone("last"))
        player().use { d ->
            d.enqueue(songs)
            d.seek(310)
            d.previous()
            d.volume(.31f)
            waitFor { d.state.value.volume == .31f }
            assertEquals(songs.first(), d.state.value.song)
            assertEquals(310L, d.state.value.positionMs)
            assertFalse(d.state.value.playing)
            d.repeat(Repeat.ONE)
            d.next()
            d.pause()
            d.seek(720)
            d.next()
            d.volume(.32f)
            waitFor { d.state.value.volume == .32f }
            assertEquals(songs.last(), d.state.value.song)
            assertEquals(720L, d.state.value.positionMs)
            assertFalse(d.state.value.playing)
            d.repeat(Repeat.ALL)
            d.next()
            waitFor { d.state.value.song == songs.first() && d.state.value.playing }
            d.previous()
            waitFor { d.state.value.song == songs.last() }
            d.play(songs.take(1))
            d.pause()
            d.seek(590)
            d.previous()
            d.volume(.33f)
            waitFor { d.state.value.volume == .33f }
            assertEquals(590L, d.state.value.positionMs)
            assertFalse(d.state.value.playing)
        }
    }

    @Test fun exhaustedAutomaticSourceAdvancesButEndTimerAndManualChoiceDoNot() {
        val bad = tone("missing").copy(path = null)
        val good = tone("good")
        val calls = ConcurrentLinkedQueue<String>()
        val resolver = Resolver { song, _, _ ->
            calls.add(song.id)
            Stream(checkNotNull(song.path))
        }
        val audio = Audio()
        player(audio, resolver).use { d ->
            d.repeat(Repeat.ONE)
            d.play(listOf(bad, good))
            waitFor("skip unreadable file") { d.state.value.song == good && audio.active.get() }
            assertNull(d.state.value.error)
            assertEquals(listOf(bad.id, good.id), calls.toList())
            d.clear()
            d.enqueue(listOf(bad, good))
            d.sleep(-1)
            d.resume()
            waitFor("timer guards failed track") { d.state.value.error != null }
            assertEquals(bad, d.state.value.song)
            assertFalse(d.state.value.playing)
            d.clear()
            d.playDownloads(listOf(bad,good).map { Download(it.id, it, DownloadStatus.COMPLETE) })
            waitFor("specific copy failed") { d.state.value.error?.contains("手动音源") == true }
            assertEquals(bad, d.state.value.song)
            assertFalse(d.state.value.playing)
        }
    }

    @Test fun anUnresolvedLookupKeepsTheCurrentSlotWithoutSkippingOrRepeatingTheRace() {
        val attempts = ConcurrentLinkedQueue<String>()
        val source = object : Resolver {
            override fun retryResolution() = false
            override suspend fun resolve(song: Song, selection: Selection, refresh: Boolean): Stream {
                attempts.add(song.id)
                if (song.sourceId == "qishui") throw LxCatalogRequired()
                throw java.net.SocketTimeoutException()
            }
        }
        player(source = source).use { d ->
            for ((platform,hint) in listOf("qq" to "超时","qishui" to "自动跨源匹配")) {
                attempts.clear()
                val songs = List(3) { Song(platform,"$it","在线歌曲") }
                d.play(songs)
                waitFor("lookup $platform") { d.state.value.error?.contains(hint) == true && !d.state.value.playing }
                assertEquals(songs.first(),d.state.value.song)
                assertEquals(listOf("0"),attempts.toList())
            }
        }
    }

    @Test fun aDeniedTargetCatalogKeepsTheSongAndClearsTheGuideOnTheNextAttempt() {
        val attempts = ConcurrentLinkedQueue<String>()
        val source = object : Resolver {
            override fun retryResolution() = false
            override suspend fun resolve(song: Song, selection: Selection, refresh: Boolean): Stream {
                attempts.add(song.id)
                if (song.id == "first") throw coda.plugins.PluginFailure("signer-account","secret URL")
                    .atProvider("qishui").atProvider("lx1")
                throw java.net.SocketTimeoutException()
            }
        }
        player(source = source).use { d ->
            val songs = listOf(Song("qq","first","曲目"),Song("qq","second","曲目"))
            d.play(songs)
            waitFor("signer") { !d.state.value.playing && d.state.value.error != null }
            assertEquals(listOf("first"),attempts.toList())
            assertEquals(songs.first(),d.state.value.song)
            assertEquals(AccessHelp(AccessIssue.SignerAccount,"qishui"),d.state.value.accessHelp)
            assertFalse(d.state.value.error.orEmpty().contains("secret"))
            d.play(songs.drop(1))
            waitFor("timeout") { d.state.value.error?.contains("超时") == true }
            assertNull(d.state.value.accessHelp)
        }
    }

    @Test fun automaticFailureSkipsAtMostOnePassAndStopsAtFiveConsecutiveSlots() {
        val attempts = ConcurrentLinkedQueue<String>()
        val source = Resolver { song, _, _ -> attempts.add(song.id); error("private path") }
        player(source = source).use { d ->
            d.repeat(Repeat.ALL)
            for (count in listOf(2,8)) {
                attempts.clear()
                val songs = List(count) { Song("local","$count-$it","未找到") }
                d.play(songs)
                waitFor("failure limit $count") {
                    d.state.value.song in songs && !d.state.value.playing && d.state.value.error != null
                }
                assertEquals(songs.take(5).map { it.id }, attempts.toList())
                assertFalse(d.state.value.error.orEmpty().contains("private"))
            }
        }
    }

    @Test fun playbackDoesNotAnnounceAStartBeforeOutputConsumesPcm() {
        val audio = Audio()
        player(audio).use { d ->
            d.play(listOf(tone("pending")))
            waitFor("device has accepted audio") { audio.active.get() }
            d.volume(.52f)
            waitFor { d.state.value.volume == .52f }
            assertTrue(d.state.value.loading)
            assertEquals(0L, d.state.value.positionMs)
            audio.step.set(QUANTUM)
            waitFor { d.state.value.positionMs > 0 && !d.state.value.loading }
        }
    }

    @Test fun fullHeadroomIsReservedForBackgroundAndEveryModeFitsTheDevice() {
        assertEquals(2880, OutputBuffer.Interactive.target(9600))
        assertEquals(4320, OutputBuffer.Reserve.target(9600))
        assertEquals(5760, OutputBuffer.Quiet.target(9600))
        assertEquals(7680, OutputBuffer.Background.target(9600))
        assertEquals(3360, OutputBuffer.Reserve.target(3360))
        assertEquals(4320, OutputBuffer.Quiet.target(4320))
        for (capacity in listOf(240, 480, 1200, 2880)) {
            for (mode in OutputBuffer.entries) assertEquals(capacity, mode.target(capacity))
        }
    }

    @Test fun firstTrackHeadroomStartsAfterTheDeviceClockAndCoversAColdWindowStall() {
        val audio = Audio(BACKGROUND_FRAMES)
        player(audio).use { player ->
            player.prepareForFirstPlayback()
            player.play(listOf(tone("startup")))
            waitFor { audio.active.get() && audio.accepted.get() == 6L * QUANTUM }
            audio.bursts.add(QUANTUM)
            waitFor { player.state.value.let { !it.loading && it.positionMs == 10L } }
            assertEquals(7L * QUANTUM, audio.accepted.get())
            player.prepareForFirstPlayback()
            waitFor { audio.accepted.get() == 13L * QUANTUM }
            assertEquals(10L, player.state.value.positionMs)
            repeat(44) { audio.bursts.add(QUANTUM) }
            waitFor { player.state.value.positionMs == 450L }
            // The observed stall began 450 ms into playback, before the player page opened.
            val delayed = 5429
            audio.bursts.add(delayed)
            waitFor { player.state.value.positionMs == 560L }
            audio.bursts.add(12 * QUANTUM - delayed)
            waitFor { player.state.value.positionMs == 570L }
            assertEquals(0L, player.outputWarnings)
            assertEquals(1, audio.opens.get())
        }
    }

    @Test fun windowChangeCoversAForegroundStallWithoutMovingThePlaybackClock() {
        val audio = Audio(BACKGROUND_FRAMES)
        player(audio).use { player ->
            player.prepareForWindowChange()
            player.play(listOf(tone("transition")))
            waitFor { audio.active.get() && audio.accepted.get() == 6L * QUANTUM }
            audio.bursts.add(QUANTUM)
            waitFor { player.state.value.positionMs == 10L }
            player.prepareForWindowChange()
            waitFor { audio.accepted.get() == 13L * QUANTUM }
            assertEquals(10L, player.state.value.positionMs)
            // Replay a 91.4 ms scheduling delay observed during a lyrics switch.
            val delayed = 4387
            audio.bursts.add(delayed)
            waitFor { player.state.value.positionMs == 100L }
            audio.bursts.add(10 * QUANTUM - delayed)
            repeat(47) { audio.bursts.add(QUANTUM) }
            waitFor { player.state.value.positionMs == 580L }
            // Transition ended; preserve the ordinary two-second reserve for
            // the measured stall, then return to six blocks without a flush.
            assertEquals(67L * QUANTUM, audio.accepted.get())
            repeat(160) { audio.bursts.add(QUANTUM) }
            waitFor { player.state.value.positionMs == 2180L }
            assertEquals(224L * QUANTUM, audio.accepted.get())
            assertEquals(0L, player.outputWarnings)
            assertEquals(1, audio.opens.get())
        }
    }

    @Test fun quietModeProtectsTheFirstStallAndReleasesExtraPaddingOnInput() {
        val audio = Audio(BACKGROUND_FRAMES)
        player(audio).use { player ->
            player.play(listOf(tone("quiet")))
            waitFor { audio.active.get() && audio.accepted.get() == 6L * QUANTUM }
            audio.bursts.add(QUANTUM)
            waitFor { player.state.value.positionMs == 10L }
            player.outputBuffer = OutputBuffer.Quiet
            waitFor { audio.accepted.get() == 13L * QUANTUM }
            assertEquals(10L, player.state.value.positionMs)
            audio.bursts.add(11 * QUANTUM)
            waitFor { player.state.value.positionMs == 120L && audio.accepted.get() == 24L * QUANTUM }
            assertEquals(0L, player.outputWarnings)
            player.outputBuffer = OutputBuffer.Interactive
            repeat(7) { audio.bursts.add(QUANTUM) }
            waitFor { player.state.value.positionMs == 190L }
            assertEquals(25L * QUANTUM, audio.accepted.get())
            assertEquals(1, audio.opens.get())
        }
    }

    @Test fun aDrainedRunningEndpointCanReleaseTheBackgroundBudget() {
        val audio = Audio()
        player(audio).use { player ->
            player.play(listOf(tone("buffered")))
            waitFor("initial output") { audio.active.get() && audio.accepted.get() >= QUANTUM * 4 }
            assertEquals(0L, player.underruns)
            audio.step.set(QUANTUM * 4)
            waitFor("drain") { player.underruns > 0 }
            audio.step.set(0)
            assertTrue(player.outputWarnings > 0)
            assertTrue(player.state.value.playing)
        }
    }

    @Test fun aLateBackgroundRefillCanReleaseTheLimitBeforeAnUnderrun() {
        val audio = Audio(BACKGROUND_FRAMES)
        player(audio).use { player ->
            val recovery = BackgroundRecovery()
            player.backgroundRecovery = recovery
            player.outputBuffer = OutputBuffer.Background
            player.play(listOf(tone("headroom")))
            waitFor { audio.active.get() && audio.accepted.get() == 16L * QUANTUM }
            audio.bursts.add(QUANTUM)
            waitFor { player.state.value.positionMs == 10L }
            audio.bursts.add(11 * QUANTUM)
            waitFor { player.state.value.positionMs == 120L }
            assertEquals(0L, player.outputWarnings)
            assertTrue(recovery.allowed)
            assertNotNull(player.outputAdvancingSince)
            audio.bursts.add(12 * QUANTUM)
            waitFor { player.state.value.positionMs == 240L }
            assertFalse(recovery.allowed)
            assertEquals(1L, player.outputWarnings)
            assertEquals(0L, player.underruns)
            assertTrue(player.state.value.playing)
        }
    }

    @Test fun backgroundReserveSurvivesClusteredRefillsAndDrainsBackToNormal() {
        val audio = Audio(BACKGROUND_RESERVE_FRAMES)
        player(audio).use { player ->
            player.outputBuffer = OutputBuffer.Background
            player.play(listOf(tone("clustered")))
            waitFor { audio.active.get() && audio.accepted.get() == 16L * QUANTUM }
            audio.bursts.add(QUANTUM)
            waitFor { player.state.value.positionMs == 10L }
            // A 105.98 ms refill was followed by a 177.52 ms delay. Keep
            // whole-block clock boundaries independent of the write target.
            audio.bursts.add(5087)
            waitFor { player.state.value.positionMs == 110L && audio.accepted.get() == 31L * QUANTUM }
            repeat(23) { audio.bursts.add(QUANTUM) }
            audio.bursts.add(8521)
            waitFor { player.state.value.positionMs == 520L && audio.accepted.get() == 72L * QUANTUM }
            assertEquals(0L, player.underruns)
            assertEquals(1L, player.outputWarnings)
            repeat(110) { audio.bursts.add(QUANTUM) }
            waitFor { player.state.value.positionMs == 1620L && audio.accepted.get() == 178L * QUANTUM }
            assertEquals(1, audio.opens.get())
        }
    }

    @Test fun lateRefillsTemporarilyProtectTheNextBurstWithoutMovingTheAudibleClock() {
        val audio = Audio(BACKGROUND_FRAMES)
        player(audio).use { player ->
            player.play(listOf(tone("bursts")))
            fun checkQueue(heard: Long, queued: Int) {
                waitFor("heard $heard blocks with $queued queued") {
                    audio.accepted.get() == (heard + queued) * QUANTUM &&
                        player.state.value.positionMs == heard * 10
                }
            }
            checkQueue(0, 6)
            audio.bursts.add(QUANTUM)
            checkQueue(1, 6)
            audio.bursts.add(2 * QUANTUM)
            checkQueue(3, 6)
            // A 21 ms interval announces a larger delay. Only whole
            // drained blocks may advance the published position.
            audio.bursts.add(21 * 48)
            checkQueue(5, 9)
            audio.bursts.add(69 * 48)
            checkQueue(12, 9)
            assertEquals(0L, player.underruns)
            repeat(205) { audio.bursts.add(QUANTUM) }
            checkQueue(217, 6)
            audio.bursts.add(3 * QUANTUM)
            checkQueue(220, 9)
            player.seek(0)
            waitFor("normal queue after seek") { audio.opens.get() == 2 && audio.active.get() }
            assertEquals((220L + 9 + 6) * QUANTUM, audio.accepted.get())
        }
    }

    @Test fun aTrimmedForegroundQueueStillDetectsDrainAndRestoresFullProtection() {
        val audio = Audio(BACKGROUND_FRAMES)
        player(audio).use { player ->
            player.play(listOf(tone("steady", 10000)))
            waitFor { audio.active.get() }
            repeat(640) { audio.bursts.add(QUANTUM) }
            waitFor("50 ms steady queue", 12) {
                player.state.value.positionMs == 6400L && audio.accepted.get() == 645L * QUANTUM
            }
            audio.bursts.add(QUANTUM / 2)
            audio.bursts.add(QUANTUM * 5)
            waitFor("protection after a 45 ms drain") {
                player.underruns == 1L && audio.accepted.get() == 657L * QUANTUM
            }
            assertEquals(1, audio.opens.get())
            assertTrue(player.state.value.playing)
        }
    }

    @Test fun drainedHealthyOutputProtectsTheNextLongStallEvenAfterWaking() {
        val audio = Audio(BACKGROUND_FRAMES)
        player(audio).use { player ->
            player.play(listOf(tone("recover")))
            fun expect(heard: Int, queued: Int) {
                // The simulated device advances only on explicit bursts. A
                // later device timeout must not satisfy the submitted count.
                waitFor("heard $heard blocks with $queued queued", if (heard == 0) 6 else 2) {
                    audio.opens.get() == 1 &&
                        audio.accepted.get() == (heard + queued).toLong() * QUANTUM &&
                        player.state.value.positionMs == heard * 10L
                }
            }
            expect(0, 6)
            audio.bursts.add(QUANTUM)
            expect(1, 6)
            audio.bursts.add(91 * 48)
            expect(7, 12)
            assertEquals(1L, player.underruns)
            player.outputBuffer = OutputBuffer.Quiet
            audio.bursts.add(QUANTUM)
            expect(8, 12)
            player.outputBuffer = OutputBuffer.Interactive
            repeat(12) { audio.bursts.add(QUANTUM) }
            expect(20, 12)
            audio.bursts.add(95 * 48)
            expect(29, 12)
            assertEquals(1L, player.underruns)
            player.seek(0)
            waitFor { audio.opens.get() == 2 && audio.active.get() }
            assertEquals((29L + 12 + 6) * QUANTUM, audio.accepted.get())
        }
    }

    @Test fun emptyRadioDoesNotChangePlayback() {
        player().use { player ->
            val before = player.state.value
            player.radio(emptyList(), 0)
            assertEquals(before, player.state.value)
        }
    }

    @Test fun interruptedCloseStillShutsDownTheAudioOwner() {
        val player = player()
        val entered = CompletableFuture<Thread>()
        val release = CountDownLatch(1)
        // Hold the actual owner thread so the close task cannot finish before get().
        player.enqueue(object : AbstractList<Song>() {
            override val size: Int get() {
                entered.complete(Thread.currentThread())
                release.await(8, TimeUnit.SECONDS)
                return 0
            }
            override fun get(index: Int): Song = throw IndexOutOfBoundsException()
        }, false)
        try {
            val owner = entered.get(3, TimeUnit.SECONDS)
            val failure = CompletableFuture<Throwable?>()
            val closer = Thread {
                Thread.currentThread().interrupt()
                failure.complete(runCatching { player.close() }.exceptionOrNull())
            }
            closer.start()
            assertTrue(failure.get(4, TimeUnit.SECONDS) is InterruptedException)
            release.countDown()
            owner.join(3000)
            assertFalse(owner.isAlive)
        } finally {
            release.countDown()
            player.close()
        }
    }

    @Test fun loopbackDecoderIgnoresInheritedProxiesInBothCases() {
        val env = mutableMapOf("PATH" to "/bin")
        for (name in listOf("http_proxy","https_proxy","all_proxy","no_proxy")) {
            env[name] = "inherited"
            env[name.uppercase()] = "inherited"
        }
        configureLoopback(env)
        val hosts = "127.0.0.1,localhost,::1"
        assertEquals(mapOf("PATH" to "/bin","no_proxy" to hosts,"NO_PROXY" to hosts), env)
    }

    @Test fun progressSavesReuseOnlyUnchangedSanitizedQueueSnapshots() {
        val file = PlaybackFile(temp)
        val song = Song("online", "one", "引号\"🎵", raw = """{"token":"private-value","keep":3}""")
        val slots = listOf(QueueItem(song, "a\""), QueueItem(song, "b"))
        var reads = 0
        val queue = object : AbstractList<QueueItem>() {
            override val size = slots.size
            override fun get(index: Int) = slots[index].also { reads++ }
        }
        val first = Saved(Playback(queue, slots.first().id))
        file.save(first)
        val afterFirst = reads
        val second = first.copy(player = first.player.copy(currentId = slots.last().id, positionMs = 700L))
        file.save(second, periodic = true)
        assertEquals(afterFirst, reads)
        assertFalse(temp.resolve("playback-progress.json").exists())
        val restored = file.load()
        assertEquals(700L, restored.player.positionMs)
        assertEquals(slots.last().id, restored.player.currentId)
        assertEquals(song.title, restored.player.song?.title)
        assertFalse(temp.resolve("playback.json").readText().contains("private-value"))

        val reversed = second.copy(player = second.player.copy(queue = slots.reversed(), shuffle = true))
        file.save(reversed)
        assertEquals(listOf("b", "a\""), file.load().player.queue.map { it.id })
        val renamed = slots.map { it.copy(song = song.copy(title = "新标题")) }
        file.save(reversed.copy(ordered = renamed))
        assertEquals("新标题", file.load().player.song?.title)
    }

    @Test fun largeQueueSpansMultipleUtf8WritesAndCanBeCleared() {
        val file = PlaybackFile(temp)
        val title = "歌🎶".repeat(9000)
        val queue = List(36) { QueueItem(Song("online", "id$it", "$it$title")) }
        file.save(Saved(Playback(queue, queue.last().id)))
        assertEquals(queue, file.load().player.queue)
        file.save(Saved())
        assertEquals(Saved(), file.load())
    }

    @Test fun periodicProgressOnlyAppliesToTheExactLargeQueueAndControlSnapshot() {
        val file = PlaybackFile(temp)
        val song = Song("online", "id", "云🎶".repeat(4500), durationMs = 120_000,
            raw = """{"cookie":"private-value","data":{"album":"专辑"}}""")
        val slots = List(36) { QueueItem(song, "slot-$it") }
        var reads = 0
        val queue = object : AbstractList<QueueItem>() {
            override val size = slots.size
            override fun get(index: Int) = slots[index].also { reads++ }
        }
        val start = Saved(Playback(queue, "slot-0", positionMs = 1234))
        file.save(start)
        val main = temp.resolve("playback.json")
        val bytes = main.readBytes()
        assertTrue(bytes.size > 1_048_576)
        assertFalse(bytes.decodeToString().contains("private-value"))
        val before = reads
        val tick = start.copy(player = start.player.copy(positionMs = 6200))
        file.save(tick, periodic = true)
        assertEquals(before, reads)
        assertArrayEquals(bytes, main.readBytes())
        val progress = temp.resolve("playback-progress.json")
        assertTrue(progress.length() in 1..256)
        assertFalse(progress.readText().contains("slot-"))
        val restored = PlaybackFile(temp).load().player
        assertEquals(6200L, restored.positionMs)
        assertEquals("专辑", org.json.JSONObject(restored.song!!.raw!!).getJSONObject("data").getString("album"))

        // A force-save may be conflated with a later tick. Neither the controls
        // nor a different occurrence of the same recording may be lost.
        val changed = tick.copy(player = tick.player.copy(volume = .3f, positionMs = 7000))
        file.save(changed, periodic = true)
        assertEquals(.3f, file.load().player.volume, 0f)
        file.save(changed.copy(player = changed.player.copy(currentId = "slot-1", positionMs = 12)), periodic = true)
        val advanced = file.load().player
        assertEquals("slot-1", advanced.currentId)
        assertEquals(12L, advanced.positionMs)
        file.save(tick.copy(player = tick.player.copy(queue = slots.reversed(), shuffle = true)), periodic = true)
        assertEquals(slots.reversed().map { it.id }, file.load().player.queue.map { it.id })

        // A seek back to the same position writes a new generation even if every
        // other byte in the original queue is the same.
        file.save(start)
        assertEquals(1234L, file.load().player.positionMs)
        file.save(tick, periodic = true)
        assertEquals(6200L, file.load().player.positionMs)
        val pointer = org.json.JSONObject(progress.readText())
        listOf(-1, 120000, "3", 12.3, Long.MAX_VALUE).forEach { bad ->
            progress.writeText(pointer.put("position", bad).toString())
            assertEquals(1234L, file.load().player.positionMs)
        }
        progress.writeText("{")
        assertEquals(1234L, file.load().player.positionMs)
        progress.writeText("x".repeat(400))
        assertEquals(1234L, file.load().player.positionMs)
        // A missing or truncated main file needs a full save, even if the
        // in-memory list and all controls still match the previous write.
        main.writeText("{}")
        file.save(tick, periodic = true)
        assertEquals(6200L, file.load().player.positionMs)
        assertTrue(main.delete())
        file.save(start, periodic = true)
        assertEquals(1234L, file.load().player.positionMs)
        assertTrue(progress.delete())
        assertTrue(progress.mkdir())
        progress.resolve("occupied").writeText("keep")
        file.save(tick, periodic = true)
        assertEquals(6200L, file.load().player.positionMs)
        assertEquals("keep", progress.resolve("occupied").readText())
        file.save(Saved())
        assertEquals(Saved(), file.load())
    }

    @Test fun aSingleRecordLargerThanTheQueueCacheStillRestoresExactUtf8() {
        val title = "晨曦🎧".repeat(130_000)
        val song = Song("local", "large", title, durationMs = 60_000)
        val queue = listOf(QueueItem(song, "one"))
        val file = PlaybackFile(temp)
        val saved = Saved(Playback(queue, "one"))
        file.save(saved)
        file.save(saved.copy(player = saved.player.copy(positionMs = 4500)), periodic = true)
        val restored = PlaybackFile(temp).load()
        assertEquals(title, restored.player.song?.title)
        assertSame(restored.ordered, restored.player.queue)
        assertEquals(4500L, restored.player.positionMs)
    }

    @Test fun volumeGesturesPersistTheLastValueEvenWhenClosedBeforeTheTimer() {
        val queue = PlaybackFile(temp)
        player().use { d ->
            repeat(120) { d.volume((it % 100) / 100f) }
            d.volume(.32f)
            d.volume(Float.NaN)
            waitFor("live volume") { d.state.value.volume == .32f }
            waitFor("last volume stored while paused") {
                temp.resolve("playback.json").isFile && queue.load { throw it }.player.volume == .32f
            }
            d.volume(.58f)
            d.repeat(Repeat.ALL)
            waitFor("later command includes volume") {
                val saved = queue.load { throw it }.player
                saved.volume == .58f && saved.repeat == Repeat.ALL
            }
            d.volume(.17f)
        }
        assertEquals(.17f, queue.load { throw it }.player.volume, 0f)
    }

    @Test fun saveFailureDoesNotScheduleAnotherSave() {
        val target = temp.resolve("playback.json")
        assertTrue(target.mkdir())
        target.resolve("occupied").writeText("blocked")
        val failures = AtomicInteger()
        player().use { d ->
            d.diagnostic = { event, cause ->
                if (event == "playback.queue.save.failed" && cause is IOException) failures.incrementAndGet()
            }
            d.volume(.35f)
            waitFor("save failure") { d.state.value.error == "无法保存播放队列" }
            Thread.sleep(150)
            assertEquals(1, failures.get())
            assertTrue(target.deleteRecursively())
            d.volume(.45f)
            waitFor("next save") { target.isFile }
            assertEquals(.45f, PlaybackFile(temp).load().player.volume, 0f)
        }
    }

    @Test fun successfulDecoderExitCannotHideAnInterruptedTransfer() {
        var frames = 0L
        var released = false
        val lease = object : StreamLease {
            override var problem: StreamProblem? = null
            override fun close() { released = true }
        }
        val stream = Stream(tone("partial", 300).path!!, hold = { lease })
        val failure = assertThrows(StreamReadFailure::class.java) {
            runBlocking {
                Decoder(bin).decode(stream, 0) { pcm ->
                    frames = pcm.copyTo(OutputStream.nullOutputStream()) / 8
                    lease.problem = StreamProblem.Incomplete
                }
            }
        }
        assertEquals(14_400L, frames)
        assertEquals("incomplete", failure.diagnosticReason())
        assertTrue(released)
    }

    @Test fun playbackReportsTheUpstreamNetworkFailureAfterRenewalWithoutExposingTheAddress() {
        val attempts = AtomicInteger()
        val failures = CopyOnWriteArrayList<Pair<String, Throwable>>()
        val dns = object : Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                throw UnknownHostException("private-address")
        }
        MediaCache(temp.resolve("cache"), dns, System::currentTimeMillis) { 0 }.use { cache ->
            val resolver = Resolver { _, _, _ ->
                attempts.incrementAndGet()
                val url = cache.lease(setOf("service"), "http://media.invalid/track?signature=private-address",
                    null, "", false) {}
                Stream(url, provider = "service", hold = { cache.hold(url) })
            }
            player(source = resolver).use { engine ->
                engine.diagnostic = { name, error -> if (error != null) failures += name to error }
                engine.play(listOf(Song("service", "song", "title")))
                waitFor("network error") { engine.state.value.error != null }
                assertEquals(2, attempts.get())
                val message = engine.state.value.error.orEmpty()
                assertTrue(message, "网络" in message && "代理" in message)
                assertFalse("private-address" in message)
                assertEquals(listOf("dns", "dns"), failures.map { it.second.diagnosticReason() })
                assertTrue(failures.all { (name, error) ->
                    name == "playback.stream.failed" && "private-address" !in error.stackTraceToString()
                })
            }
        }
    }

    @Test fun corruptQueueAndDecodeFailureSurviveBrokenDiagnosticSink() {
        temp.resolve("playback.json").writeText("{")
        val events = CopyOnWriteArrayList<String>()
        player().use { d ->
            d.diagnostic = { name, cause ->
                if (cause != null) events.add(name)
                error("diagnostics unavailable")
            }
            assertEquals(listOf("playback.queue.restore.failed"), events.toList())
            d.play(listOf(tone("missing").copy(path = temp.resolve("absent").absolutePath)))
            waitFor("decode error") { d.state.value.error?.startsWith("播放失败") == true }
            assertEquals(listOf("playback.queue.restore.failed", "playback.decode.failed"), events.toList())
            assertFalse(d.state.value.playing)
        }
    }

    @Test fun playbackHintsDistinguishFailuresWithoutExposingSourceDetails() {
        val privateUrl = "https://example.org/private?token=secret"
        val track = Song("qq","123","曲目")
        val failures = mapOf("permission-denied" to "权限", "auth-required" to "登录", "network" to "网络",
            "no-stream" to "切换音源", "rate-limited" to "稍后重试", "timeout" to "超时")
        player(source = Resolver { song, _, _ -> throw coda.plugins.PluginFailure(song.id,privateUrl) }).use { d ->
            for ((code,text) in failures) {
                d.play(listOf(track.copy(id = code)))
                waitFor(code) { d.state.value.song?.id == code && d.state.value.error != null }
                val message = requireNotNull(d.state.value.error)
                assertTrue(message,message.contains(text))
                assertFalse(message.contains("secret"))
            }
        }
    }

    @Test fun supersededResolutionIsNotAFailure() {
        val started = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        player(source = Resolver { _, _, _ ->
            started.countDown()
            awaitCancellation()
        }).use { d ->
            d.diagnostic = { name, _ -> events.add(name) }
            d.play(listOf(tone("cancel")))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            d.clear()
            waitFor("queue cleared") { d.state.value.queue.isEmpty() }
        }
        assertTrue(events.isEmpty())
    }

    @Test fun diagnosticsRequireDrainedPcmAndSeparateSupersededRequests() {
        val audio = Audio()
        val resolving = CountDownLatch(1)
        val source = Resolver { song, _, _ ->
            if (song.id == "private-title") {
                resolving.countDown()
                awaitCancellation()
            }
            Stream(song.path!!)
        }
        coda.Diagnostics(temp).use { log ->
            log.setMode(coda.LogMode.DETAILED)
            player(audio, source).use { d ->
                d.diagnostics = log
                d.play(listOf(tone("private-title")))
                assertTrue(resolving.await(5, TimeUnit.SECONDS))
                d.play(listOf(tone("private-path")))
                waitFor { audio.active.get() }
                assertFalse(log.snapshot().entries.any { it.name == "playback.first.audio" })
                audio.step.set(QUANTUM)
                waitFor { d.state.value.positionMs > 0 }
                d.pause()
                waitFor { !d.state.value.playing }
                val rows = log.snapshot().entries
                val cancel = rows.single { it.name == "playback.request.cancelled" }
                val first = rows.single { it.name == "playback.first.audio" }
                assertNotNull(first.operation)
                assertNotEquals(cancel.operation, first.operation)
                assertEquals(setOf(first.operation, cancel.operation),
                    rows.filter { it.name == "playback.request" }.map { it.operation }.toSet())
                assertEquals(first.operation, rows.single { it.name == "playback.pause" }.operation)
                assertFalse(rows.any { it.level == coda.LogLevel.ERROR || "private-" in it.raw })
            }
        }
    }

    @Test fun fragmentedReadsOnlyAcceptWholeFrames() {
        fun chunks(n: Int) = object : ByteArrayInputStream(ByteArray(n)) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, min(3, len))
        }
        val buffer = ByteArray(64)
        val input = chunks(80)
        assertEquals(64, readPcm(input, buffer, 8))
        assertEquals(16, readPcm(input, buffer, 8))
        assertEquals(0, readPcm(input, buffer, 8))
        assertThrows(EOFException::class.java) { readPcm(chunks(11), buffer, 8) }
    }

    @Test fun radioFollowsPublishedOrderAndNeverAdvancesTwiceForFeedback() {
        val songs = listOf(tone("one"), tone("two"), tone("three"))
        player().use { d ->
            d.shuffle(true)
            d.repeat(Repeat.ONE)
            d.radio(songs, 0)
            d.pause()
            waitFor("radio") { d.state.value.song == songs[0] && !d.state.value.playing }
            val p = d.state.value
            assertEquals(songs, p.queue.map { it.song })
            val first = checkNotNull(p.currentId)
            d.advanceRadio(first)
            d.advanceRadio(first)
            d.previous()
            d.pause()
            waitFor("only one advance") { d.state.value.song == songs[1] && !d.state.value.playing }
            d.next()
            d.next()
            waitFor("no radio wrap") { d.state.value.song == songs.last() && !d.state.value.playing }
            d.endRadio()
            waitFor("restore order settings") { d.state.value.radioSource == null }
            assertEquals(Repeat.ONE, d.state.value.repeat)
            assertTrue(d.state.value.shuffle)
        }
    }

    @Test fun radioNextAndNaturalDrainShareThePendingRefillAndNeverReplayTheTail() {
        for (natural in listOf(false, true)) {
            val audio = Audio()
            val original = tone("radio-$natural", 1200)
            val next = tone("fresh-$natural")
            val result = CompletableDeferred<List<Song>>()
            val calls = AtomicInteger()
            player(audio).use { d ->
                d.radioLoader = { tail, recent ->
                    check(tail == original && recent == setOf(original.key))
                    calls.incrementAndGet()
                    result.await()
                }
                d.radio(listOf(original), 0)
                audio.step.set(60)
                waitFor("radio prefetch") { calls.get() == 1 }
                if (natural) audio.step.set(QUANTUM * 4)
                else d.next()
                waitFor("await new FM songs") { d.state.value.loading && !audio.active.get() }
                d.next()
                d.next()
                d.volume(.7f)
                waitFor { d.state.value.volume == .7f }
                assertEquals(1, calls.get())
                assertEquals(1, audio.opens.get())
                result.complete(listOf(next))
                waitFor("new batch plays") { d.state.value.song == next && d.state.value.positionMs > 0 }
                assertEquals(listOf(original, next), d.state.value.queue.map { it.song })
                assertEquals(2, audio.opens.get())
            }
        }
    }

    @Test fun cancelledRadioCompletionIsIgnoredAndRetryCanUseANewBatch() {
        val first = tone("first")
        val second = tone("second")
        val waiting = CompletableDeferred<List<Song>>()
        val count = AtomicInteger()
        val finished = CountDownLatch(1)
        player().use { d ->
            d.radioLoader = { _, _ ->
                when (count.incrementAndGet()) {
                    1 -> withContext(NonCancellable) { waiting.await().also { finished.countDown() } }
                    2 -> emptyList()
                    else -> listOf(second)
                }
            }
            d.radio(listOf(first), 0)
            d.next()
            waitFor("pending") { count.get() == 1 }
            d.pause()
            waitFor("paused") { !d.state.value.playing && !d.state.value.loading }
            waiting.complete(listOf(second))
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            d.next()
            waitFor("no recommendations") { !d.state.value.playing && d.state.value.error != null }
            assertEquals(first, d.state.value.queue.single().song)
            d.next()
            waitFor("recovered") { d.state.value.song == second && d.state.value.playing }
            assertEquals(3, count.get())
            assertNull(d.state.value.error)
        }
    }

    @Test fun endingRadioDiscardsPreloadedSuccessorWhenSingleRepeatReturns() {
        val audio = Audio()
        player(audio).use { d ->
            d.repeat(Repeat.ONE)
            d.radio(listOf(tone("first", 1200), tone("second")), 0)
            waitFor("radio successor decoded") { d.standbyReady }
            val first = d.state.value.currentId
            d.endRadio()
            waitFor { d.state.value.radioSource == null }
            audio.step.set(QUANTUM)
            waitFor("audible second pass") { audio.accepted.get() >= 1600L * 48 }
            d.pause()
            waitFor { !d.state.value.playing }
            assertEquals(first, d.state.value.currentId)
            assertNull(d.state.value.error)
        }
    }

    @Test fun policyChangeDropsOnlyTheSpeculativeSuccessorAndChecksAgain() {
        val permitted = AtomicBoolean(true)
        val attempts = AtomicInteger()
        val preloads = AtomicInteger()
        val resolver = object : Resolver by local {
            override fun canPreload(song: Song, selection: Selection): Boolean {
                attempts.incrementAndGet()
                return permitted.get()
            }
            override suspend fun preload(song: Song, selection: Selection): Stream {
                preloads.incrementAndGet()
                return Stream(song.path!!, provider = "service")
            }
        }
        val audio = Audio()
        val successor = tone("b").copy(sourceId = "service", installation = "new")
        player(audio, resolver).use { d ->
            d.play(listOf(tone("a"), successor))
            waitFor { d.standbyReady }
            val current = d.state.value.currentId
            d.preloadPolicyChanged(successor.copy(installation = "old"))
            d.volume(.4f)
            waitFor { d.state.value.volume == .4f }
            assertTrue(d.standbyReady)
            permitted.set(false)
            d.preloadPolicyChanged()
            waitFor { !d.standbyReady && attempts.get() >= 2 }
            assertEquals(1, preloads.get())
            assertTrue(audio.active.get())
            permitted.set(true)
            d.preloadPolicyChanged(successor)
            waitFor { d.standbyReady && preloads.get() == 2 }
            assertEquals(1, audio.opens.get())
            assertEquals(current, d.state.value.currentId)
        }
    }

    @Test fun removingThePlayingTailWrapsOnlyForListRepeatEvenWithShuffle() {
        val tracks = listOf(tone("first"), tone("previous"), tone("tail"))
        player().use { d ->
            for (mode in Repeat.entries) {
                val slots = tracks.map(::QueueItem)
                d.restore(Playback(queue = slots, currentId = slots.last().id, playing = true, repeat = mode, shuffle = true))
                waitFor("start tail") { d.state.value.currentId == slots.last().id && d.state.value.playing }
                d.editQueue(d.state.value, QueueEdit.RemoveCurrent)
                waitFor("remove tail") { d.state.value.queue.size == 2 }
                val now = d.state.value
                assertEquals(slots.take(2), now.queue)
                assertEquals(if (mode == Repeat.ALL) slots.first().id else slots[1].id, now.currentId)
                assertEquals(mode == Repeat.ALL, now.playing)
                if (mode != Repeat.ALL) {
                    assertFalse(now.loading)
                    assertEquals(0L, now.positionMs)
                }
            }
        }
    }

    @Test fun removingAMiddleSlotInRepeatOneAdvancesToTheFollowingOccurrence() {
        val same = tone("same")
        val slots = List(3) { QueueItem(same) }
        player().use { d ->
            d.restore(Playback(queue = slots, currentId = slots[1].id, playing = true, repeat = Repeat.ONE))
            waitFor { d.state.value.currentId == slots[1].id && d.state.value.playing }
            d.editQueue(d.state.value, QueueEdit.RemoveCurrent)
            waitFor { d.state.value.queue.size == 2 }
            assertEquals(slots.last().id, d.state.value.currentId)
            assertTrue(d.state.value.playing)
        }
    }

    @Test fun onlyTheExplicitActionFromTheLiveQueueCanRemoveItsCurrentSlot() {
        val same = tone("same")
        player().use { d ->
            d.enqueue(listOf(same, same, tone("last")))
            waitFor { d.state.value.queue.size == 3 }
            val first = d.state.value
            d.editQueue(first, QueueEdit.Remove(first.currentId!!))
            d.editQueue(first.copy(radioSource = "radio"), QueueEdit.RemoveCurrent)
            d.volume(.2f)
            waitFor { d.state.value.volume == .2f }
            assertEquals(first.queue, d.state.value.queue)
            d.editQueue(first, QueueEdit.RemoveCurrent)
            waitFor { d.state.value.queue.size == 2 }
            val second = d.state.value
            assertEquals(first.queue.drop(1), second.queue)
            assertEquals(first.queue[1].id, second.currentId)
            assertFalse(second.playing)
            d.editQueue(first, QueueEdit.RemoveCurrent)
            d.editQueue(second.copy(queue = second.queue.reversed()), QueueEdit.RemoveCurrent)
            d.volume(.4f)
            waitFor { d.state.value.volume == .4f }
            assertEquals(second.queue, d.state.value.queue)
            d.editQueue(second, QueueEdit.RemoveCurrent)
            waitFor { d.state.value.queue.size == 1 }
            d.editQueue(d.state.value, QueueEdit.RemoveCurrent)
            waitFor { d.state.value.queue.isEmpty() }
            assertNull(d.state.value.currentId)
        }
    }

    @Test fun editsOnStaleRowsCannotRemoveTheNewCurrentOrReplaceAChangedQueue() {
        val items = listOf(tone("a"), tone("b"), tone("c"), tone("d"))
        player().use { d ->
            d.enqueue(items)
            waitFor { d.state.value.queue.size == 4 }
            val old = d.state.value
            val (a, b, c, last) = old.queue
            d.editQueue(old, QueueEdit.Select(b.id))
            d.editQueue(old, QueueEdit.Remove(b.id))
            d.editQueue(old, QueueEdit.Move(last.id, 1))
            d.editQueue(old, QueueEdit.Select(a.id))
            d.editQueue(old, QueueEdit.Clear)
            d.pause()
            d.volume(.3f)
            waitFor { d.state.value.volume == .3f }
            val current = d.state.value
            assertEquals(b.id, current.currentId)
            assertEquals(old.queue, current.queue)
            d.editQueue(current, QueueEdit.Remove(b.id))
            d.editQueue(current.copy(positionMs = 1300), QueueEdit.Move(last.id, 2))
            d.editQueue(current, QueueEdit.Remove(c.id))
            d.volume(.2f)
            waitFor { d.state.value.volume == .2f }
            assertEquals(listOf(a, b, last, c), d.state.value.queue)
            d.editQueue(d.state.value, QueueEdit.Remove(c.id))
            waitFor { d.state.value.queue.size == 3 }
            d.editQueue(d.state.value, QueueEdit.Clear)
            waitFor { d.state.value.queue.isEmpty() }
        }
    }

    @Test fun emptyWorkerWarmupIsOncePerSuccessorAndCannotAuthorizeAnEarlyPreload() {
        val warmed = AtomicInteger()
        val queuedAtWarmup = AtomicLong()
        val audio = Audio()
        val checks = AtomicInteger()
        val resolver = object : Resolver by local, SourceWarmup {
            override fun prepareWorker(song: Song, selection: Selection) {
                assertEquals("b", song.id)
                if (audio.active.get()) queuedAtWarmup.set(audio.accepted.get())
                warmed.incrementAndGet()
            }
            override fun canPreload(song: Song, selection: Selection): Boolean {
                checks.incrementAndGet()
                return true
            }
        }
        player(audio, resolver).use { d ->
            d.play(listOf(tone("long", 13800), tone("b")))
            waitFor { audio.active.get() && warmed.get() == 1 }
            assertEquals(4L * QUANTUM, queuedAtWarmup.get())
            assertEquals(0, checks.get())
            assertFalse(d.standbyReady)
            audio.step.set(QUANTUM)
            waitFor { d.standbyReady }
            assertEquals(1, warmed.get())
            assertEquals(1, checks.get())
        }
    }

    @Test fun aLateWarmupIsSkippedWithoutBlockingActualPreloadOrSearch() {
        val warmed = AtomicInteger()
        val checks = AtomicInteger()
        val resolver = object : Resolver by local, SourceWarmup {
            override fun prepareWorker(song: Song, selection: Selection) { warmed.incrementAndGet() }
            override fun canPreload(song: Song, selection: Selection): Boolean {
                checks.incrementAndGet()
                return true
            }
        }
        val audio = Audio()
        player(audio, resolver).use { d ->
            assertTrue(d.canWarmSearch())
            d.play(listOf(tone("near", 12400), tone("next")))
            waitFor { audio.active.get() && d.state.value.loading }
            assertFalse(d.canWarmSearch())
            audio.step.set(48)
            waitFor { d.state.value.positionMs > 0 && d.canWarmSearch() }
            waitFor { d.standbyReady }
            assertEquals(1, checks.get())
            assertEquals(0, warmed.get())
        }
    }

    @Test fun preloadPolicyIsOnlyConsultedInsideTheLeadWindow() {
        val checks = AtomicInteger()
        val resolver = object : Resolver by local {
            override fun canPreload(song: Song, selection: Selection): Boolean {
                checks.incrementAndGet()
                return true
            }
        }
        val audio = Audio()
        player(audio, resolver).use { d ->
            d.play(listOf(tone("long", 14000), tone("next")))
            waitFor { audio.active.get() }
            assertEquals(0, checks.get())
            d.seek(3500)
            waitFor("preload after seek") { d.standbyReady }
            audio.step.set(QUANTUM)
            waitFor("standby still parked") { d.state.value.positionMs > 3800 }
            assertEquals(1, checks.get())
        }
    }

    @Test fun deniedPreloadDoesNotBlockAudioAndRechecksAuthorization() {
        val calls = AtomicInteger()
        val allow = AtomicBoolean()
        val release = CountDownLatch(1)
        val audio = Audio()
        val resolver = object : Resolver by local {
            override fun canPreload(song: Song, selection: Selection): Boolean {
                calls.incrementAndGet()
                release.await(5, TimeUnit.SECONDS)
                return allow.get()
            }
        }
        player(audio, resolver).use { d ->
            d.play(listOf(tone("a", 10000), tone("b")))
            waitFor { calls.get() == 1 }
            audio.step.set(QUANTUM)
            try {
                waitFor("audio advances during blocking check", 3) { d.state.value.positionMs >= 500 }
            } finally { release.countDown() }
            waitFor("denial expires") { calls.get() >= 2 && d.state.value.positionMs >= 2550 }
            audio.step.set(0)
            assertTrue(calls.get() in 2..6)
            assertFalse(d.standbyReady)
            allow.set(true)
            waitFor("permission restored") { d.standbyReady }
        }
    }

    @Test fun latePreloadMissStillGivesTheNextSongItsNormalSourceSearch() = latePreload(Handoff.Alternative)
    @Test fun latePreloadSuccessDoesNotResolveTwice() = latePreload(Handoff.Ready)
    @Test fun latePreloadFailureCannotLoopAfterAllProvidersFail() = latePreload(Handoff.Unavailable)
    @Test fun latePreloadMissAfterManualReplacementCannotRestartTheOldQueue() = latePreload(Handoff.Replaced)

    private enum class Handoff { Ready, Alternative, Unavailable, Replaced }

    private fun latePreload(outcome: Handoff) {
        val audio = Audio()
        val outgoing = tone("ending",800)
        val next = tone("next",1200).copy(sourceId = "catalog")
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val events = ConcurrentLinkedQueue<String>()
        val resolutions = ConcurrentLinkedQueue<Pair<String,Boolean>>()
        val source = object : Resolver {
            override fun canPreload(song: Song, selection: Selection) = song == next
            override fun retryResolution() = false
            override suspend fun preload(song: Song, selection: Selection): Stream {
                entered.countDown()
                try { release.await() } finally { finished.countDown() }
                if (outcome == Handoff.Ready) return Stream(song.path!!,provider = "catalog")
                error("direct source unavailable")
            }
            override suspend fun resolve(song: Song, selection: Selection, refresh: Boolean): Stream {
                resolutions.add(song.id to refresh)
                if (song == next && outcome == Handoff.Unavailable) error("no eligible provider")
                return Stream(song.path!!,provider = if (song == next) "alternate" else "local")
            }
        }
        player(audio,source).use { d ->
            d.diagnostic = { name,_ -> events.add(name) }
            d.play(listOf(outgoing,next))
            assertTrue(entered.await(4,TimeUnit.SECONDS))
            audio.step.set(QUANTUM * 4)
            waitFor("natural handoff while the direct lookup is pending") { d.state.value.song == next }
            assertTrue(d.state.value.loading)
            if (outcome == Handoff.Replaced) {
                d.play(listOf(tone("new",600)))
                assertTrue(finished.await(3,TimeUnit.SECONDS))
                waitFor("replacement queue") { d.state.value.song?.id == "new" && !d.state.value.playing }
                assertNull(d.state.value.error)
                assertFalse("playback.preload.fallback" in events)
                assertEquals(listOf("ending" to false,"new" to false),resolutions.toList())
                return
            }
            release.complete(Unit)
            waitFor("end of queue") { !d.state.value.playing }
            val direct = outcome == Handoff.Ready
            val calls = if (direct) listOf("ending" to false) else listOf("ending" to false,"next" to false)
            assertEquals(calls,resolutions.toList())
            assertEquals(if (direct) 0 else 1,events.count { it == "playback.preload.fallback" })
            if (outcome == Handoff.Unavailable) assertNotNull(d.state.value.error)
            else {
                assertNull(d.state.value.error)
                assertEquals(2L * RATE,audio.accepted.get())
                assertEquals(if (direct) "catalog" else "alternate",d.state.value.resolvedProvider)
            }
        }
    }

    @Test fun replacingSuccessorCancelsBlockedEligibilityAndChecksNewSlot() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val loaded = CopyOnWriteArrayList<String>()
        val resolver = object : Resolver by local {
            override fun canPreload(song: Song, selection: Selection): Boolean {
                if (song.id == "b") {
                    entered.countDown()
                    try { Thread.sleep(10000) }
                    catch (_: InterruptedException) { cancelled.countDown() }
                }
                return true
            }
            override suspend fun preload(song: Song, selection: Selection): Stream {
                loaded.add(song.id)
                return Stream(song.path!!)
            }
        }
        player(source = resolver).use { d ->
            d.play(listOf(tone("a"), tone("b"), tone("c")))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            d.remove(d.state.value.queue[1].id)
            assertTrue(cancelled.await(3, TimeUnit.SECONDS))
            waitFor { d.standbyReady }
            assertEquals(listOf("c"), loaded)
        }
    }

    @Test fun tailEditsKeepBothDecksBeforeAndAfterHandoff() {
        val songs = listOf("a", "b", "c", "d").map { tone(it) }
        for (remove in listOf(false, true)) {
            val audio = Audio()
            player(audio).use { d ->
                for (percent in listOf(20, 66)) {
                    audio.step.set(0)
                    val opens = audio.opens.get()
                    d.configure(MixOptions(method = MixMethod.Crossfade, fixedDuration = 3))
                    d.autoMix(true)
                    d.play(songs)
                    waitFor { audio.opens.get() > opens && d.standbyReady }
                    audio.step.set(QUANTUM)
                    waitFor { (d.state.value.mixPercent ?: -1) >= percent }
                    val before = d.state.value
                    val tail = before.queue.last().id
                    // Settings can be re-applied while a handoff is already audible.
                    d.autoMix(true)
                    d.configure(MixOptions(method = MixMethod.Crossfade, fixedDuration = 3))
                    if (remove) d.remove(tail) else d.move(tail, 2)
                    waitFor { d.state.value.queue.last().id != tail }
                    assertEquals(before.currentId, d.state.value.currentId)
                    assertTrue((d.state.value.mixPercent ?: -1) >= percent)
                    waitFor("uninterrupted overlap") { (d.state.value.mixPercent ?: -1) >= percent + 10 }
                    assertEquals(opens + 1, audio.opens.get())
                }
            }
        }
    }

    @Test fun removingIncomingSlotBeforeHandoffReplansAgainstNewSuccessor() {
        val audio = Audio()
        player(audio).use { d ->
            d.configure(MixOptions(method = MixMethod.Crossfade, fixedDuration = 3))
            d.autoMix(true)
            d.play(listOf(tone("a"), tone("b"), tone("c")))
            waitFor { d.standbyReady }
            audio.step.set(QUANTUM)
            waitFor { d.state.value.mixTarget == "b" }
            d.remove(d.state.value.queue[1].id)
            waitFor { d.state.value.mixTarget == "c" }
            assertEquals("a", d.state.value.song?.id)
            waitFor { d.state.value.song?.id == "c" }
        }
    }

    @Test fun stalledIncomingBeforeHandoffFinishesOutgoingAndRetriesFromStart() = stalledIncoming(6)
    @Test fun stalledIncomingAfterHandoffKeepsIncomingPositionAndIdentity() = stalledIncoming(10)

    private fun stalledIncoming(seconds: Int) {
        val a = tone("a", 18000)
        val b = tone("b", 18000)
        val data = File(b.path!!).readBytes()
        val gate = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { request ->
            request.sendResponseHeaders(200, data.size.toLong())
            request.responseBody.use { output ->
                val prefix = seconds * 96000
                output.write(data, 0, prefix)
                output.flush()
                gate.await(20, TimeUnit.SECONDS)
                if (seconds > 8) output.write(data, prefix, data.size - prefix)
            }
        }
        server.start()
        val audio = Audio()
        val resolver = object : Resolver by local {
            override suspend fun preload(song: Song, selection: Selection) =
                Stream("http://127.0.0.1:${server.address.port}/")
        }
        try {
            player(audio, resolver).use { d ->
                d.configure(MixOptions(method = MixMethod.Crossfade, fixedDuration = 16))
                d.autoMix(true)
                d.play(listOf(a, b))
                waitFor { d.standbyReady }
                audio.step.set(QUANTUM * 3)
                waitFor { (d.state.value.mixPercent ?: -1) in 10..35 }
                if (seconds < 8) {
                    waitFor("A continues while B is stalled") { d.state.value.positionMs > 10500 }
                    assertEquals(a, d.state.value.song)
                    assertNull(d.state.value.mixPercent)
                    assertFalse(d.state.value.loading)
                    assertEquals(1, audio.opens.get())
                    waitFor("ordinary transition") { d.state.value.song == b }
                } else {
                    waitFor("B buffers as primary") { d.state.value.song == b && d.state.value.loading }
                    assertTrue(d.state.value.positionMs in 9000L..10000L)
                    gate.countDown()
                    waitFor { d.state.value.positionMs > 11000 }
                    assertEquals(b, d.state.value.song)
                    assertEquals(1, audio.opens.get())
                }
                waitFor("complete") { !d.state.value.playing }
                assertNull(d.state.value.error)
                assertEquals((if (seconds < 8) 36L else 20L) * RATE, audio.accepted.get())
            }
        } finally {
            gate.countDown()
            server.stop(0)
        }
    }

    @Test fun persistedPriorityRangeMustHaveTheSameSlotsInBothOrders() {
        val file = PlaybackFile(temp)
        val ordered = (1..4).map { QueueItem(Song("online","$it","Song $it"),"slot-$it") }
        val queue = listOf(ordered[0], ordered[3], ordered[2], ordered[1])
        val state = Playback(queue,queue.first().id,shuffle = true)
        file.save(Saved(state, ordered, priorityEnd = ordered[2].id))
        val loaded = file.load()
        assertEquals(queue.map { it.id }, loaded.player.queue.map { it.id })
        assertNull(loaded.priorityEnd)
    }

    @Test fun playNextIsFifoAcrossShuffleDuplicateSlotsAndRestart() {
        val first = tone("current")
        val last = tone("last")
        val priority = tone("queued")
        val another = tone("another")
        player().use { d ->
            d.enqueue(listOf(first, last))
            d.enqueue(listOf(priority), true)
            d.enqueue(listOf(priority, another), true)
            d.autoMix(true)
            d.shuffle(true)
            waitFor { d.state.value.shuffle }
            assertEquals(listOf(first, priority, priority, another, last), d.state.value.queue.map { it.song })
            assertEquals(5, d.state.value.queue.distinctBy { it.id }.size)
            assertTrue(d.state.value.autoMix)
            d.remove(d.state.value.queue[3].id)
            waitFor { d.state.value.queue.size == 4 }
        }
        player().use { d ->
            assertTrue(d.state.value.shuffle)
            d.enqueue(listOf(another), true)
            d.shuffle(false)
            waitFor { !d.state.value.shuffle }
            assertTrue(d.state.value.autoMix)
            assertEquals(listOf(first, priority, priority, another, last), d.state.value.queue.map { it.song })
            d.next()
            d.pause()
            d.enqueue(listOf(first), true)
            waitFor { d.state.value.queue.size == 6 }
            assertEquals(listOf(first, priority, priority, another, first, last), d.state.value.queue.map { it.song })
            d.move(d.state.value.queue.last().id, 2)
            d.enqueue(listOf(another), true)
            waitFor { d.state.value.queue.size == 7 }
            assertEquals(listOf(first, priority, another, last, priority, another, first),
                d.state.value.queue.map { it.song })
        }
    }

    @Test fun playNextStartsAnEmptyPlayerAndKeepsAnAlreadyPausedPlayerPaused() {
        val first = tone("a")
        val next = tone("b")
        player().use { d ->
            d.enqueue(listOf(first), next = true)
            waitFor { d.state.value.playing && d.state.value.song == first }
            d.pause()
            d.enqueue(listOf(next), next = true)
            waitFor { d.state.value.queue.size == 2 }
            assertFalse(d.state.value.playing)
            assertEquals(first, d.state.value.song)
        }
    }

    @Test fun queueIdentityShuffleEditRestore() {
        val a = tone("a")
        val b = tone("b")
        var id = ""
        player().use { d ->
            d.enqueue(listOf(a, a, b))
            waitFor { d.state.value.queue.size == 3 }
            val q = d.state.value.queue
            assertNotEquals(q[0].id, q[1].id)
            d.shuffle(true)
            d.enqueue(listOf(b), next = true)
            waitFor { d.state.value.queue.size == 4 }
            val state = d.state.value
            assertEquals(q[0].id, state.currentId)
            id = state.queue[1].id
            d.remove(q[1].id)
            d.shuffle(false)
            d.move(id, 2)
            d.seek(570)
            d.repeat(Repeat.ALL)
            d.configure(MixOptions(bars = 16))
            waitFor { d.state.value.repeat == Repeat.ALL }
            assertEquals(listOf(q[0].id, q[2].id, id), d.state.value.queue.map { it.id })
        }
        player().use { d ->
            val state = d.state.value
            assertEquals(id, state.queue.last().id)
            assertEquals(570L, state.positionMs)
            assertEquals(16, d.mixOptions.value.bars)
            assertFalse(state.playing)
        }
    }

    @Test fun exactFinalFramesDrainBeforeStop() {
        val audio = Audio()
        player(audio).use { d ->
            d.play(listOf(tone("tiny", 23)))
            waitFor { audio.accepted.get() > 0 }
            Thread.sleep(120)
            assertEquals(23L * 48, audio.accepted.get())
            assertTrue(d.state.value.playing)
            assertEquals(0L, d.state.value.positionMs)
            audio.step.set(480)
            waitFor { !d.state.value.playing }
            assertEquals(23L, d.state.value.positionMs)
            assertFalse(audio.active.get())
        }
    }

    @Test fun expiryRefreshOnceAndSwitchRollback() {
        val audio = Audio()
        val file = tone("rev")
        val attempts = AtomicInteger()
        val source = Resolver { _, selection, refresh ->
            attempts.incrementAndGet()
            if (selection.provider == "bad") error("private failure")
            Stream(file.path!!, format = selection.quality, expiresAtMs = if (refresh || selection.quality == "hi") Long.MAX_VALUE else 0)
        }
        player(audio, source).use { d ->
            val events = CopyOnWriteArrayList<String>()
            d.diagnostic = { name, _ -> events.add(name) }
            d.play(listOf(file.copy(sourceId = "external")))
            waitFor { audio.active.get() }
            assertEquals(2, attempts.get())
            d.switch(Selection(provider = "bad"))
            waitFor { d.state.value.error != null }
            assertTrue(d.state.value.playing)
            assertEquals("", d.state.value.selection.provider)
            d.switch(Selection("hi"))
            waitFor { d.state.value.selection.quality == "hi" }
            audio.step.set(120)
            waitFor { d.state.value.positionMs > 100 }
            d.pause()
            waitFor { !d.state.value.playing }
            val t = d.state.value.positionMs
            Thread.sleep(60)
            assertEquals(t, d.state.value.positionMs)
            d.seek(1600)
            d.resume()
            waitFor { d.state.value.positionMs > 1600 }
            val opens = audio.opens.get()
            audio.invalid.set(true)
            waitFor { audio.opens.get() > opens && audio.active.get() }
            assertTrue(d.state.value.positionMs >= 1600)
            assertTrue(events.containsAll(listOf("playback.resolve.failed", "playback.source.refresh",
                "playback.switch.rollback", "playback.switch.accepted", "playback.output.pending.failed",
                "playback.output.retry")))
        }
    }

    @Test fun partialNetworkFailureRenewsThenChangesProviderWithoutReplayingThePrefix() =
        partialFailure(downloaded = false)

    @Test fun corruptDownloadedPrefixIsNotOpenedTwiceBeforeAnAuthorizedFallback() =
        partialFailure(downloaded = true)

    private fun partialFailure(downloaded: Boolean) {
        val audio = Audio().apply { step.set(QUANTUM * 3) }
        val whole = tone("whole")
        val track = whole.copy(sourceId = "service", path = null)
        fun truncated(seconds: Int) = temp.resolve("short-$seconds.wav").apply {
            // Preserve the original RIFF length. FFmpeg produces real PCM and then reports a truncated packet.
            writeBytes(File(whole.path!!).readBytes().copyOf(44 + seconds * 96000))
        }.absolutePath
        val first = truncated(1)
        val second = truncated(2)
        val attempts = CopyOnWriteArrayList<String>()
        val heardBeforeFallback = AtomicLong()
        val provider = if (downloaded) "local" else "source"
        val resolver = object : Resolver {
            override suspend fun resolve(song: Song, selection: Selection, refresh: Boolean): Stream {
                attempts += if (refresh) "renew" else "first"
                return Stream(if (refresh) second else first, provider = provider)
            }
            override suspend fun recover(song: Song, failed: Stream, excluded: Set<String>): Stream {
                attempts += "recover ${excluded.single()}"
                heardBeforeFallback.set(audio.accepted.get())
                return Stream(whole.path!!, provider = "authorized")
            }
        }
        player(audio, resolver).use { d ->
            d.play(listOf(track))
            waitFor("full track after a partial stream") { d.state.value.song == track && !d.state.value.playing }
            assertNull(d.state.value.error)
            val expected = if (downloaded) listOf("first", "recover local") else listOf("first", "renew", "recover source")
            assertEquals(expected, attempts.toList())
            val target = if (downloaded) RATE else 2 * RATE
            assertTrue(heardBeforeFallback.get() in target * 8L / 10..target.toLong())
            // -ss and QueueItem positions are in whole milliseconds. Allow one rounding interval per switch.
            assertTrue(audio.accepted.get() in 4L * RATE..4L * RATE + 96)
            assertEquals(whole.durationMs, d.state.value.positionMs)
        }
    }

    @Test fun automaticRepeatRevalidatesTheNextStreamInsteadOfReusingAnotherProvidersLease() {
        val file = tone("single")
        val song = file.copy(sourceId = "catalog", path = null)
        val preloads = AtomicInteger()
        val resolver = object : Resolver {
            override fun canPreload(song: Song, selection: Selection) = true
            override suspend fun resolve(song: Song, selection: Selection, refresh: Boolean) =
                Stream(file.path!!, provider = "other-source")
            override suspend fun preload(song: Song, selection: Selection): Stream {
                preloads.incrementAndGet()
                return Stream(file.path!!, provider = "local")
            }
        }
        player(source = resolver).use { d ->
            d.repeat(Repeat.ONE)
            d.play(listOf(song))
            waitFor("newly downloaded copy") { d.standbyReady }
            assertEquals(1, preloads.get())
        }
    }

    @Test fun overlapTransfersSlotAtAudibleMidpointAndReusesDecodedStandby() {
        val audio = Audio()
        val count = AtomicInteger()
        val source = Resolver { song, _, _ ->
            count.incrementAndGet()
            Stream(song.path!!)
        }
        player(audio, source).use { d ->
            d.configure(MixOptions(method = MixMethod.Crossfade, fixedDuration = 3))
            d.autoMix(true)
            d.play(listOf(tone("a"), tone("b")))
            // Resolution starts before FFmpeg has supplied its diagnostics or PCM.
            // Keep the simulated device stopped until both are available.
            waitFor("decoded standby and input formats") { d.standbyReady }
            assertEquals(2, count.get())
            audio.step.set(960)
            waitFor { (d.state.value.mixPercent ?: -1) in 5..49 }
            assertEquals("a", d.state.value.song?.id)
            waitFor { (d.state.value.mixPercent ?: -1) in 51..95 }
            assertEquals("b", d.state.value.song?.id)
            waitFor { !d.state.value.playing }
            assertEquals(2, count.get())
            assertEquals(5L * RATE, audio.accepted.get())
        }
    }

    @Test fun beatNetModelRunsOnHost() {
        val samples = FloatArray(32 * MIX_RATE) {
            if (it % (MIX_RATE / 2) < 600) sin(it * .04).toFloat() * .4f else 0f
        }
        val result = BeatNet().analyze(samples, 0.0)
        assertEquals(1600, result.beatActivations.size)
        assertTrue(result.beatActivations.any { it > .05f })
        assertTrue(result.statistics.nonzero > 0)
        assertTrue(result.confidence in 0.0..1.0)
    }

    @Test fun handoffAndLateResultDoNotReplaceCurrent() {
        val audio = Audio()
        val a = tone("a")
        val b = tone("b")
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val source = Resolver { song, _, _ ->
            if (song == a) {
                entered.countDown()
                gate.await(3, TimeUnit.SECONDS)
            }
            Stream(song.path!!)
        }
        player(audio, source).use { d ->
            d.play(listOf(a))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val q = listOf(QueueItem(a), QueueItem(b), QueueItem(b))
            d.restore(Playback(queue = q, currentId = q.last().id, positionMs = 1220, shuffle = true))
            waitFor { d.state.value.currentId == q.last().id }
            assertFalse(d.state.value.playing)
            assertTrue(d.state.value.shuffle)
            d.resume()
            waitFor { audio.active.get() }
            gate.countDown()
            Thread.sleep(80)
            assertEquals(q.last().id, d.state.value.currentId)
            assertEquals(1220L, d.state.value.positionMs)
            assertEquals(1, audio.opens.get())
        }
    }

    @Test fun repeatAfterSeekReplacesAnAlreadyDecodedNextSong() {
        val audio = Audio()
        player(audio).use { d ->
            val first = tone("repeat-first")
            val other = tone("repeat-next")
            d.play(listOf(first, other))
            waitFor("next song ready") { d.standbyReady }
            val slot = d.state.value.currentId
            d.repeat(Repeat.ONE)
            d.seek(3200)
            waitFor("repeat ready") { d.state.value.positionMs >= 3200 && d.standbyReady }
            audio.step.set(960)
            waitFor("same song restarted") { d.state.value.positionMs in 10..1500 }
            assertEquals(slot, d.state.value.currentId)
            assertEquals(first, d.state.value.song)
            d.next()
            waitFor("explicit Next still works") { d.state.value.song == other }
        }
    }

    @Test fun repeatAfterSeekDoesNotSkipWhenTransferFailsAfterTheLastSample() {
        val audio = Audio()
        val file = tone("end", 2400)
        val first = file.copy(sourceId = "catalog", path = null)
        val problem = object : StreamLease {
            override val problem = StreamProblem.Incomplete
            override fun close() = Unit
        }
        val source = Resolver { song, _, refresh ->
            if (song == first) {
                check(!refresh) { "Cannot renew beyond the last frame" }
                Stream(file.path!!, provider = "catalog", hold = { problem })
            } else Stream(song.path!!)
        }
        player(audio, source).use { d ->
            d.play(listOf(first, tone("other")))
            waitFor { audio.active.get() }
            val slot = d.state.value.currentId
            d.repeat(Repeat.ONE)
            d.seek(1400)
            waitFor { d.state.value.positionMs >= 1400 && audio.active.get() }
            audio.step.set(960)
            waitFor("wrap to zero") { d.state.value.positionMs in 5..1000 || d.state.value.song != first }
            assertEquals(slot, d.state.value.currentId)
            assertTrue(d.state.value.playing)
            assertNull(d.state.value.error)
        }
    }

    @Test fun seekCancelsBothDecksAndSingleRepeatSuppressesMix() {
        val audio = Audio()
        player(audio).use { d ->
            d.configure(MixOptions(method = MixMethod.Crossfade, fixedDuration = 3))
            d.autoMix(true)
            audio.step.set(480)
            d.play(listOf(tone("a"), tone("b")))
            waitFor { d.state.value.mixPercent != null }
            d.pause()
            d.seek(3900)
            d.repeat(Repeat.ONE)
            d.resume()
            waitFor { d.state.value.mixPercent == null && d.state.value.positionMs in 30..900 }
            assertEquals("a", d.state.value.song?.id)
            d.clear()
            waitFor { d.state.value.queue.isEmpty() }
            assertFalse(audio.active.get())
        }
    }

    @Test fun memoryPressureReleasesPausedDecodersAndRestartsAtTheAudiblePosition() {
        val audio = Audio()
        player(audio).use { d ->
            d.outputBuffer = OutputBuffer.Background
            audio.step.set(240)
            d.play(listOf(tone("a", 12000),tone("b")))
            waitFor("preload") { d.standbyReady && d.state.value.positionMs > 100 }
            d.releaseIdleResources(pressure = true)
            d.pause()
            waitFor("pause") { !d.state.value.playing && !audio.active.get() }
            assertTrue(d.standbyReady)
            val at = d.state.value.positionMs
            val id = d.state.value.currentId
            d.releaseIdleResources(pressure = true)
            waitFor("drop both decks") { !d.standbyReady }
            assertEquals(at, d.state.value.positionMs)
            d.outputBuffer = OutputBuffer.Interactive
            d.resume()
            waitFor("fresh decoder") { audio.opens.get() == 2 && d.state.value.positionMs > at }
            assertEquals(id, d.state.value.currentId)
            assertNull(d.state.value.error)
        }
    }

    @Test fun trimmingSpareBuffersLeavesPlaybackAndActiveReadersAloneAndAllowsReopening() {
        val audio = Audio()
        player(audio).use { d ->
            d.play(listOf(tone("a",12000),tone("b")))
            waitFor("preload") { d.standbyReady }
            val id = d.state.value.currentId
            val opens = audio.opens.get()
            repeat(3) {
                d.openSpectrum().use { reader ->
                    d.releaseIdleResources()
                    audio.step.set(240)
                    waitFor("meter $it") { reader.levels(System.nanoTime(),id)?.any { level -> level > .01f } == true }
                }
                audio.step.set(0)
                d.releaseIdleResources()
                assertEquals(id,d.state.value.currentId)
                assertTrue(d.standbyReady)
                assertTrue(d.state.value.playing)
                assertEquals(opens,audio.opens.get())
                assertNull(d.state.value.error)
            }
        }
    }

    @Test fun spectrumFollowsDrainedSamplesAndSleepAtEndOverridesMixAndRepeat() {
        val audio = Audio()
        player(audio).use { d ->
            val a = tone("a", 2200)
            val b = tone("b")
            d.openSpectrum().use { reader ->
                d.enqueue(listOf(a, b))
                d.autoMix(true)
                d.repeat(Repeat.ONE)
                d.sleep(-1)
                d.resume()
                waitFor { audio.active.get() }
                val slot = d.state.value.currentId
                Thread.sleep(80)
                assertNull(reader.levels(System.nanoTime(), slot))
                audio.step.set(480)
                waitFor { reader.levels(System.nanoTime(), slot)?.any { it > .01f } == true }
                waitFor { !d.state.value.playing }
                assertEquals(slot, d.state.value.currentId)
                assertEquals(2200L, d.state.value.positionMs)
                assertFalse(d.state.value.sleepAtEnd)
                assertNull(reader.levels(System.nanoTime(), slot))
            }
        }
    }

    @Test fun aPausedSeekKeepsTheDecodedDurationWhenTheCatalogIsShorter() {
        val audio = Audio().apply { step.set(120) }
        val file = tone("measured")
        val song = file.copy(sourceId = "service", durationMs = 3830, path = null)
        val resolver = Resolver { _, _, _ -> Stream(file.path!!, durationMs = song.durationMs, provider = "service") }
        player(audio, resolver).use { d ->
            d.play(listOf(song))
            waitFor("decoded duration") { d.state.value.durationMs == 4000L && d.state.value.positionMs > 0 }
            d.pause()
            d.seek(3900L)
            waitFor("paused seek") { !d.state.value.playing && d.state.value.positionMs == 3900L }
            assertEquals(4000L, d.state.value.durationMs)
            d.seek(3950L)
            d.volume(.39f)
            waitFor { d.state.value.volume == .39f }
            assertEquals(3950L, d.state.value.positionMs)
            assertEquals(4000L, d.state.value.durationMs)
        }
    }

    @Test fun manualProviderAndDurationAreScopedToTheSlot() {
        val audio = Audio()
        val a = tone("a")
        val b = tone("b")
        val calls = ConcurrentLinkedQueue<Pair<String, Selection>>()
        val resolver = Resolver { song, selection, _ ->
            calls.add(song.id to selection)
            Stream(song.path!!, durationMs = 4000L)
        }
        player(audio, resolver).use { d ->
            d.play(listOf(a.copy(durationMs = 0), b))
            waitFor { audio.active.get() }
            val selection = Selection("lossless", "override")
            d.switch(selection)
            waitFor { d.state.value.selection == selection }
            audio.step.set(120)
            waitFor { d.state.value.durationMs == 4000L }
            d.seek(1800L)
            waitFor { d.state.value.positionMs > 1800L }
            assertEquals(selection, d.state.value.selection)
            d.next()
            waitFor { d.state.value.song?.id == b.id && d.state.value.positionMs > 0 }
            assertEquals(Selection(), d.state.value.selection)
            assertTrue(calls.any { it.first == b.id })
            assertTrue(calls.filter { it.first == b.id }.all { it.second == Selection() })
            d.chooseEndpoint("pinned-device")
            waitFor { d.endpoint.value == "pinned-device" && audio.active.get() }
            val before = audio.opens.get()
            audio.invalid.set(true)
            waitFor { !d.state.value.playing }
            assertTrue(d.state.value.error.orEmpty().contains("指定播放设备"))
            assertEquals(before, audio.opens.get())
        }
        player().use { assertEquals("pinned-device", it.endpoint.value) }
    }

    private fun beat(id: String, beatLength: Double): Song {
        val rate = 22050
        val frames = rate * 16
        val bytes = ByteBuffer.allocate(frames * 2 + 44).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(bytes.capacity() - 8)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) {
            val t = it.toDouble() / rate
            val offset = t - floor(t / beatLength) * beatLength
            val amplitude = if (beatLength == 0.0) 0.0 else
                .6 * sin(2 * PI * (58 * offset + 4 * (1 - exp(-25 * offset)))) * exp(-15 * offset)
            bytes.putShort((32767 * amplitude).roundToInt().toShort())
        }
        val path = temp.resolve("$id.bin").apply { writeBytes(bytes.array()) }
        return Song("local", id, id, durationMs = 16000, path = path.absolutePath)
    }

    @Test fun actualBeatNetSmartOverlapAndSilentFallback() {
        val weights = javaClass.getResourceAsStream("/playback/beatnet.fp16")!!.use { it.readBytes() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(weights)
        assertEquals("07925e7cb66cb1bf852ee7458c43e0ee3c51b5d04b42598006ed57530f95e07c",
            java.util.HexFormat.of().formatHex(digest))
        val a = beat("120", .5)
        val b = beat("125", .48)
        val quiet = beat("quiet", 0.0)
        val audio = Audio()
        player(audio).use { d ->
            d.configure(MixOptions(bars = 4, earlyBars = 0, fixedDuration = 3))
            d.autoMix(true)
            for ((second, plan) in listOf(b to MixKind.Smart, quiet to MixKind.Fallback)) {
                audio.step.set(120)
                d.play(listOf(a, second))
                waitFor("BeatNet ${plan.name}", 20) { d.state.value.mixStatus.startsWith(plan.label) }
                if (plan == MixKind.Smart) {
                    assertTrue(d.state.value.mixStatus, d.state.value.mixStatus.contains("1.042× / 0.960×"))
                }
                audio.step.set(4 * QUANTUM)
                waitFor("overlap", 12) { d.state.value.mixPercent != null }
                waitFor("audible identity", 12) { d.state.value.song == second && d.state.value.mixPercent != null }
                waitFor("complete", 12) { !d.state.value.playing }
                assertNull(d.state.value.error)
                assertEquals(second, d.state.value.song)
            }
        }
    }

    @Test fun actualDecodeOverridesClaimAndStopsPreviewMix() {
        val a = tone("a", 3000)
        val b = tone("b", 3000)
        val audio = Audio()
        val source = Resolver { s, _, _ ->
            Stream(s.path!!, quality = "standard", format = "fake.codec", provider = "source", preview = true)
        }
        player(audio, source).use { d ->
            d.configure(MixOptions(method = MixMethod.Crossfade))
            d.autoMix(true)
            d.play(listOf(a, b))
            audio.step.set(QUANTUM)
            waitFor { d.state.value.format.startsWith("PCM") }
            assertEquals("PCM · 16bit · 48kHz · 768kb/s", d.state.value.format)
            assertEquals("standard", d.state.value.resolvedQuality)
            assertEquals("source", d.state.value.resolvedProvider)
            waitFor { !d.state.value.playing }
            assertEquals(6L * RATE, audio.accepted.get())
        }
    }

    @Test fun inputParserIgnoresMetadataAndTranscodedOutput() {
        val parsed = mutableListOf<InputFormat>()
        val description = listOf(
            "Input #0, mov,mp4,m4a, from 'sensitive':",
            "    auth-secret: ignored",
            "  Duration: 00:03:20.51, bitrate: 467 kb/s",
            "  Stream #0:0[0x1](und): Audio: aac (LC), 44100 Hz, stereo, fltp, 256 kb/s (default)",
            "Output #0, f32le, to 'pipe:1':",
            "  Stream #0:0: Audio: pcm_f32le, 48000 Hz, stereo, flt, 3072 kb/s",
        ).joinToString("\r\n")
        inspectInput(description.byteInputStream(), parsed::add)
        assertEquals(InputFormat("aac", 44100, "stereo", null, 256, false, 200510), parsed.single())
    }
}
