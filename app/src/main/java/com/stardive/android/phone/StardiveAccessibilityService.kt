package com.stardive.android.phone

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * The phone's eyes and hands on Android, where iOS had the iCTRL runner.
 *
 * The service does nothing by itself: it holds the connection Android gives an accessibility
 * service, and [AccessibilityPhoneControl] uses it to read the screen and to perform gestures.
 * The user turns it on once, in Settings, and can turn it off at any time.
 */
class StardiveAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Nothing here: the loop asks for the screen when it needs it, rather than following events.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: StardiveAccessibilityService? = null
            private set

        val isConnected: Boolean get() = instance != null
    }
}
