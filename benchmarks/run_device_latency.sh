#!/usr/bin/env bash
# On-device (Pixel) classifier benchmark: fp32 vs int8, XNNPACK on vs off.
# Runs the instrumentation benchmark, which classifies a landmark sequence 200
# times per configuration and logs p50/p95.
# Requires: connected device with USB debugging, Android SDK in PATH.
# Usage: ./run_device_latency.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ANDROID="$HERE/../android"
OUT="$HERE/results/device"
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

echo "== running instrumentation benchmark on $DEVICE_MODEL (Android $DEVICE_OS, $DEVICE_ABI) =="
adb logcat -c
(cd "$ANDROID" && ./gradlew connectedDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=dev.motionkey.OnDeviceBenchmarkTest)

LINES="$(adb logcat -d -s MotionKeyBenchmark | grep device_latency_ms || true)"
[ -n "$LINES" ] || { echo "no benchmark lines found in logcat"; exit 1; }
DELEGATE="$(adb logcat -d -s MotionKeyBenchmark | grep -o 'delegate=[A-Z]*' | tail -1 || true)"

# Turn "model=... xnnpack=... p50=... p95=..." lines into a markdown table.
TABLE="$(echo "$LINES" | sed -E 's/.*model=([^ ]+) xnnpack=([^ ]+) p50=([^ ]+) p95=([^ ]+) runs=([^ ]+).*/| \1 | \2 | \3 | \4 | \5 |/')"

{
    echo "# MotionKey on-device classifier latency"
    echo
    echo "Device: $DEVICE_MODEL, Android $DEVICE_OS (build $DEVICE_BUILD), ABI $DEVICE_ABI"
    echo "Hand Landmarker ${DELEGATE:-delegate=unknown}"
    echo "Generated: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    echo "Personalized gesture classifier only (one landmark sequence per run)."
    echo "For the whole camera → landmarks → gesture pipeline see latency-pipeline.md."
    echo
    echo "| model | xnnpack | p50 (ms) | p95 (ms) | runs |"
    echo "|---|---|---|---|---|"
    echo "$TABLE"
    echo
    echo '```'
    echo "$LINES"
    echo '```'
} > "$OUT/latency.md"
echo "done: benchmarks/results/device/latency.md"
cat "$OUT/latency.md"
