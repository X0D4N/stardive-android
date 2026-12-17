package com.stardive.android.actionmodels

import com.stardive.android.protocol.Action
import com.stardive.android.protocol.SwipeDirection

/**
 * Reads and writes one action in the line format documented on [Action]. Ported unchanged from
 * `Core/ActionModels/Sources/ActionModels/ActionLine.swift`.
 *
 * Parsing is tolerant of how models actually write: it ignores case, leading bullets and
 * numbering ("- ", "1. ", "2) "), Markdown backticks and asterisks, trailing punctuation,
 * "tap #12", "tap(12)", "tap <12>", "tap_xy 376, 870", "tap_xy(376, 870)", "type: ...", straight or
 * typographic quotes and backslash escapes inside them. A short note after an action, such as
 * "tap 12 (the 7 key)", is ignored, but prose that merely starts with a keyword, such as
 * "tap 12 would be the 7 key" or "Type the number", is not an action.
 */
object ActionLine {
    /** Parses one line of model output, or returns null when the line is not an action. */
    fun parse(line: String): Action? {
        var text = stripDecorations(line)
        val keywordLength = text.takeWhile { it.isAsciiWordCharacter() || it == '_' || it == '-' }.length
        val keyword = text.substring(0, keywordLength)
        text = text.substring(keywordLength)
        if (keyword.isEmpty() || !startsWithSeparator(text)) return null
        var argument = text.trimStart()
        if (argument.startsWith(":")) argument = argument.substring(1).trimStart()
        argument = unwrapParentheses(argument)

        return when (keyword.lowercase()) {
            "tap" -> tap(argument)
            "tap_xy", "tap-xy", "tapxy" -> point(argument)?.let { Action.TapPoint(it.first, it.second) }
            "type" -> quoted(argument)?.let { Action.TypeText(it) }
            "enter" -> if (isNote(argument)) Action.Enter else null
            "home" -> if (isNote(argument)) Action.Home else null
            "swipe" -> swipe(argument)
            "open" -> textArgument(argument)?.takeIf { it.isNotEmpty() }?.let { Action.Open(it) }
            "wait" -> wait(argument)
            "confirm" -> textArgument(argument)?.let { Action.Confirm(it) }
            "say" -> textArgument(argument)?.takeIf { it.isNotEmpty() }?.let { Action.Say(it) }
            "done" -> textArgument(argument)?.let { Action.Done(it) }
            else -> null
        }
    }

    /** Writes `action` the way the prompt teaches it. [parse] reads the result back unchanged. */
    fun format(action: Action): String = when (action) {
        is Action.Tap -> "tap ${action.element}"
        is Action.TapPoint -> "tap_xy ${number(action.x)} ${number(action.y)}"
        is Action.TypeText -> "type ${quote(action.text)}"
        Action.Enter -> "enter"
        is Action.Swipe -> "swipe ${action.direction.name}"
        Action.Home -> "home"
        is Action.Open -> "open ${quote(action.app)}"
        is Action.Wait -> "wait ${number(action.seconds)}"
        is Action.Confirm -> "confirm ${quote(action.what)}"
        is Action.Say -> "say ${quote(action.text)}"
        is Action.Done -> if (action.summary.isEmpty()) "done" else "done ${quote(action.summary)}"
    }

    // MARK: - Arguments

