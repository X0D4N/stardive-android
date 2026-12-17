package com.stardive.android.agentloop

import kotlinx.coroutines.delay

/** The loop's source of time, so tests can run countdowns and pauses without waiting. */
interface AgentClock {
    /** Milliseconds since the epoch. */
    fun now(): Long

    /** Suspends for `seconds`. Throws [kotlinx.coroutines.CancellationException] if cancelled first. */
    suspend fun sleep(seconds: Double)
}

/** Real time. */
class SystemClock : AgentClock {
    override fun now(): Long = System.currentTimeMillis()

    override suspend fun sleep(seconds: Double) {
        delay((maxOf(0.0, seconds) * 1000).toLong())
    }
}
