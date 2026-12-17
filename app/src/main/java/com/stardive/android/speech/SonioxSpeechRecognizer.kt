package com.stardive.android.speech

import com.stardive.android.protocol.SpeechEvent
import com.stardive.android.protocol.SpeechRecognizing
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Streaming speech recognition with Soniox's real-time API. Ported from
 * `Core/SonioxSpeech/Sources/SonioxSpeech/SonioxSpeechRecognizer.swift`.
 *
 * Feed it mono 16-bit little-endian PCM. It emits [SpeechEvent.Partial] with the text of the
 * utterance in progress whenever that text changes, and [SpeechEvent.Utterance] once per
 * utterance when Soniox's endpoint marker arrives.
 *
 * Audio appended before [start] returns, or while a connection is being replaced, is buffered and
 * sent in order. A session may last for hours with long silences: the recognizer pings Soniox
 * every 5 s, which keeps the stream within its idle timeout and detects a dead connection. When a
 * stream ends unexpectedly, or Soniox ends it, the recognizer opens a new one and resends the
 * audio Soniox had not yet finalized, so nothing is lost or transcribed twice. It emits
 * [SpeechEvent.Failed] only when Soniox refuses the session (bad key, exhausted balance, invalid
 * settings), or after 5 minutes of audio have piled up with no connection.
 *
 * One recognizer runs one session: after [stop] or a failure, create a new one to listen again.
 */
class SonioxSpeechRecognizer(
    apiKey: String,
    model: String = DEFAULT_MODEL,
    languageHints: List<String> = listOf("en"),
    endpoint: SonioxEndpointSettings = SonioxEndpointSettings(),
) : SpeechRecognizing {

    private val session = SonioxSession(
        SonioxSession.Settings(apiKey, model, languageHints, endpoint),
    )

    override val events: Flow<SpeechEvent> = session.events.receiveAsFlow()

    /** Opens the first stream and returns once Soniox has answered it. */
    override suspend fun start(sampleRate: Double) {
        session.start(sampleRate)
    }

    /** Adds mono 16-bit little-endian PCM at the rate given to [start]. Never blocks. */
    override fun append(pcm16: ByteArray) {
        session.append(pcm16)
    }

    /** Sends the audio already appended, waits for Soniox to transcribe it, and finishes [events]. */
    override suspend fun stop() {
        session.stop()
    }

    /** Ends the session at once, without waiting for transcripts. */
    suspend fun cancel() {
        session.cancel()
    }

    companion object {
        /** Soniox Realtime v6, its model for live dictation. */
        const val DEFAULT_MODEL = "stt-rt-v6"
    }
}
