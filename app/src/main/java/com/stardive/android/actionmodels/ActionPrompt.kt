package com.stardive.android.actionmodels


import com.stardive.android.protocol.ModelRequest
import com.stardive.android.protocol.ScreenElement

/**
 * What every action model is told: the system prompt and the text describing one request.
 * Ported from `Core/ActionModels/Sources/ActionModels/ActionPrompt.swift`.
 *
 * Two words differ from the iOS prompt, and only because they name the phone: it says the model
 * operates an Android phone, and it points at the floating status chip the Android app shows
 * instead of the iOS Dynamic Island pill. Everything the model is asked to do is unchanged.
 */
object ActionPrompt {
    /**
     * Teaches the action lines of [com.stardive.android.protocol.Action] and when to use them,
     * with positions in `coordinates`. Kept short: every prompt token adds latency to every step.
     */
    fun system(coordinates: ModelCoordinates = ModelCoordinates.points): String {
        val tapPoint: String
        val readPoint: String
        when (coordinates) {
            ModelCoordinates.points -> {
                tapPoint = "tap a point in screen points (not 0-1000), origin top left"
                readPoint = "read it from the screenshot, which is one pixel per point"
            }
            ModelCoordinates.normalized1000 -> {
                tapPoint = "tap a point, 0-1000 across and 0-1000 down the screen"
                readPoint = "read it from the screenshot"
            }
        }
        return """
        You operate the user's Android phone. Each message gives their instruction, the steps already taken, the screen size, a numbered list of visible elements and usually a screenshot.

        You have no tools. Reply in plain text with actions only, one per line, nothing else:
        tap <n>                 tap element n of the list
        tap_xy <x> <y>          $tapPoint
        type "<text>"           type into the focused field
        enter                   press the keyboard's Return, Search or Send key
        swipe <up|down|left|right>
        home                    go to the Home Screen
        open "<app name>"       open an app directly
        wait <seconds>
        confirm "<what>"        announce a risky action before it
        say "<text>"            a short answer for the user
        done "<few words>"      the instruction is complete

        Rules:
        - Emit every action you can decide from this screen, in order, then stop. Unless you emitted done, you will then be shown the new screen. Stop after an action that leads to a screen you cannot see yet.
        - Prefer tap <n>. Use tap_xy only for something in the screenshot that no listed element fits. Copy its y from a listed element in the same row and its x from one in the same column; otherwise $readPoint.
        - A key listed as "unlabelled key" is on screen but the phone gave no name for it: tell which key it is from the screenshot at that position.
        - The floating status chip near the top of the screenshot is this assistant's own status. Ignore it.
        - type needs a focused field: tap the field first unless the keyboard is up.
        - Right before an action that sends, posts, pays, buys or deletes, emit confirm "<what it will do>".
        - Answer questions with say, from what is on the screen.
        - An instruction marked unfinished is cut off mid-sentence: the user is still speaking, and you will be asked again as they say more. Emit only the steps that are already certain whatever they say next, such as opening the app they named, then stop. If nothing is certain yet, reply with just: wait
        - When the instruction is complete, or your actions will complete it, end with done.
        - Steps already taken were performed on earlier screens. Their numbers refer to those screens, not this one; the name in brackets is what was tapped. Continue after them; never redo a step that is ok. If one failed, try another way.
        """.trimIndent()
    }

    /**
     * The text of the user message: the instruction (marked when the user is still speaking), the
     * steps taken with their outcomes, the screen (its size, plus the app and keyboard when known)
     * and the element list, one element per line as `<n> <Kind> "<label>" at <cx>,<cy>`. Positions
     * are in `coordinates`. The screenshot is sent separately.
     */
    fun userText(request: ModelRequest, coordinates: ModelCoordinates = ModelCoordinates.points): String {
        val observation = request.observation
        val text = StringBuilder()
        if (request.sentenceUnfinished) {
            text.append("Instruction (unfinished, the user is still speaking): ${request.instruction}\n")
        } else {
            text.append("Instruction: ${request.instruction}\n")
        }
        if (request.history.isEmpty()) {
            text.append("Steps already taken: none\n")
        } else {
            text.append("Steps already taken:\n")
            for (step in request.history) {
                val action = coordinates.fromScreen(step.action, observation.width, observation.height)
                val target = if (step.target.isEmpty()) "" else " (${step.target})"
                text.append("${ActionLine.format(action)}$target -> ${step.outcome}\n")
            }
        }
        when (coordinates) {
            ModelCoordinates.points ->
                text.append("Screen: ${integer(observation.width)}x${integer(observation.height)} points")
            ModelCoordinates.normalized1000 ->
                text.append("Screen: positions 0-1000 across and down")
        }
        if (observation.appBundleId.isNotEmpty()) text.append(", app ${observation.appBundleId}")
        if (observation.keyboardVisible) text.append(", keyboard up")
        text.append(if (observation.elements.isEmpty()) "\nElements: none" else "\nElements:")
        for (element in observation.elements) {
            val center = coordinates.fromScreen(element.centerX, element.centerY, observation.width, observation.height)
            text.append("\n${element.index} ${element.kind}${quotedName(element)} at ${integer(center.first)},${integer(center.second)}")
        }
        return text.toString()
    }

    /**
     * The element's label, or its identifier when it has no label, quoted with a leading space;
     * empty when it has neither.
     */
    private fun quotedName(element: ScreenElement): String {
        val name = if (element.label.isEmpty()) element.identifier else element.label
        if (name.isEmpty()) return ""
        return " \"${name.replace("\"", "\\\"").replace("\n", " ")}\""
    }

    private fun integer(value: Double): Long = if (value.isFinite()) Math.rint(value).toLong() else 0L
}
