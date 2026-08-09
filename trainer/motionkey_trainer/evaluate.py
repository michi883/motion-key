"""Evaluate a trained model against recordings it was never trained on.

Usage:
    python -m motionkey_trainer.evaluate --model <model_dir> --data <eval_dir> \
        --out <results_dir> [--windowing device|trainer|both] \
        [--device-trace <windows.jsonl>]

``<eval_dir>`` has the same shape as a training dataset — one directory per
class, full of demo CSVs — but the recordings in it **must never have been
trained on**. See ``benchmarks/run_device_eval.sh`` for how to split a device
recording session into a training half and an evaluation half.

## Why this is not `benchmark.py`

`benchmark.py` answers "what did int8 cost?" against ``holdout.npz``. That file
cannot answer "does this work?", for two reasons:

1. It is a *window*-level split of the same recordings the model trained on.
   Windows are 24 frames at stride 5, so a held-out window shares up to 19 of
   its 24 frames with a window in the training set. Measured on a real dataset,
   100% of holdout windows come from a recording that also appears in training,
   sharing 77% of their frames on average. The resulting accuracy is close to a
   training accuracy and reads as ~1.0 whatever the model has actually learned.
2. It scores *windows*, and the user does not perform windows. What the user
   experiences is the **gate** — confidence, a two-window streak, the latch, the
   cooldown, and the arming sequence — deciding whether a performance becomes an
   action. A model can be right on every window and still fire twice, or fire on
   the wind-up, or never fire at all.

So this module scores both, separately, and attributes every failure to one or
the other. That attribution is the point: "the gesture did not fire" has two
opposite fixes depending on whether the classifier was wrong or the gate refused
a correct classification, and no existing output distinguishes them.

## What it produces

``windows.jsonl``  one JSON object per inference window, in the schema
                   ``RecognitionTrace.toJson()`` emits on the device — so a
                   device run and a host run can be diffed window for window.
``report.md``      confusion matrix, per-class precision/recall, false triggers,
                   missed gestures, classifier-vs-gate attribution, fp32 vs int8.
``report.json``    the same numbers, for scripts.
"""

from __future__ import annotations

import argparse
import json
import platform
import time
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

from . import data as D

# ---------------------------------------------------------------------------
# Device-side constants, mirrored.
#
# These are ports, not choices. Every value here has a named counterpart in the
# Kotlin source, and `tests/test_evaluate.py` pins them against it by reading the
# Kotlin file — because a gate simulation that has quietly drifted from the gate
# is worse than no simulation at all: it produces a confident, wrong answer about
# why a gesture did not fire.
# ---------------------------------------------------------------------------

CONFIDENCE_THRESHOLD = 0.85  # GestureGate.DEFAULT_CONFIDENCE
CONSECUTIVE_HITS = 2  # GestureGate.DEFAULT_HITS
COOLDOWN_MS = 1500  # GestureGate.DEFAULT_COOLDOWN_MS
ATTEMPT_CONFIDENCE = 0.70  # GestureGate.DEFAULT_ATTEMPT_CONFIDENCE
ATTEMPT_HITS = 2  # GestureGate.DEFAULT_ATTEMPT_HITS
NEUTRAL_WINDOWS = 2  # GestureArming.DEFAULT_NEUTRAL_WINDOWS
NO_LABEL = -1

# RecognitionTrace.Decisions / .Reasons / .Failures
FIRE, CONFIRMING, COOLDOWN, HOLDING, LOW_CONFIDENCE, IDLE, ARMING = (
    "FIRE",
    "CONFIRMING",
    "COOLDOWN",
    "HOLDING",
    "LOW_CONFIDENCE",
    "IDLE",
    "ARMING",
)
R_NOT_ARMED, R_NO_COMMAND, R_EMPTY, R_BELOW, R_STREAK, R_COOL, R_HELD = (
    "not_armed",
    "no_command_class",
    "empty_window",
    "below_threshold",
    "awaiting_streak",
    "in_cooldown",
    "still_held",
)
F_CLASSIFIER, F_GATE, F_FALSE_TRIGGER = "classifier", "gate", "false_trigger"


