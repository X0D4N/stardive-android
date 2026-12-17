package com.stardive.android.agentloop

/** Limits and timings of an [AgentLoop]. Ported from `Core/AgentLoop/Sources/AgentLoop/AgentLoopConfig.swift`. */
class AgentLoopConfig(
    /** Phone actions one task may perform before it is stopped with an error. */
    val maxActions: Int = 25,
    /** Model calls one task may make before it is stopped with an error. A task always makes its first call. */
    val maxModelCalls: Int = 12,
    /** Length of the cancellable countdown before a risky action, in whole seconds. */
    val confirmationSeconds: Int = 3,
    /** How long "Done", an error, "Stopped" or "Cancelled" stays up before the status returns to listening. */
    val outcomePause: Double = 1.2,
    /**
     * How long after a task ends an utterance still counts as a correction of it. An utterance
     * that lands within this many seconds of the end is appended to the ended task's instruction;
     * a later one starts a fresh task.
     */
    val correctionWindow: Double = 5.0,
    /** The oldest look taken during speech that a new turn may start from, in seconds. */
    val glanceFreshness: Double = 0.7,
    /** How the loop waits for the screen to stop changing between model calls. */
    val settling: ScreenSettling = ElementListSettling(),
    /** Whether a turn starts from the partial transcript while the user is still speaking. */
    val startsWhileSpeaking: Boolean = true,
    /** Model calls one sentence may cost before it has ended. Later calls wait for its end. */
    val maxEarlyModelCalls: Int = 8,
    /**
     * How long a look serves for asking the model again while the user is still speaking and
     * nothing has been done on the phone since it was taken. An older one is replaced first.
     */
    val earlyLookLifetime: Double = 2.0,
    /** The most taps of one reply sent to the phone in a single request. */
    val maxTapsTogether: Int = 8,
    /**
     * How long a tap waits for the next line of the reply, so that taps on a keypad go to the
     * phone together. Only spent while the screen is still as the model saw it.
     */
    val tapGatherPause: Double = 0.04,
)
