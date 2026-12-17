package com.stardive.android.agentloop

import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.PhoneControl
import com.stardive.android.protocol.ScreenElement

/**
 * Decides when the screen has stopped moving after a batch of actions, so the next look shows the
 * result and not an animation in flight. Ported from
 * `Core/AgentLoop/Sources/AgentLoop/ScreenSettling.swift`.
 */
interface ScreenSettling {
    /** Returns once the screen has settled, or once the strategy gives up waiting. */
    suspend fun waitUntilSettled(phone: PhoneControl, clock: AgentClock)

    /**
     * Returns a look, with its image, at the settled screen. The default waits with
     * [waitUntilSettled] and then looks; a strategy that can make the look part of the waiting
     * saves a round trip to the phone.
     */
    suspend fun settledLook(phone: PhoneControl, clock: AgentClock): Observation {
        waitUntilSettled(phone, clock)
        return phone.observe(includeImage = true)
    }
}

/**
 * Settled means two consecutive element lists are equal.
 *
 * Waits [pollInterval], reads the elements without an image, and repeats until a read matches the
 * one before it or the next wait would end after [timeout]. The first wait gives the screen time
 * to start changing, so an action whose effect has not begun is not mistaken for one that had
 * none.
 */
class ElementListSettling(
    private val timeout: Double = 1.5,
    private val pollInterval: Double = 0.15,
) : ScreenSettling {
    override suspend fun waitUntilSettled(phone: PhoneControl, clock: AgentClock) {
        val deadline = clock.now() + (timeout * 1000).toLong()
        var previous: List<ScreenElement>? = null
        while (clock.now() + (pollInterval * 1000).toLong() <= deadline) {
            clock.sleep(pollInterval)
            val elements = phone.observe(includeImage = false).elements
            if (elements == previous) return
            previous = elements
        }
    }

    /**
     * Looks after one [pollInterval] and keeps that look if the element list read straight after
     * it is the same: most taps change the screen within that time or not at all, and then the
     * look that confirms the screen is still is the look the model gets. Otherwise the screen was
     * moving: it keeps looking, with the image, every [pollInterval] until a look matches the read
     * before it, and returns that look, or the last one when the next wait would end after
     * [timeout]. So the look that finds the screen still is always the one returned, and no
     * further look follows it.
     */
    override suspend fun settledLook(phone: PhoneControl, clock: AgentClock): Observation {
        val deadline = clock.now() + (timeout * 1000).toLong()
        clock.sleep(pollInterval)
        var look = phone.observe(includeImage = true)
        var latest = phone.observe(includeImage = false).elements
        if (latest == look.elements) return look
        var looked = false
        while (clock.now() + (pollInterval * 1000).toLong() <= deadline) {
            clock.sleep(pollInterval)
            look = phone.observe(includeImage = true)
            looked = true
            if (look.elements == latest) return look
            latest = look.elements
        }
        // Out of time. Without a pass through the loop, the look is older than the last read.
        return if (looked) look else phone.observe(includeImage = true)
    }
}
