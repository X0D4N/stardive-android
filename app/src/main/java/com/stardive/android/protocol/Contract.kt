package com.stardive.android.protocol

/**
 * The contract between Stardive's parts, ported from `Core/StardiveProtocol/Contract.swift`.
 *
 *   phone        implements [PhoneControl] against Android's AccessibilityService
 *   actionmodels implements [ActionModel] against hosted models
 *   speech       implements [SpeechRecognizing] against Soniox
 *   agentloop    drives a [PhoneControl] with an [ActionModel] and reports [AgentStatus]
 */

/** A control the user can see, taken from the phone's element list. */
data class ScreenElement(
    /** 1-based position in the list shown to the model. [Action.Tap] refers to it. */
    val index: Int,
    /** The control type, such as "Button", "Key", "TextField" or "Cell". */
    val kind: String,
    val label: String,
    /** The view id, resource name or content description; empty when the element has none. */
    val identifier: String = "",
    /** Frame in points, origin at the top left of the screen. */
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
) {
    val centerX: Double get() = x + width / 2
    val centerY: Double get() = y + height / 2
}

/** One look at the screen. */
class Observation(
    /** A JPEG of the whole screen at one pixel per point, or null when no image was requested. */
    val jpeg: ByteArray?,
    /** Screen size in points. Tap coordinates use this space. */
    val width: Double,
    val height: Double,
    /** Visible elements, numbered from 1 in list order. */
    val elements: List<ScreenElement>,
    /** Package name of the app in front; empty when unknown. */
    val appBundleId: String = "",
    val keyboardVisible: Boolean = false,
    val capturedAt: Long = System.currentTimeMillis(),
) {
    fun element(index: Int): ScreenElement? = elements.firstOrNull { it.index == index }
}

enum class SwipeDirection { up, down, left, right }

/**
 * One step decided by a model.
 *
 * Models write actions as text, one per line. The line format, which `actionmodels` parses and
 * documents in its prompt, is:
 *
 *     tap <number>              a listed element
 *     tap_xy <x> <y>            a point, in points, when no listed element fits
 *     type "<text>"             into the focused field
 *     enter                     the keyboard's Return, Search or Send key
 *     swipe <up|down|left|right>
 *     home
 *     open "<app name>"
 *     wait <seconds>
 *     confirm "<what>"          the next action is risky; the loop counts down first
 *     say "<text>"              a short answer for the user
 *     done "<few words>"        the instruction is complete
 */
sealed class Action {
    data class Tap(val element: Int) : Action()
    data class TapPoint(val x: Double, val y: Double) : Action()
    data class TypeText(val text: String) : Action()
    data object Enter : Action()
    data class Swipe(val direction: SwipeDirection) : Action()
    data object Home : Action()
    data class Open(val app: String) : Action()
    data class Wait(val seconds: Double) : Action()
    data class Confirm(val what: String) : Action()
    data class Say(val text: String) : Action()
    data class Done(val summary: String) : Action()

    /** Whether a [PhoneControl] performs this action. `confirm`, `say` and `done` are handled by the loop. */
    val touchesPhone: Boolean
        get() = when (this) {
            is Confirm, is Say, is Done -> false
            else -> true
        }

    /** Whether this is a tap on an element or at a point. */
    val isTap: Boolean get() = this is Tap || this is TapPoint
}

/** The phone's eyes and hands. */
interface PhoneControl {
    /**
     * Reads the screen. The image costs about as much time as the element list, so callers that
     * only need elements pass `includeImage = false`.
     */
    suspend fun observe(includeImage: Boolean): Observation

    /**
     * Performs one action for which [Action.touchesPhone] is true and returns once it has been
     * sent, without waiting for the screen to settle. Element numbers in `action` refer to
     * `observation`, the look the action was decided from. `open` is the exception to not
     * waiting: it returns once the app is in front and has drawn its first screen.
     */
    suspend fun perform(action: Action, decidedFrom: Observation)

    /**
     * Performs several taps (`tap` and `tap_xy` actions only), all decided from `observation`,
     * in order, and returns once they have been sent. Android sends them in one gesture, which
     * costs little more than one tap. Either all are sent or, when this throws, it is unknown
     * how many were.
     */
    suspend fun perform(taps: List<Action>, decidedFrom: Observation) {
        for (tap in taps) perform(tap, decidedFrom)
    }
}

/** An action already performed for the current instruction, and how it went. */
data class CompletedStep(
    val action: Action,
    /**
     * For a tap, the label of what it touched on the screen it was decided from. Element numbers
     * change from one screen to the next, so the number alone would not tell a later request
     * what was tapped. Empty for other actions and for a tap on nothing listed.
     */
    val target: String = "",
    /** "ok", or a short description of what went wrong. */
    val outcome: String = "ok",
)

class ModelRequest(
    /** What the user asked for, with any later corrections appended on new lines. */
    val instruction: String,
    val observation: Observation,
    /** Steps already performed for this instruction, oldest first. */
    val history: List<CompletedStep> = emptyList(),
    /**
     * True while the user is still speaking: `instruction` then ends with their words so far,
     * cut off mid-sentence, and the model is asked again as they say more.
     */
    val sentenceUnfinished: Boolean = false,
)

data class ModelTiming(
    /** Milliseconds from sending the request to the first streamed token of any kind. */
    val firstTokenMs: Double,
    /** Milliseconds to the first complete action. */
    val firstActionMs: Double,
    val totalMs: Double,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
)

sealed class ModelEvent {
    /** Emitted as soon as the action's line is complete, before the model finishes its reply. */
    data class ActionEmitted(val action: Action) : ModelEvent()
    /** Emitted once, last. */
    data class Finished(val timing: ModelTiming) : ModelEvent()
}

/** A model that turns one look at the screen into the next actions. */
interface ActionModel {
    /** A short name for logs and comparisons, such as "inkling-2-small". */
    val name: String

    /**
     * Streams the actions the model can decide from `request.observation`, in order. Cancelling
     * the collecting coroutine cancels the network request.
     */
    fun actions(request: ModelRequest): kotlinx.coroutines.flow.Flow<ModelEvent>
}

sealed class SpeechEvent {
    /** The transcript so far of the utterance in progress. */
    data class Partial(val text: String) : SpeechEvent()
    /** A finished utterance. */
    data class Utterance(val text: String) : SpeechEvent()
    /** Recognition stopped working; the text says why. */
    data class Failed(val reason: String) : SpeechEvent()
}

/** Streaming speech recognition fed with microphone audio. */
interface SpeechRecognizing {
    /** Delivers events until [stop]. Read by one consumer. */
    val events: kotlinx.coroutines.flow.Flow<SpeechEvent>
    /** Opens the recognizer for mono 16-bit little-endian PCM at `sampleRate` hertz. */
    suspend fun start(sampleRate: Double)
    /** Adds audio. Safe to call from the audio thread; never blocks. */
    fun append(pcm16: ByteArray)
    suspend fun stop()
}

enum class AgentPhase { listening, thinking, acting, confirming, done, error }

/** What the status surface should show. */
data class AgentStatus(
    val phase: AgentPhase,
    /** One or two words, such as "Listening", "Tapping" or "Typing". */
    val label: String,
    /** A longer line: what was heard, an answer, or what is about to happen. */
    val detail: String = "",
    /** Seconds left before a risky action runs, while `phase` is [AgentPhase.confirming]. */
    val countdown: Double? = null,
)
