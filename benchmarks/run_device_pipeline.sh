#!/usr/bin/env bash
# End-to-end on-device pipeline latency, measured on a live camera stream:
# camera frame -> MediaPipe Hand Landmarker -> personalized LiteRT classifier.
#
# Unlike run_device_latency.sh (which benchmarks the classifier in isolation),
# this needs a human: start recognition in the app and gesture at the phone
# while the script watches logcat. It reports what the user actually waits for.
#
# Requires: connected device with USB debugging, the app installed and
# recognizing (Start recognizing).
# Usage: ./run_device_pipeline.sh [seconds]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/results/device"
SECONDS_TO_WATCH="${1:-30}"
# What was actually in front of the camera. Recorded verbatim in the results
# file: MediaPipe's cost differs sharply between tracking a hand and re-running
# palm detection on an empty frame, so a number without its conditions is not a
# number anyone can act on.
CONDITIONS="${CONDITIONS:-not recorded — pass CONDITIONS=\"...\" to describe the scene}"
mkdir -p "$OUT"

command -v adb >/dev/null 2>&1 || {
    echo "ERROR: adb not on PATH. Add \$ANDROID_HOME/platform-tools to PATH." >&2
    exit 1
}
adb devices | awk 'NR>1 && $2 == "device"' | grep -q . || {
    echo "ERROR: no authorized device. Plug in the Pixel, enable USB debugging," >&2
    echo "       accept the prompt, then check with: adb devices" >&2
    exit 1
}

DEVICE_MODEL="$(adb shell getprop ro.product.model | tr -d '\r')"
DEVICE_OS="$(adb shell getprop ro.build.version.release | tr -d '\r')"
DEVICE_BUILD="$(adb shell getprop ro.build.id | tr -d '\r')"
DEVICE_ABI="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"

echo "== watching $DEVICE_MODEL for ${SECONDS_TO_WATCH}s =="
echo "   In the app: tap 'Start recognizing', then perform your gestures."
adb logcat -c
sleep "$SECONDS_TO_WATCH"

LINE="$(adb logcat -d -s MotionKeyBenchmark | grep pipeline_ms | tail -1 || true)"
[ -n "$LINE" ] || {
    echo "No pipeline_ms lines found. Is recognition running in the app?"
    exit 1
}
DELEGATE="$(adb logcat -d -s MotionKeyBenchmark | grep -o 'delegate=[A-Z]*' | tail -1 || true)"

{
    echo "# MotionKey end-to-end on-device pipeline latency"
    echo
    echo "Device: $DEVICE_MODEL, Android $DEVICE_OS (build $DEVICE_BUILD), ABI $DEVICE_ABI"
    echo "Hand Landmarker ${DELEGATE:-delegate=unknown}"
    echo "Generated: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    echo "Camera frame -> MediaPipe Hand Landmarker -> int8 LiteRT classifier,"
    echo "measured live on a rolling window of the running app."
    echo
    echo "Scene: $CONDITIONS"
    echo
    echo '```'
    echo "$LINE"
    echo '```'
} > "$OUT/latency-pipeline.md"
echo "done: benchmarks/results/device/latency-pipeline.md"
cat "$OUT/latency-pipeline.md"
