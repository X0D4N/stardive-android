package com.stardive.android

import com.stardive.android.agentloop.RiskGate
import com.stardive.android.protocol.Action
import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.ScreenElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The behaviours `Core/AgentLoop/Tests/AgentLoopTests/RiskGateTests.swift` pins down, checked here
 * against the port: what counts as a committing tap, what never does, and when Return sends.
 */
class RiskGateTest {

    private fun screen(vararg elements: ScreenElement) = Observation(
        jpeg = null, width = 400.0, height = 800.0, elements = elements.toList(),
    )

    private fun element(index: Int, kind: String, label: String, identifier: String = "", x: Double = 0.0, y: Double = 0.0) =
        ScreenElement(index, kind, label, identifier, x, y, 100.0, 40.0)

    @Test
    fun aSendButtonIsRisky() {
        val send = element(1, "Button", "Send")
        assertEquals("Tap Send", RiskGate.risk(Action.Tap(1), screen(send)))
    }

    @Test
    fun aTwoWordPhraseIsRiskyAndASimilarWordIsNot() {
        assertEquals("Tap Place Order", RiskGate.risk(Action.Tap(1), screen(element(1, "Button", "Place Order"))))
        assertNull(RiskGate.risk(Action.Tap(1), screen(element(1, "Button", "Posts"))))
        assertNull(RiskGate.risk(Action.Tap(1), screen(element(1, "Button", "Payments"))))
    }

    @Test
    fun camelCaseIdentifiersAreSplitIntoWords() {
        val unnamed = element(1, "Button", "", "sendButton")
        assertEquals("Tap sendButton", RiskGate.risk(Action.Tap(1), screen(unnamed)))
    }

    @Test
    fun keysTextFieldsAndSwitchesAreNeverRisky() {
        assertNull(RiskGate.risk(Action.Tap(1), screen(element(1, "Key", "Delete"))))
        assertNull(RiskGate.risk(Action.Tap(1), screen(element(1, "TextField", "Reply"))))
        assertNull(RiskGate.risk(Action.Tap(1), screen(element(1, "Switch", "Send"))))
    }

    @Test
    fun aLongLabelIsContentAndOnlyItsIdentifierIsChecked() {
        val preview = element(1, "Button", "Tap to confirm your order was placed today")
        assertNull(RiskGate.risk(Action.Tap(1), screen(preview)))
        val sameWithIdentifier = element(1, "Button", "Tap to confirm your order was placed today", "payNow")
        assertEquals("Tap Tap to confirm your order was placed today", RiskGate.risk(Action.Tap(1), screen(sameWithIdentifier)))
    }

    @Test
    fun aTapOnAChildTextInsideAPayButtonIsRisky() {
        val button = ScreenElement(1, "Button", "Pay", "", 0.0, 0.0, 200.0, 60.0)
        val price = ScreenElement(2, "StaticText", "$12.00", "", 20.0, 20.0, 60.0, 20.0)
        assertEquals("Tap Pay", RiskGate.risk(Action.Tap(2), screen(button, price)))
    }

    @Test
    fun returnSendsOnAMessagingScreenButNotOnASearchField() {
        val messageBox = element(1, "TextField", "Message")
        assertEquals("Send with the Return key", RiskGate.risk(Action.Enter, screen(messageBox)))
        val search = element(1, "TextField", "Search")
        assertNull(RiskGate.risk(Action.Enter, screen(search)))
    }

    @Test
    fun deleteIsRiskyAndRemoveIsRisky() {
        assertEquals("Tap Delete", RiskGate.risk(Action.Tap(1), screen(element(1, "Button", "Delete"))))
        assertEquals("Tap Remove", RiskGate.risk(Action.Tap(1), screen(element(1, "Button", "Remove"))))
    }

    @Test
    fun otherActionsAreNeverRisky() {
        val send = screen(element(1, "Button", "Send"))
        assertNull(RiskGate.risk(Action.TypeText("hello"), send))
        assertNull(RiskGate.risk(Action.Home, send))
        assertNull(RiskGate.risk(Action.Say("hi"), send))
    }

    @Test
    fun wordsSplitsCamelCaseAndPunctuation() {
        assertEquals(listOf("send", "button"), RiskGate.words("sendButton"))
        assertEquals(listOf("place", "order"), RiskGate.words("Place Order"))
        assertEquals(listOf("delete"), RiskGate.words("Delete!"))
    }
}
