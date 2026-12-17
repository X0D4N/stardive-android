package com.stardive.android.app

import com.stardive.android.actionmodels.ActionLine
import com.stardive.android.protocol.Action
import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.PhoneControl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * An in-memory record of what the app's sessions did since it launched, shown in the app. Times
 * are seconds since launch. Ported from `App/SessionLog.swift`.
 */
class SessionLog {
    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val started = System.currentTimeMillis()
    private val limit = 400

    fun add(line: String) {
        val stamp = String.format("%7.2f", (System.currentTimeMillis() - started) / 1000.0)
        synchronized(lock) {
            lines.addLast("$stamp  $line")
            while (lines.size > limit) lines.removeFirst()
        }
    }

    val recent: List<String>
        get() = synchronized(lock) { lines.toList() }
}

/** Records each call to the model: how long it took and what it returned, or why it failed. */
class LoggedActionModel(private val model: ActionModel, private val log: SessionLog) : ActionModel {
    override val name: String get() = model.name

    override fun actions(request: ModelRequest): Flow<ModelEvent> = flow {
        val started = System.currentTimeMillis()
        val heard = if (request.sentenceUnfinished) ", mid-sentence" else ""
        val size = "${request.observation.elements.size} elements, " +
            "${(request.observation.jpeg?.size ?: 0) / 1024} KB image$heard"
        var actions = 0
        val lines = mutableListOf<String>()
        try {
            model.actions(request).collect { event ->
                if (event is ModelEvent.ActionEmitted) {
                    actions += 1
                    lines += ActionLine.format(event.action)
                } else if (event is ModelEvent.Finished) {
                    log.add(
                        "$name: $actions actions, first token ${event.timing.firstTokenMs.toInt()} ms, " +
                            "first action ${event.timing.firstActionMs.toInt()} ms, total ${event.timing.totalMs.toInt()} ms " +
                            "($size): ${lines.joinToString(" | ")}",
                    )
                }
                emit(event)
            }
        } catch (error: Throwable) {
            val seconds = String.format("%.2f", (System.currentTimeMillis() - started) / 1000.0)
            log.add("$name failed after $seconds s with $actions actions: ${error.message} ($size)")
            throw error
        }
    }
}

/** Records how long each request to the phone took. */
class LoggedPhone(private val phone: PhoneControl, private val log: SessionLog) : PhoneControl {
    override suspend fun observe(includeImage: Boolean): Observation = timed(
        { "look${if (includeImage) "" else ", elements only"} (${it.elements.size} elements)" },
    ) {
        phone.observe(includeImage)
    }

    override suspend fun perform(action: Action, decidedFrom: Observation) =
        timed({ ActionLine.format(action) }) { phone.perform(action, decidedFrom) }

    override suspend fun perform(taps: List<Action>, decidedFrom: Observation) =
        timed({ "${taps.size} taps together" }) { phone.perform(taps, decidedFrom) }

    private suspend fun <T> timed(what: (T) -> String, request: suspend () -> T): T {
        val began = System.currentTimeMillis()
        fun milliseconds() = (System.currentTimeMillis() - began).toInt()
        return try {
            val result = request()
            log.add("  phone: ${what(result)} took ${milliseconds()} ms")
            result
        } catch (error: Throwable) {
            log.add("  phone: a request failed after ${milliseconds()} ms: ${error.message}")
            throw error
        }
    }
}
