package com.stardive.android

import com.stardive.android.agentloop.LocalCommand
import com.stardive.android.agentloop.Transcript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The comparisons `Core/AgentLoop/Sources/AgentLoop/Transcript.swift` and `LocalCommand.swift`
 * make, checked against the port.
 */
class TranscriptTest {

    @Test
    fun wordsIgnoreCaseAndPunctuation() {
        assertEquals(listOf("open", "the", "calculator"), Transcript.words("Open, the Calculator!"))
        assertEquals(listOf("its", "56"), Transcript.words("it's 56"))
    }

    @Test
    fun aCutOffLastWordStillExtends() {
        assertTrue(Transcript.extends("open Google Translate", "open Google Trans"))
        assertTrue(Transcript.extends("open google translate", "open Google Translate"))
        assertFalse(Transcript.extends("open Google", "open Google Translate"))
        assertFalse(Transcript.extends("open Maps", "open Google"))
    }

    @Test
    fun aTranscriptCanEndInsideAName() {
        assertTrue(Transcript.endsInside("open Google", "Google Translate"))
        assertTrue(Transcript.endsInside("open the calc", "Calculator"))
        assertFalse(Transcript.endsInside("open Maps", "Calculator"))
    }

    @Test
    fun localCommandsAreTheWholeUtteranceOnly() {
        assertEquals(LocalCommand.stop, LocalCommand.parse("Stop!"))
        assertEquals(LocalCommand.stop, LocalCommand.parse("please stop"))
        assertEquals(LocalCommand.stop, LocalCommand.parse("stop stop stop"))
        assertEquals(LocalCommand.stop, LocalCommand.parse("Never mind"))
        assertEquals(LocalCommand.home, LocalCommand.parse("go home"))
        assertEquals(LocalCommand.scrollDown, LocalCommand.parse("scroll down"))
        assertEquals(LocalCommand.scrollUp, LocalCommand.parse("Scroll up, please"))
        assertNull(LocalCommand.parse("stop the timer"))
        assertNull(LocalCommand.parse("scroll down and tap Save"))
        assertNull(LocalCommand.parse("go back"))
    }
}
