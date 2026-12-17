package com.stardive.android.agentloop

import com.stardive.android.protocol.Action
import com.stardive.android.protocol.Observation

/**
 * How much of the observation a batch was decided from still holds while the batch runs. Ported
 * unchanged from `Core/AgentLoop/Sources/AgentLoop/ScreenTrust.swift`.
 *
 * A model writes a whole batch of actions from one look at the screen, and the loop performs them
 * as they stream in, without looking again. That is only sound while the screen is still the one
 * the model saw. The loop cannot see the screen between actions, so it reasons from the action it
 * just performed, and when in doubt it assumes the screen changed: a wrong tap on a changed
 * screen is worse than one extra model call.
 *
 * Each action needs something from the screen, and may take something away:
 *
 * - Taps, swipes and waits need the layout the model saw, so they run only while the screen is
 *   [asObserved].
 * - `type` and `enter` need only a focused text field, so they also run after the layout has
 *   become unknown but focus is still known ([focusOnly]).
 * - Tapping a key of a keyboard or keypad changes nothing the model relied on, so the screen
 *   stays [asObserved]. A whole calculation or passcode runs from one look.
 * - Tapping a text field, or typing, leaves a field focused but may raise the keyboard, scroll the
 *   page or replace a list with search results: [focusOnly]. So "tap the search field, type,
 *   enter" runs from one look, but a tap on another control after it does not.
 * - Everything else that touches the screen (tapping any other control or point, `enter`, `swipe`,
 *   `home`, `open`) may show a different screen: [unknown].
 *
 * When an action arrives that the current trust does not permit, the loop drops it and the rest
 * of the batch, stops reading the model's reply, waits for the screen to settle, looks again and
 * asks again. `say` and `done` touch nothing, so they are honoured at any level: `open "Maps"`
 * followed by `done` completes in one model call.
 */
enum class ScreenTrust {
    /** The screen is as the model saw it. */
    asObserved,

    /** A text field has focus, but controls may have moved or been replaced. */
    focusOnly,

    /** Nothing the model saw can be relied on. */
    unknown;

    /** Whether a phone action written for the observed screen may still run. */
    fun permits(action: Action): Boolean = when (this) {
        asObserved -> true
        focusOnly -> action is Action.TypeText || action is Action.Enter
        unknown -> false
    }

    /** The trust left after `action`, which this trust permitted, was performed. */
    fun after(action: Action, decidedFrom: Observation): ScreenTrust = when (action) {
        is Action.Wait, is Action.Confirm, is Action.Say, is Action.Done -> this
        is Action.TypeText -> focusOnly
        is Action.Enter, is Action.Swipe, is Action.Home, is Action.Open -> unknown
        is Action.Tap -> {
            val element = decidedFrom.element(action.element)
            when {
                element == null -> unknown
                element.isKey -> this
                element.isTextInput -> focusOnly
                else -> unknown
            }
        }
        is Action.TapPoint -> when {
            decidedFrom.isOnKeypad(action.x, action.y) -> this
            decidedFrom.elementAt(action.x, action.y)?.isTextInput == true -> focusOnly
            else -> unknown
        }
    }
}
