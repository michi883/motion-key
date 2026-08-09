# MotionKey on-device classifier latency

Device: Pixel 4, Android 13 (build TP1A.221005.002.B2), ABI arm64-v8a
Hand Landmarker delegate=CPU
Generated: 2026-07-31T00:58:43Z

Personalized gesture classifier only (one landmark sequence per run).
For the whole camera → landmarks → gesture pipeline see latency-pipeline.md.

| model | xnnpack | p50 (ms) | p95 (ms) | runs |
|---|---|---|---|---|
| model_fp32.tflite | true | 0.146 | 2.512 | 200 |
| model_fp32.tflite | false | 0.164 | 0.190 | 200 |
| model_int8.tflite | true | 0.141 | 0.159 | 200 |
| model_int8.tflite | false | 0.151 | 0.173 | 200 |

```
07-30 20:58:42.058 14058 14077 I MotionKeyBenchmark: device_latency_ms model=model_fp32.tflite xnnpack=true p50=0.146 p95=2.512 runs=200
07-30 20:58:42.098 14058 14077 I MotionKeyBenchmark: device_latency_ms model=model_fp32.tflite xnnpack=false p50=0.164 p95=0.190 runs=200
07-30 20:58:42.133 14058 14077 I MotionKeyBenchmark: device_latency_ms model=model_int8.tflite xnnpack=true p50=0.141 p95=0.159 runs=200
07-30 20:58:42.171 14058 14077 I MotionKeyBenchmark: device_latency_ms model=model_int8.tflite xnnpack=false p50=0.151 p95=0.173 runs=200
```
