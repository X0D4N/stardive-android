package com.stardive.android.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.stardive.android.protocol.Action
import com.stardive.android.protocol.Observation
import com.stardive.android.protocol.PhoneControl
import com.stardive.android.protocol.ScreenElement
import com.stardive.android.protocol.SwipeDirection
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/** What the phone reported when it could not do something. */
class PhoneError(message: String) : Exception(message)

/**
 * [PhoneControl] on Android's accessibility service, in place of the iOS app's iCTRL runner.
 *
 * The element list is Android's accessibility tree (see [ElementList]); a screenshot comes from
 * the accessibility service's own screenshot API. Touches are dispatched as accessibility
 * gestures, so a batch of taps is one gesture with several strokes: the same "taps sent together"
 * the iOS runner did in one request.
 *
 * Coordinates cross this boundary in points, the space the model sees; the phone takes pixels, so
 * every gesture multiplies by the display density.
 */
class AccessibilityPhoneControl(private val service: StardiveAccessibilityService) : PhoneControl {

    private val density: Float get() = service.resources.displayMetrics.density

    private val metrics: android.util.DisplayMetrics get() = service.resources.displayMetrics

    override suspend fun observe(includeImage: Boolean): Observation {
        // A window that is mid-transition, or a permission dialog still animating in, has no root
        // for a moment. Waiting it out is the difference between a wrong answer and a right one.
        var root = activeRoot()
        var waited = 0L
        while (root == null && waited < ROOT_WAIT_MS) {
            delay(ROOT_POLL_MS)
            waited += ROOT_POLL_MS
            root = activeRoot()
        }
        if (root == null) throw PhoneError("no window is in front")
        val width = metrics.widthPixels / density.toDouble()
        val height = metrics.heightPixels / density.toDouble()
        val elements = try {
            ElementList.elements(root!!, width, height, density)
        } catch (stale: IllegalStateException) {
            throw PhoneError("the screen changed while it was being read")
        }
        val jpeg = if (includeImage) screenshot(width, height) else null
        return Observation(
            jpeg = jpeg,
            width = width,
            height = height,
            elements = elements,
            appBundleId = root.packageName?.toString() ?: "",
            keyboardVisible = keyboardVisible(),
        )
    }

    /**
     * The window the user is looking at.
     *
     * `rootInActiveWindow` is null whenever the focused window has no accessibility root: while a
     * dialog animates in, and for some system dialogs entirely. The window list still has it, so
     * the active application window is used next, then any window.
     */
    private fun activeRoot(): AccessibilityNodeInfo? {
        val service = liveService()
        service.rootInActiveWindow?.let { return it }
        val windows = try {
            service.windows
        } catch (error: Exception) {
            null
        } ?: return null
        val active = windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: windows.firstOrNull { it.isActive }
        return active?.root
    }

    override suspend fun perform(action: Action, decidedFrom: Observation) {
        when (action) {
            is Action.Tap -> {
                val element = decidedFrom.element(action.element)
                    ?: throw PhoneError("there is no element ${action.element} on the screen")
                tapAt(element.centerX, element.centerY)
            }
            is Action.TapPoint -> tapAt(action.x, action.y)
            is Action.TypeText -> type(action.text)
            Action.Enter -> enter()
            is Action.Swipe -> swipe(action.direction)
            Action.Home -> {
                if (!service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
                    throw PhoneError("the phone refused to go home")
                }
            }
            is Action.Open -> open(action.app)
            is Action.Wait -> delay((maxOf(0.0, action.seconds) * 1000).toLong())
            // Handled by the loop, never by the phone.
            is Action.Confirm, is Action.Say, is Action.Done -> Unit
        }
    }

    override suspend fun perform(taps: List<Action>, decidedFrom: Observation) {
        val points = taps.map { action ->
            when (action) {
                is Action.Tap -> {
                    val element = decidedFrom.element(action.element)
                        ?: throw PhoneError("there is no element ${action.element} on the screen")
                    element.centerX to element.centerY
                }
                is Action.TapPoint -> action.x to action.y
                else -> throw PhoneError("only taps can be sent together")
            }
        }
        // One gesture carries up to ten strokes; a longer batch goes in consecutive gestures.
        for (group in points.chunked(MAX_STROKES)) {
            val builder = GestureDescription.Builder()
            for (point in group) builder.addStroke(tapStroke(point.first, point.second))
            dispatch(builder.build())
        }
    }

    // MARK: - Touches

    private suspend fun tapAt(x: Double, y: Double) {
        val builder = GestureDescription.Builder()
        builder.addStroke(tapStroke(x, y))
        dispatch(builder.build())
    }

    private fun tapStroke(x: Double, y: Double): GestureDescription.StrokeDescription {
        val path = Path()
        path.moveTo(px(x), px(y))
        // A zero-length path is not a tap Android accepts, so the finger rests for one frame.
        path.lineTo(px(x) + 1f, px(y) + 1f)
        return GestureDescription.StrokeDescription(path, 0, TAP_MS)
    }

