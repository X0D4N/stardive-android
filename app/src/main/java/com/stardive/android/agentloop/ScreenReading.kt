package com.stardive.android.agentloop

import com.stardive.android.protocol.Action
import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.ScreenElement

/**
 * Reading the observation: which element a tap lands on, and what makes an action impossible.
 * Ported from `Core/AgentLoop/Sources/AgentLoop/ScreenReading.swift`.
 */

/** A keyboard or keypad key. Tapping one enters a character and leaves the layout alone. */
val ScreenElement.isKey: Boolean get() = kind == "Key"

/** A field that takes the keyboard when tapped. */
val ScreenElement.isTextInput: Boolean
    get() = kind == "TextField" || kind == "SecureTextField" || kind == "SearchField" || kind == "TextView"

/** An on/off control. Tapping one changes a setting; it never sends or deletes. */
val ScreenElement.isToggle: Boolean get() = kind == "Switch" || kind == "Toggle"

fun ScreenElement.contains(x: Double, y: Double): Boolean =
    x >= this.x && x <= this.x + width && y >= this.y && y <= this.y + height

/** Every listed element whose frame contains the point, smallest first. */
fun Observation.elementsAt(x: Double, y: Double): List<ScreenElement> =
    elements.filter { it.contains(x, y) }.sortedBy { it.width * it.height }

/**
 * The smallest listed element whose frame contains the point: the control a tap there most
 * plausibly lands on. Null when no listed element covers the point.
 */
fun Observation.elementAt(x: Double, y: Double): ScreenElement? = elementsAt(x, y).firstOrNull()

/** The element a tap acts on; null for other actions and for taps that hit nothing listed. */
fun Observation.target(action: Action): ScreenElement? = when (action) {
    is Action.Tap -> element(action.element)
    is Action.TapPoint -> elementAt(action.x, action.y)
    else -> null
}

/**
 * Where a tap touches the screen: the centre of a listed element, or the point given. Null for
 * other actions and for an element number that is not listed.
 */
fun Observation.point(action: Action): Pair<Double, Double>? = when (action) {
    is Action.Tap -> element(action.element)?.let { it.centerX to it.centerY }
    is Action.TapPoint -> action.x to action.y
    else -> null
}

/**
 * Whether a point is a key of the keypad or keyboard on screen, including a key the element list
 * left out.
 *
 * Android's keyboard is its own window and is not part of the app's node tree, so a listed key
 * only appears when an app draws its own keypad (a calculator, a dialler). The keypad is then the
 * box around every listed key: a point inside it is a key unless it lands on a listed control
 * that sits inside the keypad and is not a key. A larger element that merely contains the keypad
 * is a backdrop and does not count.
 */
fun Observation.isOnKeypad(x: Double, y: Double): Boolean {
    val keys = elements.filter { it.isKey }
    val first = keys.firstOrNull() ?: return false
    var left = first.x
    var top = first.y
    var right = first.x + first.width
    var bottom = first.y + first.height
    for (key in keys.drop(1)) {
        left = minOf(left, key.x)
        top = minOf(top, key.y)
        right = maxOf(right, key.x + key.width)
        bottom = maxOf(bottom, key.y + key.height)
    }
    if (x < left || x > right || y < top || y > bottom) return false
    val hit = elementAt(x, y)
    if (hit == null || hit.isKey) return true
    val hitIsInsideKeypad = hit.x >= left && hit.y >= top && hit.x + hit.width <= right && hit.y + hit.height <= bottom
    return !hitIsInsideKeypad
}

/** Why `action` cannot be performed on this screen, or null when it can be attempted. */
fun Observation.problem(action: Action): String? = when (action) {
    is Action.Tap -> if (element(action.element) == null) "there is no element ${action.element} on the screen" else null
    is Action.TapPoint ->
        if (action.x < 0 || action.y < 0 || action.x > width || action.y > height) "the point is off the screen" else null
    else -> null
}
