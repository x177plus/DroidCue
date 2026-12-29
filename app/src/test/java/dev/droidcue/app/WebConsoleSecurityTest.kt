package dev.droidcue.app

import dev.droidcue.app.web.PairOutcome
import dev.droidcue.app.web.SecretKv
import dev.droidcue.app.web.WebConsoleSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class WebConsoleSecurityTest {
    private class FakeKv : SecretKv {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun ensurePinIsSixDigitsAndStable() {
        val kv = FakeKv()
        var clock = 1_000_000L
        val security = WebConsoleSecurity(kv, { clock }, Random(7))
        val pin = security.ensurePin()
        assertEquals(6, pin.length)
        assertTrue(pin.all { it in '0'..'9' })
        assertEquals(pin, security.ensurePin())
        assertEquals(pin, security.currentPin())

        val reopened = WebConsoleSecurity(kv, { clock }, Random(99))
        assertEquals(pin, reopened.ensurePin())
        assertEquals("web_pin", WebConsoleSecurity.KEY_PIN)
    }

    @Test
    fun refreshPinChangesPinAndRevokesSessions() {
        val kv = FakeKv()
        var clock = 5_000_000L
        val security = WebConsoleSecurity(kv, { clock }, Random(11))
        val oldPin = security.ensurePin()
        val outcome = security.attemptPair(oldPin)
        assertTrue(outcome is PairOutcome.Ok)
        val sessionId = (outcome as PairOutcome.Ok).sessionId
        assertEquals(64, sessionId.length)
        assertTrue(sessionId.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(security.validateSession(sessionId))

        val newPin = security.refreshPin()
        assertNotEquals(oldPin, newPin)
        assertEquals(6, newPin.length)
        assertFalse(security.validateSession(sessionId))
        assertTrue(security.attemptPair(oldPin) is PairOutcome.Invalid)
        val second = security.attemptPair(newPin)
        assertTrue(second is PairOutcome.Ok)
        assertTrue(security.validateSession((second as PairOutcome.Ok).sessionId))
    }

    @Test
    fun sessionExpiresAfterThirtyDays() {
        val kv = FakeKv()
        var clock = 10_000_000L
        val security = WebConsoleSecurity(kv, { clock }, Random(13))
        val created = security.createSession()
        assertTrue(security.validateSession(created))
        clock += WebConsoleSecurity.SESSION_TTL_MS - 1
        assertTrue(security.validateSession(created))
        clock += 2
        assertFalse(security.validateSession(created))
    }

    @Test
    fun fiveFailuresLockForSixtySeconds() {
        val kv = FakeKv()
        var clock = 20_000_000L
        val security = WebConsoleSecurity(kv, { clock }, Random(17))
        val pin = security.ensurePin()
        repeat(4) { i ->
            assertTrue("attempt ${i + 1} should be Invalid", security.attemptPair("000000") is PairOutcome.Invalid)
            clock += 1_000
        }
        val fifth = security.attemptPair("000000")
        assertTrue("5th wrong attempt should lock", fifth is PairOutcome.Locked)
        assertEquals(60, (fifth as PairOutcome.Locked).retryAfterSeconds)

        // Even the correct code is rejected while locked.
        val whileLocked = security.attemptPair(pin)
        assertTrue(whileLocked is PairOutcome.Locked)
        assertTrue((whileLocked as PairOutcome.Locked).retryAfterSeconds in 1..60)

        clock += 30_000
        val half = security.attemptPair(pin)
        assertTrue(half is PairOutcome.Locked)
        assertTrue((half as PairOutcome.Locked).retryAfterSeconds in 1..30)

        clock += 30_001
        val afterLock = security.attemptPair(pin)
        assertTrue("correct code works after lock expires", afterLock is PairOutcome.Ok)
        assertTrue(security.validateSession((afterLock as PairOutcome.Ok).sessionId))
    }

    @Test
    fun failuresOutsideSixtySecondWindowDoNotAccumulate() {
        val kv = FakeKv()
        var clock = 30_000_000L
        val security = WebConsoleSecurity(kv, { clock }, Random(19))
        val pin = security.ensurePin()
        repeat(4) {
            assertTrue(security.attemptPair("999999") is PairOutcome.Invalid)
            clock += 20_000
        }
        // 4 failures spread over 80s: the first ones aged out, so no lock yet.
        clock += 20_000
        assertTrue(security.attemptPair("999999") is PairOutcome.Invalid)
        assertTrue(security.attemptPair(pin) is PairOutcome.Ok)
    }

    @Test
    fun sessionsPersistAcrossInstances() {
        val kv = FakeKv()
        var clock = 40_000_000L
        val first = WebConsoleSecurity(kv, { clock }, Random(23))
        val pin = first.ensurePin()
        val paired = first.attemptPair(pin)
        assertTrue(paired is PairOutcome.Ok)
        val sessionId = (paired as PairOutcome.Ok).sessionId

        val second = WebConsoleSecurity(kv, { clock }, Random(29))
        assertTrue(second.validateSession(sessionId))

        second.revokeSession(sessionId)
        assertFalse(second.validateSession(sessionId))
        assertFalse(first.validateSession(sessionId))
    }
}
