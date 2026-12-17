package com.stardive.android.agentloop

import com.stardive.android.actionmodels.ActionModelError
import com.stardive.android.protocol.Action
import com.stardive.android.protocol.AgentPhase
import com.stardive.android.protocol.AgentStatus

/**
 * Why a task ended without finishing. The text is short and fit to show the user. Ported from
 * `Core/AgentLoop/Sources/AgentLoop/StatusText.swift`.
 */
sealed class TaskFailure(message: String) : Exception(message) {
    class Model(val text: String) : TaskFailure(text)
    class Phone(val text: String) : TaskFailure(text)
    class Limit(val text: String) : TaskFailure(text)

    val label: String
        get() = when (this) {
            is Model -> "Model Error"
            is Phone -> "Phone Error"
            is Limit -> "Step Limit"
        }

    val detail: String
        get() = when (this) {
            is Model -> text
            is Phone -> text
            is Limit -> text
        }

    companion object {
        /** One bounded line saying what a phone or model implementation reported. */
        fun describe(error: Throwable): String {
            val text = when (error) {
                is ActionModelError -> error.description
                else -> error.message ?: error.toString()
            }
            val line = text.lineSequence().firstOrNull()?.takeIf { it.isNotEmpty() } ?: "Unknown error"
            return if (line.length > 120) line.take(119) + "\u2026" else line
        }
    }
}

/** One or two words for the status surface while this action runs. */
val Action.statusLabel: String
    get() = when (this) {
        is Action.Tap, is Action.TapPoint -> "Tapping"
        is Action.TypeText -> "Typing"
        Action.Enter -> "Entering"
        is Action.Swipe -> "Scrolling"
        Action.Home -> "Going Home"
        is Action.Open -> "Opening $app"
        is Action.Wait -> "Waiting"
        is Action.Confirm -> "Confirming"
        is Action.Say -> "Answering"
        is Action.Done -> "Done"
    }

object Statuses {
    val listening = AgentStatus(AgentPhase.listening, "Listening")

    fun thinking(heard: String) = AgentStatus(AgentPhase.thinking, "Thinking", heard)

    /** `detail` is the utterance being worked on, or the text of a `say`. */
    fun acting(action: Action, detail: String) = AgentStatus(AgentPhase.acting, action.statusLabel, detail)

    fun confirming(what: String, secondsLeft: Int) =
        AgentStatus(AgentPhase.confirming, "Confirming", what, secondsLeft.toDouble())

    fun done(detail: String) = AgentStatus(AgentPhase.done, "Done", detail)

    /** The user halted the task: "Stopped" or "Cancelled". */
    fun halted(label: String, detail: String) = AgentStatus(AgentPhase.done, label, detail)

    fun failed(failure: TaskFailure) = AgentStatus(AgentPhase.error, failure.label, failure.detail)
}
