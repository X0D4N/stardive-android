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

# The screen must stay on: a sleeping emulator has no window in front and nothing to read.
adb shell svc power stayon true || true
adb shell settings put system screen_off_timeout 1800000 || true
adb shell wm dismiss-keyguard || true
# The sweep opens system apps that ask for permissions on first launch; a runtime permission
# dialog has no accessibility root, so grant them up front.
for permission in READ_CONTACTS WRITE_CONTACTS READ_CALENDAR READ_EXTERNAL_STORAGE READ_MEDIA_IMAGES CALL_PHONE READ_PHONE_STATE; do
  adb shell pm grant com.android.contacts android.permission.$permission 2>/dev/null || true
  adb shell pm grant com.android.dialer android.permission.$permission 2>/dev/null || true
  adb shell pm grant com.android.gallery3d android.permission.$permission 2>/dev/null || true
  adb shell pm grant com.android.calendar android.permission.$permission 2>/dev/null || true
done

adb shell dumpsys accessibility > artifacts/accessibility.txt
adb shell am start -n com.stardive.android/.app.MainActivity
sleep 4
adb exec-out screencap -p > artifacts/app.png
adb shell uiautomator dump /sdcard/app.xml > /dev/null 2>&1
adb pull /sdcard/app.xml artifacts/app-tree.xml || true

# The app's own self-test, run inside the app's process so it can see the accessibility service.
# It reads the screen, taps a listed element and runs the loop with a scripted model: no key.
adb shell am broadcast -a com.stardive.android.SELFTEST -n com.stardive.android/.SelfTestReceiver
# The self-test walks several apps, so wait for its result rather than guessing a duration.
for i in $(seq 1 30); do
  sleep 5
  adb shell run-as com.stardive.android cat files/selftest.txt > artifacts/selftest.txt 2>/dev/null || true
  grep -q "^RESULT " artifacts/selftest.txt && break
done
cat artifacts/selftest.txt
grep -q "RESULT PASS" artifacts/selftest.txt || TEST_STATUS=1

adb exec-out screencap -p > artifacts/after-test.png
adb shell uiautomator dump /sdcard/after.xml > /dev/null 2>&1
adb pull /sdcard/after.xml artifacts/after-test-tree.xml || true
adb logcat -d > artifacts/logcat.txt
adb shell dumpsys accessibility > artifacts/accessibility-after.txt
exit ${TEST_STATUS:-0}
