package com.stardive.android.speech

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

sealed class SonioxSocketMessage {
    class Text(val text: String) : SonioxSocketMessage()
    class Binary(val data: ByteArray) : SonioxSocketMessage()
}

/** Why a socket stopped working. [httpStatus] is set when the server refused the handshake. */
class SonioxSocketError(val httpStatus: Int?, message: String) : Exception(message)

/** One WebSocket connection to Soniox. */
interface SonioxSocket {
    /** Queues a message. Messages go out in the order of calls. */
    fun send(message: SonioxSocketMessage)

    /** The next message from the server. Throws [SonioxSocketError] once the connection has ended. */
    suspend fun receive(): SonioxSocketMessage

    /** Closes the connection; a pending [receive] throws. */
    fun close()
}

/** A [SonioxSocket] on OkHttp, connecting as soon as it is made. */
class OkHttpSonioxSocket(apiKey: String) : SonioxSocket {
    private val incoming = Channel<SonioxSocketMessage>(Channel.UNLIMITED)
    private val webSocket: WebSocket

    init {
        val client = OkHttpClient.Builder()
            // Bounds the handshake. Soniox answers a ping every few seconds, so an open socket is
            // never idle this long.
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(0, TimeUnit.MILLISECONDS)
            .build()
        // The key travels in the Authorization header, never in the start request.
        val request = Request.Builder()
            .url(SonioxRequest.URL)
            .header("Authorization", "Bearer $apiKey")
            .build()
        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    incoming.trySend(SonioxSocketMessage.Text(text))
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    incoming.trySend(SonioxSocketMessage.Binary(bytes.toByteArray()))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    incoming.close()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    incoming.close()
                }

                override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                    incoming.close(SonioxSocketError(response?.code, error.message ?: "the connection failed"))
                }
            },
        )
    }

    override fun send(message: SonioxSocketMessage) {
        when (message) {
            is SonioxSocketMessage.Text -> webSocket.send(message.text)
            is SonioxSocketMessage.Binary -> webSocket.send(message.data.toByteString())
        }
    }

    override suspend fun receive(): SonioxSocketMessage {
        val result = incoming.receiveCatching()
        result.exceptionOrNull()?.let { error ->
            throw error as? SonioxSocketError ?: SonioxSocketError(null, error.message ?: "the connection closed")
        }
        return result.getOrThrow()
    }

    override fun close() {
        webSocket.close(1000, null)
    }
}
