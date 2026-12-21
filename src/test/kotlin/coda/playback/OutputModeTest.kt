// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import coda.system.BackgroundRecovery
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import org.junit.Assert.*
import org.junit.Test

class OutputModeTest {
    private val dir = createTempDirectory("coda-output").toFile()
    private val bin = System.getenv("CODA_TEST_WINDOWS_HOME")?.let { File(it, "bin") } ?: dir
    private val local = Resolver { song, _, _ -> Stream(checkNotNull(song.path), provider = "local") }

    @org.junit.After fun clean() { dir.deleteRecursively() }

    @Test fun equallyNamedOutputsKeepTheirNumbersWhenWindowsChangesTheDefaultOrListOrder() {
        val a = outputDevices(arrayOf("usb-b", "usb-b", "USB-DAC", "jack", "耳机", "usb-a", "USB-DAC"))
        assertEquals(listOf(
            Endpoint("usb-b", "2 · USB-DAC", true), Endpoint("jack", "耳机", false), Endpoint("usb-a", "1 · USB-DAC", false),
        ), a)
        val b = outputDevices(arrayOf("usb-a", "usb-a", "USB-DAC", "usb-b", "USB-DAC", "jack", "耳机"))
        assertEquals(a.associate { it.id to it.name }, b.associate { it.id to it.name })
        assertEquals("usb-a", b.single { it.system }.id)
        assertEquals(listOf(Endpoint("usb-b", "USB-DAC", false)), outputDevices(arrayOf(null, "usb-b", "USB-DAC")))
    }

    @Test fun outputPickerKeepsCustomNamesAndDoesNotExposeRawIdsOrDuplicateKeys() {
        val devices = outputDevices(arrayOf(
            "a", "a", " DAC ", null, null, "c", "1 · DAC", "b", "dac", "a", "stale",
            "raw-id-2", "raw-id-2", "raw-id-1", null, "raw-id-3", " ", "", "bad", "incomplete",
        ))
        assertEquals(listOf("2 · DAC", "1 · DAC", "3 · dac", "2 · 音频设备", "1 · 音频设备", "3 · 音频设备"),
            devices.map { it.name })
        assertEquals("a", devices.single { it.system }.id)
        assertTrue(outputDevices(emptyArray()).isEmpty())
        assertTrue(outputDevices(arrayOf(null)).isEmpty())
    }

    private fun await(label: String, test: () -> Boolean) {
        val limit = System.nanoTime() + 9_000_000_000L
        while (!test()) {
            if (System.nanoTime() >= limit) fail("Timed out $label")
            Thread.sleep(5)
        }
    }

