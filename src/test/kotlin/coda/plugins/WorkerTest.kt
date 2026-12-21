// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class WorkerTest {
    @Test fun pluginProcessLeavesRenderingAndQrLibrariesInTheDesktopProcess() {
        val names = WorkerPool.workerClasspath().split(java.io.File.pathSeparatorChar).map { java.io.File(it).name }
        assertTrue(names.any { it.startsWith("okhttp-jvm-") })
        assertTrue(names.any { it.startsWith("kotlin-stdlib-") })
        for (prefix in listOf("skiko-", "ui-skiko-", "material3-", "foundation-", "core-3.", "haze-")) {
            assertFalse(names.any { it.startsWith(prefix) }, prefix)
        }
    }

    private fun load(script: String): ByteArray {
        val setup = """{"device":{},"language":"en","sources":{},"locales":{}}""".toByteArray()
        val bytes = "module.exports.activate = function() { $script };".toByteArray()
        return ByteBuffer.allocate(4 + setup.size + bytes.size).putInt(setup.size).put(setup).put(bytes).array()
    }

    private fun LinkedBlockingQueue<Frame>.next(op: String): Frame {
        val frame = poll(4, TimeUnit.SECONDS) ?: fail("Missing $op")
        assertEquals(op, frame.op)
        return frame
    }

    @Test fun preparationCreatesOneEmptyWorkerAndTheFirstRealLinkClaimsIt() {
        WorkerPool().use { pool ->
            assertTrue(pool.prepare())
            assertFalse(pool.prepare())
            assertFalse(pool.retireUnused(keepPrepared = true))
            val frames = LinkedBlockingQueue<Frame>()
            pool.open { frames.add(it) }.use { link ->
                assertEquals(1, link.id)
                assertFalse(pool.retireUnused())
                link.send("load", load(""))
                link.acknowledge(frames.next("settle"), "{}".toByteArray())
            }
            assertTrue(pool.retireUnused(keepPrepared = true))
            assertTrue(pool.prepare())
            assertTrue(pool.retireUnused())
        }
    }

    @Test fun backgroundRetirementOnlyReapsAnEmptyWorkerAndAllowsReopening() {
        WorkerPool().use { pool ->
            val first = pool.open {}
            val second = pool.open {}
            first.close()
            assertFalse(pool.retireUnused())
            second.close()
            assertTrue(pool.retireUnused())
            assertFalse(pool.retireUnused())
            val frames = LinkedBlockingQueue<Frame>()
            pool.open { frames.add(it) }.use { fresh ->
                assertFalse(pool.retireUnused())
                fresh.send("load", load(""))
                fresh.acknowledge(frames.next("settle"), "{}".toByteArray())
            }
            assertTrue(pool.retireUnused())
        }
    }

    @Test fun closeReturnsQueuedBytesExactlyOnceWhileWaitingForHost() {
        val budget = Semaphore(1024)
        val frames = LinkedBlockingQueue<Frame>()
        val context = WorkerMain.Context(1, false, budget) { frames.add(it) }
        try {
            context.accept(Frame(1, "load", load("")))
            val request = frames.next("settle")
            assertEquals(1024, budget.availablePermits())
            repeat(4) { context.accept(Frame(1, "cancel", ByteArray(256))) }
            assertEquals(0, budget.availablePermits())
            context.accept(Frame(1, "close"))
            context.accept(Frame(1, "ack", byteArrayOf(), ticket = request.ticket))
            assertEquals(1024, budget.availablePermits())
        } finally {
            context.accept(Frame(1, "close"))
            assertTrue(context.awaitRelease())
        }
        assertEquals(1024, budget.availablePermits())
    }

    @Test fun duplicateSyncRepliesCannotSatisfyAnotherCallOrKillOtherLinks() {
        val replies = LinkedBlockingQueue<Frame>()
        val healthy = LinkedBlockingQueue<Frame>()
        val ok = "{}".toByteArray()
        WorkerPool().use { pool ->
            val first = pool.open { replies.add(it) }
            val second = pool.open { healthy.add(it) }
            first.send("load", load("console.log('one'); console.log('two');"))
            val one = replies.next("log")
            first.acknowledge(one, ok)
            val two = replies.next("log")
            assertEquals(one.seq, two.seq)
            assertNotEquals(one.ticket, two.ticket)
            repeat(3) { first.acknowledge(one, "invalid".toByteArray()) }
            first.acknowledge(two, ok)
            val result = replies.next("settle")
            assertTrue(CodaWire.array(result.data.decodeToString()).getBoolean(1))
            first.acknowledge(result, ok)
            first.close()
            repeat(3) { first.acknowledge(result, ok) }
            second.send("load", load(""))
            second.acknowledge(healthy.next("settle"), ok)
            second.close()
        }
    }

    @Test fun closeInterruptsRunawayScriptWithoutKillingSiblingLinks() {
        val runaway = LinkedBlockingQueue<Frame>()
        val healthy = LinkedBlockingQueue<Frame>()
        val ok = "{}".toByteArray()
        val loopScript = """
            coda.sources.register({id:'loop',capabilities:{'search@1':{searchSongs(){ while(true){} }}}});
        """.trimIndent()
        val setup = """{"device":{},"language":"en","sources":{"loop":{"requires":["search@1"]}},"locales":{}}""".toByteArray()
        val loopBytes = "module.exports.activate = function(coda) { $loopScript };".toByteArray()
        val loopPacket = ByteBuffer.allocate(4 + setup.size + loopBytes.size).putInt(setup.size).put(setup).put(loopBytes).array()

        // Closing a context mid-loop must interrupt QuickJS immediately rather than waiting for the 5s deadline.
        val poolDirect = LinkedBlockingQueue<Frame>()
        val ctx = WorkerMain.Context(2, false, Semaphore(4096)) { poolDirect.add(it) }
        try {
            ctx.accept(Frame(2, "load", loopPacket))
            val reg = poolDirect.next("sources.register")
            ctx.accept(Frame(2, "ack", ok, ticket = reg.ticket))
            val settled = poolDirect.next("settle")
            ctx.accept(Frame(2, "ack", ok, ticket = settled.ticket))
            ctx.accept(Frame(2, "invoke", CodaWire.args(2, "loop", "search@1", "searchSongs", org.json.JSONArray())))
            Thread.sleep(50)
            ctx.accept(Frame(2, "close"))
            assertTrue(ctx.awaitRelease(), "Runaway QuickJS context did not release within 1s after close()")
        } finally {
            ctx.accept(Frame(2, "close"))
            ctx.awaitRelease()
        }

        WorkerPool().use { pool ->
            val bad = pool.open { runaway.add(it) }
            val good = pool.open { healthy.add(it) }
            good.send("load", load(""))
            good.acknowledge(healthy.next("settle"), ok)

            bad.send("load", loopPacket)
            bad.acknowledge(runaway.next("sources.register"), ok)
            bad.acknowledge(runaway.next("settle"), ok)

            bad.send("invoke", CodaWire.args(1, "loop", "search@1", "searchSongs", org.json.JSONArray()))
            Thread.sleep(50)
            bad.close()
            good.send("invoke", CodaWire.args(2, "missing", "search@1", "searchSongs", org.json.JSONArray()))
            assertEquals("settle", healthy.next("settle").op)
            good.close()
        }
    }

    @Test fun closingCodaSlotsAwaitReleaseBeforeReturningBusy() {
        val ok = "{}".toByteArray()
        WorkerPool().use { pool ->
            repeat(20) {
                val frames = LinkedBlockingQueue<Frame>()
                val link = pool.open { frames.add(it) }
                link.send("load", load(""))
                val reply = frames.poll(4, TimeUnit.SECONDS) ?: fail("Missing reply at cycle $it")
                assertEquals("settle", reply.op, "Unexpected ${reply.op} at cycle $it")
                link.acknowledge(reply, ok)
                link.close()
            }
        }
    }
}
