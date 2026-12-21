package com.github.kr328.clash.service

import java.util.UUID
import java.util.concurrent.TimeUnit

/** Per-profile backoff, including Android 5 and 6 where Map.merge is unavailable. */
internal class ProfileRetries {
    private val failures = mutableMapOf<UUID, Int>()
    private val minimum = TimeUnit.MINUTES.toMillis(15)

    @Synchronized
    fun nextDelay(id: UUID, interval: Long): Long? {
        if (interval < minimum) {
            reset(id)
            return null
        }
        val exponent = failures[id] ?: 0
        failures[id] = minOf(exponent + 1, 10)
        return minOf(interval, minimum shl exponent)
    }

    @Synchronized
    fun reset(id: UUID) {
        failures.remove(id)
    }
}
