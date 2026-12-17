package com.stardive.android.actionmodels

import com.stardive.android.protocol.Action

/**
 * Turns streamed model text into actions as soon as each line is complete. Ported from
 * `Core/ActionModels/Sources/ActionModels/ActionLineParser.swift`.
 *
 * Feed it the text deltas in order. A line ends at any newline ("\n", "\r\n" or "\r"); lines
 * that are not actions are skipped (see [ActionLine.parse]). A line holding several actions is
 * read as all of them when they are run together after a number, as in "tap 38tap_xy 376 905"
 * (Cerebras sometimes drops the newline between them), or separated by "," or ";", as in
 * "tap 37, tap 40". The text of `type`, `say`, `open`, `confirm` and `done` is never split.
 */
class ActionLineParser {
    private var pending = StringBuilder()

    /** Adds a text delta and returns the actions on the lines it completed, in order. */
    fun feed(delta: String): List<Action> {
        pending.append(delta)
        val actions = mutableListOf<Action>()
        while (true) {
            val newline = pending.indexOfFirst { it == '\n' || it == '\r' }
            if (newline < 0) break
            actions += actionsOnLine(pending.substring(0, newline))
            pending.delete(0, newline + 1)
        }
        return actions
    }

    /** Parses the final line, which the stream ended without terminating, and clears it. */
    fun finish(): List<Action> {
        val actions = actionsOnLine(pending.toString())
        pending = StringBuilder()
        return actions
    }

    private companion object {
        val keywords = listOf("tap", "type", "enter", "swipe", "home", "open", "wait", "confirm", "say", "done")

        /**
         * The actions on `line`: the pieces of a split line when there are two or more and every
         * one parses, or else the line read as one action, or none.
         */
        fun actionsOnLine(line: String): List<Action> {
            val whole = ActionLine.parse(line)
            if (whole != null && carriesText(whole)) return listOf(whole)
            val pieces = split(line)
            if (pieces.size > 1) {
                val parsed = pieces.map { ActionLine.parse(it) }
                if (parsed.all { it != null }) return parsed.filterNotNull()
            }
            return if (whole != null) listOf(whole) else emptyList()
        }

        /**
         * `line` cut before each keyword that directly follows a digit, or follows "," or ";"
         * and any spaces.
         */
        fun split(line: String): List<String> {
            val pieces = mutableListOf<String>()
            var start = 0
            var index = 0
            while (index < line.length) {
                var next = index + 1
                if (line[index] == ',' || line[index] == ';') {
                    var probe = next
                    while (probe < line.length && line[probe].isWhitespace()) probe++
                    next = probe
                } else if (!line[index].isDigit()) {
                    index = next
                    continue
                }
                if (next < line.length && startsWithKeyword(line.substring(next))) {
                    pieces += line.substring(start, next)
                    start = next
                }
                index = next
            }
            pieces += line.substring(start)
            return pieces
        }

        fun carriesText(action: Action): Boolean = when (action) {
            is Action.TypeText, is Action.Say, is Action.Open, is Action.Confirm, is Action.Done -> true
            else -> false
        }

        fun startsWithKeyword(text: String): Boolean {
            val word = text.takeWhile { it.isLetter() }.lowercase()
            return keywords.contains(word)
        }
    }
}
