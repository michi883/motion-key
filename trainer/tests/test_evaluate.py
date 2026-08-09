"""Tests for the held-out evaluation harness.

The harness contains *ports* — of `GestureGate`, `GestureArming`, and
`SequenceBuffer` — and a port that has silently drifted from the thing it ports
is worse than no port at all: it produces a confident, wrong answer about why a
gesture did not fire. So the constants are checked against the Kotlin sources
themselves rather than copied and hoped over.
"""

from __future__ import annotations

import re
from pathlib import Path

import numpy as np
import pytest

from motionkey_trainer import data as D
from motionkey_trainer import evaluate as E

ANDROID = Path(__file__).resolve().parents[2] / "android/app/src/main/java/dev/motionkey"


def kotlin_const(path: Path, name: str) -> str:
    """The literal assigned to `const val <name>` in a Kotlin source."""
    text = path.read_text()
    match = re.search(rf"const val {name}\s*[:\w]*\s*=\s*([0-9.]+)[fLm]?", text)
    assert match, f"{name} not found in {path.name}"
    return match.group(1)


# --------------------------------------------------------------------------- #
# The ports must not drift from the code they mirror.
# --------------------------------------------------------------------------- #


@pytest.mark.parametrize(
    ("source", "kotlin_name", "python_value"),
    [
        ("inference/GestureGate.kt", "DEFAULT_CONFIDENCE", E.CONFIDENCE_THRESHOLD),
        ("inference/GestureGate.kt", "DEFAULT_HITS", E.CONSECUTIVE_HITS),
        ("inference/GestureGate.kt", "DEFAULT_COOLDOWN_MS", E.COOLDOWN_MS),
        ("inference/GestureGate.kt", "DEFAULT_ATTEMPT_CONFIDENCE", E.ATTEMPT_CONFIDENCE),
        ("inference/GestureGate.kt", "DEFAULT_ATTEMPT_HITS", E.ATTEMPT_HITS),
        ("inference/GestureArming.kt", "DEFAULT_NEUTRAL_WINDOWS", E.NEUTRAL_WINDOWS),
    ],
)
def test_gate_constants_match_the_device(source, kotlin_name, python_value):
    assert float(kotlin_const(ANDROID / source, kotlin_name)) == float(python_value)


def test_decision_and_failure_tokens_match_the_device():
    """The trace schema is shared, so the tokens have to be identical strings."""
    text = (ANDROID / "inference/RecognitionTrace.kt").read_text()
    for token in (E.FIRE, E.CONFIRMING, E.COOLDOWN, E.HOLDING, E.LOW_CONFIDENCE, E.IDLE, E.ARMING):
        assert f'"{token}"' in text
    reasons = (E.R_NOT_ARMED, E.R_NO_COMMAND, E.R_EMPTY, E.R_BELOW, E.R_STREAK, E.R_COOL, E.R_HELD)
    for token in reasons:
        assert f'"{token}"' in text
    for token in (E.F_CLASSIFIER, E.F_GATE, E.F_FALSE_TRIGGER):
        assert f'"{token}"' in text


# --------------------------------------------------------------------------- #
# Gate behaviour
# --------------------------------------------------------------------------- #


def test_gate_needs_a_streak_before_it_fires():
    gate = E.Gate()
    assert gate.offer(1, 0.99, 0)[0] == E.CONFIRMING
    assert gate.offer(1, 0.99, 100)[0] == E.FIRE


def test_gate_latches_so_one_performance_is_one_action():
    gate = E.Gate()
    gate.offer(1, 0.99, 0)
    assert gate.offer(1, 0.99, 100)[0] == E.FIRE
    # The overlapping windows that follow the same performance.
    assert gate.offer(1, 0.99, 400)[0] == E.HOLDING
    assert gate.offer(1, 0.99, 700)[0] == E.HOLDING


def test_gate_releases_the_latch_when_the_gesture_stops():
    gate = E.Gate()
    gate.offer(1, 0.99, 0)
    gate.offer(1, 0.99, 100)
    gate.offer(0, 0.99, 400)  # no-command: the user lowered their hand
    gate.offer(1, 0.99, 2000)
    assert gate.offer(1, 0.99, 2100)[0] == E.FIRE


