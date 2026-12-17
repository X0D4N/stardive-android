package com.stardive.android.agentloop

/**
 * Comparisons between transcripts of the same sentence at different moments. Case and
 * punctuation are ignored, since a recogniser revises both as it hears more. Ported from
 * `Core/AgentLoop/Sources/AgentLoop/Transcript.swift`.
 */
object Transcript {
    /** The words of `text` in lower case, without punctuation. */
    fun words(text: String): List<String> = text.lowercase()
        .replace("'", "")
        .replace("\u2019", "")
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }

    fun sameWords(one: String, other: String): Boolean = words(one) == words(other)

    /**
     * Whether `later` says everything `earlier` did and possibly more. The last word of
     * `earlier` may have been cut off: "open Google Trans" is extended by "open Google Translate".
     */
    fun extends(later: String, earlier: String): Boolean {
        val earlierWords = words(earlier)
        val laterWords = words(later)
        val cutOff = earlierWords.lastOrNull() ?: return true
        if (laterWords.size < earlierWords.size) return false
        if (!laterWords[earlierWords.size - 1].startsWith(cutOff)) return false
        return laterWords.take(earlierWords.size - 1) == earlierWords.dropLast(1)
    }

    /**
     * Whether the last word of `transcript`, which may be cut off or about to be followed by
     * more of a name, could be part of `name`: "open Google" ends inside "Google Translate",
     * and "open the calc" inside "Calculator".
     */
    fun endsInside(transcript: String, name: String): Boolean {
        val last = words(transcript).lastOrNull() ?: return false
        return words(name).any { it.startsWith(last) || last.startsWith(it) }
    }
}