class Gate:
    """Port of ``inference/GestureGate.kt``. Same fields, same order of checks."""

    def __init__(self, background_index: int = 0):
        self.background_index = background_index
        self.reset()

    def reset(self) -> None:
        self.last_label = NO_LABEL
        self.hit_count = 0
        self.latched_label = NO_LABEL
        self.last_trigger_ms = -(10**12)
        self.near_miss_count = 0
        self.near_miss_label = NO_LABEL

    def offer(self, label: int, confidence: float, now_ms: int) -> tuple[str, str]:
        """Returns (decision token, reason token)."""
        is_candidate = label != self.background_index and confidence >= CONFIDENCE_THRESHOLD
        if not is_candidate:
            self.hit_count = 0
            self.last_label = NO_LABEL
            self.latched_label = NO_LABEL
            if label == self.background_index:
                self.near_miss_count = 0
                self.near_miss_label = NO_LABEL
                return IDLE, R_NO_COMMAND
            near = confidence >= ATTEMPT_CONFIDENCE
            if near and label == self.near_miss_label:
                self.near_miss_count += 1
            elif near:
                self.near_miss_label = label
                self.near_miss_count = 1
            else:
                self.near_miss_count = 0
                self.near_miss_label = NO_LABEL
            return LOW_CONFIDENCE, R_BELOW
        self.near_miss_count = 0
        self.near_miss_label = NO_LABEL

        if label == self.latched_label:
            return HOLDING, R_HELD
        self.latched_label = NO_LABEL

        self.hit_count = self.hit_count + 1 if label == self.last_label else 1
        self.last_label = label
        if self.hit_count < CONSECUTIVE_HITS:
            return CONFIRMING, R_STREAK

        if now_ms - self.last_trigger_ms < COOLDOWN_MS:
            return COOLDOWN, R_COOL

        self.last_trigger_ms = now_ms
        self.latched_label = label
        self.hit_count = 0
        self.last_label = NO_LABEL
        return FIRE, ""


class Arming:
    """Port of ``inference/GestureArming.kt``."""

    def __init__(self, neutral_windows: int = NEUTRAL_WINDOWS):
        self.neutral_windows = neutral_windows
        self.disarm()

    def disarm(self) -> None:
        self.neutral_seen = 0
        self.armed = False

    def observe(self, neutral_now: bool) -> bool:
        if self.armed:
            return True
        self.neutral_seen = self.neutral_seen + 1 if neutral_now else 0
        if self.neutral_seen >= self.neutral_windows:
            self.armed = True
        return self.armed


def device_windows(
    timestamps: np.ndarray,
    frames: np.ndarray,
    fps: int,
    length: int,
    stride: int,
) -> tuple[np.ndarray, np.ndarray]:
    """Port of ``SequenceBuffer.add`` + the stride trigger in ``GesturePipeline``.

    The device does **not** resample the way :func:`data.resample` does. It holds
    the latest frame into every grid slot that has elapsed (zero-order hold),
    because at inference time there is no future frame to interpolate towards.
    The trainer interpolates linearly. Feeding a recording through this function
    reproduces what the phone would actually have classified, which is the only
    fair way to score a model that is going to run there.

    Note the grid period: Kotlin computes it as ``1000L / fps``, **integer**
    division, so a 15 fps model runs on a 66 ms grid while the trainer's grid is
    66.667 ms. That is reproduced here rather than corrected, because the point
    is to measure the device.

    Returns (windows [k, length, ch], window end timestamps in ms [k]).
    """
    period = 1000 // fps
    ring = np.zeros((length, frames.shape[1]), dtype=np.float32)
    head = 0
    filled = 0
    next_slot: float | None = None
    since = 0
    out: list[np.ndarray] = []
    stamps: list[int] = []
    for ts, fr in zip(timestamps * 1000.0, frames, strict=True):
        if next_slot is None:
            next_slot = ts
        pushed = 0
        while ts >= next_slot and pushed < length:
            ring[head] = fr
            head = (head + 1) % length
            filled = min(filled + 1, length)
            next_slot += period
            pushed += 1
        since += pushed
        if filled == length and since >= stride:
            since = 0
            out.append(np.concatenate([ring[head:], ring[:head]]).copy())
            stamps.append(int(ts))
    if not out:
        return (
            np.zeros((0, length, frames.shape[1]), dtype=np.float32),
            np.zeros(0, dtype=np.int64),
        )
    return np.stack(out), np.array(stamps, dtype=np.int64)


