package com.stardive.android.speech

import org.json.JSONObject

/**
 * What this client sends to Soniox's real-time API and what it reads back. Ported from
 * `Core/SonioxSpeech/Sources/SonioxSpeech/SonioxMessages.swift`.
 */
object SonioxRequest {
    const val URL = "wss://stt-rt.soniox.com/transcribe-websocket"

    /** The first message of every stream: raw mono 16-bit little-endian PCM with endpoint detection. */
    fun start(model: String, languageHints: List<String>, sampleRate: Int, endpoint: SonioxEndpointSettings): String {
        val json = JSONObject()
        json.put("model", model)
        json.put("audio_format", "pcm_s16le")
        json.put("sample_rate", sampleRate)
        json.put("num_channels", 1)
        if (languageHints.isNotEmpty()) json.put("language_hints", org.json.JSONArray(languageHints))
        json.put("enable_endpoint_detection", true)
        json.put("max_endpoint_delay_ms", endpoint.maxDelayMs)
        json.put("endpoint_sensitivity", endpoint.sensitivity)
        json.put("endpoint_latency_adjustment_level", endpoint.latencyAdjustmentLevel)
        return json.toString()
    }

    /** Asks for a pong, which proves the connection is alive and resets Soniox's idle timeout. */
    fun ping(id: Int): String = JSONObject().put("type", "ping").put("id", id).toString()

    /** Asks Soniox to finalize all audio sent so far; it answers with a `<fin>` token. */
    val finalize: String = JSONObject().put("type", "finalize").toString()

    /** An empty text frame ends the stream; Soniox answers with a `finished` response and closes. */
    const val END_OF_STREAM = ""
}

/** How quickly an utterance ends after the user stops speaking. */
class SonioxEndpointSettings(
    /** Soniox's `endpoint_latency_adjustment_level`, 0 to 3. */
    val latencyAdjustmentLevel: Int = 2,
    /** Soniox's `endpoint_sensitivity`, -1.0 to 1.0. */
    val sensitivity: Double = 0.3,
    /** Soniox's `max_endpoint_delay_ms`: 500 ms to 3 s. */
    val maxDelayMs: Int = 1500,
    /** The local fallback: seconds of unchanged text that end an utterance here. */
    val fallbackDelayMs: Long? = 2000,
)

/** One recognized piece of text. */
class SonioxToken(val text: String, val isFinal: Boolean) {
    val isMarker: Boolean get() = text == ENDPOINT_MARKER || text == FINALIZE_MARKER

    companion object {
        const val ENDPOINT_MARKER = "<end>"
        const val FINALIZE_MARKER = "<fin>"
    }
}

/** A transcription response. */
class SonioxTranscript(
    val tokens: List<SonioxToken>,
    /** Milliseconds of the stream's audio, from its start, that Soniox has turned into final tokens. */
    val finalAudioMs: Double,
    /** The last response of a stream that the client ended. */
    val finished: Boolean,
)

/** An error Soniox reported. */
class SonioxServiceError(val code: Int, val message: String) {
    /**
     * Whether a new stream may succeed. 400 to 403 mean the request, key or account is wrong; the
     * rest end this stream but not the next one.
     */
    val isRetryable: Boolean get() = code !in 400..403
}

sealed class SonioxServerMessage {
    class Transcript(val transcript: SonioxTranscript) : SonioxServerMessage()
    class Pong(val id: Int?) : SonioxServerMessage()
    class Error(val error: SonioxServiceError) : SonioxServerMessage()

    companion object {
        /** Reads one text frame. Null for message types this client does not use. */
        fun parse(text: String): SonioxServerMessage? {
            val wire = JSONObject(text)
            if (wire.has("error_code") && !wire.isNull("error_code")) {
                return Error(SonioxServiceError(wire.optInt("error_code"), wire.optString("error_message", "")))
            }
            if (wire.has("type") && !wire.isNull("type")) {
                return if (wire.optString("type") == "pong") {
                    Pong(if (wire.has("id")) wire.optInt("id") else null)
                } else {
                    null
                }
            }
            val tokens = mutableListOf<SonioxToken>()
            val array = wire.optJSONArray("tokens")
            if (array != null) {
                for (index in 0 until array.length()) {
                    val token = array.optJSONObject(index) ?: continue
                    tokens += SonioxToken(token.optString("text", ""), token.optBoolean("is_final", false))
                }
            }
            return Transcript(
                SonioxTranscript(
                    tokens = tokens,
                    finalAudioMs = wire.optDouble("final_audio_proc_ms", 0.0),
                    finished = wire.optBoolean("finished", false),
                ),
            )
        }
    }
}

/** Why a recognizer could not start or had to give up. */
sealed class SonioxError(message: String) : Exception(message) {
    /** Soniox refused the session for a reason retrying will not fix. */
    class Refused(val code: Int, val detail: String) :
        SonioxError("Soniox refused the session ($code): $detail")

    class InvalidSampleRate(val rate: Double) :
        SonioxError("The sample rate must be a positive whole number of hertz, not $rate.")

    data object AlreadyStarted : SonioxError("The recognizer has already started; create a new one to listen again.")

    data object Stopped : SonioxError("The recognizer was stopped before Soniox accepted the session.")

    class UnreadableMessage(val prefix: String) :
        SonioxError("Soniox sent a message this client cannot read: $prefix")

    class Unreachable(val seconds: Int) :
        SonioxError("Soniox has been unreachable for over $seconds s of audio; speech recognition stopped.")

    val description: String get() = message ?: toString()
}
