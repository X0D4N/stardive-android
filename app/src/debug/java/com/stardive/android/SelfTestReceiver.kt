package com.stardive.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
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

/**
 * Debug builds only: the app's own self-test, run by a machine.
 *
 *     adb shell am broadcast -a com.stardive.android.SELFTEST
 *     adb shell run-as com.stardive.android cat files/selftest.txt
 *
 * It lives inside the app rather than in an instrumented test because an instrumented test runs in
 * the test package's process, and the accessibility service runs in the app's: a test could never
 * see the service's instance. Here everything is one process, and the checks use the same classes
 * the app does, with a scripted model, so no API key is involved.
 */
class SelfTestReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            val lines = mutableListOf<String>()
            var passed = true
            fun record(name: String, condition: Boolean, detail: String = "") {
                if (!condition) passed = false
                lines += (if (condition) "PASS " else "FAIL ") + name + if (detail.isEmpty()) "" else " - $detail"
            }

            try {
                val service = StardiveAccessibilityService.instance
                record("accessibility service connected", service != null)
                if (service != null) runChecks(service, ::record, lines)
            } catch (error: Throwable) {
                record("no exception", false, error.toString())
            }
            lines += if (passed) "RESULT PASS" else "RESULT FAIL"
            val text = lines.joinToString("\n")
            context.openFileOutput(FILE, Context.MODE_PRIVATE).use { it.write(text.toByteArray()) }
            Log.i(TAG, text)
            pending.finish()
        }.start()
    }

    private fun runChecks(
        service: StardiveAccessibilityService,
        record: (String, Boolean, String) -> Unit,
        lines: MutableList<String>,
    ) = runBlocking {
        val phone = AccessibilityPhoneControl(service)

        // 1. Reading the screen: the element list and the screenshot.
        val seen = phone.observe(includeImage = true)
        record("screen has a size", seen.width > 0 && seen.height > 0, "${seen.width.toInt()}x${seen.height.toInt()} points")
        record("elements listed", seen.elements.isNotEmpty(), "${seen.elements.size} elements")
        record("numbered from 1 in list order", seen.elements.map { it.index } == (1..seen.elements.size).toList(), "")
        record("every element has a label or an identifier", seen.elements.all { it.label.isNotEmpty() || it.identifier.isNotEmpty() }, "")
        record("every element is on the screen", seen.elements.all { it.x >= 0 && it.y >= 0 && it.width > 0 && it.height > 0 }, "")
        record("screenshot came back", (seen.jpeg?.size ?: 0) > 5_000, "${(seen.jpeg?.size ?: 0) / 1024} KB")
        record("app in front is known", seen.appBundleId.isNotEmpty(), seen.appBundleId)
        lines += "  elements:"
        seen.elements.take(15).forEach {
            lines += "    ${it.index} ${it.kind} \"${it.label}\" at ${it.centerX.toInt()},${it.centerY.toInt()}"
        }

        // 2. Touching the screen: a tap on a listed element must land on it.
        val keys = seen.elements.firstOrNull { it.label.equals("API KEYS", ignoreCase = true) }
        record("the app's own API KEYS button is listed", keys != null, "")
        if (keys != null) {
            phone.perform(Action.Tap(keys.index), seen)
            Thread.sleep(1_200)
            val after = phone.observe(includeImage = false)
            val opened = after.elements.any {
                it.label.contains("OpenRouter", ignoreCase = true) || it.label.contains("Soniox", ignoreCase = true)
            }
            record("the tap opened the keys dialog", opened, "${after.elements.size} elements after the tap")
            service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            Thread.sleep(800)
        }

        // 3. The loop, end to end, with a scripted model: say, then done.
        val model = object : ActionModel {
            override val name: String get() = "scripted"
            override fun actions(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.ActionEmitted(Action.Say("self test")))
                emit(ModelEvent.ActionEmitted(Action.Done("self test finished")))
                emit(ModelEvent.Finished(ModelTiming(10.0, 20.0, 30.0)))
            }
        }
        val clock = object : AgentClock {
            override fun now(): Long = System.currentTimeMillis()
            override suspend fun sleep(seconds: Double) = Unit
        }
        val loop = AgentLoop(phone, model, AgentLoopConfig(), clock)
        val statuses = Collections.synchronizedList(mutableListOf<AgentStatus>())
        val finished = CompletableDeferred<TaskMetrics>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { loop.statuses.collect { statuses += it } }
        scope.launch { loop.metrics.collect { if (!finished.isCompleted) finished.complete(it) } }
        withTimeout(30_000) {
            loop.handle("run the self test")
            finished.await()
        }
        val metrics = finished.await()
        record("the loop finished the instruction", metrics.outcome == TaskMetrics.Outcome.Done, metrics.outcome.toString())
        record("the loop showed Done", statuses.any { it.phase == AgentPhase.done }, "")
        record("the loop showed the answer", statuses.any { it.phase == AgentPhase.acting && it.detail == "self test" }, "")
        lines += "  statuses: " + statuses.joinToString(" | ") { "${it.phase}:${it.label}" }
        loop.shutdown()

        // 4. A sweep of real apps: what each screen looks like to the model, and how long it
        // takes to read, plus one tap that must change the screen it lands on.
        for (app in listOf("Settings", "Calculator", "Contacts", "Clock", "Messages", "Files")) {
            try {
                val before = phone.observe(includeImage = false)
                val openBegan = System.currentTimeMillis()
                phone.perform(Action.Open(app), before)
                val openMs = System.currentTimeMillis() - openBegan
                Thread.sleep(1_200)

                val observeBegan = System.currentTimeMillis()
                val seen = phone.observe(includeImage = true)
                val observeMs = System.currentTimeMillis() - observeBegan
                val buttons = seen.elements.count { it.kind == "Button" }
                val keys = seen.elements.count { it.kind == "Key" }
                record(
                    "$app: opened and read",
                    seen.elements.isNotEmpty() && seen.jpeg != null,
                    "${seen.appBundleId}, ${seen.elements.size} elements ($buttons buttons, $keys keys), " +
                        "open ${openMs} ms, look ${observeMs} ms, ${(seen.jpeg?.size ?: 0) / 1024} KB",
                )
                if (app == "Settings") checkScreenshotScale(seen, record)
                lines += "  $app elements:"
                seen.elements.take(10).forEach {
                    lines += "    ${it.index} ${it.kind} \"${it.label}\" at ${it.centerX.toInt()},${it.centerY.toInt()}"
                }

                // A tap that must change the screen: the calculator's 7 key.
                if (app == "Calculator") {
                    val seven = seen.elements.firstOrNull { it.label.trim() == "7" || it.identifier.contains("digit_7") }
                    if (seven != null) {
                        val labelsBefore = seen.elements.map { it.label }
                        val tapBegan = System.currentTimeMillis()
                        phone.perform(Action.Tap(seven.index), seen)
                        val tapMs = System.currentTimeMillis() - tapBegan
                        Thread.sleep(600)
                        val after = phone.observe(includeImage = false)
                        record(
                            "Calculator: the 7 key changed the screen",
                            after.elements.map { it.label } != labelsBefore,
                            "tap ${tapMs} ms, now: " + after.elements.joinToString(" | ") { it.label },
                        )
                    } else {
                        record("Calculator: a 7 key is listed", false, "no key labelled 7 on the screen")
                    }
                }
            } catch (error: Throwable) {
                record("$app: opened and read", false, "not available: ${error.message}")
            }
        }
        service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
    }

    /** The screenshot must be the same size in pixels as the screen is in points, one to one. */
    private fun checkScreenshotScale(seen: com.stardive.android.protocol.Observation, record: (String, Boolean, String) -> Unit) {
        val jpeg = seen.jpeg ?: return
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        val widthOff = Math.abs(bitmap.width - seen.width.toInt())
        val heightOff = Math.abs(bitmap.height - seen.height.toInt())
        record(
            "screenshot is one pixel per point",
            widthOff <= 1 && heightOff <= 1,
            "${bitmap.width}x${bitmap.height} px for ${seen.width.toInt()}x${seen.height.toInt()} points",
        )
        bitmap.recycle()
    }

    private companion object {
        const val TAG = "StardiveSelfTest"
        const val FILE = "selftest.txt"
    }
}
