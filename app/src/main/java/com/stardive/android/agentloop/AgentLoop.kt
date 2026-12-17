package com.stardive.android.agentloop

import com.stardive.android.protocol.Action
import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.AgentPhase
import com.stardive.android.protocol.AgentStatus
import com.stardive.android.protocol.CompletedStep
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.PhoneControl
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Turns utterances into actions on the phone. Ported from
 * `Core/AgentLoop/Sources/AgentLoop/AgentLoop.swift`; the behaviour described there is the
 * behaviour here.
 *
 * A loop is one long-lived session. Every utterance is an instruction or a correction; there is
 * no filter for speech meant for someone else.
 *
 * **Turns.** A turn looks at the screen (with an image), asks the model for actions and performs
 * them as they stream in, each against the look the model saw. If the reply ends without `done`,
 * or the rest of a batch can no longer be trusted (see [ScreenTrust]), the loop waits for the
 * screen to settle, looks again and asks again with the steps completed so far. A turn ends at
 * `done`, a step limit, an error or an interruption. A turn that starts within a moment of an
 * action nobody waited out also waits for the screen to settle before its first look.
 *
 * **Starting while the user is still speaking.** With [AgentLoopConfig.startsWhileSpeaking], a
 * turn starts from the partial transcript as soon as it has two words, and the model is told the
 * sentence is unfinished. Steps that cannot depend on the rest of the sentence run at once:
 * opening an app, tapping a control. Everything else is held until the sentence ends: typing,
 * `enter`, `say`, `done`, anything risky, and any step aimed at the name the transcript ends in,
 * since "open Google" may become "open Google Translate". If the sentence then ends with the words
 * the model was asked with, the held steps run; if the user said more, or the recogniser revised
 * what it heard, the model is asked again with the newer words and the steps already performed. A
 * `wait` in such a reply is the model saying nothing is certain yet and is never carried out.
 * Until something is done on the phone, the model is asked again from the look it already has, for
 * up to [AgentLoopConfig.earlyLookLifetime], rather than from a new one each time.
 *
 * **Taps sent together.** The lines of a reply arrive within milliseconds of each other, and the
 * phone takes far longer over a tap. So when a tap is about to be performed, the taps that follow
 * it in the reply and have already arrived (or arrive within
 * [AgentLoopConfig.tapGatherPause] while the screen is still trusted) go to the phone in the same
 * request, up to [AgentLoopConfig.maxTapsTogether]. Only taps that would have been performed one
 * by one anyway are joined. They cannot be interrupted part-way.
 *
 * **Interruptions and corrections.** New speech always interrupts: the model request in flight is
 * cancelled and no queued action runs. Whether the utterance then corrects the current task or
 * starts a fresh one follows one rule:
 *
 * - While a task is running, or within [AgentLoopConfig.correctionWindow] seconds of it ending,
 *   the utterance is a correction. The next turn's instruction is the earlier instruction with
 *   the utterance appended on a new line, and the steps already performed stay in the history, so
 *   "open Maps" then "no wait, Safari" works even when Maps finished opening first, and "try
 *   again" after an error means something.
 * - Otherwise the utterance starts a fresh task with an empty history. That includes any
 *   utterance after the user dismissed the task with a stop command, [stop], the Cancel button,
 *   or a "go home" or "scroll" command: a dismissed task is never corrected.
 *
 * **Local commands** ("stop", "cancel", "never mind", "go home", "home", "scroll down", "scroll
 * up"; see [LocalCommand]) never reach the model. Each halts the current task and any countdown
 * first; the navigation ones then act on the phone.
 *
 * **Risky actions.** Before an action the model announced with `confirm`, or that [RiskGate]
 * flags, the loop counts down [AgentLoopConfig.confirmationSeconds] with a `confirming` status
 * once per second. The Cancel button, a stop command, a new utterance, or the first partial
 * transcript of new speech cancels the countdown, and the action is never performed.
 *
 * **Status.** [statuses] starts with "Listening" and never repeats a status twice in a row.
 */
class AgentLoop(
    private val phone: PhoneControl,
    private val model: ActionModel,
    private val config: AgentLoopConfig = AgentLoopConfig(),
    private val clock: AgentClock = SystemClock(),
) {
    // One thread, so state is touched by one piece of work at a time, as the iOS actor arranged.
    private val dispatcher = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "agent-loop") }
        .asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val statusChannel = Channel<AgentStatus>(Channel.UNLIMITED)
    private val metricsChannel = Channel<TaskMetrics>(Channel.UNLIMITED)

    /** What the status surface should show. Read by one consumer. */
    val statuses: Flow<AgentStatus> = statusChannel.receiveAsFlow()

    /** One value per task, when it ends. Read by one consumer. */
    val metrics: Flow<TaskMetrics> = metricsChannel.receiveAsFlow()

    private var lastStatus = Statuses.listening
    private var assignment: Assignment? = null
    private var assignmentCount = 0

    /** The turn, local command or pause in progress. Each waits for the one it replaced. */
    private var work: Job? = null

    /** Pieces of work started and not yet finished, the cancelled ones still unwinding included. */
    private var unfinishedWork = 0
    private var isCountingDown = false

    /** The turn that has the phone, or is queued for it, and the assignment it works on. */
    private var activeTurn: Pair<Int, Int>? = null
    private var turnCount = 0

    private val speechLock = Any()
    private var speechSignal = CompletableDeferred<Unit>()

    private var glance: Glance? = null
    private var isGlancing = false

    /** When the loop last acted on the phone without waiting for the screen to settle. */
    private var unsettledSince: Long? = null

    /** Whether the last thing performed was `open`, which returns once the app has drawn its first screen. */
    private var lastTouchDrewItsScreen = false

    init {
        statusChannel.trySend(Statuses.listening)
    }

    /**
     * How long after an action the screen may still be moving. A turn that starts this soon after
     * an action nobody waited out settles before it looks.
     */
    private val unsettledWindowMs = 1500L

    // MARK: - What the app calls

    /**
     * Acts on a finished utterance: a local command runs at once, anything else interrupts the
     * running task and starts a turn. Returns once the work is queued.
     */
    suspend fun handle(utterance: String) = withContext(dispatcher) {
        val heard = utterance.trim()
        if (heard.isEmpty()) return@withContext
        val command = LocalCommand.parse(heard)
        if (command != null) {
            runCommand(command, heard)
            return@withContext
        }

        val now = clock.now()
        val current = assignment
        if (current != null && !current.isSpoken && activeTurn?.second == current.id) {
            // A turn is already working from this sentence's partial transcript. It carries on
            // with the finished sentence; nothing is restarted.
            current.spoken = heard
            current.isSpoken = true
            current.spokenAt = now
            assignment = current
            speechMoved()
            return@withContext
        }
        begin(heard, isSpoken = true, at = now)
    }

    /**
     * Call with each partial transcript while the user is speaking.
     *
     * With `startsWhileSpeaking`, a partial of two or more words that is not a local command
     * starts a turn, and later partials of the same sentence feed that turn. Otherwise, when the
     * loop is idle it looks at the screen (it never acts), at most once per `glanceFreshness`, and
     * the turn started next reuses the look if it is still that fresh, saving one observation.
     * During a countdown, the first partial cancels the risky action.
     */
    suspend fun handlePartial(partial: String) = withContext(dispatcher) {
        val heard = partial.trim()
        if (heard.isEmpty()) return@withContext
        if (isCountingDown) {
            isCountingDown = false
            work?.cancel()
            speechMoved()
            assignment?.endedAt = clock.now()
            emit(Statuses.listening)
            return@withContext
        }
        val now = clock.now()
        if (config.startsWhileSpeaking) {
            val current = assignment
            if (current != null && !current.isSpoken && activeTurn?.second == current.id) {
                if (current.spoken == heard) return@withContext
                current.spoken = heard
                assignment = current
                speechMoved()
                return@withContext
            }
            if (LocalCommand.parse(heard) == null && Transcript.words(heard).size >= 2) {
                begin(heard, isSpoken = false, at = now)
                return@withContext
            }
        }
        val freshGlance = glance?.let { now - it.startedAt < (config.glanceFreshness * 1000).toLong() } ?: false
        if (unfinishedWork != 0 || isGlancing || freshGlance) return@withContext
        isGlancing = true
        glance = Glance(now, scope.async { takeGlance() })
    }

    /** Cancels the countdown before a risky action, which is then never performed. */
    suspend fun cancelPendingConfirmation() = withContext(dispatcher) {
        if (!isCountingDown) return@withContext
        dismiss(Statuses.halted("Cancelled", lastStatus.detail))
    }

    /** Halts the current task and any countdown. The loop stays ready for the next utterance. */
    suspend fun stop() = withContext(dispatcher) {
        dismiss(Statuses.halted("Stopped", ""))
    }

    /** Ends the loop for good. */
    suspend fun shutdown() = withContext(dispatcher) {
        work?.cancel()
        statusChannel.close()
        metricsChannel.close()
        scope.cancel()
        dispatcher.close()
    }

    // MARK: - Work

    /** Cancels the work in progress and queues `body` to run once that work has unwound. */
    private fun startWork(body: suspend () -> Unit) {
        val previous = work
        previous?.cancel()
        speechMoved()
        isCountingDown = false
        unfinishedWork += 1
        work = scope.launch {
            previous?.join()
            try {
                body()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // The work was replaced or stopped; nothing to report.
            } finally {
                unfinishedWork -= 1
            }
        }
    }

    /** Ends the task for good (it will not be corrected), shows `status`, then returns to listening. */
    private fun dismiss(status: AgentStatus) {
        assignment = null
        emit(status)
        startWork { returnToListening() }
    }

    private suspend fun returnToListening() {
        try {
            clock.sleep(config.outcomePause)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            return
        }
        if (!currentCoroutineContext().isActive) return
        emit(Statuses.listening)
    }

    private fun emit(status: AgentStatus) {
        if (status == lastStatus) return
        lastStatus = status
        statusChannel.trySend(status)
    }

    // MARK: - Local commands

    private fun runCommand(command: LocalCommand, heard: String) {
        when (command) {
            LocalCommand.stop -> dismiss(Statuses.halted("Stopped", heard))
            LocalCommand.home -> runOnPhone(Action.Home, heard)
            // Content further down comes into view when the finger moves up.
            LocalCommand.scrollDown -> runOnPhone(Action.Swipe(com.stardive.android.protocol.SwipeDirection.up), heard)
            LocalCommand.scrollUp -> runOnPhone(Action.Swipe(com.stardive.android.protocol.SwipeDirection.down), heard)
        }
    }

    /** Halts the current task, then performs one action the user asked for directly. */
    private fun runOnPhone(action: Action, heard: String) {
        assignment = null
        emit(Statuses.acting(action, heard))
        startWork { performLocal(action) }
    }

    private suspend fun performLocal(action: Action) {
        try {
            // A look still in flight is waited out, so the phone is never asked two things at
            // once, and dropped: it shows the screen before this action.
            collectGlance()
            currentCoroutineContext().ensureActive()
            val observation = onPhone { phone.observe(includeImage = false) }
            onPhone { phone.perform(action, observation) }
            unsettledSince = clock.now()
            emit(Statuses.listening)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            return
        } catch (failure: TaskFailure) {
            emit(Statuses.failed(failure))
            returnToListening()
        }
    }

    // MARK: - Turns

    /** Runs one turn to its end, reports its outcome and metrics, then returns to listening. */
    private suspend fun runTurn(start: Turn) {
        val turn = start
        try {
            currentCoroutineContext().ensureActive()
            pursue(turn)
            turn.metrics.outcome = TaskMetrics.Outcome.Done
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            turn.metrics.outcome = if (turn.isDone) TaskMetrics.Outcome.Done else TaskMetrics.Outcome.Interrupted
        } catch (error: Throwable) {
            if (turn.isDone) {
                turn.metrics.outcome = TaskMetrics.Outcome.Done
            } else {
                val failure = error as? TaskFailure ?: TaskFailure.Model(TaskFailure.describe(error))
                end(turn.assignmentID)
                emit(Statuses.failed(failure))
                turn.metrics.outcome = TaskMetrics.Outcome.Failed(failure.detail)
            }
        }
        if (currentCoroutineContext().isActive) noteSentenceEnd(turn)
        if (activeTurn?.first == turn.serial) {
            if (turn.startedAt != turn.spokenAt) assignment?.let { turn.metrics.instruction = it.instruction }
            activeTurn = null
        }
        // Times are counted from the end of the sentence, or from the start of a turn whose
        // sentence never ended, so work done while the user was speaking shows as negative.
        val reference = turn.spokenAt ?: turn.startedAt
        turn.metrics.utteranceReceivedAt = reference
        turn.metrics.startedEarlyBy = maxOf(0.0, (reference - turn.startedAt) / 1000.0)
        turn.metrics.firstActionEmittedAfter = turn.firstEmittedAt?.let { (it - reference) / 1000.0 }
        turn.metrics.firstActionPerformedAfter = turn.firstPerformedAt?.let { (it - reference) / 1000.0 }
        turn.metrics.totalTime = (clock.now() - reference) / 1000.0
        metricsChannel.trySend(turn.metrics)
        if (!currentCoroutineContext().isActive) return
        returnToListening()
    }

    /** Looks, asks and acts until the model says `done`. */
    private suspend fun pursue(turn: Turn) {
        var observation = firstLook()
        var lookedAt = clock.now()
        while (true) {
            emit(Statuses.thinking(heard(turn)))
            val batchEnd = runBatch(observation, turn)
            if (batchEnd is BatchEnd.Done) return
            // Checked before settling and looking, which would only delay the error.
            if (turn.metrics.modelCalls - turn.metrics.earlyModelCalls >= config.maxModelCalls) {
                throw TaskFailure.Limit("Stopped after ${config.maxModelCalls} model calls without finishing")
            }
            val recentLook = clock.now() - lookedAt <= (config.earlyLookLifetime * 1000).toLong()
            when {
                batchEnd is BatchEnd.AskAgain && recentLook -> {
                    // The look it decided from still serves.
                }
                batchEnd is BatchEnd.AskAgain || (batchEnd is BatchEnd.LookAgain && !batchEnd.afterTouching) ->
                    observation = onPhone { phone.observe(includeImage = true) }
                batchEnd is BatchEnd.LookAgain && batchEnd.afterTouching && lastTouchDrewItsScreen -> {
                    observation = onPhone { phone.observe(includeImage = true) }
                    unsettledSince = null
                }
                else -> observation = settledLook()
            }
            lookedAt = clock.now()
        }
    }

    /** Waits, with the configured strategy, for the screen to stop changing. */
    private suspend fun settle() {
        onPhone { config.settling.waitUntilSettled(phone, clock) }
        unsettledSince = null
    }

    /** Waits for the screen to stop changing and returns a look at it. */
    private suspend fun settledLook(): Observation {
        val look = onPhone { config.settling.settledLook(phone, clock) }
        unsettledSince = null
        return look
    }

    private sealed class BatchEnd {
        data object Done : BatchEnd()

        /**
         * The model must decide again from a new look. `afterTouching` is false when the batch
         * performed nothing on the phone, so there is no change to wait out.
         */
        data class LookAgain(val afterTouching: Boolean) : BatchEnd()

        /**
         * The model must decide again because the user has said more, and the batch performed
         * nothing on the phone: the look it decided from still serves while it is recent.
         */
        data object AskAgain : BatchEnd()
    }

    /** Makes one model call and performs the actions of its reply as they arrive. */
    private suspend fun runBatch(observation: Observation, turn: Turn): BatchEnd {
        currentCoroutineContext().ensureActive()
        if (!sentenceHasEnded(turn) && turn.metrics.earlyModelCalls >= config.maxEarlyModelCalls) {
            // Enough asked on half a sentence; the next request waits for the whole of it.
            while (!sentenceHasEnded(turn)) nextSpeech()
        }
        val current = assignment ?: throw kotlinx.coroutines.CancellationException()
        if (!owns(turn)) throw kotlinx.coroutines.CancellationException()
        noteSentenceEnd(turn)
        val early = !current.isSpoken
        val request = ModelRequest(
            instruction = current.instruction,
            observation = observation,
            history = current.history.toList(),
            sentenceUnfinished = early,
        )
        turn.metrics.modelCalls += 1
        if (early) turn.metrics.earlyModelCalls += 1
        val call = ModelCall(model, request, scope)
        try {
            return carryOut(call.events, observation, if (early) current.spoken else null, turn)
        } finally {
            call.cancel()
        }
    }

    /**
     * Performs a reply's actions in order, each against `observation`, until the reply ends, the
     * model says `done`, or an action arrives that the screen can no longer be trusted for.
     */
    private suspend fun carryOut(
        reply: ReplyEvents,
        observation: Observation,
        askedWhileHearing: String?,
        turn: Turn,
    ): BatchEnd {
        var trust = ScreenTrust.asObserved
        var announcedRisk: String? = null
        var sawAction = false
        var touchedPhone = false
        // Null once the sentence has ended as the model heard it; the reply is then an ordinary one.
        var heardThen = askedWhileHearing
        try {
            while (true) {
                val event = reply.next() ?: break
                currentCoroutineContext().ensureActive()
                if (event !is ModelEvent.ActionEmitted) {
                    if (event is ModelEvent.Finished) turn.metrics.modelTimings += event.timing
                    continue
                }
                val action = event.action
                // After `done` the reply is read to its end only to collect its timing.
                if (turn.isDone) continue
                if (turn.firstEmittedAt == null) turn.firstEmittedAt = clock.now()
                sawAction = true

                val asked = heardThen
                if (asked != null) {
                    var speech = speech(since = asked, turn = turn)
                    // "wait" is the model saying that nothing is certain yet. It is never carried
                    // out: the model is asked again when the user has said more or has finished.
                    if (action is Action.Wait) continue
                    val needsRest = needsRestOfSentence(action, observation, asked)
                    if (needsRest && speech == Speech.unchanged) speech = speechAfter(asked, turn)
                    if (speech == Speech.endedAsAsked) {
                        heardThen = null
                        noteSentenceEnd(turn)
                    } else if ((speech == Speech.saidMore && needsRest) || speech == Speech.revised) {
                        return if (touchedPhone) BatchEnd.LookAgain(true) else BatchEnd.AskAgain
                    }
                }

                when (action) {
                    is Action.Done -> {
                        record(CompletedStep(action), turn.assignmentID)
                        end(turn.assignmentID)
                        turn.isDone = true
                        emit(Statuses.done(turn.answer ?: action.summary))
                    }
                    is Action.Say -> {
                        record(CompletedStep(action), turn.assignmentID)
                        turn.answer = action.text
                        emit(Statuses.acting(action, action.text))
                    }
                    is Action.Confirm -> announcedRisk = action.what
                    else -> {
                        if (!trust.permits(action)) return BatchEnd.LookAgain(touchedPhone)
                        if (turn.metrics.actions >= config.maxActions) {
                            throw TaskFailure.Limit("Stopped after ${config.maxActions} actions without finishing")
                        }
                        val problem = observation.problem(action)
                        if (problem != null) {
                            record(CompletedStep(action, outcome = "failed: $problem"), turn.assignmentID)
                            return BatchEnd.LookAgain(touchedPhone)
                        }
                        val risk = announcedRisk ?: RiskGate.risk(action, observation)
                        if (risk != null) countDown(risk)
                        announcedRisk = null
                        // Taps that follow in the same reply go to the phone with this one, as
                        // long as each would have been performed anyway.
                        val together = mutableListOf(action)
                        var trustAfter = trust.after(action, observation)
                        while (action.isTap && together.size < config.maxTapsTogether) {
                            if (trustAfter == ScreenTrust.asObserved && config.tapGatherPause > 0) {
                                reply.waitForArrival(config.tapGatherPause)
                            }
                            val performed = turn.metrics.actions + together.size
                            val next = reply.takeArrivedAction { tap ->
                                if (!tap.isTap || !trustAfter.permits(tap) || performed >= config.maxActions) {
                                    false
                                } else if (observation.problem(tap) != null) {
                                    false
                                } else if (RiskGate.risk(tap, observation) != null) {
                                    false
                                } else {
                                    val heard = heardThen
                                    heard == null || !needsRestOfSentence(tap, observation, heard)
                                }
                            } ?: break
                            together += next
                            trustAfter = trustAfter.after(next, observation)
                        }
                        emit(Statuses.acting(action, heard(turn)))
                        perform(together, observation, turn)
                        touchedPhone = true
                        trust = trustAfter
                    }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (turn.isDone) return BatchEnd.Done
            val failure = error as? TaskFailure
            if (failure != null) throw failure
            val asked = heardThen ?: throw TaskFailure.Model(TaskFailure.describe(error))
            // A request made on half a sentence may fail quietly: the model is asked again once
            // the user has said more.
            speechAfter(asked, turn)
            return if (touchedPhone) BatchEnd.LookAgain(true) else BatchEnd.AskAgain
        }
        // A stream whose reader was cancelled ends quietly, so cancellation is checked here.
        currentCoroutineContext().ensureActive()
        if (turn.isDone) return BatchEnd.Done
        val asked = heardThen
        if (asked != null) {
            // Everything the words so far allow is done. If the user has said more meanwhile, the
            // model is asked again at once; otherwise waiting for more words is also the time the
            // screen needs to settle.
            if (speech(since = asked, turn = turn) != Speech.unchanged) {
                return if (touchedPhone) BatchEnd.LookAgain(true) else BatchEnd.AskAgain
            }
            if (!touchedPhone) {
                speechAfter(asked, turn)
                return BatchEnd.AskAgain
            }
            if (lastTouchDrewItsScreen) unsettledSince = null else settle()
            speechAfter(asked, turn)
            return BatchEnd.LookAgain(false)
        }
        if (!sawAction) throw TaskFailure.Model("The model returned no actions")
        return BatchEnd.LookAgain(touchedPhone)
    }

    // MARK: - Speech in progress

    /** What the user has said since a model request was made with the transcript `asked`. */
    private enum class Speech {
        /** Still speaking, and nothing new was heard. */
        unchanged,

        /** More words followed, and those of `asked` stand. */
        saidMore,

        /** The recogniser changed words of `asked`. */
        revised,

        /** The sentence ended with exactly the words of `asked`. */
        endedAsAsked,
    }

    /** Whether `turn` is still the one working on the current assignment. */
    private fun owns(turn: Turn): Boolean {
        val current = assignment ?: return false
        return current.id == turn.assignmentID && activeTurn?.first == turn.serial
    }

    private fun sentenceHasEnded(turn: Turn): Boolean {
        val current = assignment ?: throw kotlinx.coroutines.CancellationException()
        if (!owns(turn)) throw kotlinx.coroutines.CancellationException()
        return current.isSpoken
    }

    private fun speech(since: String, turn: Turn): Speech {
        val current = assignment ?: throw kotlinx.coroutines.CancellationException()
        if (!owns(turn)) throw kotlinx.coroutines.CancellationException()
        if (Transcript.sameWords(current.spoken, since)) {
            return if (current.isSpoken) Speech.endedAsAsked else Speech.unchanged
        }
        return if (Transcript.extends(current.spoken, since)) Speech.saidMore else Speech.revised
    }

    /** Waits until the user has said more than `asked` or the sentence has ended. */
    private suspend fun speechAfter(asked: String, turn: Turn): Speech {
        while (true) {
            val speech = speech(since = asked, turn = turn)
            if (speech != Speech.unchanged) return speech
            nextSpeech()
        }
    }

    /** Suspends until the next partial or utterance. */
    private suspend fun nextSpeech() {
        currentCoroutineContext().ensureActive()
        val signal = synchronized(speechLock) { speechSignal }
        signal.await()
        currentCoroutineContext().ensureActive()
    }

    /** Wakes the turn waiting in [nextSpeech], if one is. */
    private fun speechMoved() {
        val next = CompletableDeferred<Unit>()
        val previous = synchronized(speechLock) {
            val old = speechSignal
            speechSignal = next
            old
        }
        previous.complete(Unit)
    }

    /**
     * Whether an action from a reply written on the unfinished transcript `heard` must wait for
     * the end of the sentence: it writes or reports something, it is risky, or it is aimed at the
     * name the transcript ends in, which the next word may change.
     */
    private fun needsRestOfSentence(action: Action, observation: Observation, heard: String): Boolean =
        when (action) {
            is Action.Done, is Action.Say, is Action.Confirm, is Action.TypeText, Action.Enter -> true
            is Action.Wait, is Action.Swipe, Action.Home -> false
            is Action.Open -> Transcript.endsInside(heard, action.app)
            is Action.Tap, is Action.TapPoint -> {
                if (RiskGate.risk(action, observation) != null) {
                    true
                } else {
                    val target = observation.target(action)
                    target != null && Transcript.endsInside(heard, target.label)
                }
            }
        }

    /** Records when the sentence a turn started early on ended, once it has. */
    private fun noteSentenceEnd(turn: Turn) {
        val current = assignment ?: return
        if (turn.spokenAt != null) return
        if (current.id != turn.assignmentID) return
        if (activeTurn?.first != turn.serial) return
        if (!current.isSpoken) return
        turn.spokenAt = current.spokenAt
    }

    /** The latest transcript of the sentence a turn works on, for the status detail. */
    private fun heard(turn: Turn): String {
        val current = assignment ?: return turn.heard
        if (current.id != turn.assignmentID || activeTurn?.first != turn.serial) return turn.heard
        return current.spoken
    }

    /**
     * Shows the seconds left, once per second, before a risky action. Throws
     * [kotlinx.coroutines.CancellationException] when anything cancels the countdown.
     */
    private suspend fun countDown(what: String) {
        isCountingDown = true
        for (secondsLeft in config.confirmationSeconds downTo 1) {
            emit(Statuses.confirming(what, secondsLeft))
            clock.sleep(1.0)
            currentCoroutineContext().ensureActive()
        }
        isCountingDown = false
    }

    /**
     * Performs actions and records how they went, even when the turn is interrupted while they
     * are in flight: the next turn's model should know what may have happened.
     */
    private suspend fun perform(actions: List<Action>, observation: Observation, turn: Turn) {
        fun target(action: Action): String = observation.target(action)?.label ?: ""
        try {
            if (actions.size == 1) {
                phone.perform(actions[0], observation)
            } else {
                phone.perform(actions, observation)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            unsettledSince = clock.now()
            for (action in actions) {
                record(
                    CompletedStep(action, target(action), "interrupted; it may not have happened"),
                    turn.assignmentID,
                )
            }
            throw cancelled
        } catch (error: Throwable) {
            val failure = TaskFailure.Phone(TaskFailure.describe(error))
            for (action in actions) {
                record(CompletedStep(action, target(action), "failed: ${failure.detail}"), turn.assignmentID)
            }
            throw failure
        }
        unsettledSince = clock.now()
        lastTouchDrewItsScreen = actions.lastOrNull() is Action.Open
        for (action in actions) record(CompletedStep(action, target(action)), turn.assignmentID)
        turn.metrics.actions += actions.size
        if (turn.firstPerformedAt == null) turn.firstPerformedAt = clock.now()
        currentCoroutineContext().ensureActive()
    }

    /**
     * Runs a phone request for a turn or local command. Its failure becomes a
     * [TaskFailure.Phone]; if the work was cancelled meanwhile, the result is discarded.
     */
    private suspend fun <T> onPhone(request: suspend () -> T): T {
        try {
            val result = request()
            currentCoroutineContext().ensureActive()
            return result
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw TaskFailure.Phone(TaskFailure.describe(error))
        }
    }

    /** Adds a step to the history of the assignment a turn belongs to. */
    private fun record(step: CompletedStep, assignmentID: Int) {
        val current = assignment ?: return
        if (current.id != assignmentID) return
        current.history += step
    }

    /** Marks an assignment as ended now, which starts its correction window. */
    private fun end(assignmentID: Int) {
        val current = assignment ?: return
        if (current.id != assignmentID) return
        current.endedAt = clock.now()
    }

    // MARK: - Looking

    /**
     * The look a turn starts from: the glance taken during speech when it is fresh enough,
     * otherwise a new observation.
     */
    private suspend fun firstLook(): Observation {
        val glance = collectGlance()
        currentCoroutineContext().ensureActive()
        val now = clock.now()
        val unsettled = unsettledSince
        if (unsettled != null && now - unsettled < unsettledWindowMs) return settledLook()
        if (glance != null && now - glance.second <= (config.glanceFreshness * 1000).toLong()) return glance.first
        return onPhone { phone.observe(includeImage = true) }
    }

    /**
     * Takes the glance, if there is one, waiting for it to finish so that two requests to the
     * phone never overlap. Null when there was no glance or it failed.
     */
    private suspend fun collectGlance(): Pair<Observation, Long>? {
        val glance = glance ?: return null
        this.glance = null
        return try {
            glance.look.await()
        } catch (error: Throwable) {
            null
        }
    }

    private suspend fun takeGlance(): Pair<Observation, Long> {
        try {
            val seen = phone.observe(includeImage = true)
            return seen to clock.now()
        } finally {
            isGlancing = false
        }
    }

    // MARK: - State

    private fun begin(heard: String, isSpoken: Boolean, at: Long) {
        val corrected = assignment
        if (corrected != null && corrected.acceptsCorrection(at, config.correctionWindow)) {
            // A sentence whose turn died before it ended is replaced, not kept as an instruction line.
            if (corrected.isSpoken) corrected.earlier = corrected.instruction
            corrected.spoken = heard
            corrected.isSpoken = isSpoken
            corrected.spokenAt = if (isSpoken) at else null
            corrected.endedAt = null
            assignment = corrected
        } else {
            assignmentCount += 1
            assignment = Assignment(
                id = assignmentCount,
                spoken = heard,
                isSpoken = isSpoken,
                spokenAt = if (isSpoken) at else null,
            )
        }
        val current = assignment ?: return

        turnCount += 1
        activeTurn = turnCount to current.id
        val turn = Turn(
            serial = turnCount,
            assignmentID = current.id,
            heard = heard,
            startedAt = at,
            spokenAt = current.spokenAt,
            metrics = TaskMetrics(current.instruction, at),
        )
        emit(Statuses.thinking(heard))
        startWork { runTurn(turn) }
    }

    /** The instruction the loop is working on, kept after it ends so a follow-up can correct it. */
    private class Assignment(
        val id: Int,
        var spoken: String,
        var isSpoken: Boolean,
        var spokenAt: Long?,
    ) {
        /** The instruction lines from earlier utterances that the current one corrects. */
        var earlier = ""

        /** Steps performed for this instruction across all of its turns, oldest first. */
        val history = mutableListOf<CompletedStep>()

        /** When the last turn ended; null while one is running. */
        var endedAt: Long? = null

        /** What the user asked for, with corrections on new lines. */
        val instruction: String get() = if (earlier.isEmpty()) spoken else "$earlier\n$spoken"

        fun acceptsCorrection(at: Long, window: Double): Boolean {
            val ended = endedAt ?: return true
            return at - ended <= (window * 1000).toLong()
        }
    }

    /** The state of one turn, owned by the work that runs it. */
    private class Turn(
        val serial: Int,
        val assignmentID: Int,
        /** The transcript that started the turn, shown as the status detail. */
        val heard: String,
        val startedAt: Long,
        /** When the sentence ended; null while a turn started early is still hearing it. */
        var spokenAt: Long?,
        val metrics: TaskMetrics,
    ) {
        var firstEmittedAt: Long? = null
        var firstPerformedAt: Long? = null

        /** The text of the turn's latest `say`. */
        var answer: String? = null

        /** Whether the model has declared the instruction complete. */
        var isDone = false
    }

    /** A look at the screen taken while the user was still speaking. */
    private class Glance(
        val startedAt: Long,
        /** The look and when it came back. */
        val look: Deferred<Pair<Observation, Long>>,
    )
}