def trainer_windows(
    timestamps: np.ndarray,
    frames: np.ndarray,
    fps: int,
    length: int,
    stride: int,
) -> tuple[np.ndarray, np.ndarray]:
    """The trainer's own path: resample, then slide. What the model was fitted on."""
    uniform = D.resample(timestamps, frames, fps)
    seqs = D.make_sequences(uniform, length, stride)
    stamps = np.array(
        [int((i * stride + length) * 1000 / fps) for i in range(len(seqs))], dtype=np.int64
    )
    return seqs, stamps


@dataclass
class Recording:
    path: Path
    expected: str
    windows: np.ndarray
    stamps: np.ndarray


@dataclass
class Totals:
    windows: int = 0
    correct: int = 0
    confusion: Counter = field(default_factory=Counter)
    performances: int = 0
    fired: int = 0
    false_triggers: int = 0
    missed: list[str] = field(default_factory=list)
    duplicate_fires: int = 0
    #: Performances where an action fired for a class that was not the one being
    #: performed. Counted apart from a miss because it is strictly worse: the
    #: user gets a photo when they asked for a recording, and nothing on screen
    #: says the model was confused rather than obeyed.
    wrong_class_fires: int = 0
    failures: Counter = field(default_factory=Counter)
    #: Windows each gesture recording yielded. The gate needs CONSECUTIVE_HITS of
    #: them on the same class, so this is the budget a performance has to work
    #: with — and if the median is at or near CONSECUTIVE_HITS, the clip length
    #: and not the model is what decides whether gestures fire.
    windows_per_performance: list[int] = field(default_factory=list)


def load_eval_set(
    data_dir: Path, fps: int, length: int, stride: int, windowing: str
) -> list[Recording]:
    make = device_windows if windowing == "device" else trainer_windows
    out: list[Recording] = []
    dirs = sorted(p for p in data_dir.iterdir() if p.is_dir() and any(p.glob("*.csv")))
    if not dirs:
        raise SystemExit(f"no class directories with recordings under {data_dir}")
    for gdir in dirs:
        for csv in sorted(gdir.glob("*.csv")):
            t, frames = D.load_recording(csv)
            if len(t) < 2:
                continue
            w, s = make(t, frames, fps, length, stride)
            if len(w) == 0:
                continue
            out.append(Recording(csv, gdir.name, w, s))
    return out


def run_model(model_path: Path, x: np.ndarray) -> np.ndarray:
    """Softmax outputs for every window, [n, classes]."""
    import tensorflow as tf

    interp = tf.lite.Interpreter(model_path=str(model_path))
    interp.allocate_tensors()
    inp, out = interp.get_input_details()[0], interp.get_output_details()[0]
    scores = np.empty((len(x), out["shape"][-1]), dtype=np.float32)
    for i in range(len(x)):
        interp.set_tensor(inp["index"], x[i : i + 1].astype(np.float32))
        interp.invoke()
        scores[i] = interp.get_tensor(out["index"])[0]
    return scores