    private val elementPattern = Regex("""^[#\[<]?\s*(\d+)\s*[\]>]?(.*)$""")
    private val pointPattern = Regex(
        """^\[?\s*(?:x\s*[:=]\s*)?(-?\d+(?:\.\d+)?)\s*(?:,\s*|\s+)(?:y\s*[:=]\s*)?(-?\d+(?:\.\d+)?)\s*[\])]?(.*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val secondsPattern = Regex(
        """^(\d+(?:\.\d+)?)\s*(?:seconds|second|secs|sec|s)?(.*)$""",
        RegexOption.IGNORE_CASE,
    )

    private fun tap(argument: String): Action? {
        point(argument)?.let { return Action.TapPoint(it.first, it.second) }
        val match = elementPattern.matchEntire(argument) ?: return null
        if (!isNote(match.groupValues[2])) return null
        val element = match.groupValues[1].toIntOrNull() ?: return null
        if (element < 1) return null
        return Action.Tap(element)
    }

    private fun point(argument: String): Pair<Double, Double>? {
        val match = pointPattern.matchEntire(argument) ?: return null
        if (!isNote(match.groupValues[3])) return null
        val x = match.groupValues[1].toDoubleOrNull() ?: return null
        val y = match.groupValues[2].toDoubleOrNull() ?: return null
        return x to y
    }

    private fun swipe(argument: String): Action? {
        val unquoted = argument.trimStart { isQuote(it) }
        val word = unquoted.takeWhile { it.isLetter() }
        val direction = SwipeDirection.entries.firstOrNull { it.name == word.lowercase() } ?: return null
        val rest = unquoted.substring(word.length).trimStart { isQuote(it) }
        if (!isNote(rest)) return null
        return Action.Swipe(direction)
    }

    private fun wait(argument: String): Action? {
        if (isNote(argument)) return Action.Wait(1.0)
        val match = secondsPattern.matchEntire(argument) ?: return null
        if (!isNote(match.groupValues[2])) return null
        val seconds = match.groupValues[1].toDoubleOrNull() ?: return null
        return Action.Wait(seconds)
    }

    /** Quoted text, or the bare argument without trailing punctuation. */
    private fun textArgument(argument: String): String? {
        if (argument.isNotEmpty() && isQuote(argument[0])) return quoted(argument)
        var end = argument.length
        while (end > 0 && (argument[end - 1].isWhitespace() || argument[end - 1] in ".,;:!")) end--
        return argument.substring(0, end)
    }

    /**
     * The text inside a quoted argument, unescaped. The string ends at the last matching closing
     * quote on the line, so unescaped inner quotes and apostrophes survive; without a closing
     * quote it runs to the end of the line.
     */
    private fun quoted(argument: String): String? {
        if (argument.isEmpty() || !isQuote(argument[0])) return null
        val opening = argument[0]
        val closers = if (opening in doubleQuotes) doubleQuotes else singleQuotes
        val body = argument.substring(1)
        var end = body.length
        var escaped = false
        for (index in body.indices) {
            if (escaped) {
                escaped = false
                continue
            }
            val character = body[index]
            if (character == '\\') escaped = true else if (character in closers) end = index
        }
        if (end == body.length) {
            var last = -1
            for (index in body.indices) if (!body[index].isWhitespace()) last = index
            end = last + 1
        }
        return unescape(body.substring(0, end))
    }

    /** Resolves `\"`, `\'` (and typographic quotes), `\\` and `\n`; any other backslash is kept. */
    private fun unescape(text: String): String {
        val result = StringBuilder()
        var escaped = false
        for (character in text) {
            if (!escaped) {
                if (character == '\\') escaped = true else result.append(character)
                continue
            }
            escaped = false
            when (character) {
                'n' -> result.append('\n')
                '\\' -> result.append('\\')
                else -> if (isQuote(character)) result.append(character) else result.append('\\').append(character)
            }
        }
        if (escaped) result.append('\\')
        return result.toString()
    }

    // MARK: - Line shape

    private val doubleQuotes = setOf('"', '\u201C', '\u201D', '\u201E')
    private val singleQuotes = setOf('\'', '\u2018', '\u2019')

    private fun isQuote(character: Char): Boolean = character in doubleQuotes || character in singleQuotes

    private val bulletPattern = Regex(
        """^(?:[-*•‣◦·–—>]+|(?:step\s*)?\(?\d{1,3}\s*[.):]\)?)\s*""",
        RegexOption.IGNORE_CASE,
    )

    /** Removes surrounding whitespace, list bullets, numbering and Markdown emphasis. */
    private fun stripDecorations(line: String): String {
        var text = line.trim()
        while (true) {
            val before = text.length
            val bullet = bulletPattern.find(text)
            if (bullet != null && bullet.range.first == 0) text = text.substring(bullet.range.last + 1)
            text = text.trim { it == '`' || it == '*' || it.isWhitespace() }
            if (text.length == before) return text
        }
    }

    /** Whether the text after a keyword can start an argument: "tap 3", "tap(3)", "say:", "done.". */
    private fun startsWithSeparator(text: String): Boolean {
        val first = text.firstOrNull() ?: return true
        return !(first.isLetter() || first.isDigit() || first == '_')
    }

    /** Removes one pair of parentheses around the whole argument, as in "tap_xy(376, 870)". */
    private fun unwrapParentheses(argument: String): String {
        if (!argument.startsWith("(")) return argument
        val close = argument.lastIndexOf(')')
        if (close < 0) return argument
        return argument.substring(1, close).trim()
    }

    /**
     * Whether what follows an action's arguments is empty or a note like "(the 7 key)" or
     * "- equals", rather than more words.
     */
    private fun isNote(rest: String): Boolean {
        val first = rest.firstOrNull { !it.isWhitespace() } ?: return true
        return !(first.isLetter() || first.isDigit())
    }

    // MARK: - Formatting

    private fun number(value: Double): String =
        if (value == Math.rint(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString()

    private fun quote(text: String): String {
        val escaped = StringBuilder()
        for (character in text) {
            when (character) {
                '\\' -> escaped.append("\\\\")
                '"' -> escaped.append("\\\"")
                '\n' -> escaped.append("\\n")
                else -> escaped.append(character)
            }
        }
        return "\"$escaped\""
    }

    private fun Char.isAsciiWordCharacter(): Boolean = code < 128 && isLetter()
}
