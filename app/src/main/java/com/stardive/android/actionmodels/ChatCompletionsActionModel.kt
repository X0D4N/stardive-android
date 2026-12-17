package com.stardive.android.actionmodels

import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * An [ActionModel] backed by an OpenAI-compatible streaming chat-completions endpoint. Ported
 * from `Core/ActionModels/Sources/ActionModels/ChatCompletionsActionModel.swift`.
 *
 * Each request sends [ActionPrompt.system] and one user message holding [ActionPrompt.userText]
 * and, when enabled, the screenshot as a JPEG data URL. Actions are emitted as soon as their
 * lines arrive, with point taps converted to screen points; `Finished` comes last. A reply
 * without any action fails with [ActionModelError.BadReply], since an empty answer would only
 * make the caller ask again.
 *
 * Cancelling the collecting coroutine cancels the HTTP call.
 *
 * Create one instance per endpoint and keep it: requests share its connection pool, so later
 * requests reuse the warm connection.
 */
class ChatCompletionsActionModel(
    val configuration: Configuration,
    private val client: OkHttpClient = defaultClient(configuration),
) : ActionModel {

    class Configuration(
        /** The chat-completions URL, such as https://api.cerebras.ai/v1/chat/completions. */
        val endpoint: String,
        /** Sent as a bearer token. Never included in descriptions of the configuration. */
        val apiKey: String,
        /** The model id sent in the request body. */
        val model: String,
        /** The name for logs; see [ActionModel.name]. */
        val name: String = model,
        /** Added to the request body, such as `mapOf("max_tokens" to 2000)`. */
        val extraBody: Map<String, Any?> = emptyMap(),
        /** The longest the whole reply may take, in seconds. */
        val timeout: Double = 30.0,
        /** Whether the screenshot is sent. Without it the model decides from the element list. */
        val sendsScreenshot: Boolean = true,
        /** The space the model is shown positions in and writes `tap_xy` in. */
        val coordinates: ModelCoordinates = ModelCoordinates.points,
    ) {
        override fun toString(): String =
            "$name ($model at $endpoint, timeout $timeout s, screenshot ${if (sendsScreenshot) "on" else "off"}, " +
                "$coordinates, extra ${extraBody.keys.sorted()})"
    }

    override val name: String get() = configuration.name

    override fun actions(request: ModelRequest): Flow<ModelEvent> = flow {
        val coordinates = configuration.coordinates
        val width = request.observation.width
        val height = request.observation.height
        val started = System.nanoTime()
        val body = try {
            makeRequestBody(request)
        } catch (error: Exception) {
            throw ActionModelError.BadReply("the request could not be built: ${error.message}")
        }
        val httpRequest = Request.Builder()
            .url(configuration.endpoint)
            .header("Authorization", "Bearer ${configuration.apiKey}")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = client.newCall(httpRequest)
        try {
            val response = try {
                call.execute()
            } catch (error: IOException) {
                throw describe(error)
            }
            response.use { it ->
                if (!it.isSuccessful) throw httpError(it)
                val source = it.body?.source() ?: throw ActionModelError.BadReply("the endpoint sent no body")
                val decoder = ServerSentEventDecoder()
                val reply = ChatCompletionsReply()
                while (true) {
                    val byte = try {
                        source.readByte()
                    } catch (end: java.io.EOFException) {
                        break
                    } catch (error: IOException) {
                        throw describe(error)
                    }
                    val payload = decoder.push(byte) ?: continue
                    for (action in reply.receive(payload, elapsedMs(started))) {
                        emit(ModelEvent.ActionEmitted(coordinates.toScreen(action, width, height)))
                    }
                    if (reply.isComplete) break
                }
                val (actions, timing) = reply.finish(elapsedMs(started))
                for (action in actions) emit(ModelEvent.ActionEmitted(coordinates.toScreen(action, width, height)))
                emit(ModelEvent.Finished(timing))
            }
        } finally {
            call.cancel()
        }
    }

    // MARK: - Request

    /** The JSON body for `request`: the system prompt, one user message and the extra parameters. */
    fun makeRequestBody(request: ModelRequest): String {
        val text = ActionPrompt.userText(request, configuration.coordinates)
        val jpeg = request.observation.jpeg
        val userContent: Any = if (configuration.sendsScreenshot && jpeg != null) {
            JSONArray().apply {
                put(JSONObject().put("type", "text").put("text", text))
                put(
                    JSONObject().put("type", "image_url").put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64," + android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)),
                    ),
                )
            }
        } else {
            text
        }
        val body = JSONObject()
        body.put("model", configuration.model)
        body.put("stream", true)
        body.put(
            "messages",
            JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", ActionPrompt.system(configuration.coordinates)))
                put(JSONObject().put("role", "user").put("content", userContent))
            },
        )
        for ((key, value) in configuration.extraBody) body.put(key, toJson(value))
        return body.toString()
    }

    private fun toJson(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().apply { for ((k, v) in value) put(k.toString(), toJson(v)) }
        is List<*> -> JSONArray().apply { for (item in value) put(toJson(item)) }
        else -> value
    }

    // MARK: - Response

    /** The error for a non-success response, with the server's message when it sent one. */
    private fun httpError(response: Response): ActionModelError {
        val data = try {
            response.body?.source()?.let { source ->
                val buffer = okio.Buffer()
                source.read(buffer, 8192)
                buffer.readByteArray()
            }
        } catch (error: IOException) {
            null
        } ?: ByteArray(0)
        val message = serverMessage(data) ?: "HTTP ${response.code}"
        if (response.code != 429) return ActionModelError.Http(response.code, redact(message))
        val retryAfter = response.header("Retry-After")?.trim()?.toDoubleOrNull()
        return ActionModelError.RateLimited(retryAfter, redact(message))
    }

    private fun serverMessage(data: ByteArray): String? {
        val text = String(data, Charsets.UTF_8).trim()
        if (text.isEmpty()) return null
        try {
            val json = JSONObject(text)
            val error = json.optJSONObject("error")
            if (error != null) error.optString("message", "").takeIf { it.isNotEmpty() }?.let { return it }
            for (key in listOf("message", "error", "detail")) {
                if (json.has(key) && json.get(key) is String) return json.getString(key)
            }
        } catch (ignored: Exception) {
            // Not JSON: the text is the message.
        }
        return text.take(500)
    }

    /**
     * Maps a failure to an [ActionModelError], and removes the API key, its first 8 or its last 4
     * characters from messages, since servers echo masked keys.
     */
    private fun describe(error: IOException): ActionModelError {
        val described = when (error) {
            is SocketTimeoutException -> ActionModelError.TimedOut(configuration.timeout)
            is InterruptedIOException -> ActionModelError.TimedOut(configuration.timeout)
            else -> ActionModelError.Network(error.message ?: error.toString())
        }
        return redactingKey(described)
    }

    private fun redact(text: String): String {
        val key = configuration.apiKey
        if (key.isEmpty()) return text
        if (key.length < 12) return text.replace(key, "[key]")
        var result = text
        for (secret in listOf(key, key.take(8), key.takeLast(4))) {
            if (secret.isNotEmpty()) result = result.replace(secret, "[key]")
        }
        return result
    }

    private fun redactingKey(error: ActionModelError): ActionModelError = when (error) {
        is ActionModelError.RateLimited -> ActionModelError.RateLimited(error.retryAfter, redact(error.detail))
        is ActionModelError.Http -> ActionModelError.Http(error.code, redact(error.detail))
        is ActionModelError.Network -> ActionModelError.Network(redact(error.reason))
        is ActionModelError.BadReply -> ActionModelError.BadReply(redact(error.reason))
        is ActionModelError.TimedOut -> error
    }

    private fun elapsedMs(started: Long): Double = (System.nanoTime() - started) / 1_000_000.0

    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        private fun defaultClient(configuration: Configuration): OkHttpClient {
            val milliseconds = (configuration.timeout * 1000).toLong()
            return OkHttpClient.Builder()
                .connectTimeout(milliseconds, TimeUnit.MILLISECONDS)
                .readTimeout(milliseconds, TimeUnit.MILLISECONDS)
                .callTimeout(milliseconds, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
