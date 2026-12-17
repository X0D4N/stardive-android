package com.stardive.android.agentloop

import com.stardive.android.protocol.Action
import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One streamed model request that the loop can stop reading at any point. Ported from
 * `Core/AgentLoop/Sources/AgentLoop/ModelCall.swift`.
 *
 * [ActionModel] promises to cancel its network request when the collecting coroutine is
 * cancelled. The loop sometimes stops reading while its own work carries on (the rest of a batch
 * went stale), so the model's stream is consumed by a coroutine of its own, which [cancel] ends.
 */
class ModelCall(model: ActionModel, request: ModelRequest, scope: CoroutineScope) {
    val events = ReplyEvents()
    private val reader: Job = scope.launch {
        try {
            model.actions(request).collect { events.add(it) }
            events.end(ReplyEvents.Ending.Success)
        } catch (error: Throwable) {
            events.end(ReplyEvents.Ending.Failure(error))
        }
    }

    fun cancel() {
        reader.cancel()
    }
}

/**
 * The events of one reply in the order they arrived, for a single reader that takes them one at
 * a time and can also see what has arrived already without waiting for it.
 *
 * A model writes the lines of a reply within milliseconds of each other, while the phone takes far
 * longer over each action. Seeing the taps that have already arrived lets the loop send them to
 * the phone together.
 */
class ReplyEvents {
    sealed class Ending {
        data object Success : Ending()
        class Failure(val error: Throwable) : Ending()
    }

    private val lock = Any()
    private val arrived = ArrayDeque<ModelEvent>()
    private var ending: Ending? = null
    private var waiter: CompletableDeferred<Unit>? = null
    private var readerCancelled = false

    fun add(event: ModelEvent) = wake { arrived.addLast(event) }

    fun end(result: Ending) = wake { if (ending == null) ending = result }

    /**
     * The next event, waiting for it. Null when the reply has ended; throws when the reply failed,
     * once the events before the failure are read.
     */
    suspend fun next(): ModelEvent? {
        while (true) {
            val immediate: Any? = synchronized(lock) {
                when {
                    readerCancelled -> NULL_EVENT
                    arrived.isNotEmpty() -> arrived.removeFirst()
                    ending != null -> END_EVENT
                    else -> null
                }
            }
            when (immediate) {
                NULL_EVENT -> return null
                END_EVENT -> {
                    val result = synchronized(lock) { ending }
                    return when (result) {
                        is Ending.Failure -> throw result.error
                        else -> null
                    }
                }
                null -> {
                    val wait = synchronized(lock) {
                        if (arrived.isNotEmpty() || ending != null || readerCancelled) {
                            null
                        } else {
                            CompletableDeferred<Unit>().also { waiter = it }
                        }
                    }
                    wait?.await()
                }
                else -> return immediate as ModelEvent
            }
        }
    }

    /**
     * Removes and returns the next event if it has already arrived, is an action and `wanted`
     * accepts it. Never waits.
     */
    fun takeArrivedAction(wanted: (Action) -> Boolean): Action? = synchronized(lock) {
        val first = arrived.firstOrNull() as? ModelEvent.ActionEmitted ?: return null
        if (!wanted(first.action)) return null
        arrived.removeFirst()
        first.action
    }

    /** Waits until an event has arrived or the reply has ended, for at most `seconds`. */
    suspend fun waitForArrival(seconds: Double) {
        val deadline = System.currentTimeMillis() + (seconds * 1000).toLong()
        while (System.currentTimeMillis() < deadline) {
            if (synchronized(lock) { arrived.isNotEmpty() || ending != null }) return
            delay(3)
        }
    }

    private fun wake(after: () -> Unit) {
        val waiting: CompletableDeferred<Unit>? = synchronized(lock) {
            after()
            waiter.also { waiter = null }
        }
        waiting?.complete(Unit)
    }

    private companion object {
        val NULL_EVENT = Any()
        val END_EVENT = Any()
    }
}
