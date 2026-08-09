# MotionKey benchmark: fp32 vs int8

Environment: `host-synthetic` — macOS-26.5.2-arm64-arm-64bit (arm64), Python 3.11.15, TensorFlow 2.19.1, 1 thread(s). Generated 2026-07-30T09:57:08-0400.

| metric | fp32 (before) | int8 (after) | change |
|---|---|---|---|
| size (KiB) | 116.9 | 39.7 | 2.9x smaller |
| accuracy (holdout) | 1.0000 | 1.0000 | +0.0000 |
| latency p50 (ms) | 0.005 | 0.002 | 2.50x |
| latency p95 (ms) | 0.005 | 0.002 | 2.50x |

Latency over 300 runs after 20-run warmup, single input window.
