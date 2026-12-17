package com.stardive.android

import com.stardive.android.actionmodels.ActionLine
import com.stardive.android.protocol.Action
import com.stardive.android.protocol.SwipeDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The cases of `Core/ActionModels/Tests/ActionModelsTests/ActionLineTests.swift`, unchanged: the
 * same lines must parse to the same actions here as they do in Swift.
 */
class ActionLineTest {

    @Test
    fun canonicalGrammar() {
        val cases = listOf(
            "tap 12" to Action.Tap(12),
            "tap_xy 376 870" to Action.TapPoint(376.0, 870.0),
            "tap_xy 12.5 -3" to Action.TapPoint(12.5, -3.0),
            "type \"hello world\"" to Action.TypeText("hello world"),
            "enter" to Action.Enter,
            "swipe up" to Action.Swipe(SwipeDirection.up),
            "swipe left" to Action.Swipe(SwipeDirection.left),
            "home" to Action.Home,
            "open \"Calculator\"" to Action.Open("Calculator"),
            "wait 2" to Action.Wait(2.0),
            "wait 0.5" to Action.Wait(0.5),
            "confirm \"Send the message to Sam\"" to Action.Confirm("Send the message to Sam"),
            "say \"It is 56\"" to Action.Say("It is 56"),
            "done \"Calculated 7 x 8\"" to Action.Done("Calculated 7 x 8"),
            "done" to Action.Done(""),
        )
        for ((line, action) in cases) assertEquals(line, action, ActionLine.parse(line))
    }

    @Test
    fun bulletsNumberingAndMarkdown() {
        val cases = listOf(
            "- tap 12" to Action.Tap(12),
            "* tap 12" to Action.Tap(12),
            "• tap 12" to Action.Tap(12),
            "1. tap 12" to Action.Tap(12),
            "2) tap 12" to Action.Tap(12),
            "(3) tap 12" to Action.Tap(12),
            "Step 4: tap 12" to Action.Tap(12),
            "  - 5. `tap 12`" to Action.Tap(12),
            "**tap 12**" to Action.Tap(12),
            "`home`" to Action.Home,
            "> enter" to Action.Enter,
            "TAP 12" to Action.Tap(12),
            "Swipe Down" to Action.Swipe(SwipeDirection.down),
        )
        for ((line, action) in cases) assertEquals(line, action, ActionLine.parse(line))
    }

    @Test
    fun tapVariants() {
        val cases = listOf(
            "tap #12" to Action.Tap(12),
            "tap [12]" to Action.Tap(12),
            "tap(12)" to Action.Tap(12),
            "tap <12>" to Action.Tap(12),
            "tap: 12" to Action.Tap(12),
            "tap 12." to Action.Tap(12),
            "tap 12 (the 7 key)" to Action.Tap(12),
            "tap 12 - seven" to Action.Tap(12),
            "tap 12 # Seven" to Action.Tap(12),
            "tap 12 \"7\"" to Action.Tap(12),
            "tap 376, 870" to Action.TapPoint(376.0, 870.0),
            "tap_xy 376, 870" to Action.TapPoint(376.0, 870.0),
            "tap_xy 376,870" to Action.TapPoint(376.0, 870.0),
            "tap_xy(376, 870)" to Action.TapPoint(376.0, 870.0),
            "tap_xy (376, 870)." to Action.TapPoint(376.0, 870.0),
            "tap_xy [376, 870]" to Action.TapPoint(376.0, 870.0),
            "tap_xy x=376 y=870" to Action.TapPoint(376.0, 870.0),
            "tap_xy x: 376, y: 870" to Action.TapPoint(376.0, 870.0),
            "tap_xy 376 870 (equals)" to Action.TapPoint(376.0, 870.0),
            "tap-xy 376 870" to Action.TapPoint(376.0, 870.0),
            "TAP_XY 376 870" to Action.TapPoint(376.0, 870.0),
        )
        for ((line, action) in cases) assertEquals(line, action, ActionLine.parse(line))
    }