def test_gate_holds_a_second_gesture_inside_the_cooldown():
    gate = E.Gate()
    gate.offer(1, 0.99, 0)
    assert gate.offer(1, 0.99, 100)[0] == E.FIRE
    gate.offer(0, 0.99, 200)  # release
    gate.offer(2, 0.99, 300)
    assert gate.offer(2, 0.99, 400)[0] == E.COOLDOWN


def test_below_the_threshold_never_fires():
    gate = E.Gate()
    for t in range(0, 2000, 300):
        assert gate.offer(1, E.CONFIDENCE_THRESHOLD - 0.01, t)[0] == E.LOW_CONFIDENCE


def test_arming_needs_a_consecutive_neutral_run():
    arming = E.Arming()
    assert not arming.observe(True)
    assert arming.observe(True)

    arming = E.Arming()
    arming.observe(True)
    arming.observe(False)  # a single non-neutral window resets the run
    assert not arming.observe(True)


# --------------------------------------------------------------------------- #
# Windowing
# --------------------------------------------------------------------------- #


def uniform_recording(n: int, fps: int = D.FPS):
    t = np.arange(n) / fps
    frames = np.zeros((n, D.NUM_CHANNELS), dtype=np.float32)
    frames[:, 0] = 1.0
    frames[:, 1:] = np.linspace(0.3, 0.7, n)[:, None]
    return t, frames


def test_device_and_trainer_windowing_agree_on_window_count():
    t, f = uniform_recording(40)
    dev, _ = E.device_windows(t, f, D.FPS, D.SEQUENCE_FRAMES, D.STRIDE_FRAMES)
    tr, _ = E.trainer_windows(t, f, D.FPS, D.SEQUENCE_FRAMES, D.STRIDE_FRAMES)
    assert dev.shape[1:] == tr.shape[1:] == (D.SEQUENCE_FRAMES, D.NUM_CHANNELS)
    assert abs(len(dev) - len(tr)) <= 1


def test_device_windowing_never_interpolates():
    """Zero-order hold: every device frame is a frame that was really observed.

    This is the property that makes the device path safe against the dropped-frame
    blending :func:`data.resample` does — and the reason the two paths disagree.
    """
    t, f = uniform_recording(40)
    f[10, 0] = 0.0
    f[10, 1:] = 0.0
    dev, _ = E.device_windows(t, f, D.FPS, D.SEQUENCE_FRAMES, D.STRIDE_FRAMES)
    observed = {tuple(np.round(row, 6)) for row in f}
    for window in dev:
        for row in window:
            assert tuple(np.round(row, 6)) in observed


def test_a_recording_yields_only_a_handful_of_windows():
    """The budget a single performance has to clear the gate with.

    ``CaptureSession.RECORD_MILLIS`` is 2500 ms. At 15 fps with a 24-frame window
    and a stride of 5 that is three windows, and the gate needs
    ``CONSECUTIVE_HITS`` of them to agree. Two of the three must be confidently
    correct, including the ones covering the wind-up and the return to rest.
    """
    n = int(2.5 * D.FPS) + 1
    t, f = uniform_recording(n)
    dev, _ = E.device_windows(t, f, D.FPS, D.SEQUENCE_FRAMES, D.STRIDE_FRAMES)
    assert len(dev) == 3
    assert E.CONSECUTIVE_HITS == 2


# --------------------------------------------------------------------------- #
# Attribution — the reason the harness exists
# --------------------------------------------------------------------------- #


def make_recording(expected: str, n_windows: int) -> E.Recording:
    windows = np.zeros((n_windows, D.SEQUENCE_FRAMES, D.NUM_CHANNELS), dtype=np.float32)
    windows[:, :, 0] = 1.0  # a hand is present throughout
    stamps = np.array([1000 + 333 * i for i in range(n_windows)], dtype=np.int64)
    return E.Recording(Path(f"{expected}/clip.csv"), expected, windows, stamps)


def scores(n_windows: int, winner: int, confidence: float, n_classes: int = 3) -> np.ndarray:
    out = np.full((n_windows, n_classes), (1 - confidence) / (n_classes - 1), dtype=np.float32)
    out[:, winner] = confidence
    return out


NAMES = [D.BACKGROUND_LABEL, "alpha", "beta"]


def test_a_confident_correct_performance_fires_exactly_once():
    rec = make_recording("alpha", 4)
    traces, tot = E.replay([rec], [scores(4, 1, 0.95)], NAMES, D.SEQUENCE_FRAMES)
    assert tot.fired == 1
    assert tot.duplicate_fires == 0
    assert [t["decision"] for t in traces] == [E.CONFIRMING, E.FIRE, E.HOLDING, E.HOLDING]
    assert tot.failures == {}


