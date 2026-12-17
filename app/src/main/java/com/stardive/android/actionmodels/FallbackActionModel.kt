package com.stardive.android.actionmodels

import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Answers with `primary`, or with `secondary` when the primary fails before its first action.
 * Ported from `Core/ActionModels/Sources/ActionModels/FallbackActionModel.swift`.
 *
 * Any failure before the first action falls back: rate limiting, timeouts, network and HTTP
 * errors alike. After the primary is rate limited, requests go straight to the secondary until
 * the limit window has passed: the `Retry-After` the endpoint gave, or `rateLimitWindow` when it
 * gave none. If the primary fails after emitting actions, its error propagates, because those
 * actions may already have run. The events, including `Finished`, are those of whichever model
 * answered.
 */
class FallbackActionModel(
    private val primary: ActionModel,
    private val secondary: ActionModel,
    /** Seconds to keep using the secondary after a rate limit that came without `Retry-After`. */
    private val rateLimitWindow: Double = 60.0,
) : ActionModel {

    override val name: String get() = "${primary.name} or ${secondary.name}"

    /** When the primary's rate limit ends, in epoch milliseconds. */
    @Volatile
    private var limitedUntil: Long? = null

    override fun actions(request: ModelRequest): Flow<ModelEvent> = flow {
        if (limitIsActive()) {
            secondary.actions(request).collect { emit(it) }
            return@flow
        }
        var emittedAction = false
        try {
            primary.actions(request).collect { event ->
                if (event is ModelEvent.ActionEmitted) emittedAction = true
                emit(event)
            }
            return@flow
        } catch (error: Exception) {
            if (emittedAction) throw error
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (error is ActionModelError.RateLimited) {
                activateLimit(error.retryAfter ?: rateLimitWindow)
            }
        }
        secondary.actions(request).collect { emit(it) }
    }

    private fun limitIsActive(): Boolean {
        val until = limitedUntil ?: return false
        return System.currentTimeMillis() < until
    }

    private fun activateLimit(seconds: Double) {
        val end = System.currentTimeMillis() + (seconds * 1000).toLong()
        val current = limitedUntil
        limitedUntil = if (current == null) end else maxOf(current, end)
    }
}
