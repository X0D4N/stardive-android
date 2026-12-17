package com.stardive.android.speech

/**
 * The audio Soniox has not yet confirmed: what went out on a stream but is not yet covered by
 * final tokens, followed by what has not been sent. When a stream fails, all of it goes out again
 * on the next one, so a reconnection loses nothing that was not already transcribed. Ported from
 * `Core/SonioxSpeech/Sources/SonioxSpeech/AudioLedger.swift`.
 */
class AudioLedger(private val replayLimit: Int, private val maxFrame: Int = 64_000) {
    /** Unconfirmed audio, oldest first. */
    private var audio = ByteArray(0)

    /** How many leading bytes of `audio` have gone out on some stream. */
    private var sentCount = 0

    /** Whether a stream is open. While one is, `audio` begins at byte [streamOffset] of it. */
    private var onStream = false
    private var streamOffset = 0

    /** Bytes the next stream will be sent before any new audio. */
    val backlog: Int get() = if (onStream) audio.size - sentCount else audio.size

    fun append(chunk: ByteArray) {
        audio += chunk
    }

    /** Starts a stream: returns all unconfirmed audio as frames to send on it, in order. */
    fun beginStream(): List<ByteArray> {
        onStream = true
        streamOffset = 0
        sentCount = 0
        return takeUnsent()
    }

    /** Returns the audio appended since it was last taken, as frames to send on the open stream. */
    fun takeUnsent(): List<ByteArray> {
        check(onStream) { "takeUnsent() needs an open stream" }
        val frames = mutableListOf<ByteArray>()
        var start = sentCount
        while (start < audio.size) {
            val end = minOf(start + maxFrame, audio.size)
            frames += audio.copyOfRange(start, end)
            start = end
        }
        sentCount = audio.size
        if (sentCount > replayLimit) drop(sentCount - replayLimit)
        return frames
    }

    /** Soniox has final tokens for the open stream's audio up to byte [streamByte]. */
    fun confirm(streamByte: Int) {
        if (!onStream) return
        drop(minOf(maxOf(0, streamByte - streamOffset), sentCount))
    }

    /** Everything sent so far is accounted for: an utterance was emitted without waiting. */
    fun confirmSent() {
        drop(sentCount)
    }

    /** The stream closed: its unconfirmed audio waits for the next stream. */
    fun streamEnded() {
        onStream = false
    }

    private fun drop(count: Int) {
        if (count <= 0) return
        audio = audio.copyOfRange(count, audio.size)
        sentCount -= count
        streamOffset += count
    }
}
