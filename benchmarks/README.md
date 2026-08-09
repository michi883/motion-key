# Benchmarks

Rule: **every optimization number quoted in the README traces to a script here
and a committed results file.** No hand-typed numbers.

Every results file records device/host, OS version, and runtime versions
alongside the measurements (the scripts do this automatically).

## Scripts

### `run_host_pipeline.sh`
End-to-end pipeline on the current machine using synthetic hand-landmark demos:
synthesize → train → quantize → benchmark. Writes
`results/<env-label>/results.{csv,md}` plus the train/quantize reports.

```bash
./run_host_pipeline.sh                  # env label defaults to host-$(uname -m)
./run_host_pipeline.sh arm64-axion      # run on the Arm64 cloud instance
BUNDLE_ASSETS=1 ./run_host_pipeline.sh  # also refresh the models bundled in the app
```

Run this on the GCP Axion (Arm64) instance to capture the cloud-training half of
the story: `train_report.json` includes wall-clock training time and machine
arch.

`BUNDLE_ASSETS=1` copies the resulting `model_fp32.tflite`, `model_int8.tflite`,
and `labels.json` into `android/app/src/main/assets/`, which is where the
on-device benchmark and the pre-training fallback model come from.

### `run_device_latency.sh`
On-device (Pixel) **classifier** latency via the instrumentation benchmark:
fp32 vs int8 × XNNPACK on vs off, 200 runs each. This is the before/after
optimization table. Requires a connected device with USB debugging.

```bash
./run_device_latency.sh                 # writes results/device/latency.md
```

### `run_device_pipeline.sh`
On-device **end-to-end** latency on a live camera stream: camera frame →
MediaPipe Hand Landmarker → personalized classifier. This is what the user
actually waits for, and MediaPipe dominates it. Needs a human to gesture at the
phone while it watches logcat.

```bash
./run_device_pipeline.sh 30             # writes results/device/latency-pipeline.md
```

### `run_device_eval.sh`
**Recognition quality**, as opposed to speed — the only script here that answers
"does it actually work?". Pulls every recording off the phone, splits them **by
recording** (the newest N clips of each class become a held-out evaluation set
that is never trained on), trains on the rest, then scores the held-out
recordings twice: on the host through `motionkey_trainer.evaluate`, and on the
phone through `EvaluationReplayTest`. Diffs the two window for window.

```bash
./run_device_eval.sh                    # 3 clips per class held out
./run_device_eval.sh --holdout 4 --label pixel4-session2
./run_device_eval.sh --skip-device      # host scoring only
```

Writes `results/<label>/`: `report.md` (confusion matrix, per-class precision and
recall, false triggers on everyday movement, missed performances, and — the point
of the exercise — whether each failure was the **classifier** or the **gate**),
`windows.jsonl` and `device_windows.jsonl` (one record per inference window, in
the schema `RecognitionTrace` emits), and `cold-entry/` (the entry-safety check:
replayed with a gesture already in progress, nothing may fire).

**Why this and not `train_report.json`'s `holdout_accuracy`:** that number comes
from a *window*-level split of the recordings the model trained on. Windows are
24 frames at stride 5, so consecutive windows from one recording share up to 19
of their 24 frames. Measured on a real dataset, 100% of holdout windows come from
a recording that is also in the training set, sharing 77% of their frames on
average. It is close to a training accuracy and reads ~1.0 regardless of what the
model learned. Do not quote it as evidence of recognition quality.

A live session leaves the same per-window record in logcat without any of this:

```bash
adb logcat -s MotionKeyTrace:I         # one line per inference window
```

## Results directories

- `results/host-synthetic/` — full pipeline on the dev machine (synthetic
  landmark demos; validates the harness, not gesture quality).
- `results/arm64-axion/` — same pipeline on the Arm64 cloud instance.
- `results/device/` — Pixel classifier latency and end-to-end pipeline latency
  (the numbers the judges care about).
- `results/device-eval/` — recognition quality on held-out device recordings:
  confusion matrix, precision/recall, false-trigger count, host-vs-device diff.

Note on interpreting hosts: quantization's latency win depends on the ISA. On
Arm (dot-product instructions via XNNPACK/KleidiAI) int8 beats fp32; on older
x86 dev machines fp32 can be faster. Size and accuracy deltas transfer between
hosts, latency does not — measure it on the target.
