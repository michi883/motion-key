#!/usr/bin/env bash
# Build a held-out evaluation set from real device recordings, then score the
# model on it — on the host and on the phone — and diff the two.
#
# This is the answer to "the model looks fine in training and misses in the
# room". Nothing else in the repo can produce that number, because everything
# else scores `holdout.npz`, which is a *window*-level split of the very
# recordings the model trained on: 100% of its windows come from a recording
# that is also in the training set, sharing 77% of their frames on average. It
# reads ~1.0 whatever the model has learned.
#
# What this does instead:
#   1. pulls every recording off the phone,
#   2. splits them BY RECORDING — the newest N clips of each class become the
#      evaluation set and are never trained on,
#   3. trains + quantizes on what is left,
#   4. scores the evaluation set on the host, simulating the real gate,
#   5. replays the same recordings through the real pipeline on the phone,
#   6. diffs the two, window for window.
#
# Requires: a connected Pixel with the debug build installed and recordings
# made through the Teach screen; ./scripts/setup.sh already run.
#
# Usage: ./run_device_eval.sh [--holdout N] [--label NAME] [--skip-device]
#   --holdout N     clips per class to reserve for evaluation (default 3)
#   --label NAME    results go to benchmarks/results/<NAME> (default device-eval)
#   --skip-device   host scoring only; no instrumentation run
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$HERE/.."
TRAINER="$ROOT/trainer"
ANDROID="$ROOT/android"
APP_ID="dev.motionkey"
PY="$TRAINER/.venv/bin/python"

HOLDOUT=3
LABEL="device-eval"
SKIP_DEVICE=0
while [ $# -gt 0 ]; do
    case "$1" in
        --holdout) HOLDOUT="$2"; shift 2 ;;
        --label) LABEL="$2"; shift 2 ;;
        --skip-device) SKIP_DEVICE=1; shift ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
    esac
done

OUT="$HERE/results/$LABEL"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$OUT"

[ -x "$PY" ] || { echo "ERROR: $PY not found. Run ./scripts/setup.sh first." >&2; exit 1; }
command -v adb >/dev/null 2>&1 || {
    echo "ERROR: adb not on PATH. Add \$ANDROID_HOME/platform-tools to PATH." >&2; exit 1; }
adb devices | awk 'NR>1 && $2 == "device"' | grep -q . || {
    echo "ERROR: no authorized device. Plug in the Pixel and enable USB debugging." >&2; exit 1; }

DEVICE_MODEL="$(adb shell getprop ro.product.model | tr -d '\r')"
DEVICE_OS="$(adb shell getprop ro.build.version.release | tr -d '\r')"
DEVICE_ABI="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"

echo "== pulling recordings from $DEVICE_MODEL =="
# App-private storage: run-as works because this is the debug build.
CLASSES="$(adb exec-out run-as "$APP_ID" ls files/demos 2>/dev/null | tr -d '\r' || true)"
[ -n "$CLASSES" ] || {
    echo "ERROR: no recordings on the device under files/demos." >&2
    echo "       Record examples in the app's Teach screen first — including the" >&2
    echo "       'Prevent accidental triggers' class, which is what stops the" >&2
    echo "       model firing on ordinary movement." >&2
    exit 1
}

mkdir -p "$WORK/all"
for cls in $CLASSES; do
    mkdir -p "$WORK/all/$cls"
    for f in $(adb exec-out run-as "$APP_ID" ls "files/demos/$cls" | tr -d '\r'); do
        case "$f" in
            *.csv) adb exec-out run-as "$APP_ID" cat "files/demos/$cls/$f" > "$WORK/all/$cls/$f" ;;
            *) ;;
        esac
    done
    # gesture.json carries the user's display name and chosen action.
    adb exec-out run-as "$APP_ID" cat "files/demos/$cls/gesture.json" \
        > "$WORK/all/$cls/gesture.json" 2>/dev/null || true
    n="$(find "$WORK/all/$cls" -name '*.csv' | wc -l | tr -d ' ')"
    echo "   $cls: $n clips"
done

