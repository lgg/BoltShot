#!/usr/bin/env bash
set -euo pipefail
mkdir -p app/build/reports/device-smoke
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb install -r drop-test-receiver/build/outputs/apk/debug/drop-test-receiver-debug.apk
adb shell pm grant com.lgg.boltshot android.permission.READ_MEDIA_IMAGES
adb shell pm grant com.lgg.boltshot android.permission.POST_NOTIFICATIONS
adb shell appops set com.lgg.boltshot SYSTEM_ALERT_WINDOW allow
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb logcat -c
trap 'adb logcat -d > app/build/reports/device-smoke/logcat.txt || true' EXIT
adb shell am instrument -w -r -e class com.redbolt.screenshot.overlay.OverlayDragDeviceTest \
  com.lgg.boltshot.test/androidx.test.runner.AndroidJUnitRunner | tee app/build/reports/device-smoke/instrumentation.txt
grep -F 'OK (1 test)' app/build/reports/device-smoke/instrumentation.txt
! grep -E 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED' app/build/reports/device-smoke/instrumentation.txt
