package com.stardive.android.agentloop

/**
 * An utterance the loop acts on itself, at once, without asking the model. Ported from
 * `Core/AgentLoop/Sources/AgentLoop/LocalCommand.swift`.
 *
 * A command is recognised only when it is the whole utterance after normalising: case and
 * punctuation are ignored, filler words ("please", "okay", "now", "just", "um", "uh") are
 * dropped and an immediately repeated word counts once, so "Stop!", "please stop" and
 * "stop stop stop" all stop. A longer instruction that merely contains a command, such as
 * "stop the timer" or "scroll down and tap Save", goes to the model.
 *
 * "Go back" is deliberately absent: the model handles it, since apps decide what back means.
 */
enum class LocalCommand {
    /** Halt the current task and any countdown. */
    stop,

    /** Press Home. */
    home,

    /** Reveal content further down the page. */
    scrollDown,

    /** Reveal content further up the page. */
    scrollUp;

    companion object {
        private val filler = setOf("please", "ok", "okay", "now", "just", "um", "uh")

        fun parse(utterance: String): LocalCommand? = when (normalised(utterance)) {
            "stop", "stop it", "cancel", "cancel it", "cancel that", "never mind", "nevermind" -> LocalCommand.stop
            "home", "go home" -> LocalCommand.home
            "scroll down" -> LocalCommand.scrollDown
            "scroll up" -> LocalCommand.scrollUp
            else -> null
        }

        /** Lower-case words joined by single spaces, without punctuation, filler or stutters. */
        fun normalised(utterance: String): String {
            val words = mutableListOf<String>()
            val spoken = utterance.lowercase()
                .replace("'", "")
                .replace("\u2019", "")
                .split(Regex("[^\\p{L}\\p{N}]+"))
            for (word in spoken) {
                if (word.isEmpty()) continue
                if (filler.contains(word)) continue
                if (word == words.lastOrNull()) continue
                words += word
            }
            return words.joinToString(" ")
        }
    }
}
