package com.stardive.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stardive.android.agentloop.AgentClock
import com.stardive.android.agentloop.AgentLoop
import com.stardive.android.agentloop.AgentLoopConfig
import com.stardive.android.agentloop.TaskMetrics
import com.stardive.android.phone.AccessibilityPhoneControl
import com.stardive.android.phone.StardiveAccessibilityService
import com.stardive.android.protocol.Action
import com.stardive.android.protocol.ActionModel
import com.stardive.android.protocol.AgentPhase
import com.stardive.android.protocol.AgentStatus
import com.stardive.android.protocol.ModelEvent
import com.stardive.android.protocol.ModelRequest
import com.stardive.android.protocol.ModelTiming
import com.stardive.android.protocol.Observation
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real Android screen, read and touched through the app's accessibility service, on an
 * emulator. No API key is involved: the model is scripted, so what is proven here is the phone
 * side (element listing, the screenshot, gesture dispatch) and the loop that drives it.
 *
 * The accessibility service is turned on before these tests run; see scripts/emulator-check.sh.
 */
@RunWith(AndroidJUnit4::class)
class AccessibilityLoopTest {

    /**
     * Turns the service on from inside the test. Installing the app resets the setting, so it
     * cannot be left to a step before the test run; the instrumentation runs as the shell user
     * and may set it itself.
     */
    private fun enableService() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.executeShellCommand(
            "settings put secure enabled_accessibility_services " +
                "com.stardive.android/com.stardive.android.phone.StardiveAccessibilityService",
        ).close()
        automation.executeShellCommand("settings put secure accessibility_enabled 1").close()
    }

    private fun service(): StardiveAccessibilityService {
        enableService()
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            StardiveAccessibilityService.instance?.let { return it }
            Thread.sleep(200)
        }
        throw AssertionError("Stardive's accessibility service did not connect")
    }

    private fun waitFor(what: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(150)
        }
        throw AssertionError("timed out waiting for $what")
    }

    @Test
    fun readsTheScreenAndItsScreenshot() = runBlocking {
        val phone = AccessibilityPhoneControl(service())
        val seen = phone.observe(includeImage = true)

        assertTrue("the screen has no size", seen.width > 0 && seen.height > 0)
        assertTrue("no elements were listed", seen.elements.isNotEmpty())
        assertTrue("the elements are not numbered from 1", seen.elements.first().index == 1)
        assertTrue("the elements are not in list order", seen.elements.map { it.index } == (1..seen.elements.size).toList())
        assertTrue("no element had a label", seen.elements.any { it.label.isNotEmpty() })
        assertTrue("an element sits outside the screen", seen.elements.all { it.x >= 0 && it.y >= 0 && it.width > 0 && it.height > 0 })
        assertNotNull("no screenshot came back", seen.jpeg)
        assertTrue("the screenshot is too small to be a screen", (seen.jpeg?.size ?: 0) > 5_000)
        println(
            "screen ${seen.width}x${seen.height} points, ${seen.elements.size} elements, " +
                "${(seen.jpeg?.size ?: 0) / 1024} KB jpeg, app ${seen.appBundleId}",
        )
        seen.elements.take(12).forEach { println("  ${it.index} ${it.kind} \"${it.label}\" at ${it.centerX.toInt()},${it.centerY.toInt()}") }
    }

    @Test
    fun tappingAListedElementOpensIt() = runBlocking {
        val phone = AccessibilityPhoneControl(service())
        // The home screen, whatever state the emulator is in: go there first.
        val service = service()
        service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        Thread.sleep(1_500)

        val home = phone.observe(includeImage = false)
        val settings: ScreenElement = home.elements.firstOrNull {
            it.label.equals("Settings", ignoreCase = true) ||
                it.label.contains("Settings", ignoreCase = true) ||
                it.identifier.contains("settings", ignoreCase = true)
        } ?: throw AssertionError(
            "no Settings icon on the home screen; listed: " +
                home.elements.joinToString { "${it.index}:${it.kind}:${it.label}" },
        )

        phone.perform(Action.Tap(settings.index), home)
        waitFor("Settings to come to the front") {
            runBlocking { phone.observe(includeImage = false).appBundleId.contains("settings") }
        }
    }

    @Test
    fun theLoopRunsAScriptedInstructionOnTheRealScreen() = runBlocking {
        val phone = AccessibilityPhoneControl(service())
        service().performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        Thread.sleep(1_500)
        val home = phone.observe(includeImage = false)
        val settings = home.elements.firstOrNull { it.label.contains("Settings", ignoreCase = true) }
            ?: throw AssertionError("no Settings icon on the home screen")

        // The model says: tap that element, then done. The loop has to look, tap and report.
        val model = object : ActionModel {
            var calls = 0
            override val name: String get() = "scripted"
            override fun actions(request: ModelRequest): Flow<ModelEvent> = flow {
                calls += 1
                if (calls == 1) {
                    emit(ModelEvent.ActionEmitted(Action.Tap(settings.index)))
                } else {
                    emit(ModelEvent.ActionEmitted(Action.Done("opened settings")))
                }
                emit(ModelEvent.Finished(ModelTiming(10.0, 20.0, 30.0)))
            }
        }
        val loop = AgentLoop(phone, model, AgentLoopConfig())

        val statuses = Collections.synchronizedList(mutableListOf<AgentStatus>())
        val finished = CompletableDeferred<TaskMetrics>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { loop.statuses.collect { statuses += it } }
        scope.launch { loop.metrics.collect { if (!finished.isCompleted) finished.complete(it) } }

        withTimeout(60_000) {
            loop.handle("open settings")
            finished.await()
        }

        assertEquals(TaskMetrics.Outcome.Done, finished.await().outcome)
        assertTrue("the loop never showed Done", statuses.any { it.phase == AgentPhase.done })
        assertTrue("the loop never showed it was acting", statuses.any { it.phase == AgentPhase.acting })
        waitFor("Settings to come to the front") {
            runBlocking { phone.observe(includeImage = false).appBundleId.contains("settings") }
        }
    }
}
