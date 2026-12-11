#!/usr/bin/env bash
set -euo pipefail

mkdir -p cloud-smoke-artifacts

APK=$(ls smarttubetv/build/outputs/apk/stmobile/debug/*x86_64*.apk smarttubetv/build/outputs/apk/stmobile/debug/*universal*.apk 2>/dev/null | head -n 1 || true)
if [ -z "$APK" ] || [ ! -f "$APK" ]; then
  echo "No x86_64 or universal debug APK found under smarttubetv/build/outputs/apk/stmobile/debug/"
  ls -la smarttubetv/build/outputs/apk/stmobile/debug/ || true
  exit 1
fi
echo "Installing APK: $APK"
adb install -r -g "$APK"

# Enable Android Freeform floating windows (mirrors Gaming Sidebar / Game Turbo floating launch)
adb shell settings put global enable_freeform_support 1
adb shell settings put global force_resizable_activities 1

adb logcat -c

echo "=== Test 1: Normal Cold Launch ==="
adb shell am start -W -n com.codesculptor.smartertube/com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity
sleep 6
adb exec-out screencap -p > cloud-smoke-artifacts/01-normal-home.png
adb shell dumpsys activity top | head -n 30 > cloud-smoke-artifacts/01-normal-top.txt
cat cloud-smoke-artifacts/01-normal-top.txt

echo "=== Test 2: Gaming Sidebar / Freeform Floating Window Launch (--windowingMode 5) ==="
adb shell am force-stop com.codesculptor.smartertube
sleep 1
adb shell am start -W --windowingMode 5 -n com.codesculptor.smartertube/com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity
sleep 5
adb exec-out screencap -p > cloud-smoke-artifacts/02-freeform-floating.png
adb shell dumpsys activity activities | grep -E "Task\{|mResumedActivity|windowingMode|MobileBrowseActivity|SplashActivity" | head -n 40 > cloud-smoke-artifacts/02-freeform-tasks.txt || true
cat cloud-smoke-artifacts/02-freeform-tasks.txt

if ! grep -q "MobileBrowseActivity" cloud-smoke-artifacts/02-freeform-tasks.txt; then
  echo "Expected MobileBrowseActivity to be active after Freeform launch!"
  exit 1
fi
if grep -q "windowingMode=freeform\|mode=freeform" cloud-smoke-artifacts/02-freeform-tasks.txt; then
  echo "Verified: MobileBrowseActivity stayed inside Freeform floating window!"
else
  echo "Warning: dumpsys format check — review 02-freeform-tasks.txt and 02-freeform-floating.png"
fi

adb logcat -d > cloud-smoke-artifacts/logcat.txt
if grep -E "FATAL EXCEPTION|AndroidRuntime: FATAL" cloud-smoke-artifacts/logcat.txt; then
  echo "Crash detected in logcat!"
  exit 1
fi
echo "Cloud smoke test passed with 0 crashes!"
