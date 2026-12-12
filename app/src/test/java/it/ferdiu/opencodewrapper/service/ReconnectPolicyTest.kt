package it.ferdiu.opencodewrapper.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plain JVM tests for the reconnect backoff: no Android, no real clock. The
 *  delay assertions check the documented jitter band instead of exact values
 *  so the random component can't make them flaky. */
class ReconnectPolicyTest {

    @Test
    fun `repeated failures grow the attempt and the delay`() {
        val policy = ReconnectPolicy()

        assertEquals(0, policy.currentAttempt)
        val first = policy.nextDelayMs()
        assertEquals(1, policy.currentAttempt)
        val second = policy.nextDelayMs()
        assertEquals(2, policy.currentAttempt)
        val third = policy.nextDelayMs()
        assertEquals(3, policy.currentAttempt)

        // Uncapped delays double each attempt (1s -> 2s -> 4s); with only
        // +/-20% jitter the bands don't overlap.
        assertDelayWithin(first, baseMs = 1_000)
        assertDelayWithin(second, baseMs = 2_000)
        assertDelayWithin(third, baseMs = 4_000)
    }

    @Test
    fun `decay steps back one attempt but never below zero`() {
        val policy = ReconnectPolicy()

        policy.decay() // no-op at zero
        assertEquals(0, policy.currentAttempt)

        repeat(3) { policy.nextDelayMs() }
        assertEquals(3, policy.currentAttempt)

        policy.decay()
        assertEquals(2, policy.currentAttempt)
        policy.decay()
        assertEquals(1, policy.currentAttempt)
        policy.decay()
        assertEquals(0, policy.currentAttempt)
        policy.decay() // still a no-op at zero
        assertEquals(0, policy.currentAttempt)
    }

    @Test
    fun `reset returns to the shortest delay`() {
        val policy = ReconnectPolicy()
        repeat(4) { policy.nextDelayMs() }
        assertEquals(4, policy.currentAttempt)

        policy.reset()
        assertEquals(0, policy.currentAttempt)

        // After a reset the next delay is back at the base band, not the grown one.
        assertDelayWithin(policy.nextDelayMs(), baseMs = 1_000)
    }

    /** The policy documents +/-20% jitter, so an uncapped delay for a given
     *  attempt must stay inside the 0.8-1.2x band around that attempt's
     *  exponential base. */
    private fun assertDelayWithin(actualMs: Long, baseMs: Long) {
        assertTrue(
            "delay $actualMs ms outside the 0.8-1.2x band around $baseMs ms",
            actualMs in (baseMs * 8 / 10)..(baseMs * 12 / 10),
        )
    }
}
