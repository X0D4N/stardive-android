package com.stardive.android.actionmodels

import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Asks `model` again when its reply held no action. Ported from
 * `Core/ActionModels/Sources/ActionModels/RetryingActionModel.swift`.
 *
 * A fast model that sometimes answers with nothing (inkling-2-small does on about one look in
 * six) is still quicker asked twice than a slower model asked once. Only `BadReply` failures
 * before the first action are retried: rate limits, timeouts and network errors go straight to
 * the caller, which may fall back to another model. The events, including `Finished`, are those
 * of the attempt that answered.
 */
class RetryingActionModel(private val model: ActionModel, retries: Int = 1) : ActionModel {
    /** Extra attempts after the first. */
    private val retries = maxOf(0, retries)

    override val name: String get() = model.name

    override fun actions(request: ModelRequest): Flow<ModelEvent> = flow {
        var attempt = 0
        while (true) {
            var emittedAction = false
            try {
                model.actions(request).collect { event ->
                    if (event is ModelEvent.ActionEmitted) emittedAction = true
                    emit(event)
                }
                return@flow
            } catch (error: ActionModelError.BadReply) {
                if (emittedAction || attempt >= retries) throw error
                attempt++
            }
        }
    }
}