echo
echo "== splitting by recording (newest $HOLDOUT per class held out) =="
# By recording, never by window. Clip names are creation timestamps, so the
# newest are the last ones the user recorded — held out as the evaluation set.
mkdir -p "$WORK/train" "$WORK/eval"
SHORT=0
for cls in $CLASSES; do
    mapfile -t clips < <(find "$WORK/all/$cls" -name '*.csv' | sort)
    total=${#clips[@]}
    [ "$total" -gt 0 ] || continue
    keep=$(( total - HOLDOUT ))
    if [ "$keep" -lt 3 ]; then
        echo "   WARNING: $cls has only $total clips; holding out fewer to keep training viable"
        keep=$(( total > 3 ? total - 1 : total ))
    fi
    mkdir -p "$WORK/train/$cls" "$WORK/eval/$cls"
    [ -f "$WORK/all/$cls/gesture.json" ] && cp "$WORK/all/$cls/gesture.json" "$WORK/train/$cls/"
    [ -f "$WORK/all/$cls/gesture.json" ] && cp "$WORK/all/$cls/gesture.json" "$WORK/eval/$cls/"
    i=0
    for c in "${clips[@]}"; do
        if [ "$i" -lt "$keep" ]; then cp "$c" "$WORK/train/$cls/"; else cp "$c" "$WORK/eval/$cls/"; fi
        i=$(( i + 1 ))
    done
    e="$(find "$WORK/eval/$cls" -name '*.csv' | wc -l | tr -d ' ')"
    echo "   $cls: $keep train / $e eval"
    [ "$e" -eq 0 ] && SHORT=1
done
[ "$SHORT" -eq 0 ] || echo "   NOTE: a class contributed no evaluation clips — record more examples."

echo
echo "== training on the training half only =="
"$PY" -m motionkey_trainer.train --data "$WORK/train" --out "$WORK/model"
"$PY" -m motionkey_trainer.quantize --model "$WORK/model"

echo
echo "== scoring the held-out recordings on the host =="
# Both windowings: 'device' is what the phone will really do, 'trainer' is what
# the model was fitted on. The gap between them is the train/serve skew.
"$PY" -m motionkey_trainer.evaluate \
    --model "$WORK/model" --data "$WORK/eval" --out "$OUT" --windowing both

# Entry safety over the whole evaluation set, not one fixture.
"$PY" -m motionkey_trainer.evaluate \
    --model "$WORK/model" --data "$WORK/eval" --out "$OUT/cold-entry" --arming cold >/dev/null
echo "   cold-entry check written to $OUT/cold-entry/report.md"

cp "$WORK/model/train_report.json" "$OUT/train_report.json"
cp "$WORK/model/quantize_report.json" "$OUT/quantize_report.json"

if [ "$SKIP_DEVICE" = "1" ]; then
    echo
    echo "done (host only): $OUT"
    exit 0
fi

echo
echo "== installing the model + evaluation set into the test build =="
ASSETS="$ANDROID/app/src/main/assets"
EVAL_ASSETS="$ANDROID/app/src/androidTest/assets/eval"
cp "$ASSETS/model_int8.tflite" "$WORK/model_int8.tflite.bak" 2>/dev/null || true
cp "$ASSETS/labels.json" "$WORK/labels.json.bak" 2>/dev/null || true
cp "$ASSETS/model_fp32.tflite" "$WORK/model_fp32.tflite.bak" 2>/dev/null || true
restore() {
    for f in model_int8.tflite model_fp32.tflite labels.json; do
        [ -f "$WORK/$f.bak" ] && cp "$WORK/$f.bak" "$ASSETS/$f"
    done
    rm -rf "$EVAL_ASSETS"
    echo "   restored the bundled assets"
}
trap 'restore; rm -rf "$WORK"' EXIT

cp "$WORK/model/model_int8.tflite" "$WORK/model/model_fp32.tflite" "$WORK/model/labels.json" "$ASSETS/"
rm -rf "$EVAL_ASSETS"
mkdir -p "$EVAL_ASSETS"
cp -R "$WORK/eval/." "$EVAL_ASSETS/"
find "$EVAL_ASSETS" -name gesture.json -delete

echo
echo "== replaying the same recordings on the device =="
adb logcat -c
( cd "$ANDROID" && ./gradlew -q connectedDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=dev.motionkey.EvaluationReplayTest )

DEVICE_JSONL="$OUT/device_windows.jsonl"
adb exec-out run-as "$APP_ID" cat "files/eval_windows.jsonl" > "$DEVICE_JSONL" 2>/dev/null || true
if [ ! -s "$DEVICE_JSONL" ]; then
    # getExternalFilesDir, which run-as cannot always reach.
    adb pull "/sdcard/Android/data/$APP_ID/files/eval_windows.jsonl" "$DEVICE_JSONL" >/dev/null 2>&1 || true
fi
if [ ! -s "$DEVICE_JSONL" ]; then
    echo "   file not reachable; reconstructing from logcat"
    adb logcat -d -s MotionKeyEval | grep -o '{.*}' > "$DEVICE_JSONL" || true
fi

if [ -s "$DEVICE_JSONL" ]; then
    echo
    echo "== diffing host against device =="
    "$PY" -m motionkey_trainer.evaluate \
        --model "$WORK/model" --data "$WORK/eval" --out "$OUT" \
        --windowing device --device-trace "$DEVICE_JSONL"
else
    echo "   WARNING: no device windows captured; host report kept, no diff produced."
fi

cat > "$OUT/environment.md" <<EOF
# Evaluation environment

- Device: $DEVICE_MODEL, Android $DEVICE_OS, $DEVICE_ABI
- Holdout: $HOLDOUT clips per class, split **by recording**
- Host: $(uname -srm)
- Generated: $(date -u +%Y-%m-%dT%H:%M:%SZ)

The evaluation recordings were never trained on. The training half is what
produced the model scored here; \`train_report.json\`'s own holdout accuracy is
a *window*-level split of that half and is not comparable — see report.md.
EOF

echo
echo "done: $OUT"
