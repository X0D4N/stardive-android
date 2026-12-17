package com.stardive.android.actionmodels

import com.stardive.android.protocol.Action
import com.stardive.android.protocol.ModelTiming
import org.json.JSONObject

/**
 * One streamed chat-completions reply, assembled from its SSE `data:` payloads: actions as their
 * lines complete, then the timing. Ported from
 * `Core/ActionModels/Sources/ActionModels/ChatCompletionsReply.swift`.
 *
 * Answer text comes from `choices[].delta.content`. Reasoning text, in `delta.reasoning` or
 * `delta.reasoning_content`, counts as the first token but is never parsed for actions. A reply
 * without any action is an error: the prompt asks for at least one, and an empty answer would
 * only make the caller ask again.
 */
class ChatCompletionsReply {
    private val parser = ActionLineParser()
    private var receivedPayload = false
    private var firstTokenMs: Double? = null
    private var firstActionMs: Double? = null
    private var promptTokens = 0
    private var completionTokens = 0
    private var finishReason: String? = null

    /** The start of the answer text, for errors about it. */
    private val answerStart = StringBuilder()

    /** Whether the endpoint sent `[DONE]`, after which nothing more belongs to the reply. */
    var isComplete = false
        private set

    /**
     * Handles one payload that arrived `elapsedMs` after the request was sent and returns the
     * actions whose lines it completed.
     */
    fun receive(payload: String, elapsedMs: Double): List<Action> {
        receivedPayload = true
        if (payload.trim() == "[DONE]") {
            isComplete = true
            return emptyList()
        }
        val chunk = try {
            JSONObject(payload)
        } catch (error: Exception) {
            throw ActionModelError.BadReply(
                "the stream sent something that is not a chat-completions chunk: ${payload.take(200)}",
            )
        }
        if (chunk.has("error") && !chunk.isNull("error")) throw streamFailure(chunk.get("error"))
        if (chunk.has("usage") && !chunk.isNull("usage")) {
            val usage = chunk.optJSONObject("usage")
            if (usage != null) {
                if (usage.has("prompt_tokens")) promptTokens = usage.optInt("prompt_tokens", promptTokens)
                if (usage.has("completion_tokens")) completionTokens = usage.optInt("completion_tokens", completionTokens)
            }
        }
        val actions = mutableListOf<Action>()
        val choices = chunk.optJSONArray("choices")
        if (choices != null) {
            for (index in 0 until choices.length()) {
                val choice = choices.optJSONObject(index) ?: continue
                if (choice.has("finish_reason") && !choice.isNull("finish_reason")) {
                    finishReason = choice.optString("finish_reason")
                }
                val delta = choice.optJSONObject("delta")
                val content = delta?.optString("content", "") ?: ""
                val reasoning = delta?.let { d ->
                    when {
                        d.has("reasoning") && !d.isNull("reasoning") -> d.optString("reasoning", "")
                        d.has("reasoning_content") && !d.isNull("reasoning_content") -> d.optString("reasoning_content", "")
                        else -> ""
                    }
                } ?: ""
                if (firstTokenMs == null && (content.isNotEmpty() || reasoning.isNotEmpty())) firstTokenMs = elapsedMs
                if (answerStart.length < 200) {
                    val room = 200 - answerStart.length
                    answerStart.append(content.take(room))
                }
                actions += parser.feed(content)
            }
        }
        if (firstActionMs == null && actions.isNotEmpty()) firstActionMs = elapsedMs
        return actions
    }

    /**
     * Ends the reply when the stream closes or sends `[DONE]`, `elapsedMs` after the request was
     * sent. Returns the actions on the final unterminated line, if any, and the timing.
     *
     * A reply cut off by the token limit keeps the actions already emitted but drops its
     * unfinished last line. This throws [ActionModelError.BadReply] when the reply held no action
     * at all, or the stream closed without `[DONE]` or a finish reason.
     */
    fun finish(elapsedMs: Double): Pair<List<Action>, ModelTiming> {
        if (!receivedPayload) {
            throw ActionModelError.BadReply("the endpoint closed the stream without sending any data")
        }
        var actions: List<Action> = emptyList()
        if (finishReason == "length") {
            if (firstActionMs == null) {
                throw ActionModelError.BadReply("the token limit (max_tokens) ended the reply before any action")
            }
        } else {
            if (!isComplete && finishReason == null) {
                throw ActionModelError.BadReply("the stream ended before the reply was complete")
            }
            actions = parser.finish()
            if (actions.isNotEmpty() && firstActionMs == null) firstActionMs = elapsedMs
            if (firstActionMs == null) {
                val answer = answerStart.toString().trim()
                throw ActionModelError.BadReply(
                    if (answer.isEmpty()) "the model's answer was empty" else "the model's answer held no action: $answer",
                )
            }
        }
        val timing = ModelTiming(
            firstTokenMs = firstTokenMs ?: elapsedMs,
            firstActionMs = firstActionMs ?: elapsedMs,
            totalMs = elapsedMs,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
        )
        return actions to timing
    }

    private fun streamFailure(error: Any): ActionModelError {
        var message = "no message"
        var code: Int? = null
        if (error is JSONObject) {
            message = error.optString("message", "no message")
            if (error.has("code") && !error.isNull("code")) {
                code = when (val value = error.get("code")) {
                    is Int -> value
                    is String -> value.toIntOrNull()
                    else -> null
                }
            }
        } else if (error is String) {
            message = error
        }
        return if (code == 429) {
            ActionModelError.RateLimited(null, message)
        } else {
            ActionModelError.BadReply("the endpoint reported an error in the stream: $message")
        }
    }
}
