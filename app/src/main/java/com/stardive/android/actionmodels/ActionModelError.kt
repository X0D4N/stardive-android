package com.stardive.android.actionmodels

/**
 * Why a hosted action model produced no complete reply. Ported from
 * `Core/ActionModels/Sources/ActionModels/ActionModelError.swift`.
 */
sealed class ActionModelError(message: String) : Exception(message) {
    /**
     * The endpoint answered HTTP 429. `retryAfter` is how long it asked callers to wait, in
     * seconds, when it said.
     */
    class RateLimited(val retryAfter: Double?, val detail: String) :
        ActionModelError("Rate limited (HTTP 429): $detail")

    /** The endpoint answered with another non-success HTTP status. */
    class Http(val code: Int, val detail: String) : ActionModelError("HTTP $code: $detail")

    /** The reply did not finish within the configured timeout, in seconds. */
    class TimedOut(val seconds: Double) : ActionModelError("No complete reply within ${seconds.toInt()} s")

    /** The connection failed before or during the reply. */
    class Network(val reason: String) : ActionModelError("Network error: $reason")

    /**
     * The stream reported an error, carried data that is not a chat-completions chunk, ended
     * early, or was cut off by the token limit before any action.
     */
    class BadReply(val reason: String) : ActionModelError("Bad reply: $reason")

    /** The HTTP status, for rate limits and other HTTP failures. */
    val status: Int?
        get() = when (this) {
            is RateLimited -> 429
            is Http -> code
            else -> null
        }

    /** One line fit to show the user. */
    val description: String
        get() = when (this) {
            is RateLimited -> buildString {
                append("Rate limited (HTTP 429")
                retryAfter?.let { append(", retry after ${Math.ceil(it).toInt()} s") }
                append("): $detail")
            }
            is Http -> "HTTP $code: $detail"
            is TimedOut -> "No complete reply within ${seconds.toInt()} s"
            is Network -> "Network error: $reason"
            is BadReply -> "Bad reply: $reason"
        }
}
