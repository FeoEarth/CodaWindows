// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import coda.transfer.matchedRecording
import coda.ui.qualityName
import coda.ui.measurements
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class QualityPickerTest {
    private val song = Song("a","1","离岸","甲 / 乙","海",120000)

    @Test fun losslessResolutionUsesSampleRateOrBitDepth() {
        assertEquals("hires", measuredQuality("flac",24,44100,740,""))
        assertEquals("hires", measuredQuality("alac",16,96000,1100,"hires"))
        assertEquals("hires", measuredQuality("pcm_s32le",32,48000,null,""))
        assertEquals("lossless", measuredQuality("flac",16,48000,321,"hires"))
    }

    @Test fun desktopLossyThresholdsUseTheInputBitrateAndKeepUnknownsOutOfBest() {
        for ((kbps, tier) in listOf(128 to "standard",129 to "higher",160 to "higher",192 to "higher",
                193 to "exhigh",256 to "exhigh",320 to "exhigh")) {
            assertEquals(tier, measuredQuality("mp3",null,44100,kbps,"lossless"), "at $kbps kb/s")
        }
        assertEquals("", measuredQuality("opus",null,48000,null,"lossless"))
        assertNull(bestQuality(listOf(QualityOption(QualityGroup.Local, "本地", Selection(),
            verified = QualityFacts("", "OPUS", 120_000)))))
    }

    @Test fun qualityNamesMatchThePlaybackPreferences() {
        assertEquals("全景声",qualityName("atmos"))
        assertEquals("高清臻音",qualityName("jyeffect"))
    }

    @Test fun measuredDowngradeRequiresTwoKnownTiersAndKeepsMeasurementsSeparate() {
        val reported = QualityOption(QualityGroup.Original,"平台",Selection("hires","a"))
        val facts = QualityFacts("exhigh","MP3 · 256kb/s",120000, 524288L, 456L)
        assertTrue(reported.copy(verified = facts).downgraded)
        assertFalse(reported.copy(verified = facts.copy(quality = "")).downgraded)
        assertFalse(reported.copy(verified = facts.copy(quality = "flac24bit")).downgraded)
        assertFalse(reported.copy(selection = Selection(),verified = facts).downgraded)
        assertEquals("512 KiB · 验证用时 456 ms", facts.measurements())
        assertEquals("", facts.copy(sizeBytes = null, verificationMs = null).measurements())
    }
    @Test fun recordingRequiresOneWinnerAndRejectsPrivateOrAlternateVersions() {
        val hit = song.copy(sourceId = "b",id = "2")
        val live = hit.copy(id = "3",title = "离岸 (Live)")
        assertEquals(hit,matchedRecording(song,listOf(live,hit)))
        assertNull(matchedRecording(song,listOf(hit,hit.copy(id = "4"))))
        assertNull(matchedRecording(song.copy(kind = "cloud"),listOf(hit)))
        assertNull(matchedRecording(song,listOf(live)))
    }

    @Test fun bestUsesActualQualityAndRejectsUnverifiedOrRestrictedClaims() {
        val declared = QualityOption(QualityGroup.Original,"平台",Selection("jymaster","a"))
        val local = QualityOption(QualityGroup.Local,"本地",Selection(provider = "local"),
            verified = QualityFacts("lossless","FLAC",120000))
        assertNull(bestQuality(listOf(declared,local.copy(issue = "不可用"))))
        assertEquals(local,bestQuality(listOf(declared.copy(verified = local.verified),local)))
        val better = declared.copy(verified = QualityFacts("hires","FLAC",120000))
        assertEquals(better,bestQuality(listOf(local,better)))
        assertEquals("标准",qualityName("128k"))
        assertEquals("极高",qualityName("exhigh"))
        assertEquals("母带",qualityName("jymaster"))
        assertEquals("standard",InputFormat("mp3",44100,"stereo",null,128,false,120000).quality("jymaster"))
    }

    @Test fun fullProviderOrderWithoutSpeculativeScriptSpend(): Unit = runBlocking {
        val ids = (1..9).map { "source$it" }
        val scripts = ids.drop(4).toSet()
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val result = coda.online.orderedAudio(ids,scripts,1200,3,1000) { id ->
            calls.add(id)
            if (id != ids[7]) error("unavailable")
            Stream("opaque",quality = "lossless",provider = id)
        }
        assertEquals(ids[7],result.choice?.first)
        assertEquals(ids.take(8),calls.toList())
        calls.clear()
        coda.online.orderedAudio(ids,scripts,1200,3,1000) { id ->
            calls.add(id)
            Stream("opaque",quality = "lossless",provider = id)
        }
        assertEquals(ids.take(1),calls.toList())
        val custom = listOf("slow","low","flac","unused")
        calls.clear()
        val lossless = coda.online.orderedAudio(custom,custom.toSet(),1200,3,1000,80) { id ->
            calls.add(id)
            if (id == "slow") awaitCancellation()
            Stream("opaque",quality = if (id == "low") "standard" else "lossless",provider = id)
        }
        assertEquals("flac",lossless.choice?.first)
        assertEquals(custom.take(3),calls.toList())
    }

    @Test fun cancelKeepsPausedPositionAndOldSlotCannotSwitchDuplicate(): Unit = runBlocking {
        val dir = createTempDirectory("coda-switch").toFile()
        try {
            val wav = dir.resolve("track.wav")
            val size = 96000 * 4
            wav.writeBytes(ByteBuffer.allocate(44+size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()).putInt(36+size).put("WAVEfmt ".toByteArray()).putInt(16)
                putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
                put("data".toByteArray()).putInt(size)
            }.array())
            val started = CompletableDeferred<Unit>()
            val resolver = Resolver { _,choice,_ ->
                if (choice.provider == "slow") {
                    started.complete(Unit)
                    awaitCancellation()
                }
                Stream(wav.absolutePath,provider = choice.provider)
            }
            val bin = System.getenv("CODA_TEST_WINDOWS_HOME")?.let { File(it, "bin") }
                ?: File("/usr/bin").takeIf { File(it, "ffmpeg").canExecute() }
                ?: dir
            DesktopPlayer(dir, bin, resolver) { SilentOutput() }.use { player ->
                val a = QueueItem(song)
                val b = QueueItem(song)
                withTimeout(12000) {
                    player.restore(Playback(listOf(a,b),a.id,positionMs = 1200))
                    player.state.first { it.currentId == a.id }
                    player.switchFor(a.id,Selection(provider = "slow"))
                    started.await()
                    player.state.first { it.switching }
                    player.cancelSwitch(a.id)
                    val cancelled = player.state.first { !it.switching }
                    assertFalse(cancelled.playing)
                    assertEquals(1200L,cancelled.positionMs)
                    assertEquals(Selection(),cancelled.selection)
                    player.restore(Playback(listOf(a,b),b.id,positionMs = 2300))
                    player.switchFor(a.id,Selection(provider = "stale"))
                    player.volume(.42f)
                    val after = player.state.first { it.volume == .42f }
                    assertEquals(Selection(),after.selection)
                    assertFalse(after.switching)
                    player.switchFor(b.id,Selection(provider = "chosen"))
                    val ready = player.state.first { it.resolvedProvider == "chosen" }
                    assertFalse(ready.playing)
                    assertEquals(2300L,ready.positionMs)
                    assertTrue(ready.format.startsWith("PCM"))
                }
            }
        } finally { dir.deleteRecursively() }
    }

    private class SilentOutput : Output {
        override val capacity = 1920
        override fun pending() = 0
        override fun write(pcm: FloatArray, frames: Int) {}
        override fun play(run: Boolean) {}
        override fun close() {}
    }
}
