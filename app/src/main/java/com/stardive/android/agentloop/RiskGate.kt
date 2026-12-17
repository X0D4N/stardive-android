package com.stardive.android.agentloop

import com.stardive.android.protocol.Action
import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.ScreenElement

/**
 * The deterministic check, outside the model, for actions that send, post, pay, buy or delete.
 * Ported unchanged from `Core/AgentLoop/Sources/AgentLoop/RiskGate.swift`.
 *
 * The loop runs a cancellable countdown before any action this gate flags, whether or not the
 * model asked for one with `confirm`.
 *
 * Taps are judged by every listed element under the point touched (the centre of the element for
 * `tap`), because a tap on the price text inside a "Pay" button presses the button. An element's
 * label and identifier are split into words, so "sendButton" and "Place Order" match and "Posts"
 * or "Payments" do not. Three kinds of element are never flagged, and a tap aimed at one is never
 * risky: keys, text fields (tapping "Reply" or "Message" only focuses it) and switches. A label
 * longer than [longestControlName] words is content, such as a mail preview that happens to say
 * "confirm", and only its identifier is checked.
 *
 * `enter` has no target element, and whether Return sends depends on the app. It is flagged when
 * the observed screen looks like a place where Return commits something: a control named for
 * sending or paying is visible, or a text field is named like a message box ("Message",
 * "Reply", "Add a comment"). A text field's label is read whatever its length, because a phone
 * client may append the field's contents to its name. A search field on a screen with none of
 * those is not flagged, so ordinary searches run without a countdown. Where Return only adds a
 * line the countdown is a false alarm that costs three seconds; that is the side this gate errs
 * on.
 */
object RiskGate {
    /** What is about to happen, when `action` needs a countdown; null when it does not. */
    fun risk(action: Action, observation: Observation): String? = when (action) {
        is Action.Tap, is Action.TapPoint -> {
            val target = observation.target(action)
            val point = observation.point(action)
            if (target == null || isNeverRisky(target) || point == null) {
                null
            } else {
                val risky = observation.elementsAt(point.first, point.second).firstOrNull { element ->
                    !isNeverRisky(element) && names(element).any { mentions(it, committing) || mentions(it, deleting) }
                }
                risky?.let { "Tap ${if (it.label.isEmpty()) it.identifier else it.label}" }
            }
        }
        Action.Enter -> if (commitsOnReturn(observation)) "Send with the Return key" else null
        else -> null
    }

    const val longestControlName = 6

    /** Words and phrases that name sending, posting, paying or buying. */
    private val committing = listOf(
        listOf("send"), listOf("resend"), listOf("post"), listOf("repost"), listOf("reply"), listOf("tweet"),
        listOf("retweet"), listOf("publish"), listOf("submit"), listOf("pay"), listOf("buy"), listOf("purchase"),
        listOf("subscribe"), listOf("donate"), listOf("checkout"), listOf("transfer"), listOf("confirm"),
        listOf("place", "order"), listOf("order", "now"), listOf("complete", "order"),
    )

    /** Words that name destroying something. */
    private val deleting = listOf(listOf("delete"), listOf("remove"), listOf("erase"), listOf("trash"))

    /** Words in a text field's name that mark it as a message or comment box. */
    private val messaging = listOf(
        listOf("message"), listOf("imessage"), listOf("reply"), listOf("comment"), listOf("chat"), listOf("send"),
        listOf("post"), listOf("tweet"),
    )

    private fun isNeverRisky(element: ScreenElement): Boolean = element.isKey || element.isTextInput || element.isToggle

    private fun commitsOnReturn(observation: Observation): Boolean = observation.elements.any { element ->
        val vocabulary = if (element.isTextInput) messaging else committing
        !element.isToggle && names(element).any { mentions(it, vocabulary) }
    }

    /**
     * The word lists that name an element: its label, unless that is long enough to be content and
     * the element is not a text field, and its identifier.
     */
    private fun names(element: ScreenElement): List<List<String>> {
        val label = words(element.label)
        val labelIsAName = label.size <= longestControlName || element.isTextInput
        return listOf(if (labelIsAName) label else emptyList(), words(element.identifier))
    }

    /** Whether `words` contains one of `phrases` as consecutive whole words. */
    private fun mentions(words: List<String>, phrases: List<List<String>>): Boolean = phrases.any { phrase ->
        if (words.size < phrase.size) {
            false
        } else {
            (0..(words.size - phrase.size)).any { start -> words.subList(start, start + phrase.size) == phrase }
        }
    }

    /**
     * Lower-case words of a label or identifier, split at punctuation, spaces and camel-case
     * humps: "sendButton" gives ["send", "button"].
     */
    fun words(text: String): List<String> {
        val words = mutableListOf<String>()
        val current = StringBuilder()
        var previousWasLowercase = false
        for (character in text) {
            val isWordCharacter = character.isLetterOrDigit()
            if (current.isNotEmpty() && (!isWordCharacter || (character.isUpperCase() && previousWasLowercase))) {
                words += current.toString()
                current.clear()
            }
            if (isWordCharacter) current.append(character.lowercaseChar())
            previousWasLowercase = character.isLowerCase()
        }
        if (current.isNotEmpty()) words += current.toString()
        return words
    }
}