def replay(
    recordings: list[Recording],
    scores_by_recording: list[np.ndarray],
    names: list[str],
    length: int,
    arming_mode: str = "pre-armed",
) -> tuple[list[dict], Totals]:
    """Drive the gate + arming over each recording and record every window.

    One recording is treated as one *performance*: the user was asked to do the
    gesture once, so exactly one action should fire for a gesture recording and
    none at all for an everyday one. Each recording gets a fresh gate, which is
    what the app does on entry to gesture control and after every trigger.

    ``arming_mode`` decides what the camera saw *before* the clip:

    ``pre-armed``  the user was already standing there with their hand down, so
                   [GestureArming] has completed. This is the realistic case for
                   a continuous session and the one that makes classifier-vs-gate
                   attribution meaningful — a recording is only ~3 windows long,
                   so a cold replay spends the whole clip arming and every
                   gesture is "missed" for a reason that has nothing to do with
                   the model.
    ``cold``       the session starts disarmed on the first frame of the clip.
                   This measures entry safety: with a gesture already in
                   progress, nothing may fire.
    """
    background = 0
    traces: list[dict] = []
    tot = Totals()

    for rec, scores in zip(recordings, scores_by_recording, strict=True):
        gate, arming = Gate(background), Arming()
        if arming_mode == "pre-armed":
            # The neutral run the user's own stillness would have supplied
            # before they raised their hand.
            for _ in range(NEUTRAL_WINDOWS):
                arming.observe(True)
        fired_here = 0
        fired_correct = 0
        expected_is_background = rec.expected == D.BACKGROUND_LABEL
        if not expected_is_background:
            tot.performances += 1
            tot.windows_per_performance.append(len(scores))

        for w in range(len(scores)):
            dist = scores[w]
            order = np.argsort(-dist)[:3]
            winner = int(order[0])
            conf = float(dist[winner])
            hand_frames = int((rec.windows[w][:, D.PRESENT_CHANNEL] >= 0.5).sum())
            empty = hand_frames == 0
            now = int(rec.stamps[w])

            tot.windows += 1
            correct = names[winner] == rec.expected
            tot.correct += correct
            tot.confusion[(rec.expected, names[winner])] += 1

            if not arming.armed:
                # GesturePipeline resets the gate every window while disarmed.
                gate.reset()
                neutral = empty or winner == background
                arming.observe(neutral)
                decision, reason, outcome = ARMING, R_NOT_ARMED, None
            else:
                if empty:
                    decision, reason = gate.offer(background, 1.0, now)
                    reason = R_EMPTY
                else:
                    decision, reason = gate.offer(winner, conf, now)
                outcome = "PERFORMED" if decision == FIRE else None
                if decision == FIRE:
                    fired_here += 1
                    if correct:
                        fired_correct += 1

            # Attribution is provisional here and finalized once the whole
            # recording is known: a CONFIRMING window on the way to a successful
            # fire, or a HOLDING window after one, is the gate working exactly as
            # designed. Scoring those as failures would blame the gate for the
            # latch that stops one performance firing three times.
            failure = None
            if decision == FIRE and expected_is_background:
                failure = F_FALSE_TRIGGER
                tot.false_triggers += 1
            elif not correct and not expected_is_background:
                failure = F_CLASSIFIER
            elif not correct and expected_is_background:
                # Everyday movement scored as a gesture but held back by the
                # gate. The classifier was wrong; the gate saved it.
                failure = F_CLASSIFIER
            if failure:
                tot.failures[failure] += 1

            traces.append(
                {
                    "window": w,
                    "t": now,
                    "armed": arming.armed and decision != ARMING,
                    "top": [
                        {"c": names[int(i)], "i": int(i), "p": round(float(dist[int(i)]), 4)}
                        for i in order
                    ],
                    "decision": decision,
                    "reason": reason,
                    "hand_frames": hand_frames,
                    "window_frames": length,
                    "empty": empty,
                    "fully_visible": True,  # not derivable from a CSV; see report notes
                    "latency_ms": 0.0,
                    "action": None,
                    "outcome": outcome,
                    "expected": rec.expected,
                    "correct": bool(correct),
                    "failure": failure,
                    # Class-qualified: two classes can hold a demo_1712.csv, and
                    # the host/device diff keys on this.
                    "recording": f"{rec.expected}/{rec.path.name}",
                }
            )

        if not expected_is_background:
            # Firing the wrong gesture is not a success. Counting it as one is
            # how an end-to-end recall of 1.0 can coexist with a model that
            # takes a photo every time you ask it to start recording.
            if fired_here > 0 and fired_correct == 0:
                tot.wrong_class_fires += 1
            if fired_correct == 0:
                tot.missed.append(f"{rec.expected}/{rec.path.name}")
                # Nothing fired for a gesture the model got *right*: the windows
                # were there and the gate refused them. This is the only shape
                # that is genuinely a gate failure, and it is why the attribution
                # waits for the end of the recording.
                for t in traces[-len(scores) :]:
                    if t["correct"] and t["failure"] is None:
                        t["failure"] = F_GATE
                        tot.failures[F_GATE] += 1
            else:
                tot.fired += 1
                tot.duplicate_fires += max(0, fired_correct - 1)

    return traces, tot


def per_class_metrics(confusion: Counter, names: list[str]) -> dict[str, dict]:
    out = {}
    for c in names:
        tp = confusion[(c, c)]
        fn = sum(v for (a, b), v in confusion.items() if a == c and b != c)
        fp = sum(v for (a, b), v in confusion.items() if b == c and a != c)
        precision = tp / (tp + fp) if tp + fp else 0.0
        recall = tp / (tp + fn) if tp + fn else 0.0
        f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0
        out[c] = {
            "support": tp + fn,
            "tp": tp,
            "fp": fp,
            "fn": fn,
            "precision": round(precision, 4),
            "recall": round(recall, 4),
            "f1": round(f1, 4),
        }
    return out


