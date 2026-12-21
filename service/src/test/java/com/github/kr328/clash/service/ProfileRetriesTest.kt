package com.github.kr328.clash.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID
import java.util.concurrent.TimeUnit

class ProfileRetriesTest {
    private val retries = ProfileRetries()
    private val id = UUID.randomUUID()
    private fun minutes(value: Long) = TimeUnit.MINUTES.toMillis(value)

    @Test fun exponentialDelayIsCappedByProfileInterval() {
        for (delay in listOf(15L, 30L, 60L, 90L, 90L)) {
            assertEquals(minutes(delay), retries.nextDelay(id, minutes(90)))
        }
        repeat(80) { assertEquals(minutes(90), retries.nextDelay(id, minutes(90))) }
    }

    @Test fun profilesAreIndependentAndSuccessResetsBackoff() {
        repeat(3) { retries.nextDelay(id, minutes(180)) }
        assertEquals(minutes(15), retries.nextDelay(UUID.randomUUID(), minutes(180)))
        retries.reset(id)
        assertEquals(minutes(15), retries.nextDelay(id, minutes(180)))
    }

    @Test fun disabledOrShortIntervalsDoNotRetry() {
        assertNull(retries.nextDelay(id, 0))
        assertNull(retries.nextDelay(id, minutes(15) - 1))
        assertEquals(minutes(15), retries.nextDelay(id, minutes(15)))
    }
}
