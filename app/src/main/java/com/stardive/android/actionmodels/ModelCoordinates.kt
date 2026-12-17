package com.stardive.android.actionmodels

import com.stardive.android.protocol.Action

/** The space in which a model is shown positions and writes `tap_xy` points. */
enum class ModelCoordinates {
    /** Screen points, origin top left, the space [Action.TapPoint] uses. */
    points,

    /**
     * 0 to 1000 across the screen's width and down its height. Gemini models write tap points
     * this way whatever the prompt says, so they are shown positions this way too.
     */
    normalized1000;

    /** A point in screen points, expressed in this space for a screen of `width` by `height`. */
    fun fromScreen(x: Double, y: Double, width: Double, height: Double): Pair<Double, Double> = when (this) {
        points -> x to y
        normalized1000 -> (if (width > 0) x * 1000 / width else 0.0) to (if (height > 0) y * 1000 / height else 0.0)
    }

    /** `action` with a point tap written in this space converted to screen points. */
    fun toScreen(action: Action, width: Double, height: Double): Action {
        if (action !is Action.TapPoint || this != normalized1000) return action
        return Action.TapPoint(Math.rint(action.x * width / 1000), Math.rint(action.y * height / 1000))
    }

    /** `action` with a point tap in screen points converted to this space. */
    fun fromScreen(action: Action, width: Double, height: Double): Action {
        if (action !is Action.TapPoint || this != normalized1000) return action
        val point = fromScreen(action.x, action.y, width, height)
        return Action.TapPoint(Math.rint(point.first), Math.rint(point.second))
    }
}