    private fun wav(id: String, rate: Int, bits: Int, channels: Int = 2, floating: Boolean = false, ms: Int = 231): Song {
        val stride = channels * bits / 8
        val frames = rate * ms / 1000
        val data = ByteBuffer.allocate(frames * stride + 44).order(LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(data.capacity() - 8).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(if (floating) 3 else 1).putShort(channels.toShort()).putInt(rate).putInt(rate * stride)
            .putShort(stride.toShort()).putShort(bits.toShort()).put("data".toByteArray()).putInt(frames * stride)
        val samples = intArrayOf(Int.MIN_VALUE,Int.MAX_VALUE,0,-1,1,23456789,-1,0x20800100)
        val floats = floatArrayOf(-1f,1f,-0f,0f,.02f,-.3f,.33333334f)
        repeat(frames * channels) { i ->
            if (floating) data.putFloat(floats[i % floats.size])
            else {
                val x = if (i < samples.size) samples[i] else i * 192930329
                for (j in 0 until bits / 8) data.put((x ushr (32 - bits + 8 * j)).toByte())
            }
        }
        val file = dir.resolve("$id.wav").apply { writeBytes(data.array()) }
        return Song("local", id, id, durationMs = ms.toLong(), path = file.absolutePath)
    }

    private fun Song.expected() = File(checkNotNull(path)).readBytes().copyOfRange(44,File(checkNotNull(path)).length().toInt())

    private class Sink(override val format: PcmFormat, val step: AtomicInteger,
                       override val activeEndpoint: String = "speakers") : ExclusiveOutput {
        override val capacity = format.rate * 12 / 100
        private var held = 0
        @Volatile var running = false
        @Volatile var closed = false
        @Volatile var unplugged = false
        val data = ByteArrayOutputStream()
        val dsp = mutableListOf<Float>()
        private val owner = Thread.currentThread()
        private fun checkOwner() { check(Thread.currentThread() === owner && !closed) }

        override fun pending(): Int {
            checkOwner()
            check(!unplugged)
            if (running) held = (held - step.get()).coerceAtLeast(0)
            return held
        }
        override fun write(pcm: FloatArray, frames: Int) {
            checkOwner()
            held += frames
            require(held <= capacity)
            for (i in 0 until frames * 2) dsp.add(pcm[i])
        }
        override fun writeDirect(bytes: ByteArray, frames: Int) {
            checkOwner()
            held += frames
            require(held <= capacity)
            data.write(bytes, 0, frames * format.stride)
        }
        override fun play(run: Boolean) {
            checkOwner()
            running = run
        }
        override fun close() {
            checkOwner()
            running = false
            closed = true
        }
    }

    private class Devices {
        val step = AtomicInteger(900)
        val sinks = CopyOnWriteArrayList<Sink>()
        val shared = AtomicInteger()
        val endpoint = CopyOnWriteArrayList<String?>()
        val modes = CopyOnWriteArrayList<OutputMode>()
        @Volatile var defaultEndpoint = "speakers"
        fun shared(): Output {
            shared.incrementAndGet()
            return Sink(PcmFormat.mixer, step).also { sinks += it }
        }
        fun open(id: String?, mode: OutputMode, format: PcmFormat): Sink {
            check(sinks.all { it.closed })
            modes += mode
            endpoint += id
            return Sink(format, step, id ?: defaultEndpoint).also { sinks += it }
        }
    }

    private fun player(d: Devices, resolver: Resolver = local) = DesktopPlayer(dir,bin,resolver,d::shared,d::open)

    @Test fun readsOriginalRateAndExactSamplesAcrossTrackChanges() {
        val d = Devices()
        val tracks = listOf(
            wav("m",44100,16,1), wav("a",48000,16), wav("b",96000,24),
            wav("c",192000,32), wav("f",88200,32,floating = true),
        )
        player(d).use { p ->
            assertEquals(AudioRoute(),p.audioRoute.value)
            p.volume(.19f)
            p.normalize(true)
            p.autoMix(true)
            p.chooseEndpoint("DAC")
            p.chooseOutputMode(OutputMode.Direct)
            p.play(tracks)
            p.volume(.77f)
            p.normalize(false)
            p.autoMix(false)
            await("natural drain") { p.state.value.song != null && !p.state.value.playing }
            assertNull(p.state.value.error)
            assertEquals(tracks.last(), p.state.value.song)
            assertEquals(.19f,p.state.value.volume)
            assertTrue(p.state.value.autoMix && p.state.value.normalized)
            assertEquals(AudioRoute(OutputMode.Direct),p.audioRoute.value)
            assertEquals(0,d.shared.get())
            assertEquals(listOf(44100,48000,96000,192000,88200),d.sinks.map { it.format.rate })
            assertEquals(listOf(1,2,2,2,2),d.sinks.map { it.format.channels })
            assertEquals(List(5) { "DAC" },d.endpoint)
            assertEquals(List(5) { OutputMode.Direct },d.modes)
            tracks.zip(d.sinks).forEach { (track, sink) ->
                assertTrue(sink.closed && sink.dsp.isEmpty())
                assertArrayEquals(track.title,track.expected(),sink.data.toByteArray())
            }
        }
        player(d).use { p ->
            assertEquals(OutputMode.Direct,p.audioRoute.value.mode)
            assertEquals("DAC",p.endpoint.value)
            assertFalse(p.state.value.playing)
            p.chooseOutputMode(OutputMode.Standard)
            await("standard mode") { p.audioRoute.value.mode == OutputMode.Standard }
            assertTrue(p.state.value.autoMix && p.state.value.normalized)
            assertEquals(.19f,p.state.value.volume)
        }
    }

    @Test fun losslessPaddingHonorsTheDeviceContainerAndClock() {
        val song = wav("24",44100,24,ms = 1700)
        val d = Devices()
        d.step.set(0)
        DesktopPlayer(dir,bin,local,d::shared) { id,mode,format ->
            d.open(id,mode,if (mode == OutputMode.Direct) format.copy(encoding = PcmEncoding.Pcm24In32) else format)
        }.use { p ->
            p.chooseOutputMode(OutputMode.Direct)
            p.play(listOf(song))
            val expectedBytes = 44100 * 60 / 1000 * 8
            await("initial padding") {
                d.sinks.firstOrNull()?.let { it.running && it.data.size() >= expectedBytes } == true
            }
            val sink = d.sinks.first()
            assertEquals(0L,p.state.value.positionMs)
            assertTrue(p.state.value.loading)
            assertEquals("44.1 kHz · PCM 24/32 bit · 2 声道",p.audioRoute.value.deviceFormat)
            val data = sink.data.toByteArray()
            val original = song.expected()
            assertEquals(expectedBytes, data.size)
            for (sample in 0 until data.size / 4) {
                assertEquals(0,data[sample * 4].toInt())
                for (i in 0..2) assertEquals(original[sample * 3 + i],data[sample * 4 + i + 1])
            }
            d.step.set(441)
            await("clock") { p.state.value.positionMs >= 120 }
            d.step.set(0)
            p.pause()
            await("released on pause") { sink.closed && !p.state.value.playing }
            val position = p.state.value.positionMs
            assertEquals(0L, position % 10)
            assertNull(p.audioRoute.value.deviceFormat)
            p.seek(735)
            p.resume()
            await("seek") { d.sinks.size == 2 && d.sinks[1].running }
            assertEquals(735L,p.state.value.positionMs)
            p.chooseOutputMode(OutputMode.Exclusive)
            await("new device") { d.sinks.size == 3 && d.sinks[2].running }
            assertTrue(d.sinks[1].closed)
            assertEquals(PcmFormat.mixer,d.sinks[2].format)
            assertTrue(d.sinks[2].dsp.isNotEmpty())
            assertEquals(0,d.sinks[2].data.size())
            p.chooseOutputMode(OutputMode.Standard)
            await("shared") { d.shared.get() == 1 && d.sinks.last().running }
            assertTrue(d.sinks[2].closed)
        }
        assertTrue(d.sinks.all { it.closed })
    }

    @Test fun flacAndWaveWithMatchingFormatJoinWithoutPaddingOrOverlap() {
        val first = wav("lossless",96000,24,ms = 493)
        val next = wav("raw",96000,24,ms = 357)
        val encoded = dir.resolve("无损 24.flac")
        val exe = bin.resolve(if (windows) "ffmpeg.exe" else "ffmpeg").let { if (it.isFile) it.path else "ffmpeg" }
        val convert = ProcessBuilder(exe,"-nostdin","-v","error","-i",first.path!!,
            "-c:a","flac","-sample_fmt","s32",encoded.absolutePath).inheritIO().start()
        assertEquals(0,convert.waitFor())
        val d = Devices()
        d.step.set(0)
        player(d).use { p ->
            p.autoMix(true)
            p.chooseOutputMode(OutputMode.Direct)
            p.play(listOf(first.copy(path = encoded.absolutePath),next))
            await("decoded successor") { p.standbyReady && d.sinks.firstOrNull()?.running == true }
            d.step.set(960)
            await("both tracks drained") { !p.state.value.playing }
            assertNull(p.state.value.error)
            assertEquals(next,p.state.value.song)
            assertEquals(0,d.shared.get())
            val sink = d.sinks.single()
            assertEquals(PcmFormat(96000,2,3,PcmEncoding.Pcm24),sink.format)
            assertTrue(sink.closed && sink.dsp.isEmpty())
            assertArrayEquals(first.expected() + next.expected(),sink.data.toByteArray())
        }
    }

    @Test fun exclusiveSourceSwitchCanRollBackCancelOrAcceptWithoutOwningTwoDevices() {
        val song = wav("primary",44100,16,ms = 1500)
        val replacement = wav("alternate",96000,24,ms = 1500)
        val resolver = Resolver { track, selection, _ ->
            when (selection.provider) {
                "invalid" -> error("rejected")
                "waiting" -> kotlinx.coroutines.awaitCancellation()
                "hi" -> Stream(replacement.path!!, provider = "hi")
                else -> Stream(track.path!!, provider = "local")
            }
        }
        for (mode in listOf(OutputMode.Direct,OutputMode.Exclusive)) {
            val d = Devices()
            d.step.set(0)
            player(d,resolver).use { p ->
                p.chooseOutputMode(mode)
                p.play(listOf(song))
                await("initial sink") { d.sinks.firstOrNull()?.running == true }
                p.seek(300)
                await("seek") { d.sinks.size == 2 && d.sinks.last().running }
                val id = checkNotNull(p.state.value.currentId)
                p.switchFor(id,Selection(provider = "invalid"))
                await("rolled back") { d.sinks.size == 3 && d.sinks.last().running && p.state.value.error != null }
                assertEquals(Selection(),p.state.value.selection)
                assertEquals(300L,p.state.value.positionMs)
                p.switchFor(id,Selection(provider = "waiting"))
                await("released before waiting") { p.state.value.switching && d.sinks.last().closed }
                p.cancelSwitch(id)
                await("cancelled") { d.sinks.size == 4 && d.sinks.last().running }
                assertEquals(Selection(),p.state.value.selection)
                assertEquals(300L,p.state.value.positionMs)
                val selected = Selection(provider = "hi")
                p.switchFor(id,selected)
                await("accepted") { d.sinks.size == 5 && d.sinks.last().running }
                assertEquals(selected,p.state.value.selection)
                assertEquals(300L,p.state.value.positionMs)
                assertNull(p.state.value.error)
                assertEquals(if (mode == OutputMode.Direct) 96000 else 48000,d.sinks.last().format.rate)
                assertEquals(0,d.shared.get())
            }
            assertTrue(d.sinks.all { it.closed })
        }
    }

    @Test fun refusesResamplingTruncationDownmixAndBusyDevicesWithoutSharedFallback() {
        val one = wav("high",96000,24)
        val two = wav("low",44100,16)
        for (fault in 0..4) {
            val d = Devices()
            DesktopPlayer(dir,bin,local,d::shared) { id,mode,format ->
                val actual = when (fault) {
                    0 -> format.copy(rate = 48000)
                    1 -> format.copy(encoding = PcmEncoding.Pcm16)
                    2 -> format.copy(channels = 1,mask = 4)
                    3 -> format.copy(encoding = PcmEncoding.Float32)
                    else -> throw UnsupportedAudio("音频设备正被占用")
                }
                d.open(id,mode,actual)
            }.use { p ->
                p.chooseOutputMode(OutputMode.Direct)
                p.play(listOf(one, two))
                await("refusal $fault") { p.state.value.error != null }
                assertFalse(p.state.value.playing)
                assertEquals(one,p.state.value.song)
                assertEquals(AudioRoute(OutputMode.Direct),p.audioRoute.value)
                assertEquals(0,d.shared.get())
                assertTrue(d.sinks.all { it.closed && it.data.size() == 0 && it.dsp.isEmpty() })
                assertTrue(p.state.value.error!!.contains(if (fault == 4) "占用" else "格式"))
            }
        }
    }

    @Test fun failedModeChangesAreNotUnderrunsAndCannotShortenAnExistingHold() {
        val song = wav("reopen", 48000, 16, ms = 2000)
        for (target in OutputMode.entries) {
            val devices = Devices()
            devices.step.set(240)
            var blocked = true
            fun checkDevice(mode: OutputMode) {
                if (mode == target && blocked) {
                    blocked = false
                    throw UnsupportedAudio("音频设备正被占用")
                }
            }
            val player = DesktopPlayer(dir, bin, local, {
                checkDevice(OutputMode.Standard)
                devices.shared()
            }) { id, mode, format ->
                checkDevice(mode)
                devices.open(id, mode, format)
            }
            player.use { p ->
                val recovery = BackgroundRecovery()
                p.backgroundRecovery = recovery
                p.outputBuffer = OutputBuffer.Background
                p.chooseOutputMode(if (target == OutputMode.Standard) OutputMode.Exclusive else OutputMode.Standard)
                p.play(listOf(song))
                await("initial device") { p.outputAdvancingSince != null }
                p.chooseOutputMode(target)
                await("busy $target") { p.state.value.error != null }
                assertEquals(0L, p.outputWarnings)
                assertNull(p.outputAdvancingSince)
                assertTrue(recovery.allowed)

                recovery.warn(empty = false)
                val start = System.nanoTime()
                for (i in 0..12) recovery.sample(start + i * 1_000_000_000L, p.state.value, p.outputAdvancingSince, false)
                assertFalse(recovery.allowed)
                p.resume()
                await("reopen $target") { p.outputAdvancingSince != null && !p.state.value.loading }
                val since = checkNotNull(p.outputAdvancingSince)
                for (i in 13..43) recovery.sample(start + i * 1_000_000_000L, p.state.value, since, false)
                assertTrue(recovery.allowed)
                assertEquals(target, p.audioRoute.value.mode)
            }
        }
    }

    @Test fun directOutputNeverSendsFullVolumeToAnotherDeviceOnDisconnect() {
        val d = Devices()
        d.step.set(0)
        val song = wav("unplug",44100,16,ms = 1500)
        player(d).use { p ->
            p.chooseOutputMode(OutputMode.Direct)
            p.play(listOf(song))
            await("playing") { d.sinks.firstOrNull()?.running == true }
            d.sinks.first().unplugged = true
            await("interruption") { d.sinks.first().closed && !p.state.value.playing }
            assertTrue(p.state.value.error.orEmpty().contains("音量"))
            assertEquals(1,d.sinks.size)
            assertEquals(0,d.shared.get())
            p.resume()
            await("manual resume") { d.sinks.size == 2 && d.sinks.last().running }
            p.chooseEndpoint("headphones")
            await("new endpoint") { p.endpoint.value == "headphones" && !p.state.value.playing }
            assertTrue(d.sinks.last().closed)
            assertEquals(2,d.sinks.size)
            p.resume()
            await("headphones") { d.sinks.size == 3 && d.sinks.last().running }
            assertEquals("headphones",d.endpoint.last())
            assertNull(p.state.value.error)
        }
    }

    @Test fun directReopenRequiresTheSameDefaultBeforeSubmittingAnySamples() {
        val d = Devices()
        d.step.set(0)
        val first = wav("dac",44100,16,ms = 550)
        val second = wav("headphones",96000,24,ms = 700)
        player(d).use { p ->
            p.chooseOutputMode(OutputMode.Direct)
            p.play(listOf(first,second))
            await("original default") { d.sinks.firstOrNull()?.running == true }
            d.defaultEndpoint = "headphones"
            d.step.set(480)
            await("new rate on different default") { d.sinks.size == 2 && !p.state.value.playing }
            assertTrue(d.sinks.last().closed)
            assertEquals(0,d.sinks.last().data.size())
            assertTrue(p.state.value.error.orEmpty().contains("音量"))
            assertEquals(second,p.state.value.song)
            assertNull(p.endpoint.value)
            assertEquals(0,d.shared.get())
            d.step.set(0)
            p.resume()
            await("manually confirmed new default") { d.sinks.size == 3 && d.sinks.last().running }
            p.deviceChanged()
            await("power resume notification") { d.sinks.last().closed && !p.state.value.playing }
            assertEquals(3,d.sinks.size)
            assertTrue(p.state.value.error.orEmpty().contains("音量"))
        }
    }

    @Test fun dspModeUsesExactlyTheSharedProcessingPipeline() {
        val tone = wav("processed",44100,16)
        val d = Devices()
        player(d).use { p ->
            p.volume(.23f)
            p.play(listOf(tone))
            await("shared drained") { d.sinks.firstOrNull()?.closed == true }
            p.chooseOutputMode(OutputMode.Exclusive)
            p.play(listOf(tone))
            await("exclusive drained") { d.sinks.size == 2 && d.sinks[1].closed }
            assertNull(p.state.value.error)
            assertEquals(1,d.shared.get())
            val a = d.sinks.first().dsp
            val b = d.sinks.last().dsp
            assertTrue(a.isNotEmpty())
            assertEquals(a,b)
            assertEquals(PcmFormat.mixer,d.sinks.last().format)
        }
    }

    @Test fun missingAndFutureModeNamesDoNotInvalidateExistingQueues() {
        val file = PlaybackFile(dir)
        val song = wav("header",44100,16)
        val saved = Saved(Playback(queue = listOf(QueueItem(song,"1")), currentId = "1"),mode = OutputMode.Direct)
        file.save(saved)
        val path = dir.resolve("playback.json")
        val obj = org.json.JSONObject(path.readText())
        assertEquals(OutputMode.Direct, file.load().mode)
        obj.remove("outputMode")
        path.writeText(obj.toString())
        assertEquals(OutputMode.Standard, file.load().mode)
        path.writeText(obj.put("outputMode","unrecognized").toString())
        val restored = file.load()
        assertEquals(OutputMode.Standard, restored.mode)
        assertEquals(song,restored.player.song)
    }
}
