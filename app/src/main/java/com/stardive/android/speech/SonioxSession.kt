package com.stardive.android.speech

import com.stardive.android.protocol.SpeechEvent
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One recognition session: keeps a Soniox stream open, feeds it audio in order, turns its replies
 * into speech events, and replaces the stream when it fails. Ported from
 * `Core/SonioxSpeech/Sources/SonioxSpeech/SonioxSession.swift`.
 *
 * A replacement stream first receives the previous stream's unconfirmed audio (see [AudioLedger]),
 * so a reconnection neither loses nor repeats speech. Only refusals that retrying cannot fix (bad
 * key, exhausted balance, invalid settings) end the session early.
 */
class SonioxSession(
    private val settings: Settings,
    private val timing: Timing = Timing(),
    private val makeSocket: (String) -> SonioxSocket = { OkHttpSonioxSocket(it) },
) {
    class Settings(
        val apiKey: String,
        val model: String,
        val languageHints: List<String>,
        val endpoint: SonioxEndpointSettings,
    )

    class Timing(
        /** How often to ping Soniox. An unanswered ping when the next one is due means the connection is lost. */
        val pingIntervalMs: Long = 5_000,
        /** The waits before successive attempts to open a replacement stream; the last one repeats. */
        val reconnectDelaysMs: List<Long> = listOf(0, 250, 500, 1_000, 2_000, 5_000),
        /** How long [stop] waits for Soniox to transcribe the audio already sent. */
        val finishTimeoutMs: Long = 3_000,
        /** How much audio may wait for a connection before the session fails. */
        val maxBacklogMs: Long = 300_000,
        /** How much sent, unconfirmed audio is kept to resend on a replacement stream. */
        val replayLimitMs: Long = 30_000,
    )

    private enum class Phase { idle, running, stopping, ended }

    private class Connection(
        val id: Int,
        val socket: SonioxSocket,
        var pingsSent: Int = 1,
        var pingsAnswered: Int = 0,
        var pinger: Job? = null,
    )

    /** Speech events, in order. Collected by one consumer. */
    val events = Channel<SpeechEvent>(Channel.UNLIMITED)

    private val audio = Channel<ByteArray>(Channel.UNLIMITED)
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "soniox-session") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private var phase = Phase.idle
    private var startRequest = ""
    private var bytesPerSecond = 0
    private var ledger = AudioLedger(replayLimit = 0)
    private var assembler = UtteranceAssembler(fallbackDelayMs = settings.endpoint.fallbackDelayMs)
    private var connection: Connection? = null
    private var connectionCount = 0
    private var failedAttempts = 0
    private var startWaiter: CompletableDeferred<Unit>? = null

    /** Whether the current stream has sent its last response, or the wait for it is over. */
    private var reachedEndOfStream = false
    private var endOfStreamWaiter: CompletableDeferred<Unit>? = null
    private var stopWaiters = mutableListOf<CompletableDeferred<Unit>>()
    private var pump: Job? = null
    private var reconnection: Job? = null
    private var fallback: Job? = null
    private var fallbackDeadline: Long? = null

    // MARK: - Lifecycle

    /**
     * Opens the first stream and returns once Soniox has answered it. Throws [SonioxError] if
     * Soniox refuses the session; returns anyway if the network fails, and keeps reconnecting.
     */
    suspend fun start(sampleRate: Double) = withContext(dispatcher) {
        when (phase) {
            Phase.idle -> Unit
            // Every start connects at least once, so a session that ended without a connection was
            // stopped before it started.
            Phase.ended -> if (connectionCount == 0) throw SonioxError.Stopped
            else -> throw SonioxError.AlreadyStarted
        }
        if (sampleRate < 1 || sampleRate > 1_000_000 || sampleRate != Math.rint(sampleRate)) {
            throw SonioxError.InvalidSampleRate(sampleRate)
        }
        phase = Phase.running
        bytesPerSecond = sampleRate.toInt() * 2
        startRequest = SonioxRequest.start(
            model = settings.model,
            languageHints = settings.languageHints,
            sampleRate = sampleRate.toInt(),
            endpoint = settings.endpoint,
        )
        ledger = AudioLedger(replayLimit = bytesIn(timing.replayLimitMs))
        pump = scope.launch {
            for (chunk in audio) enqueue(chunk)
        }
        val answered = CompletableDeferred<Unit>()
        startWaiter = answered
        connect()
        answered.await()
    }

    /**
     * Sends the remaining audio and waits up to [Timing.finishTimeoutMs] for Soniox to transcribe
     * it, then emits any pending text as a last utterance and finishes the events.
     */
    suspend fun stop() {
        val wait = withContext(dispatcher) {
            when (phase) {
                Phase.running -> {
                    phase = Phase.stopping
                    resolveStart(SonioxError.Stopped)
                    reconnection?.cancel()
                    audio.close()
                    pump?.join()
                    val current = connection
                    if (current != null && !reachedEndOfStream) {
                        current.pinger?.cancel()
                        current.socket.send(SonioxSocketMessage.Text(SonioxRequest.END_OF_STREAM))
                        waitForEndOfStream()
                    }
                    assembler.finish()?.let { events.trySend(it) }
                    end()
                    null
                }
                Phase.stopping -> CompletableDeferred<Unit>().also { stopWaiters += it }
                Phase.idle -> {
                    end()
                    null
                }
                Phase.ended -> null
            }
        }
        wait?.await()
    }

    /** Ends the session at once, without waiting for transcripts. */
    suspend fun cancel() = withContext(dispatcher) {
        if (phase == Phase.ended) return@withContext
        resolveStart(SonioxError.Stopped)
        end()
    }

    /** Adds audio; safe to call from the audio thread, never blocks. */
    fun append(pcm16: ByteArray) {
        if (pcm16.isEmpty()) return
        audio.trySend(pcm16)
    }

    // MARK: - Audio

    private suspend fun enqueue(chunk: ByteArray) {
        if (phase != Phase.running && phase != Phase.stopping) return
        ledger.append(chunk)
        val current = connection
        if (current != null) {
            for (frame in ledger.takeUnsent()) current.socket.send(SonioxSocketMessage.Binary(frame))
        } else if (ledger.backlog > bytesIn(timing.maxBacklogMs)) {
            fail(SonioxError.Unreachable((timing.maxBacklogMs / 1000).toInt()))
        }
    }

    private fun bytesIn(milliseconds: Long): Int =
        (milliseconds.toDouble() * bytesPerSecond / 1000.0).toInt() and 1.inv()

    // MARK: - Connections

    private fun connect() {
        connectionCount += 1
        val id = connectionCount
        val socket = makeSocket(settings.apiKey)
        reachedEndOfStream = false
        socket.send(SonioxSocketMessage.Text(startRequest))
        // Its pong shows that Soniox accepted the start request.
        socket.send(SonioxSocketMessage.Text(SonioxRequest.ping(1)))
        for (frame in ledger.beginStream()) socket.send(SonioxSocketMessage.Binary(frame))
        val current = Connection(id = id, socket = socket)
        current.pinger = scope.launch { keepPinging(id) }
        connection = current
        scope.launch { receive(socket, id) }
        if (id > 1) {
            assembler.streamRestarted(System.currentTimeMillis())
            scheduleFallback()
        }
    }

    private suspend fun receive(socket: SonioxSocket, id: Int) {
        while (true) {
            val message = try {
                socket.receive()
            } catch (error: Throwable) {
                connectionEnded(id, error)
                return
            }
            withContext(dispatcher) {
                if (connection?.id != id) return@withContext
                handle(message)
            }
        }
    }

    private suspend fun keepPinging(id: Int) {
        while (true) {
            delay(timing.pingIntervalMs)
            withContext(dispatcher) {
                if (phase != Phase.running) return@withContext
                val current = connection ?: return@withContext
                if (current.id != id) return@withContext
                if (current.pingsAnswered < current.pingsSent) {
                    replaceStream()
                    return@withContext
                }
                current.pingsSent += 1
                current.socket.send(SonioxSocketMessage.Text(SonioxRequest.ping(current.pingsSent)))
            }
        }
    }

    private suspend fun handle(message: SonioxSocketMessage) {
        val text = (message as? SonioxSocketMessage.Text)?.text ?: return
        val parsed = try {
            SonioxServerMessage.parse(text)
        } catch (error: Throwable) {
            fail(SonioxError.UnreadableMessage(text.take(120)))
            return
        }
        when (parsed) {
            null -> Unit
            is SonioxServerMessage.Pong -> {
                val current = connection
                if (current != null) current.pingsAnswered = maxOf(current.pingsAnswered, parsed.id ?: current.pingsSent)
                streamAnswered()
            }
            is SonioxServerMessage.Error -> {
                if (phase == Phase.stopping) {
                    endOfStream()
                } else if (parsed.error.isRetryable) {
                    replaceStream()
                } else {
                    fail(SonioxError.Refused(parsed.error.code, parsed.error.message))
                }
            }
            is SonioxServerMessage.Transcript -> {
                streamAnswered()
                val transcript = parsed.transcript
                ledger.confirm((transcript.finalAudioMs * bytesPerSecond / 1000).toInt() and 1.inv())
                for (event in assembler.consume(transcript.tokens, System.currentTimeMillis())) events.trySend(event)
                scheduleFallback()
                if (transcript.finished) endOfStream()
            }
        }
    }

    private fun streamAnswered() {
        failedAttempts = 0
        resolveStart(null)
    }

    private suspend fun connectionEnded(id: Int, error: Throwable) {
        withContext(dispatcher) {
            if (connection?.id != id) return@withContext
            val status = (error as? SonioxSocketError)?.httpStatus
            when {
                phase == Phase.stopping -> endOfStream()
                status != null && status in 400..403 -> fail(SonioxError.Refused(status, error.message ?: "refused"))
                else -> replaceStream()
            }
        }
    }

    /** Closes the current stream and opens another after a backoff delay. */
    private suspend fun replaceStream() {
        dropConnection()
        // start() returns; the session keeps trying in the background.
        resolveStart(null)
        val delayMs = timing.reconnectDelaysMs[minOf(failedAttempts, timing.reconnectDelaysMs.size - 1)]
        failedAttempts += 1
        reconnection = scope.launch {
            delay(delayMs)
            withContext(dispatcher) {
                if (phase != Phase.running || connection != null) return@withContext
                connect()
            }
        }
    }

    private fun dropConnection() {
        val current = connection ?: return
        current.pinger?.cancel()
        current.socket.close()
        connection = null
        ledger.streamEnded()
    }

    // MARK: - Local fallback endpoint

    private fun scheduleFallback() {
        val deadline = assembler.fallbackDeadline
        if (deadline == fallbackDeadline) return
        fallback?.cancel()
        fallback = null
        fallbackDeadline = deadline
        if (deadline == null) return
        fallback = scope.launch {
            delay(maxOf(0, deadline - System.currentTimeMillis()))
            withContext(dispatcher) { fallbackDue() }
        }
    }

    /** Without a connection the fallback waits: the next stream restarts its delay. */
    private suspend fun fallbackDue() {
        fallback = null
        fallbackDeadline = null
        if (phase != Phase.running) return
        val current = connection ?: return
        val utterance = assembler.expireFallback(System.currentTimeMillis())
        if (utterance == null) {
            scheduleFallback()
            return
        }
        current.socket.send(SonioxSocketMessage.Text(SonioxRequest.finalize))
        // The utterance covers all audio sent so far; resending it after a reconnection would
        // transcribe it twice.
        ledger.confirmSent()
        events.trySend(utterance)
    }

    // MARK: - Ending

    private suspend fun waitForEndOfStream() {
        if (reachedEndOfStream) return
        val waiter = CompletableDeferred<Unit>()
        endOfStreamWaiter = waiter
        val timeout = scope.launch {
            delay(timing.finishTimeoutMs)
            withContext(dispatcher) { endOfStream() }
        }
        waiter.await()
        timeout.cancel()
    }

    private fun endOfStream() {
        reachedEndOfStream = true
        val waiter = endOfStreamWaiter
        endOfStreamWaiter = null
        waiter?.complete(Unit)
    }

    private fun fail(error: SonioxError) {
        if (phase == Phase.ended) return
        val waiter = startWaiter
        if (waiter != null) {
            resolveStart(error)
        } else {
            events.trySend(SpeechEvent.Failed(error.description))
        }
        end()
    }

    private fun resolveStart(error: Throwable?) {
        val waiter = startWaiter ?: return
        startWaiter = null
        if (error != null) waiter.completeExceptionally(error) else waiter.complete(Unit)
    }

    private fun end() {
        phase = Phase.ended
        reconnection?.cancel()
        fallback?.cancel()
        fallback = null
        connection?.pinger?.cancel()
        connection?.socket?.close()
        connection = null
        audio.close()
        events.close()
        endOfStream()
        for (waiter in stopWaiters) waiter.complete(Unit)
        stopWaiters = mutableListOf()
    }
}
