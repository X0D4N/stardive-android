package com.stardive.android

import com.stardive.android.protocol.SpeechEvent
import com.stardive.android.speech.SonioxServerMessage
import com.stardive.android.speech.SonioxToken
import com.stardive.android.speech.UtteranceAssembler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The cases of `Core/SonioxSpeech/Tests/SonioxSpeechTests/UtteranceAssemblerTests.swift`,
 * including the three recorded sessions it replays, so the Android assembler is checked against
 * real Soniox output rather than against a guess at it.
 */
class UtteranceAssemblerTest {

    /** Feeds a recorded session's transcripts to an assembler at their recorded times. */
    private fun replay(name: String, fallbackDelayMs: Long? = null): List<SpeechEvent> {
        val text = javaClass.classLoader!!.getResourceAsStream("soniox/$name.json")!!.bufferedReader().readText()
        val received = JSONObject(text).getJSONArray("received")
        val assembler = UtteranceAssembler(fallbackDelayMs)
        val events = mutableListOf<SpeechEvent>()
        for (index in 0 until received.length()) {
            val message = received.getJSONObject(index)
            val parsed = SonioxServerMessage.parse(message.getString("text"))
            if (parsed !is SonioxServerMessage.Transcript) continue
            events += assembler.consume(parsed.transcript.tokens, message.getDouble("t").toLong())
        }
        return events
    }

    private fun utterances(events: List<SpeechEvent>) = events.filterIsInstance<SpeechEvent.Utterance>()

    // MARK: Recorded sessions

    @Test
    fun recordedSessionYieldsGrowingPartialsThenOneUtterance() {
        assertEquals(
            listOf(
                SpeechEvent.Partial("Open"),
                SpeechEvent.Partial("Open the"),
                SpeechEvent.Partial("Open the cal"),
                SpeechEvent.Partial("Open the calcul"),
                SpeechEvent.Partial("Open the calculator"),
                SpeechEvent.Partial("Open the calculator and"),
                SpeechEvent.Partial("Open the calculator and add"),
                SpeechEvent.Partial("Open the calculator and add 2"),
                SpeechEvent.Utterance("Open the calculator and add 2 plus 2."),
            ),
            replay("default-endpoint"),
        )
    }

    @Test
    fun recordedPauseYieldsTwoUtterances() {
        val events = replay("two-utterances")
        assertEquals(
            listOf(SpeechEvent.Utterance("Open the calculator."), SpeechEvent.Utterance("And add 2 plus 2.")),
            utterances(events),
        )
        assertEquals(SpeechEvent.Partial("Open"), events.first())
    }

    @Test
    fun endAndFinMarkersInOneResponseEndOneUtterance() {
        assertEquals(
            listOf(SpeechEvent.Utterance("Open the calculator and add 2 plus 2.")),
            utterances(replay("finalize")),
        )
    }

    // MARK: Assembly

    @Test
    fun anUtteranceCanEndMidResponse() {
        val assembler = UtteranceAssembler(null)
        val events = assembler.consume(
            listOf(
                SonioxToken("Call", true), SonioxToken(" Sam", true),
                SonioxToken("<end>", true), SonioxToken(" Then", false),
            ),
            0,
        )
        assertEquals(listOf(SpeechEvent.Utterance("Call Sam"), SpeechEvent.Partial("Then")), events)
    }

    @Test
    fun retractedTextClearsThePartial() {
        val assembler = UtteranceAssembler(null)
        assertEquals(listOf(SpeechEvent.Partial("Uh")), assembler.consume(listOf(SonioxToken("Uh", false)), 0))
        assertEquals(listOf(SpeechEvent.Partial("")), assembler.consume(emptyList(), 100))
        assertEquals(emptyList<SpeechEvent>(), assembler.consume(emptyList(), 200))
    }

    @Test
    fun unchangedTextEmitsNothing() {
        val assembler = UtteranceAssembler(null)
        assembler.consume(listOf(SonioxToken("Open", false)), 0)
        assertEquals(emptyList<SpeechEvent>(), assembler.consume(listOf(SonioxToken("Open", true)), 100))
    }

    @Test
    fun endpointWithoutWordsEmitsNoUtterance() {
        val assembler = UtteranceAssembler(null)
        assertEquals(emptyList<SpeechEvent>(), assembler.consume(listOf(SonioxToken(" ", true), SonioxToken("<end>", true)), 0))
        assertEquals(emptyList<SpeechEvent>(), assembler.consume(listOf(SonioxToken(".", true), SonioxToken("<end>", true)), 10))
    }

