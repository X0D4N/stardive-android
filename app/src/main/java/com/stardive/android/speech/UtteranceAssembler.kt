package com.stardive.android.speech

import com.stardive.android.protocol.SpeechEvent

/**
 * Turns Soniox's token stream into speech events: a partial whenever the text of the utterance in
 * progress changes, and one utterance per endpoint. Ported from
 * `Core/SonioxSpeech/Sources/SonioxSpeech/UtteranceAssembler.swift`.
 *
 * The utterance in progress is its final tokens followed by the latest non-final ones. It ends at
 * Soniox's `<end>` or `<fin>` marker, or locally when its text has not changed for the fallback
 * delay. Time is passed in, so tests drive the fallback with their own instants.
 */
class UtteranceAssembler(private val fallbackDelayMs: Long?) {
    private var finalText = ""
    private var provisionalText = ""

    /** The last partial emitted, or "" once the utterance it belonged to has ended. */
    private var shownText = ""
    private var lastChange: Long? = null

    /**
     * After a local endpoint: tokens up to the `<fin>` that answers its finalize request repeat
     * the utterance already emitted.
     */
    private var discardingUntilFinalized = false

    /**
     * After a stream restart: the new stream re-transcribes audio whose words are already shown,
     * so partials that only regrow the shown text are held back.
     */
    private var regrowing = false

    /**
     * After a stream restart that kept final words: Soniox begins each stream's text without a
     * leading space, so the new stream's first word needs one to stay apart from those words.
     */
    private var separateNextWord = false

    /** The text of the utterance in progress, trimmed. */
    val text: String get() = (finalText + provisionalText).trim()

    /** When the fallback will end the utterance in progress, if it has any text. */
    val fallbackDeadline: Long?
        get() {
            val delay = fallbackDelayMs ?: return null
            val change = lastChange ?: return null
            if (text.isEmpty()) return null
            return change + delay
        }

    /** Applies the tokens of one response received at `now` and returns the events to emit, in order. */
    fun consume(tokens: List<SonioxToken>, now: Long): List<SpeechEvent> {
        val events = mutableListOf<SpeechEvent>()
        val before = text
        provisionalText = ""
        for (token in tokens) {
            if (discardingUntilFinalized) {
                if (token.isFinal && token.text == SonioxToken.FINALIZE_MARKER) discardingUntilFinalized = false
                continue
            }
            if (token.isMarker) {
                if (token.isFinal) endUtterance()?.let { events += it }
            } else if (token.isFinal) {
                finalText += separated(token.text)
                if (token.text.isNotEmpty()) separateNextWord = false
            } else {
                provisionalText += if (provisionalText.isEmpty()) separated(token.text) else token.text
            }
        }
        val current = text
        // A new utterance that began in this response starts its own clock.
        if (current != before || lastChange == null) lastChange = now
        if (current != shownText && !(regrowing && shownText.startsWith(current))) {
            regrowing = false
            shownText = current
            events += SpeechEvent.Partial(current)
        }
        return events
    }

    /**
     * Ends the utterance in progress if its text has not changed since `now - fallbackDelay`. The
     * caller sends Soniox a finalize request with it; Soniox then re-sends this utterance's words
     * as final tokens up to a `<fin>` marker, and those are dropped.
     */
    fun expireFallback(now: Long): SpeechEvent? {
        val deadline = fallbackDeadline ?: return null
        if (now < deadline) return null
        discardingUntilFinalized = true
        return endUtterance(includingProvisional = true)
    }

    /**
     * A replacement stream started at `now`. It is sent the previous stream's unconfirmed audio,
     * which produced the tentative words, so they are forgotten and transcribed afresh.
     */
    fun streamRestarted(now: Long) {
        provisionalText = ""
        discardingUntilFinalized = false
        regrowing = true
        separateNextWord = finalText.lastOrNull()?.isWhitespace()?.not() ?: false
        lastChange = now
    }

    /** Ends the session: whatever text is pending becomes the last utterance. */
    fun finish(): SpeechEvent? = endUtterance(includingProvisional = true)

    private fun endUtterance(includingProvisional: Boolean = false): SpeechEvent? {
        val utterance = (if (includingProvisional) finalText + provisionalText else finalText).trim()
        finalText = ""
        provisionalText = ""
        shownText = ""
        regrowing = false
        separateNextWord = false
        lastChange = null
        // A stray "." or "?" is not something the user said.
        if (!utterance.any { it.isLetterOrDigit() }) return null
        return SpeechEvent.Utterance(utterance)
    }

    /**
     * `text` with a space in front when it begins the first word of a replacement stream that
     * continues final words. Punctuation and text that already starts with a space are left alone.
     */
    private fun separated(text: String): String {
        val first = text.firstOrNull()
        if (!separateNextWord || first == null || !first.isLetterOrDigit()) return text
        return " $text"
    }
}
