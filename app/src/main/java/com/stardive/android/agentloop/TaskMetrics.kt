package com.stardive.android.agentloop

import com.stardive.android.protocol.ModelTiming

/**
 * How fast one task ran. A task is the work started by one utterance; a correction that
 * interrupts it starts a new task with its own metrics. Ported from
 * `Core/AgentLoop/Sources/AgentLoop/TaskMetrics.swift`.
 */
class TaskMetrics(
    /** The instruction sent to the model, corrections included. */
    var instruction: String,
    /**
     * When the utterance ended. For a turn that started while the user was speaking and was
     * interrupted before the sentence ended, when the turn started.
     */
    var utteranceReceivedAt: Long,
) {
    sealed class Outcome {
        /** The model declared the instruction complete. */
        data object Done : Outcome()

        /** A model error, a phone error or a step limit ended the task; the text is the status detail. */
        data class Failed(val detail: String) : Outcome()

        /** New speech, a stop or a cancelled countdown ended the task. */
        data object Interrupted : Outcome()
    }

    var outcome: Outcome = Outcome.Interrupted

    /** How long before the end of the utterance the turn started, in seconds; 0 for a normal turn. */
    var startedEarlyBy: Double = 0.0

    /** Seconds from the end of the utterance to the first action the model emitted; null if none. */
    var firstActionEmittedAfter: Double? = null

    /** Seconds from the end of the utterance to the end of the first action performed on the phone. */
    var firstActionPerformedAfter: Double? = null

    var modelCalls: Int = 0

    /** How many of [modelCalls] were made before the utterance ended. */
    var earlyModelCalls: Int = 0

    /** Actions performed on the phone, including one in flight when the task was interrupted. */
    var actions: Int = 0

    /** Seconds from the end of the utterance to the end of the task. */
    var totalTime: Double = 0.0

    /** The timing of each model call that ran to its end, in order. */
    val modelTimings: MutableList<ModelTiming> = mutableListOf()
}
