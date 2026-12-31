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
capture_reports() {
  adb logcat -d > app/build/reports/device-smoke/logcat.txt || true
  for report in ci-gesture-diagnostics.json ci-custom-diagnostics.json; do
    if ! adb exec-out run-as com.lgg.boltshot cat "files/$report" > "app/build/reports/device-smoke/$report"; then
      rm -f "app/build/reports/device-smoke/$report"
    fi
  done
}
trap capture_reports EXIT
run_device_test() {
  local class="$1" report="$2"
  adb shell am force-stop com.lgg.boltshot || return 1
  adb shell am instrument -w -r -e class "$class" \
    com.lgg.boltshot.test/androidx.test.runner.AndroidJUnitRunner | tee "$report" || return 1
  grep -F 'OK (1 test)' "$report" || return 1
  if grep -E 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED' "$report"; then
    return 1
  fi
  return 0
}
# The two independent tests run even if one fails, but both must pass.
settings_status=0
overlay_status=0
run_device_test com.redbolt.screenshot.overlay.SettingsDeviceTest app/build/reports/device-smoke/settings.txt || settings_status=$?
run_device_test com.redbolt.screenshot.overlay.OverlayDragDeviceTest app/build/reports/device-smoke/instrumentation.txt || overlay_status=$?
echo "Settings status: $settings_status; cross-app overlay status: $overlay_status"
(( settings_status == 0 && overlay_status == 0 ))