def test_the_wrong_class_winning_is_a_classifier_failure():
    rec = make_recording("alpha", 3)
    traces, tot = E.replay([rec], [scores(3, 2, 0.95)], NAMES, D.SEQUENCE_FRAMES)
    assert tot.failures[E.F_CLASSIFIER] == 3
    assert E.F_GATE not in tot.failures
    assert tot.missed == ["alpha/clip.csv"]
    # It fired — for "beta". Firing the wrong shortcut is worse than firing
    # nothing, so it is counted apart rather than folded into the recall.
    assert tot.wrong_class_fires == 1
    assert tot.fired == 0


def test_the_right_class_below_the_threshold_is_a_gate_failure():
    """The model was right on every window and nothing fired.

    This is the case that is invisible today: the classifier is working and the
    gate is what the user is fighting. It must never be reported as a model
    problem, because raising the model's capacity would not move it.
    """
    rec = make_recording("alpha", 3)
    traces, tot = E.replay([rec], [scores(3, 1, 0.80)], NAMES, D.SEQUENCE_FRAMES)
    assert tot.fired == 0
    assert tot.failures[E.F_GATE] == 3
    assert E.F_CLASSIFIER not in tot.failures
    assert all(t["decision"] == E.LOW_CONFIDENCE for t in traces)


def test_everyday_movement_that_fires_is_a_false_trigger():
    rec = make_recording(D.BACKGROUND_LABEL, 3)
    _, tot = E.replay([rec], [scores(3, 1, 0.99)], NAMES, D.SEQUENCE_FRAMES)
    assert tot.false_triggers == 1
    assert tot.performances == 0  # everyday clips are not performances


def test_everyday_movement_the_gate_catches_is_not_a_false_trigger():
    """The classifier was wrong; the gate saved it. Both facts get recorded."""
    rec = make_recording(D.BACKGROUND_LABEL, 3)
    _, tot = E.replay([rec], [scores(3, 1, 0.75)], NAMES, D.SEQUENCE_FRAMES)
    assert tot.false_triggers == 0
    assert tot.failures[E.F_CLASSIFIER] == 3


def test_a_cold_session_cannot_fire_however_confident_the_model_is():
    """The entry-safety guarantee, measured rather than assumed."""
    rec = make_recording("alpha", 6)
    traces, tot = E.replay([rec], [scores(6, 1, 1.0)], NAMES, D.SEQUENCE_FRAMES, arming_mode="cold")
    assert tot.fired == 0
    assert all(t["decision"] == E.ARMING for t in traces)


def test_windows_per_performance_is_reported():
    rec = make_recording("alpha", 3)
    _, tot = E.replay([rec], [scores(3, 1, 0.95)], NAMES, D.SEQUENCE_FRAMES)
    assert tot.windows_per_performance == [3]


def test_per_class_metrics_are_precision_and_recall_not_accuracy():
    confusion = {
        ("alpha", "alpha"): 8,
        ("alpha", "beta"): 2,
        ("beta", "alpha"): 4,
        ("beta", "beta"): 6,
    }
    m = E.per_class_metrics(__import__("collections").Counter(confusion), ["alpha", "beta"])
    # Reported rounded to 4dp, which is the precision the markdown table shows.
    assert m["alpha"]["recall"] == pytest.approx(0.8, abs=1e-4)
    assert m["alpha"]["precision"] == pytest.approx(8 / 12, abs=1e-4)
    assert m["beta"]["recall"] == pytest.approx(0.6, abs=1e-4)
    assert m["beta"]["precision"] == pytest.approx(6 / 8, abs=1e-4)


def test_trace_json_carries_every_key_the_device_emits():
    """The host and device schemas must be diffable, so the key sets must match."""
    rec = make_recording("alpha", 2)
    traces, _ = E.replay([rec], [scores(2, 1, 0.95)], NAMES, D.SEQUENCE_FRAMES)
    kotlin = (ANDROID / "inference/RecognitionTrace.kt").read_text()
    for key in traces[0]:
        if key == "recording":
            continue  # added by the replay harness on both sides, not by the trace
        assert f'"{key}\\":' in kotlin or f'\\"{key}\\"' in kotlin or f'"{key}"' in kotlin, key
