// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.Offer
import coda.core.smsNumberInput
import coda.core.validSmsNumber
import coda.plugins.PluginFailure
import coda.ui.awaitQrConfirmation
import coda.ui.firstCompatibleOffers
import coda.ui.updateOfferSelection
import kotlinx.coroutines.*
import kotlin.test.*

class LoginLifecycleTest {
    private val owner = Triple("plugin", 1L, "account")

    @Test fun reopeningWaitsForOldCleanupAndIgnoresStaleCallbacks() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val closed = mutableListOf<LoginChallenge>()
        val sessions = SourceLogins { _, challenge ->
            entered.complete(Unit)
            release.await()
            closed.add(challenge)
        }
        val old = sessions.begin("a") { owner }
        val closing = launch(start = CoroutineStart.UNDISPATCHED) { sessions.cancel("a", old) }
        assertTrue(entered.isCompleted)
        val next = async(start = CoroutineStart.UNDISPATCHED) { sessions.begin("a") { owner } }
        try {
            assertFalse(next.isCompleted)
            assertNull(sessions["a"])
            val independent = withTimeout(1000) { sessions.begin("b") { owner } }
            assertSame(independent, sessions["b"])
        } finally { release.complete(Unit) }
        closing.join()
        val fresh = next.await()
        sessions.cancel("a", old)
        assertFailsWith<IllegalStateException> { sessions.complete("a", old) { fail("stale save") } }
        assertSame(fresh, sessions["a"])
        assertEquals(listOf(old), closed)
    }

    @Test fun verifyRequiresSuccessfulSendToSameRecipient() {
        val challenge = LoginChallenge(owner)
        assertFailsWith<IllegalStateException> { challenge.requireRecipient("123456", "86") }
        challenge.sent("123456", "86")
        challenge.requireRecipient("123456", "86")
        assertFailsWith<IllegalStateException> { challenge.requireRecipient("123457", "86") }
        assertFailsWith<IllegalStateException> { challenge.requireRecipient("123456", "1") }
    }

    @Test fun oldSmsDeadlineCannotCloseResendAndCompletedSessionsForgetRecipient() = runBlocking {
        val closed = mutableListOf<LoginChallenge>()
        val sessions = SourceLogins { _, challenge -> closed.add(challenge) }
        suspend fun start() = sessions.beginSms("a", "00000000", "852", null, { 0 }) { owner }
        val first = start()
        first.sent("00000000", "852", 100)
        first.sending = false
        assertSame(first, start())
        sessions.cancel("a", first, 100)
        assertSame(first, sessions["a"])
        first.sent("00000000", "852", 200)
        first.sending = false
        sessions.cancel("a", first, 100)
        first.requireRecipient("00000000", "852")
        assertTrue(closed.isEmpty())
        sessions.cancel("a", first, 200)
        assertNull(sessions["a"])
        assertNull(first.receipt)
        assertEquals(listOf(first), closed)
        val next = start()
        next.sent("00000000", "852", 300)
        next.sending = false
        sessions.complete("a", next) {}
        assertNull(next.receipt)
        assertNull(sessions["a"])
    }

    @Test fun pasteSeparatesCallingCodeWithoutStrippingLocalDigits() {
        for (text in listOf("+852 0000 0000", "00852-00000000")) {
            assertEquals("852" to "00000000", smsNumberInput("86", text))
        }
        assertEquals("852" to "00000000", smsNumberInput("852", "85200000000"))
        assertEquals("852" to "85200000", smsNumberInput("852", "85200000"))
        assertEquals("86" to "13800000000", smsNumberInput("852", "+86 138 0000 0000"))
        assertEquals("1" to "2025550100", smsNumberInput("1", "+1 202-555-0100"))
        assertTrue(validSmsNumber("852", "00000000"))
        assertFalse(validSmsNumber("852", "85200000000"))
        assertFalse(validSmsNumber("86", "85200000000"))
        assertFalse(validSmsNumber("86", smsNumberInput("86", "+1 202-555-0100").second))
    }

    @Test fun onlyOneSmsAttemptAndOnlyForTheCurrentOwner() = runBlocking {
        val closed = mutableListOf<LoginChallenge>()
        val sessions = SourceLogins { _, challenge -> closed.add(challenge) }
        var revision = owner
        suspend fun send(phone: String = "00000000", remaining: Int = 0) =
            sessions.beginSms("a", phone, "852", null, { remaining }) { revision }
        val first = send()
        assertFailsWith<IllegalStateException> { send() }
        first.sent("00000000", "852")
        first.sending = false
        assertFailsWith<IllegalStateException> { send(remaining = 1) }
        first.requireRecipient("00000000", "852")
        assertSame(first, send())
        first.sending = false
        revision = owner.copy(second = 2)
        val second = send()
        assertNotSame(first, second)
        second.sent("00000000", "852")
        second.sending = false
        assertNotSame(second, send("00000001"))
        assertEquals(listOf(first, second), closed)
    }

    @Test fun pollingSurvivesTransientErrorsButStopsForDenialAndHasABound() = runBlocking {
        val delays = mutableListOf<Long>()
        var scanned = 0
        var polls = 0
        awaitQrConfirmation({
            when (++polls) {
                1, 3 -> throw PluginFailure("network", "断线")
                2, 4 -> "scanned"
                else -> "confirmed"
            }
        }, { scanned++ }, { delays.add(it) })
        assertEquals(1, scanned)
        assertEquals(listOf(2200L, 3000L, 2200L, 3000L, 2200L), delays)
        for ((code, expected) in mapOf("permission-denied" to 1, "rate-limited" to 1, "timeout" to 15)) {
            polls = 0
            assertFailsWith<PluginFailure> {
                awaitQrConfirmation({ polls++; throw PluginFailure(code, "失败") }, { fail() }, {})
            }
            assertEquals(expected, polls)
        }
    }

    @Test fun largeSubscriptionsCanDeselectAtCapacity() {
        val offers = List(2048) { Offer("$it", "test", "1", if (it % 2 == 0) "宿主版本不兼容" else "") }
        val chosen = firstCompatibleOffers(offers).toMutableList()
        assertEquals((1..127 step 2).map(Int::toString), chosen)
        updateOfferSelection(chosen, "129", true)
        assertFalse("129" in chosen)
        updateOfferSelection(chosen, "1", false)
        updateOfferSelection(chosen, "3", true)
        updateOfferSelection(chosen, "129", true)
        assertEquals(64, chosen.size)
        assertTrue("129" in chosen)
    }
}
