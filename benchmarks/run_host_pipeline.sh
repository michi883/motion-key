#!/usr/bin/env bash
# End-to-end MotionKey pipeline benchmark on the current machine.
# Usage: ./run_host_pipeline.sh [env-label]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
TRAINER="$HERE/../trainer"
ENV_LABEL="${1:-host-$(uname -m)}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

PY="$TRAINER/.venv/bin/python"
[ -x "$PY" ] || {
    echo "ERROR: $PY not found. Run ./scripts/setup.sh first." >&2
    exit 1
}

echo "== synthesize demos =="
# Names are arbitrary on purpose: the bundled model is a placeholder trained on
# synthetic motion, and nothing in MotionKey has a built-in gesture vocabulary.
"$PY" -m motionkey_trainer.synthesize --out "$WORK/data" \
    --gestures sample_one sample_two sample_three \
    --actions TAKE_PHOTO TOGGLE_RECORDING TELEPROMPTER_NEXT

echo "== train (fp32) =="
"$PY" -m motionkey_trainer.train --data "$WORK/data" --out "$WORK/model"

echo "== quantize (int8) =="
"$PY" -m motionkey_trainer.quantize --model "$WORK/model"

echo "== benchmark before/after =="
"$PY" -m motionkey_trainer.benchmark \
    --before "$WORK/model/model_fp32.tflite" \
    --after "$WORK/model/model_int8.tflite" \
    --holdout "$WORK/model/holdout.npz" \
    --out "$HERE/results/$ENV_LABEL" \
    --env-label "$ENV_LABEL"

cp "$WORK/model/train_report.json" "$HERE/results/$ENV_LABEL/train_report.json"
cp "$WORK/model/quantize_report.json" "$HERE/results/$ENV_LABEL/quantize_report.json"

# Keep the model bundled in the app in sync with this pipeline, so a fresh
# install can run recognition (and the on-device benchmark) before first training.
if [ "${BUNDLE_ASSETS:-0}" = "1" ]; then
    ASSETS="$HERE/../android/app/src/main/assets"
    cp "$WORK/model/model_int8.tflite" "$ASSETS/model_int8.tflite"
    cp "$WORK/model/model_fp32.tflite" "$ASSETS/model_fp32.tflite"
    cp "$WORK/model/labels.json" "$ASSETS/labels.json"
    echo "updated bundled assets in android/app/src/main/assets/"

    # Replay fixtures for the on-device pipeline test: one recording per class,
    # from the same dataset this model was trained on. They must be regenerated
    # with the model, or the test would replay recordings the bundled model was
    # never trained to recognize.
    REPLAY="$HERE/../android/app/src/androidTest/assets/replay"
    rm -rf "$REPLAY"
    mkdir -p "$REPLAY"
    for dir in "$WORK/data"/*/; do
        class="$(basename "$dir")"
        cp "$dir/demo_000.csv" "$REPLAY/$class.csv"
    done
    echo "updated replay fixtures in android/app/src/androidTest/assets/replay/"
fi
echo "done: benchmarks/results/$ENV_LABEL/"
