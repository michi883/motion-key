"""Before/after benchmark: model size, accuracy, and latency for two .tflite files.

Usage:
    python -m motionkey_trainer.benchmark --before <fp32.tflite> --after <int8.tflite> \
        --holdout <holdout.npz> --out <results_dir> [--env-label host]

Writes results.csv and results.md into <results_dir>, with full environment
info. Latency measured here is HOST latency — on-device (Pixel) numbers come
from the Android instrumentation benchmark (see benchmarks/README.md).
"""

from __future__ import annotations

import argparse
import csv
import json
import platform
import time
from pathlib import Path

import numpy as np


def bench_tflite(model_path: Path, x: np.ndarray, y: np.ndarray, runs: int, threads: int) -> dict:
    import tensorflow as tf

    interpreter = tf.lite.Interpreter(model_path=str(model_path), num_threads=threads)
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]
    out = interpreter.get_output_details()[0]

    correct = 0
    for i in range(len(x)):
        interpreter.set_tensor(inp["index"], x[i : i + 1].astype(np.float32))
        interpreter.invoke()
        pred = int(np.argmax(interpreter.get_tensor(out["index"])))
        correct += pred == int(y[i])
    accuracy = correct / len(x)

    sample = x[:1].astype(np.float32)
    for _ in range(20):  # warmup
        interpreter.set_tensor(inp["index"], sample)
        interpreter.invoke()
    latencies = np.empty(runs)
    for i in range(runs):
        interpreter.set_tensor(inp["index"], sample)
        start = time.perf_counter_ns()
        interpreter.invoke()
        latencies[i] = (time.perf_counter_ns() - start) / 1e6

    return {
        "model": model_path.name,
        "size_kib": round(model_path.stat().st_size / 1024, 1),
        "accuracy": round(accuracy, 4),
        "latency_p50_ms": round(float(np.percentile(latencies, 50)), 3),
        "latency_p95_ms": round(float(np.percentile(latencies, 95)), 3),
        "latency_mean_ms": round(float(latencies.mean()), 3),
        "runs": runs,
        "threads": threads,
    }


def write_results(results: list[dict], env: dict, out_dir: Path) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    with open(out_dir / "results.csv", "w", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=list(results[0]) + list(env))
        writer.writeheader()
        for row in results:
            writer.writerow(row | env)

    before, after = results
    lines = [
        "# MotionKey benchmark: fp32 vs int8",
        "",
        f"Environment: `{env['env_label']}` — {env['platform']} ({env['machine']}), "
        f"Python {env['python']}, TensorFlow {env['tensorflow']}, "
        f"{env['threads']} thread(s). Generated {env['timestamp']}.",
        "",
        "| metric | fp32 (before) | int8 (after) | change |",
        "|---|---|---|---|",
        f"| size (KiB) | {before['size_kib']} | {after['size_kib']} | "
        f"{before['size_kib'] / after['size_kib']:.1f}x smaller |",
        f"| accuracy (holdout) | {before['accuracy']:.4f} | {after['accuracy']:.4f} | "
        f"{after['accuracy'] - before['accuracy']:+.4f} |",
        f"| latency p50 (ms) | {before['latency_p50_ms']} | {after['latency_p50_ms']} | "
        f"{before['latency_p50_ms'] / after['latency_p50_ms']:.2f}x |",
        f"| latency p95 (ms) | {before['latency_p95_ms']} | {after['latency_p95_ms']} | "
        f"{before['latency_p95_ms'] / after['latency_p95_ms']:.2f}x |",
        "",
        f"Latency over {before['runs']} runs after 20-run warmup, single input window.",
        "",
    ]
    (out_dir / "results.md").write_text("\n".join(lines))


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--before", required=True, help="fp32 .tflite")
    parser.add_argument("--after", required=True, help="int8 .tflite")
    parser.add_argument("--holdout", required=True, help="holdout.npz from train.py")
    parser.add_argument("--out", required=True, help="results directory")
    parser.add_argument("--runs", type=int, default=300)
    parser.add_argument("--threads", type=int, default=1)
    parser.add_argument("--env-label", default="host", help="e.g. host, arm64-axion, pixel8")
    args = parser.parse_args(argv)

    import tensorflow as tf

    holdout = np.load(args.holdout)
    x, y = holdout["x"], holdout["y"]
    results = [
        bench_tflite(Path(p), x, y, args.runs, args.threads) for p in (args.before, args.after)
    ]
    env = {
        "env_label": args.env_label,
        "platform": platform.platform(),
        "machine": platform.machine(),
        "python": platform.python_version(),
        "tensorflow": tf.__version__,
        "threads": args.threads,
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
    }
    write_results(results, env, Path(args.out))
    print(json.dumps(results, indent=2))
    print(f"wrote results.csv + results.md to {args.out}")


if __name__ == "__main__":
    main()
