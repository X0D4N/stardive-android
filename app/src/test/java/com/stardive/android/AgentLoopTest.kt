package com.stardive.android

import com.stardive.android.agentloop.AgentClock
import com.stardive.android.agentloop.AgentLoop
import com.stardive.android.agentloop.AgentLoopConfig
import com.stardive.android.agentloop.TaskMetrics
import com.stardive.android.protocol.Action
import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.AgentPhase
import com.stardive.android.protocol.AgentStatus
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import com.stardive.android.protocol.ModelTiming
import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.PhoneControl
import com.stardive.android.protocol.ScreenElement
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The loop, driven end to end against a fake phone and a scripted model: no screen and no network,
 * but the real [AgentLoop] with its trust, batching, countdown and settle rules. This is the
 * "open the calculator and multiply twelve by twelve" instruction at the logic level.
 */
class AgentLoopTest {

    /** Real time, but a sleep returns at once: the countdown is checked, not waited out. */
    private class ImmediateClock : AgentClock {
        override fun now(): Long = System.currentTimeMillis()
        override suspend fun sleep(seconds: Double) = Unit
    }

    private class FakePhone(private var screens: List<Observation>) : PhoneControl {
        val performed: MutableList<Action> = Collections.synchronizedList(mutableListOf())
        private var index = 0

        /** Each look shows the next scripted screen, as a real screen changes after an action. */
        override suspend fun observe(includeImage: Boolean): Observation {
            val seen = screens[minOf(index, screens.lastIndex)]
            if (index < screens.lastIndex) index++
            return seen
        }

        override suspend fun perform(action: Action, decidedFrom: Observation) {
            performed += action
        }
    }

    private class ScriptedModel(private val script: List<List<Action>>) : ActionModel {
        var calls = 0
            private set

        override val name: String get() = "scripted"

        override fun actions(request: ModelRequest): Flow<ModelEvent> = flow {
            val batch = script.getOrElse(calls) { emptyList() }
            calls += 1
            for (action in batch) emit(ModelEvent.ActionEmitted(action))
            emit(ModelEvent.Finished(ModelTiming(10.0, 20.0, 30.0)))
        }
    }

    private fun element(index: Int, kind: String, label: String, x: Double, y: Double) =
        ScreenElement(index, kind, label, "", x, y, 60.0, 60.0)

    private fun screen(vararg elements: ScreenElement) =
        Observation(null, 400.0, 800.0, elements.toList())

    /** Runs one utterance and returns the statuses seen and the task's metrics. */
    private fun drive(loop: AgentLoop, utterance: String): Pair<List<AgentStatus>, TaskMetrics> = runBlocking {
        val statuses = Collections.synchronizedList(mutableListOf<AgentStatus>())
        val finished = CompletableDeferred<TaskMetrics>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { loop.statuses.collect { statuses += it } }
        scope.launch { loop.metrics.collect { if (!finished.isCompleted) finished.complete(it) } }
        withTimeout(10_000) {
            loop.handle(utterance)
            finished.await()
        }
        statuses.toList() to finished.await()
    }

    @Test
    fun theCalculatorInstructionRunsEndToEnd() {
        val home = screen(
            element(1, "Button", "Phone", 20.0, 600.0),
            element(2, "Button", "Messages", 100.0, 600.0),
            element(3, "Button", "Calculator", 180.0, 600.0),
        )
        val calculator = screen(
            element(1, "Key", "1", 20.0, 400.0),
            element(2, "Key", "2", 100.0, 400.0),
            element(3, "Key", "x", 180.0, 400.0),
            element(4, "Key", "1", 20.0, 480.0),
            element(5, "Key", "2", 100.0, 480.0),
            element(6, "Key", "=", 260.0, 480.0),
        )
        val phone = FakePhone(listOf(home, calculator))
        val model = ScriptedModel(
            listOf(
                listOf(Action.Open("Calculator")),
                listOf(Action.Tap(1), Action.Tap(2), Action.Tap(3), Action.Tap(4), Action.Tap(5), Action.Tap(6), Action.Done("144")),
            ),
        )
        val loop = AgentLoop(phone, model, AgentLoopConfig())

        val (statuses, metrics) = drive(loop, "open the calculator and multiply twelve by twelve")

        // The app was opened, then the six keys were pressed in order, in one batch of taps.
        assertEquals(
            listOf(Action.Open("Calculator"), Action.Tap(1), Action.Tap(2), Action.Tap(3), Action.Tap(4), Action.Tap(5), Action.Tap(6)),
            phone.performed.toList(),
        )
        assertEquals(TaskMetrics.Outcome.Done, metrics.outcome)
        assertEquals(7, metrics.actions)
        assertEquals(2, metrics.modelCalls)
        assertTrue(statuses.any { it.phase == AgentPhase.done && it.label == "Done" })
        assertTrue(statuses.any { it.phase == AgentPhase.acting })
    }

    @Test
    fun aCommittingTapCountsDownAndRuns() {
        val inbox = screen(
            element(1, "TextField", "Message", 20.0, 300.0),
            element(2, "Button", "Send", 300.0, 300.0),
        )
        val phone = FakePhone(listOf(inbox))
        val model = ScriptedModel(
            listOf(listOf(Action.Confirm("Send the message"), Action.Tap(2), Action.Done(""))),
        )
        val loop = AgentLoop(phone, model, AgentLoopConfig())

        val (statuses, metrics) = drive(loop, "send it")

        val countdowns = statuses.filter { it.phase == AgentPhase.confirming }.mapNotNull { it.countdown }
        assertEquals(listOf(3.0, 2.0, 1.0), countdowns)
        assertEquals(listOf<Action>(Action.Tap(2)), phone.performed.toList())
        assertEquals(TaskMetrics.Outcome.Done, metrics.outcome)
    }

    @Test
    fun aTapOnNothingListedIsDroppedAndTheModelIsAskedAgain() {
        val first = screen(element(1, "Button", "Settings", 20.0, 100.0))
        val second = screen(element(1, "Button", "Settings", 20.0, 100.0), element(2, "Button", "Display", 20.0, 200.0))
        val phone = FakePhone(listOf(first, second))
        val model = ScriptedModel(
            listOf(
                listOf(Action.Tap(9)),
                listOf(Action.Tap(2), Action.Done("")),
            ),
        )
        val loop = AgentLoop(phone, model, AgentLoopConfig())

        val (_, metrics) = drive(loop, "open display settings")

        assertEquals(listOf<Action>(Action.Tap(2)), phone.performed.toList())
        assertEquals(TaskMetrics.Outcome.Done, metrics.outcome)
        assertEquals(2, metrics.modelCalls)
    }
}
