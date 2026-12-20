package com.stardive.android

import com.stardive.android.speech.AudioLedger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The cases of `Core/SonioxSpeech/Tests/SonioxSpeechTests/AudioLedgerTests.swift`: what is resent
 * after a reconnection, and what is forgotten, must be the same here as in Swift.
 */
class AudioLedgerTest {

    /** `count` bytes that depend on `seed`, so a wrong slice shows up as a wrong byte. */
    private fun audio(count: Int, seed: Int = 0): ByteArray = ByteArray(count) { ((it + seed) and 0xFF).toByte() }

    private fun join(frames: List<ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (frame in frames) out.write(frame)
        return out.toByteArray()
    }

    @Test
    fun audioAppendedBeforeAStreamGoesOutFirstAndInOrder() {
        val ledger = AudioLedger(replayLimit = 1_000_000)
        ledger.append(audio(100, seed = 1))
        ledger.append(audio(50, seed = 2))
        assertEquals(150, ledger.backlog)
        assertArrayEquals(audio(100, seed = 1) + audio(50, seed = 2), join(ledger.beginStream()))
        assertEquals(0, ledger.backlog)
        ledger.append(audio(30, seed = 3))
        assertArrayEquals(audio(30, seed = 3), join(ledger.takeUnsent()))
        assertEquals(0, ledger.takeUnsent().size)
    }

    @Test
    fun largeBacklogsAreSplitIntoFrames() {
        val ledger = AudioLedger(replayLimit = 1_000_000, maxFrame = 64)
        ledger.append(audio(150))
        assertEquals(listOf(64, 64, 22), ledger.beginStream().map { it.size })
    }

    @Test
    fun aNewStreamResendsOnlyWhatWasNotConfirmed() {
        val ledger = AudioLedger(replayLimit = 1_000_000)
        val sent = audio(1000)
        ledger.append(sent)
        ledger.beginStream()
        ledger.confirm(streamByte = 600)
        ledger.streamEnded()
        ledger.append(audio(10, seed = 9))
        assertEquals(410, ledger.backlog)
        assertArrayEquals(sent.copyOfRange(600, 1000) + audio(10, seed = 9), join(ledger.beginStream()))

        // Offsets on the new stream count from its own start.
        ledger.confirm(streamByte = 400)
        ledger.streamEnded()
        assertArrayEquals(audio(10, seed = 9), join(ledger.beginStream()))
    }

    @Test
    fun confirmationCannotReachPastWhatWasSent() {
        val ledger = AudioLedger(replayLimit = 1_000_000)
        ledger.append(audio(100))
        ledger.beginStream()
        ledger.append(audio(50, seed = 4))
        ledger.confirm(streamByte = 10_000)
        assertArrayEquals(audio(50, seed = 4), join(ledger.takeUnsent()))
    }

    @Test
    fun anUtteranceEmittedLocallyConfirmsAllSentAudio() {
        val ledger = AudioLedger(replayLimit = 1_000_000)
        ledger.append(audio(100))
        ledger.beginStream()
        ledger.confirmSent()
        ledger.append(audio(20, seed = 5))
        ledger.takeUnsent()
        // The stream's offsets still line up after the local confirmation.
        ledger.confirm(streamByte = 110)
        ledger.streamEnded()
        assertArrayEquals(audio(20, seed = 5).copyOfRange(10, 20), join(ledger.beginStream()))
    }

    @Test
    fun onlyTheReplayLimitOfSentAudioIsKept() {
        val ledger = AudioLedger(replayLimit = 300)
        ledger.append(audio(1000))
        ledger.beginStream()
        ledger.confirm(streamByte = 800)
        ledger.streamEnded()
        assertArrayEquals(audio(1000).copyOfRange(800, 1000), join(ledger.beginStream()))
    }
}
