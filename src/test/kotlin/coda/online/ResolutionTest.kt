// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.*
import coda.library.publicRecording
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.test.*
import java.util.concurrent.atomic.AtomicInteger

class ResolutionTest {
    @Test fun delayedFirstAnswerHasItsOwnComparisonWindow() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val b = racePlaybackBest<String,Int>(listOf("low","high"), 400L, 4000L,
            comparator = reverseOrder(), acceptable = { it == 10 }, settleBestAvailableAtWindow = true) {
            if (it == "low") { delay(550); first.complete(Unit); 1 } else { first.await(); delay(40); 9 }
        }
        assertEquals(9,b.choice?.second)
        val missing = racePlayback<String,Int>(listOf("lost"), 100L, 120L) { awaitCancellation() }
        assertNull(missing.choice)
        assertEquals("查找超时",missing.failures["lost"])
    }

    @Test fun sharedLookupSurvivesCancellationAndIsPromoted() = runBlocking {
        PlaybackResolutionScheduler<String,String>(25).use { requests ->
            val count = AtomicInteger()
            val locked = CompletableDeferred<Unit>()
            val blocked = async { requests.resolve("busy", true) { locked.complete(Unit); awaitCancellation() } }
            locked.await()
            val prefetch = async(start = CoroutineStart.UNDISPATCHED) { requests.resolve("next",true) {
                count.incrementAndGet(); delay(100); "correct"
            } }
            val playback = async(start = CoroutineStart.UNDISPATCHED) {
                requests.resolve("next",false) { error("duplicated lookup") }
            }
            prefetch.cancelAndJoin()
            assertEquals("correct",withTimeout(1800) { playback.await() })
            assertEquals(1,count.get())
            requests.invalidate { it == "busy" }
            blocked.join()
            assertTrue(blocked.isCancelled)
        }
    }

    @Test fun cancelledScriptStopsWithoutWaitingForTheReuseWindow() = runBlocking {
        PlaybackResolutionScheduler<String,Unit>(60_000).use { requests ->
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val job = launch {
                requests.resolve("script",false,keepAlive = false) {
                    started.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }
            }
            started.await()
            job.cancelAndJoin()
            withTimeout(1000) { stopped.await() }
        }
    }

    @Test fun cloudIdentityAndPublicationRightsNeverFollowThePlaybackLease() {
        val cloud = JSONObject("""{"cloudId":"file","song":{"id":"1","title":"t","data":{"shareUrl":"https://example.org/share"}}}""")
            .song("example","user")
        assertEquals("cloud",cloud.kind)
        assertFalse(cloud.publicRecording())
        assertNull(SongLinks.forTrack(cloud))
        assertNull(SongLinks.publicUrl("https://media.example.org/stream/audio?token=secret"))
        assertEquals("https://music.example.org/track/1",SongLinks.publicUrl("https://music.example.org/track/1"))
        assertEquals(DownloadRights.Device,pluginDownloadRights(null,JSONObject()))
        val protected = JSONObject().put("encryption",JSONObject().put("scheme","qmc")).put("export",true)
        assertEquals(DownloadRights.Denied,pluginDownloadRights(null,protected))
    }

    @Test fun transportFailuresAreDistinctFromAccountAndHttpResponses() {
        assertTrue(java.net.SocketTimeoutException().transientLookupFailure())
        assertTrue(coda.plugins.PluginFailure("network", "ignored").transientLookupFailure())
        for (error in listOf(CancellationException(), coda.plugins.PluginFailure("permission-denied", "ignored"),
            coda.plugins.PluginFailure("network", "ignored", responseStatus = 403), java.io.IOException())) {
            assertFalse(error.transientLookupFailure())
        }
    }

    @Test fun historyIsCatalogScopedBoundedAndForgetsLateResults() {
        var now = 0L
        val history = SourceHistory({ now }, 2)
        val round = history.begin("album")
        val ids = listOf("one", "two", "three")
        for (code in listOf("auth-required", "no-stream", "permission-denied")) {
            round.failure("one", coda.plugins.PluginFailure(code, "ignored"))
        }
        round.failure("one", CancellationException())
        assertTrue(round.scores(ids).isEmpty())
        round.failure("one", java.net.SocketTimeoutException())
        round.failure("one", java.net.UnknownHostException())
        val bad = round.scores(ids).getValue("one")
        assertEquals(2, bad.failures)
        assertTrue(bad.reliability < .5)
        round.success("one", 100)
        round.success("one", 200)
        val recovered = round.scores(ids).getValue("one")
        assertEquals(0, recovered.failures)
        assertTrue(recovered.reliability > bad.reliability)
        assertEquals(125L, recovered.latencyMs)
        assertTrue(history.begin("other").scores(ids).isEmpty())
        round.success("two", 5)
        round.success("three", 7)
        assertEquals(setOf("two", "three"), round.scores(ids).keys)
        now += 600_000
        assertTrue(round.scores(ids).isEmpty())
        history.clear()
        round.success("one", 1)
        assertTrue(history.begin("album").scores(ids).isEmpty())
    }

    @Test fun aPreviewDoesNotCutOffDiscoveryOfFullAudio() = runBlocking {
        val result = orderedAudio(listOf("preview", "full"), emptySet(), 10, qualityRank("standard")) {
            if (it == "full") delay(80)
            Stream("opaque", quality = "standard", preview = it == "preview")
        }
        assertEquals("full", result.choice?.first)
    }

    @Test fun lastSourceCanFinishVerificationAfterThePerCandidateTimeSlice() = runBlocking {
        val calls = mutableListOf<String>()
        val result = orderedAudio(listOf("offline","only"),setOf("only"),50,0,candidateMs = 80) { id ->
            calls += id
            if (id == "offline") error("no audio")
            delay(180)
            Stream("opaque",quality = "standard")
        }
        assertEquals(listOf("offline","only"),calls)
        assertEquals("only",result.choice?.first)
    }

    @Test fun aSlowScriptCanFinishWithThirteenOtherScriptsQueued() = runBlocking {
        val ids = List(14) { "lx:$it" }
        val calls = mutableListOf<String>()
        val result = orderedAudio(ids,ids.toSet(),20,qualityRank("standard"),candidateMs = 100) { id ->
            calls += id
            delay(170)
            Stream("opaque",quality = "standard")
        }
        assertEquals(ids.first(),result.choice?.first)
        assertEquals(ids.take(1),calls)
        assertTrue(result.causes.isEmpty())
    }

    @Test fun fastMissesYieldToEveryScriptAndCannotHideATimeout() = runBlocking {
        val ids = List(14) { "lx:$it" }
        val calls = mutableListOf<String>()
        val timeout = java.net.SocketTimeoutException()
        val result = orderedAudio(ids,ids.toSet(),20,0) { id ->
            calls += id
            if (id == ids[6]) throw timeout
            throw coda.plugins.PluginFailure("no-stream","unavailable")
        }
        assertNull(result.choice)
        assertSame(timeout,result.failure(ids.first()))
        assertSame(timeout,result.failure(ids.first(),coda.plugins.PluginFailure("no-stream","retry")))
        assertEquals(ids,calls)
    }

    @Test fun emptyPrimaryCannotHideAnIdentifiedFallbackPermissionFailure() = runBlocking {
        val ids = listOf("original","lx:source")
        val miss = coda.plugins.PluginFailure("no-stream","nothing")
        val denied = coda.plugins.PluginFailure("signer-account","ignored").atProvider("qishui")
        val result = orderedAudio(ids,setOf(ids.last()),20,0) { id ->
            throw if (id == ids.first()) miss else denied
        }
        assertSame(denied,result.failure(ids.first()))
        assertSame(denied,result.failure(ids.first(),miss))
        val network = java.net.UnknownHostException()
        assertSame(network,result.failure(ids.first(),network))
        assertTrue(result.copy(deadlineReached = true).failure(ids.first()) is java.net.SocketTimeoutException)
        for (other in listOf(
            coda.plugins.PluginFailure("permission-denied","unattributed"),
            coda.plugins.PluginFailure("membership-required","ignored").atProvider("catalog"),
            coda.plugins.PluginFailure("script","permission-denied").atProvider("catalog"),
        )) {
            val ordinary = result.copy(causes = mapOf(ids.first() to miss,ids.last() to other))
            assertSame(miss,ordinary.failure(ids.first()))
        }
    }

    @Test fun staggeredLxCapsFourteenScriptsAtTwoAndCancelsTheLoser() = runBlocking {
        val ids = List(14) { "lx:$it" }
        val scripts = ids.toSet()
        val calls = mutableListOf<String>()
        val stopped = CompletableDeferred<Unit>()
        var running = 0
        var peak = 0
        val result = withTimeout(4000) {
            orderedAudio(ids,scripts,100,0,concurrentLx = scripts,lxStaggerMs = 30) { id ->
                calls += id
                peak = maxOf(peak,++running)
                try {
                    when (id) {
                        ids[0] -> awaitCancellation()
                        ids[1] -> { delay(100); error("unavailable") }
                        else -> Stream("opaque",quality = "standard")
                    }
                } finally {
                    running--
                    if (id == ids[0]) stopped.complete(Unit)
                }
            }
        }
        withTimeout(1000) { stopped.await() }
        assertEquals(2,peak)
        assertEquals(0,running)
        assertEquals(ids.take(3),calls)
        assertEquals(ids[2],result.choice?.first)
        assertEquals(setOf(ids[1]),result.causes.keys)
    }

    @Test fun staggerDoesNotDelayAFastMissOrSpendOnAnUnneededThirdScript() = runBlocking {
        val ids = listOf("lx:miss","lx:winner","lx:unused")
        val calls = mutableListOf<String>()
        val result = withTimeout(2000) {
            orderedAudio(ids,ids.toSet(),100,0,concurrentLx = ids.toSet(),lxStaggerMs = 10_000) { id ->
                calls += id
                if (id == ids.first()) error("unavailable")
                Stream("opaque",quality = "standard")
            }
        }
        assertEquals(ids[1],result.choice?.first)
        assertEquals(ids.take(2),calls)
        calls.clear()
        val early = orderedAudio(ids,ids.toSet(),100,0,concurrentLx = ids.toSet(),lxStaggerMs = 10_000) { id ->
            calls += id
            delay(50)
            Stream("opaque",quality = "standard")
        }
        assertEquals(ids.first(),early.choice?.first)
        assertEquals(ids.take(1),calls)
    }

    @Test fun aSecondLxFailureCannotOverlapAnIndependentBillableProviderWithTheFirst() = runBlocking {
        val ids = listOf("lx:slow","lx:empty","standalone")
        val second = CompletableDeferred<Unit>()
        var busy = true
        val result = withTimeout(3000) {
            orderedAudio(ids,ids.toSet(),100,0,concurrentLx = ids.take(2).toSet(),lxStaggerMs = 5) { id ->
                when (id) {
                    ids[0] -> { second.await(); delay(50); busy = false; error("unavailable") }
                    ids[1] -> { second.complete(Unit); error("unavailable") }
                    else -> { check(!busy); Stream("opaque",quality = "standard") }
                }
            }
        }
        assertEquals("standalone",result.choice?.first)
    }

    @Test fun anInFlightSourceCanFinishWhenAllOtherCandidatesHaveAlreadyFailed() = runBlocking {
        val result = orderedAudio(listOf("slow","empty"),emptySet(),50,0,fallbackMs = 1,candidateMs = 80) { id ->
            if (id == "empty") error("no audio")
            delay(180)
            Stream("opaque",quality = "standard")
        }
        assertEquals("slow",result.choice?.first)
    }

    @Test fun anOlderPlatformFinishingCannotStartTwoBillableSources() = runBlocking {
        val scriptStarted = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val max = AtomicInteger()
        val scripts = setOf("first", "second")
        val result = orderedAudio(listOf("catalog") + scripts, scripts, 100, 0, fallbackMs = 2) { id ->
            if (id == "catalog") {
                scriptStarted.await()
                error("unavailable")
            }
            max.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                if (id == "first") {
                    scriptStarted.complete(Unit)
                    delay(50)
                    error("failed")
                }
                Stream("opaque", quality = "standard")
            } finally { running.decrementAndGet() }
        }
        assertEquals("second", result.choice?.first)
        assertEquals(1, max.get())
    }

    @Test fun ordinaryFallbackNeedsADeclaredLowerTierAndExplicitUnavailability() {
        fun fallback(tier: String, code: String = "no-stream", status: Int? = null) =
            lowerPlaybackTier(tier, listOf("standard", "320k", "flac", "lossless", "sky", "jyeffect"),
                coda.plugins.PluginFailure(code, "ignored", responseStatus = status))
        assertEquals("320k", fallback("flac"))
        assertEquals("standard", fallback("320k", "unavailable", 200))
        for (tier in listOf("hires", "standard", "sky", "jyeffect")) assertNull(fallback(tier))
        for (code in listOf("permission-denied", "auth-required", "rate-limited", "network", "not-found"))
            assertNull(fallback("flac", code))
        for (status in listOf(401, 403, 429, 503)) assertNull(fallback("flac", status = status))
    }
}
