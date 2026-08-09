# MotionKey end-to-end on-device pipeline latency

Device: Pixel 4, Android 13 (build TP1A.221005.002.B2), ABI arm64-v8a
Hand Landmarker delegate=unknown
Generated: 2026-07-31T01:01:08Z

Camera frame -> MediaPipe Hand Landmarker -> int8 LiteRT classifier,
measured live on a rolling window of the running app.

Scene: empty scene — phone on a desk, no hand in frame. MediaPipe re-runs palm detection every frame when it has nothing to track, so this is the hand-absent path, not a gesture being performed. Re-run with a hand in shot for the tracking-path figure.

```
07-30 21:01:03.528 14849 14979 I MotionKeyBenchmark: pipeline_ms p50=82.55 p95=144.51 n=240 frames=24 fps=15
```