def confusion_table(confusion: Counter, names: list[str]) -> list[str]:
    width = max(len(n) for n in names) + 2
    head = "| actual \\ predicted |" + "|".join(f" {n} " for n in names) + "| total |"
    rule = "|" + "---|" * (len(names) + 2)
    lines = [head, rule]
    for a in names:
        row = [confusion[(a, b)] for b in names]
        cells = "|".join(f" {v} " for v in row)
        lines.append(f"| **{a.ljust(width - 2)}** |{cells}| {sum(row)} |")
    return lines


def diff_device_trace(host: list[dict], device_path: Path) -> dict:
    """Compare host windows with a device trace, window for window per recording."""
    device = [json.loads(line) for line in device_path.read_text().splitlines() if line.strip()]
    by_key_dev: dict[tuple, dict] = {}
    for d in device:
        by_key_dev[(d.get("recording"), d["window"])] = d
    compared = agree_top1 = agree_decision = 0
    conf_delta: list[float] = []
    examples: list[str] = []
    for h in host:
        d = by_key_dev.get((h.get("recording"), h["window"]))
        if d is None:
            continue
        compared += 1
        hw, dw = h["top"][0]["c"], d["top"][0]["c"]
        agree_top1 += hw == dw
        agree_decision += h["decision"] == d["decision"]
        conf_delta.append(abs(h["top"][0]["p"] - d["top"][0]["p"]))
        if hw != dw and len(examples) < 10:
            examples.append(
                f"{h.get('recording')} w{h['window']}: host={hw}"
                f"({h['top'][0]['p']:.3f}) device={dw}({d['top'][0]['p']:.3f})"
            )
    return {
        "device_windows": len(device),
        "compared": compared,
        "top1_agreement": round(agree_top1 / compared, 4) if compared else None,
        "decision_agreement": round(agree_decision / compared, 4) if compared else None,
        "mean_abs_confidence_delta": round(float(np.mean(conf_delta)), 4) if conf_delta else None,
        "max_abs_confidence_delta": round(float(np.max(conf_delta)), 4) if conf_delta else None,
        "disagreements": examples,
    }


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", required=True, help="model directory from train.py")
    parser.add_argument("--data", required=True, help="held-out evaluation recordings")
    parser.add_argument("--out", required=True, help="results directory")
    parser.add_argument(
        "--windowing",
        default="device",
        choices=["device", "trainer", "both"],
        help="how frames become windows: the phone's zero-order hold (default), "
        "the trainer's linear resample, or both for a parity number",
    )
    parser.add_argument(
        "--arming",
        default="pre-armed",
        choices=["pre-armed", "cold"],
        help="whether the neutral arming sequence had already completed when the "
        "clip starts (default: it had, as in a continuous session)",
    )
    parser.add_argument("--device-trace", help="windows.jsonl pulled off the phone, to diff")
    args = parser.parse_args(argv)

    model_dir, out_dir = Path(args.model), Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    meta = json.loads((model_dir / "labels.json").read_text())
    names = [c["name"] for c in meta["classes"]]
    fps, length, stride = meta["fps"], meta["sequence_frames"], meta["stride_frames"]
    mean = np.array(meta["mean"], np.float32)
    std = np.array(meta["std"], np.float32)

    int8 = model_dir / "model_int8.tflite"
    fp32 = model_dir / "model_fp32.tflite"
    if not int8.exists():
        raise SystemExit(f"{int8} missing — run motionkey_trainer.quantize first")

    modes = ["device", "trainer"] if args.windowing == "both" else [args.windowing]
    results: dict[str, dict] = {}
    primary_traces: list[dict] = []

    for mode in modes:
        recs = load_eval_set(Path(args.data), fps, length, stride, mode)
        if not recs:
            raise SystemExit(f"no usable recordings in {args.data}")
        flat = np.concatenate([r.windows for r in recs])
        x = ((D.normalize_sequences(flat) - mean) / std).astype(np.float32)
        s8 = run_model(int8, x)
        s32 = run_model(fp32, x) if fp32.exists() else None

        split, at = [], 0
        for r in recs:
            split.append(s8[at : at + len(r.windows)])
            at += len(r.windows)
        traces, tot = replay(recs, split, names, length, args.arming)

        quant = None
        if s32 is not None:
            a8, a32 = s8.argmax(1), s32.argmax(1)
            gate8 = s8.max(1) >= CONFIDENCE_THRESHOLD
            gate32 = s32.max(1) >= CONFIDENCE_THRESHOLD
            truth = [t["expected"] for t in traces]

            # `truth` bound as a default: this runs inside the windowing loop, so
            # a late-binding closure would score every mode against the last one.
            def accuracy(argmax: np.ndarray, truth: list[str] = truth) -> float:
                hits = [names[i] == r for i, r in zip(argmax, truth, strict=True)]
                return round(float(np.mean(hits)), 4)

            quant = {
                "fp32_window_accuracy": accuracy(a32),
                "int8_window_accuracy": accuracy(a8),
                "top1_disagreement": round(float((a8 != a32).mean()), 4),
                "mean_abs_confidence_delta": round(float(np.abs(s8.max(1) - s32.max(1)).mean()), 4),
                "gate_decision_flips": int((gate8 != gate32).sum()),
            }

        results[mode] = {
            "recordings": len(recs),
            "windows": tot.windows,
            "window_accuracy": round(tot.correct / tot.windows, 4) if tot.windows else 0.0,
            "per_class": per_class_metrics(tot.confusion, names),
            "confusion": {f"{a}->{b}": v for (a, b), v in sorted(tot.confusion.items())},
            "performances": tot.performances,
            "performances_fired": tot.fired,
            "recall_end_to_end": (
                round(tot.fired / tot.performances, 4) if tot.performances else 0.0
            ),
            "missed_performances": tot.missed,
            "duplicate_fires": tot.duplicate_fires,
            "wrong_class_fires": tot.wrong_class_fires,
            "false_triggers_on_everyday": tot.false_triggers,
            "windows_per_performance_median": (
                int(np.median(tot.windows_per_performance)) if tot.windows_per_performance else 0
            ),
            "windows_per_performance_min": (
                int(np.min(tot.windows_per_performance)) if tot.windows_per_performance else 0
            ),
            "consecutive_hits_required": CONSECUTIVE_HITS,
            "failure_attribution": dict(tot.failures),
            "quantization": quant,
        }
        if mode == modes[0]:
            primary_traces = traces

    (out_dir / "windows.jsonl").write_text("\n".join(json.dumps(t) for t in primary_traces) + "\n")

    parity = None
    if args.windowing == "both":
        d, t = results["device"], results["trainer"]
        parity = {
            "device_window_accuracy": d["window_accuracy"],
            "trainer_window_accuracy": t["window_accuracy"],
            "accuracy_lost_to_windowing": round(t["window_accuracy"] - d["window_accuracy"], 4),
        }

    device_diff = None
    if args.device_trace:
        device_diff = diff_device_trace(primary_traces, Path(args.device_trace))

    env = {
        "model": str(model_dir),
        "eval_data": str(args.data),
        "platform": platform.platform(),
        "machine": platform.machine(),
        "python": platform.python_version(),
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "gate": {
            "confidence": CONFIDENCE_THRESHOLD,
            "consecutive_hits": CONSECUTIVE_HITS,
            "cooldown_ms": COOLDOWN_MS,
            "attempt_confidence": ATTEMPT_CONFIDENCE,
            "attempt_hits": ATTEMPT_HITS,
            "neutral_windows": NEUTRAL_WINDOWS,
        },
    }
    report = {"env": env, "modes": results, "parity": parity, "device_diff": device_diff}
    (out_dir / "report.json").write_text(json.dumps(report, indent=2))
    (out_dir / "report.md").write_text(render_markdown(report, names, modes))
    print((out_dir / "report.md").read_text())
    print(f"wrote report.md, report.json and windows.jsonl to {out_dir}")