    private suspend fun swipe(direction: SwipeDirection) {
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()
        val left = width * 0.5f
        val top = height * 0.35f
        val bottom = height * 0.65f
        val path = Path()
        when (direction) {
            // Content further down comes into view when the finger moves up.
            SwipeDirection.up -> {
                path.moveTo(left, bottom)
                path.lineTo(left, top)
            }
            SwipeDirection.down -> {
                path.moveTo(left, top)
                path.lineTo(left, bottom)
            }
            SwipeDirection.left -> {
                path.moveTo(width * 0.8f, height * 0.5f)
                path.lineTo(width * 0.2f, height * 0.5f)
            }
            SwipeDirection.right -> {
                path.moveTo(width * 0.2f, height * 0.5f)
                path.lineTo(width * 0.8f, height * 0.5f)
            }
        }
        dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, SWIPE_MS)).build())
    }

    private suspend fun dispatch(gesture: GestureDescription) {
        suspendCancellableCoroutine { continuation ->
            val dispatched = service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(PhoneError("the phone cancelled the touch")))
                        }
                    }
                },
                Handler(Looper.getMainLooper()),
            )
            if (!dispatched && continuation.isActive) {
                continuation.resumeWith(Result.failure(PhoneError("the phone refused the touch")))
            }
        }
    }

    // MARK: - Text

    private suspend fun type(text: String) {
        val node = focusedInput() ?: throw PhoneError("no field has focus, so there is nowhere to type")
        val current = node.text?.toString() ?: ""
        val bundle = Bundle()
        bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, current + text)
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
            throw PhoneError("the field refused the text")
        }
        delay(30)
    }

    private suspend fun enter() {
        val node = focusedInput() ?: throw PhoneError("no field has focus, so there is nothing to submit")
        if (!node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
            throw PhoneError("the field refused the Return key")
        }
        delay(30)
    }

    private fun focusedInput(): AccessibilityNodeInfo? {
        val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return focused?.takeIf { it.isEditable }
    }

    // MARK: - Apps

    private suspend fun open(app: String) {
        val manager = service.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = manager.queryIntentActivities(intent, 0)
        val wanted = app.trim().lowercase()
        val exact = activities.firstOrNull { it.loadLabel(manager).toString().lowercase() == wanted }
        val match = exact
            ?: activities.firstOrNull { it.loadLabel(manager).toString().lowercase().contains(wanted) }
            ?: activities.firstOrNull { it.activityInfo.packageName.lowercase().contains(wanted) }
            ?: throw PhoneError("no app called \"$app\" is installed")
        val launch = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(match.activityInfo.packageName, match.activityInfo.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        service.startActivity(launch)
        // `open` returns once the app is in front and has drawn its first screen, as iOS's did.
        // Being in front is not the same thing: until the app's window has a node tree there is
        // only a starting window, and a look at it finds nothing. On a slow device that gap is
        // seconds, so this waits for the tree rather than for the task.
        val packageName = match.activityInfo.packageName
        val deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(80)
            val root = activeRoot()
            if (root?.packageName?.toString() == packageName) {
                delay(150)
                return
            }
        }
    }

    // MARK: - Screen

    private fun keyboardVisible(): Boolean = try {
        liveService().windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    } catch (error: Exception) {
        false
    }

    /**
     * The connected service. Android can drop and rebind an accessibility service; when it does,
     * the object the app was built with is dead, and the static holds the live one.
     */
    private fun liveService(): StardiveAccessibilityService = StardiveAccessibilityService.instance ?: service

    private suspend fun screenshot(widthPoints: Double, heightPoints: Double): ByteArray? =
        suspendCancellableCoroutine { continuation ->
            try {
                liveService().takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val bytes = try {
                                val hardware = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                val software = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                                hardware?.recycle()
                                val scaled = software?.let {
                                    Bitmap.createScaledBitmap(
                                        it,
                                        maxOf(1, widthPoints.toInt()),
                                        maxOf(1, heightPoints.toInt()),
                                        true,
                                    )
                                }
                                if (scaled != null && scaled !== software) software?.recycle()
                                ByteArrayOutputStream().use { output ->
                                    scaled?.compress(Bitmap.CompressFormat.JPEG, 80, output)
                                    scaled?.recycle()
                                    output.toByteArray()
                                }
                            } catch (error: Exception) {
                                null
                            } finally {
                                screenshot.hardwareBuffer.close()
                            }
                            if (continuation.isActive) continuation.resume(bytes)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (continuation.isActive) continuation.resume(null)
                        }
                    },
                )
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resume(null)
            }
        }

    private fun px(points: Double): Float = (points * density).toFloat()

    private companion object {
        const val TAP_MS = 60L
        const val SWIPE_MS = 240L
        const val OPEN_TIMEOUT_MS = 6000L
        const val MAX_STROKES = 10
        const val ROOT_WAIT_MS = 3_000L
        const val ROOT_POLL_MS = 100L
    }
}