    @Test
    fun restartedStreamKeepsFinalWordsAndForgetsTentativeOnes() {
        val assembler = UtteranceAssembler(null)
        assembler.consume(listOf(SonioxToken("Open", true), SonioxToken(" the", false)), 0)
        assembler.streamRestarted(100)
        assertEquals("Open", assembler.text)
        assertEquals(
            listOf(SpeechEvent.Utterance("Open the app")),
            assembler.consume(
                listOf(SonioxToken(" the", true), SonioxToken(" app", true), SonioxToken("<end>", true)),
                500,
            ),
        )
    }

    @Test
    fun aRestartedStreamsFirstWordIsSeparatedFromTheFinalWords() {
        val assembler = UtteranceAssembler(null)
        assertEquals(
            listOf(SpeechEvent.Partial("Open the")),
            assembler.consume(listOf(SonioxToken("Open", true), SonioxToken(" the", false)), 0),
        )
        assembler.streamRestarted(100)
        assertEquals("the shown text is regrown", emptyList<SpeechEvent>(), assembler.consume(listOf(SonioxToken("the", false)), 200))
        assertEquals("Open the", assembler.text)
        assertEquals(
            listOf(SpeechEvent.Partial("Open the calculator")),
            assembler.consume(
                listOf(SonioxToken("the", true), SonioxToken(" cal", true), SonioxToken("culator", true)),
                300,
            ),
        )
        assertEquals(
            listOf(SpeechEvent.Utterance("Open the calculator.")),
            assembler.consume(listOf(SonioxToken(".", true), SonioxToken("<end>", true)), 400),
        )

        // Punctuation starting a replacement stream stays attached.
        assembler.consume(listOf(SonioxToken("Call", true), SonioxToken(" Sam", true)), 500)
        assembler.streamRestarted(600)
        assertEquals(
            listOf(SpeechEvent.Utterance("Call Sam.")),
            assembler.consume(listOf(SonioxToken(".", true), SonioxToken("<end>", true)), 700),
        )
    }

    @Test
    fun aRestartedStreamCatchingUpDoesNotShrinkThePartial() {
        val assembler = UtteranceAssembler(null)
        assembler.consume(listOf(SonioxToken("Open", false), SonioxToken(" the", false)), 0)
        assembler.streamRestarted(100)
        assertEquals(emptyList<SpeechEvent>(), assembler.consume(emptyList(), 200))
        assertEquals(emptyList<SpeechEvent>(), assembler.consume(listOf(SonioxToken("Open", false)), 300))
        assertEquals(
            listOf(SpeechEvent.Partial("Open the app")),
            assembler.consume(listOf(SonioxToken("Open", false), SonioxToken(" the", false), SonioxToken(" app", false)), 400),
        )
        // Caught up: shorter text is news again.
        assertEquals(listOf(SpeechEvent.Partial("Open")), assembler.consume(listOf(SonioxToken("Open", false)), 500))
    }

    @Test
    fun aRestartedStreamGetsAFreshFallbackDelay() {
        val assembler = UtteranceAssembler(2000)
        assembler.consume(listOf(SonioxToken("Open", true)), 0)
        assembler.streamRestarted(5000)
        assertEquals(7000L, assembler.fallbackDeadline)
    }

    @Test
    fun finishTurnsPendingTextIntoTheLastUtterance() {
        val assembler = UtteranceAssembler(null)
        assembler.consume(listOf(SonioxToken("Go", true), SonioxToken(" home ", false)), 0)
        assertEquals(SpeechEvent.Utterance("Go home"), assembler.finish())
        assertNull(assembler.finish())
    }

    // MARK: Local fallback endpoint

    @Test
    fun fallbackEndsTheUtteranceWhenTextStopsChanging() {
        val assembler = UtteranceAssembler(2000)
        assembler.consume(listOf(SonioxToken("Open", true), SonioxToken(" Notes", false)), 1000)
        assertEquals(3000L, assembler.fallbackDeadline)
        assertNull(assembler.expireFallback(2999))
        assertEquals(SpeechEvent.Utterance("Open Notes"), assembler.expireFallback(3000))
        assertNull(assembler.fallbackDeadline)
    }

    @Test
    fun eachChangeRestartsTheFallbackDelay() {
        val assembler = UtteranceAssembler(2000)
        assembler.consume(listOf(SonioxToken("Open", false)), 0)
        assembler.consume(listOf(SonioxToken("Open", false)), 1500)
        assertEquals("a repeated token is not new text", 2000L, assembler.fallbackDeadline)
        assembler.consume(listOf(SonioxToken("Open", false), SonioxToken(" Maps", false)), 1800)
        assertEquals(3800L, assembler.fallbackDeadline)
    }
}