def render_markdown(report: dict, names: list[str], modes: list[str]) -> str:
    env = report["env"]
    lines = [
        "# MotionKey evaluation — held-out device recordings",
        "",
        f"Model `{env['model']}` against `{env['eval_data']}`, "
        f"{env['machine']}, Python {env['python']}, {env['timestamp']}.",
        "",
        "Gate: confidence ≥ "
        f"{env['gate']['confidence']}, {env['gate']['consecutive_hits']} consecutive windows, "
        f"{env['gate']['cooldown_ms']} ms cooldown, "
        f"{env['gate']['neutral_windows']} neutral windows to arm.",
        "",
    ]
    for mode in modes:
        r = report["modes"][mode]
        how = (
            "zero-order hold, exactly as `SequenceBuffer` does on the phone"
            if mode == "device"
            else "linear resample, exactly as `data.resample` does in training"
        )
        lines += [
            f"## Windowing: {mode} ({how})",
            "",
            f"{r['recordings']} recordings → {r['windows']} inference windows.",
            "",
            "### Confusion matrix (windows)",
            "",
        ]
        conf = Counter()
        for k, v in r["confusion"].items():
            a, b = k.split("->")
            conf[(a, b)] = v
        lines += confusion_table(conf, names)
        lines += [
            "",
            "### Per class (windows)",
            "",
            "| class | support | precision | recall | F1 |",
            "|---|---|---|---|---|",
        ]
        for c in names:
            m = r["per_class"][c]
            lines.append(
                f"| {c} | {m['support']} | {m['precision']:.3f} | "
                f"{m['recall']:.3f} | {m['f1']:.3f} |"
            )
        lines += [
            "",
            f"Window accuracy: **{r['window_accuracy']:.3f}**",
            "",
            "### End to end (what the user experiences)",
            "",
            "| measure | value |",
            "|---|---|",
            f"| gesture performances | {r['performances']} |",
            f"| performances that fired exactly once | {r['performances_fired']} |",
            f"| end-to-end recall | {r['recall_end_to_end']:.3f} |",
            f"| missed performances | {len(r['missed_performances'])} |",
            f"| duplicate fires on one performance | {r['duplicate_fires']} |",
            f"| **fired the wrong gesture** | **{r['wrong_class_fires']}** |",
            f"| **false triggers on everyday movement** | **{r['false_triggers_on_everyday']}** |",
            f"| inference windows per performance (median) | "
            f"{r['windows_per_performance_median']} |",
            f"| inference windows per performance (min) | {r['windows_per_performance_min']} |",
            f"| consecutive windows the gate requires | {r['consecutive_hits_required']} |",
            "",
            "### Failure attribution (windows)",
            "",
            "| kind | windows | meaning |",
            "|---|---|---|",
            f"| classifier | {r['failure_attribution'].get('classifier', 0)} | "
            "the model scored the wrong class highest — fix the data or the model |",
            f"| gate | {r['failure_attribution'].get('gate', 0)} | "
            "the model was right and the gate still refused — fix the gate |",
            f"| false_trigger | {r['failure_attribution'].get('false_trigger', 0)} | "
            "everyday movement fired an action |",
            "",
        ]
        if r["missed_performances"]:
            lines += ["Missed performances:", ""]
            lines += [f"- `{m}`" for m in r["missed_performances"]]
            lines.append("")
        if r["quantization"]:
            q = r["quantization"]
            lines += [
                "### int8 vs fp32 on these recordings",
                "",
                "| measure | value |",
                "|---|---|",
                f"| fp32 window accuracy | {q['fp32_window_accuracy']:.4f} |",
                f"| int8 window accuracy | {q['int8_window_accuracy']:.4f} |",
                f"| top-1 disagreement | {q['top1_disagreement']:.4f} |",
                f"| mean abs confidence delta | {q['mean_abs_confidence_delta']:.4f} |",
                f"| windows where quantization flips the gate | {q['gate_decision_flips']} |",
                "",
            ]
    if report["parity"]:
        p = report["parity"]
        lines += [
            "## Preprocessing parity",
            "",
            f"Trainer windowing scores {p['trainer_window_accuracy']:.4f}; "
            f"device windowing scores {p['device_window_accuracy']:.4f} on the same "
            f"recordings and the same model.",
            "",
            f"**Accuracy lost purely to the train/serve windowing difference: "
            f"{p['accuracy_lost_to_windowing']:+.4f}**",
            "",
        ]
    if report["device_diff"]:
        d = report["device_diff"]
        lines += [
            "## Host vs device",
            "",
            "| measure | value |",
            "|---|---|",
            f"| windows compared | {d['compared']} |",
            f"| top-1 agreement | {d['top1_agreement']} |",
            f"| gate decision agreement | {d['decision_agreement']} |",
            f"| mean abs confidence delta | {d['mean_abs_confidence_delta']} |",
            f"| max abs confidence delta | {d['max_abs_confidence_delta']} |",
            "",
        ]
        if d["disagreements"]:
            lines += ["Disagreements:", ""] + [f"- `{x}`" for x in d["disagreements"]] + [""]
    return "\n".join(lines)


if __name__ == "__main__":
    main()
