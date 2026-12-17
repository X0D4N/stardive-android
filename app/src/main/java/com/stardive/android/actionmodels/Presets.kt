package com.stardive.android.actionmodels

/**
 * The models Stardive uses, unchanged from `Core/ActionModels/Sources/ActionModels/Presets.swift`:
 * the same endpoints, model ids, timeouts and routing hints, so the same keys and the same model
 * behaviour carry over from the iOS app.
 */
object Presets {
    /**
     * How long inkling-2-small reasons before it answers. Reasoning always stays on: with it off,
     * the model leaked its thinking into the answer.
     */
    enum class InklingReasoning(val value: String) {
        /** The endpoint's default effort. The most accurate setting measured. */
        standard("standard"),

        /** `reasoning_effort` "low": about 300 ms faster, but in testing it often answered with no action. */
        low("low"),

        /** `reasoning_effort` "minimal": faster still, and less reliable than `low`. */
        minimal("minimal"),
    }

    /**
     * inkling-2-small on Cerebras, the primary when there is no OpenRouter key. `max_tokens`
     * leaves room for about 1,000 reasoning tokens plus the answer.
     */
    fun inkling(apiKey: String, reasoning: InklingReasoning = InklingReasoning.standard): ChatCompletionsActionModel {
        val extraBody = mutableMapOf<String, Any?>(
            "max_tokens" to 2000,
            "stream_options" to mapOf("include_usage" to true),
        )
        if (reasoning != InklingReasoning.standard) extraBody["reasoning_effort"] = reasoning.value
        return ChatCompletionsActionModel(
            ChatCompletionsActionModel.Configuration(
                endpoint = "https://api.cerebras.ai/v1/chat/completions",
                apiKey = apiKey,
                model = "inkling-2-small",
                name = if (reasoning == InklingReasoning.standard) "inkling-2-small" else "inkling-2-small (${reasoning.value} reasoning)",
                extraBody = extraBody,
                timeout = 10.0,
            ),
        )
    }

    /** The OpenRouter endpoint every OpenRouter preset posts to. */
    private const val OPEN_ROUTER = "https://openrouter.ai/api/v1/chat/completions"

    /**
     * DeepSeek V4.1 Flash (the December 14 build) through OpenRouter, the fast primary: about
     * 0.3 to 0.5 s to its first action, with its default reasoning (some 30 tokens a look).
     *
     * Only the providers' fast tiers are used, quickest first; all three were equally accurate.
     * The ordinary tiers of the same model run at a third of the speed, so a request is never
     * routed to them: when all three fast tiers are down the request fails and the caller's
     * fallback model answers.
     */
    fun deepSeekFlash(apiKey: String): ChatCompletionsActionModel = ChatCompletionsActionModel(
        ChatCompletionsActionModel.Configuration(
            endpoint = OPEN_ROUTER,
            apiKey = apiKey,
            model = "deepseek/deepseek-v4.1-flash-1214",
            name = "deepseek-v4.1-flash",
            extraBody = mapOf(
                "max_tokens" to 2000,
                "usage" to mapOf("include" to true),
                "provider" to mapOf(
                    "order" to listOf("modal/fast", "fireworks/ultrafast", "particle-ai/us/fast"),
                    "allow_fallbacks" to false,
                ),
            ),
            timeout = 8.0,
        ),
    )

    /**
     * openai/gpt-6.1-terra on OpenAI's priority tier through OpenRouter: accurate, about 1.1 s to
     * its first action. Falls back to OpenAI's ordinary tier when the priority one is down.
     */
    fun terraFast(apiKey: String): ChatCompletionsActionModel = ChatCompletionsActionModel(
        ChatCompletionsActionModel.Configuration(
            endpoint = OPEN_ROUTER,
            apiKey = apiKey,
            model = "openai/gpt-6.1-terra",
            name = "gpt-6.1-terra",
            extraBody = mapOf(
                "max_tokens" to 2000,
                "usage" to mapOf("include" to true),
                "provider" to mapOf("order" to listOf("openai/fast", "openai"), "allow_fallbacks" to false),
            ),
            timeout = 15.0,
        ),
    )

    /**
     * openai/gpt-6.1-terra on GMI Cloud: accurate, but takes about 3 to 5 seconds. Used only when
     * there is no OpenRouter key.
     */
    fun terra(apiKey: String): ChatCompletionsActionModel = ChatCompletionsActionModel(
        ChatCompletionsActionModel.Configuration(
            endpoint = "https://api.gmi-serving.com/v1/chat/completions",
            apiKey = apiKey,
            model = "openai/gpt-6.1-terra",
            name = "gpt-6.1-terra",
            extraBody = mapOf("stream_options" to mapOf("include_usage" to true)),
        ),
    )

    /**
     * google/gemini-3.5-flash-lite on GMI Cloud. It writes tap points as 0-1000 of the screen
     * whatever the prompt says, so it is shown and read positions that way.
     */
    fun flashLite(apiKey: String): ChatCompletionsActionModel = ChatCompletionsActionModel(
        ChatCompletionsActionModel.Configuration(
            endpoint = "https://api.gmi-serving.com/v1/chat/completions",
            apiKey = apiKey,
            model = "google/gemini-3.5-flash-lite",
            name = "gemini-3.5-flash-lite",
            extraBody = mapOf("stream_options" to mapOf("include_usage" to true)),
            coordinates = ModelCoordinates.normalized1000,
        ),
    )
}