    @Test
    fun quotes() {
        val cases = listOf(
            "type 'hello'" to Action.TypeText("hello"),
            "type “hello”" to Action.TypeText("hello"),
            "type ‘hello’" to Action.TypeText("hello"),
            "type “hello\"" to Action.TypeText("hello"),
            "type \"say \\\"hi\\\" now\"" to Action.TypeText("say \"hi\" now"),
            "type \"back\\\\slash\"" to Action.TypeText("back\\slash"),
            "type \"two\\nlines\"" to Action.TypeText("two\nlines"),
            "type \"C:\\temp\"" to Action.TypeText("C:\\temp"),
            "say \"The film \"Dune\" is on\"" to Action.Say("The film \"Dune\" is on"),
            "say 'It's 56'" to Action.Say("It's 56"),
            "say ‘It’s 56’" to Action.Say("It’s 56"),
            "type \"she said 'no'\"" to Action.TypeText("she said 'no'"),
            "type \"\"" to Action.TypeText(""),
            "type \"  spaced  \"" to Action.TypeText("  spaced  "),
            "type \"unterminated" to Action.TypeText("unterminated"),
            "type(\"in parens\")" to Action.TypeText("in parens"),
            "type: \"after colon\"" to Action.TypeText("after colon"),
            "type \"hello\"." to Action.TypeText("hello"),
            "type \"a (b)\"" to Action.TypeText("a (b)"),
            "open \"Safari\"." to Action.Open("Safari"),
            "confirm \"\"" to Action.Confirm(""),
        )
        for ((line, action) in cases) assertEquals(line, action, ActionLine.parse(line))
    }

    @Test
    fun bareTextArguments() {
        val cases = listOf(
            "open Safari" to Action.Open("Safari"),
            "open Safari." to Action.Open("Safari"),
            "say It is 56." to Action.Say("It is 56"),
            "done." to Action.Done(""),
            "Done!" to Action.Done(""),
            "done: Calculated" to Action.Done("Calculated"),
            "confirm" to Action.Confirm(""),
            "confirm Pay 5 dollars" to Action.Confirm("Pay 5 dollars"),
            "wait" to Action.Wait(1.0),
            "wait 2s" to Action.Wait(2.0),
            "wait 1.5 seconds." to Action.Wait(1.5),
            "swipe 'up'" to Action.Swipe(SwipeDirection.up),
            "swipe(up)" to Action.Swipe(SwipeDirection.up),
            "home." to Action.Home,
            "enter()" to Action.Enter,
        )
        for ((line, action) in cases) assertEquals(line, action, ActionLine.parse(line))
    }

    @Test
    fun linesThatAreNotActions() {
        val lines = listOf(
            "", "   ", "```", "```text", "Here are the actions:", "Sure!", "<think>",
            "tap 12 would be the 7 key", "tap the 7 key", "Type the number", "type hello",
            "Enter the number", "home screen", "tap 0", "tap", "tap_xy 376", "swipe sideways",
            "swipe up to see more", "wait for the page", "open", "say", "tapped 12", "tap12",
            "12", "7 times 8 is 56", "Thinking: tap 12",
        )
        for (line in lines) assertNull(line, ActionLine.parse(line))
    }

    @Test
    fun formatIsCanonicalAndRoundTrips() {
        val actions = listOf(
            Action.Tap(3), Action.TapPoint(376.0, 870.0), Action.TapPoint(10.5, -2.0),
            Action.TypeText("a \"quoted\" \\ line\nnext"),
            Action.Enter, Action.Swipe(SwipeDirection.right), Action.Home, Action.Open("Calculator"),
            Action.Wait(1.5), Action.Confirm("Delete the alarm"), Action.Say("It's 56"),
            Action.Done("Done it"), Action.Done(""),
        )
        assertEquals("tap_xy 376 870", ActionLine.format(Action.TapPoint(376.0, 870.0)))
        assertEquals("type \"say \\\"hi\\\"\"", ActionLine.format(Action.TypeText("say \"hi\"")))
        assertEquals("done", ActionLine.format(Action.Done("")))
        for (action in actions) {
            val formatted = ActionLine.format(action)
            assertEquals(formatted, action, ActionLine.parse(formatted))
        }
    }
}
