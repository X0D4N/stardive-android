#!/bin/bash
# Runs on the emulator: installs the app, turns its accessibility service on, then drives it.
set -x
mkdir -p artifacts

adb install -r app/build/outputs/apk/debug/app-debug.apk || exit 1

# Turn Stardive's accessibility service on, which is what the app's eyes and hands are.
adb shell settings put secure enabled_accessibility_services \
  com.stardive.android/com.stardive.android.phone.StardiveAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb shell pm grant com.stardive.android android.permission.POST_NOTIFICATIONS || true
adb shell pm grant com.stardive.android android.permission.RECORD_AUDIO || true
adb shell appops set com.stardive.android SYSTEM_ALERT_WINDOW allow || true
sleep 2

adb shell dumpsys accessibility > artifacts/accessibility.txt
adb shell am start -n com.stardive.android/.app.MainActivity
sleep 4
adb exec-out screencap -p > artifacts/app.png
adb shell uiautomator dump /sdcard/app.xml > /dev/null 2>&1
adb pull /sdcard/app.xml artifacts/app-tree.xml || true

# The instrumented test reads the screen through the accessibility service and taps a listed
# element, with a scripted model, so no key is needed.
adb shell settings put secure enabled_accessibility_services \
  com.stardive.android/com.stardive.android.phone.StardiveAccessibilityService
./gradlew --no-daemon connectedDebugAndroidTest || TEST_STATUS=$?

adb exec-out screencap -p > artifacts/after-test.png
adb shell uiautomator dump /sdcard/after.xml > /dev/null 2>&1
adb pull /sdcard/after.xml artifacts/after-test-tree.xml || true
adb logcat -d > artifacts/logcat.txt
adb shell dumpsys accessibility > artifacts/accessibility-after.txt
exit ${TEST_STATUS:-0}
