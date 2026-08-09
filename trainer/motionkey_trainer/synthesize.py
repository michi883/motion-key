"""Generate synthetic hand-landmark demos so the whole pipeline runs without a phone.

Usage:
    python -m motionkey_trainer.synthesize --out <data_dir> \
        [--gestures my_gesture other_gesture] [--actions TOGGLE_RECORDING ...] [--demos 10]

Gesture names are arbitrary — pass whatever you like. Each name gets one of the
built-in *motion primitives* by position, purely so the classes are separable;
the primitives are stick-figure motions, not a gesture vocabulary, and nothing
downstream attaches meaning to a name.

A crude 21-landmark hand skeleton is posed by two parameters per frame (finger
curl and spread) plus a global rotation, size, and position, then animated with
a distinct signature per class. Every demo gets a random hand size, position,
and rotation — exactly the nuisance factors :func:`data.normalize_sequence` is
supposed to remove — plus landmark noise and a few dropped frames so the
presence channel is exercised.

This validates sequencing → normalization → training → quantization →
benchmarking end to end. It is NOT a substitute for real demos recorded from
the camera: the synthetic hand is a stick figure, not a hand.
"""

from __future__ import annotations

import argparse
from pathlib import Path

import numpy as np

from .data import (
    BACKGROUND_LABEL,
    FPS,
    NUM_CHANNELS,
    NUM_LANDMARKS,
    save_gesture_meta,
    save_recording,
    validate_gesture_name,
)

# One entry per finger: (base point in hand-local units, base direction in
# degrees, three bone lengths, fan angle applied when the hand spreads).
# Landmark order matches MediaPipe: wrist, then thumb, index, middle, ring, pinky.
FINGERS = [
    ((-0.12, 0.10), 135.0, (0.10, 0.08, 0.07), -25.0),  # thumb
    ((-0.09, 0.40), 95.0, (0.13, 0.09, 0.07), -12.0),  # index
    ((0.00, 0.43), 90.0, (0.14, 0.10, 0.07), -2.0),  # middle
    ((0.08, 0.41), 85.0, (0.13, 0.09, 0.06), 8.0),  # ring
    ((0.15, 0.36), 78.0, (0.10, 0.07, 0.05), 20.0),  # pinky
]
CURL_DEGREES_PER_BONE = 65.0  # fully curled ≈ fingertips back at the knuckle row


def hand_pose(curl: np.ndarray, spread: float, rotation_deg: float) -> np.ndarray:
    """Build one [21, 3] hand pose in hand-local units (wrist at the origin).

    ``curl`` is five values in 0..1 (0 = extended, 1 = folded into the palm),
    ``spread`` in 0..1 fans the fingers, ``rotation_deg`` rotates the whole hand.
    """
    points = [(0.0, 0.0, 0.0)]
    for finger, ((base_x, base_y), base_angle, bones, fan) in enumerate(FINGERS):
        f = float(np.clip(curl[finger], 0.0, 1.0))
        x, y = base_x, base_y
        points.append((x, y, 0.0))
        angle = base_angle + fan * spread
        for k, bone in enumerate(bones):
            angle -= f * CURL_DEGREES_PER_BONE
            rad = np.deg2rad(angle)
            x += bone * np.cos(rad)
            y += bone * np.sin(rad)
            # Curled fingers come toward the camera-facing palm: small negative depth.
            points.append((x, y, -0.02 * f * (k + 1)))
    pose = np.array(points, dtype=np.float64)
    assert len(pose) == NUM_LANDMARKS

    rad = np.deg2rad(rotation_deg)
    rot = np.array([[np.cos(rad), -np.sin(rad)], [np.sin(rad), np.cos(rad)]])
    pose[:, :2] = pose[:, :2] @ rot.T
    return pose


def _sigmoid(u: np.ndarray | float, center: float, width: float) -> np.ndarray | float:
    return 1.0 / (1.0 + np.exp(-(u - center) / width))


def hold_open(u: float, rng: np.random.Generator) -> tuple[np.ndarray, float, float, tuple]:
    """Held-open hand with a small breathing motion."""
    curl = np.full(5, 0.05) + 0.03 * np.sin(2 * np.pi * u)
    return curl, 0.85 + 0.1 * np.sin(2 * np.pi * u), 3.0 * np.sin(2 * np.pi * u), (0.0, 0.0)


def close_fingers(u: float, rng: np.random.Generator) -> tuple[np.ndarray, float, float, tuple]:
    """Open hand closing up — the signature is the curl over time."""
    c = 0.05 + 0.9 * _sigmoid(u, 0.45, 0.08)
    return np.full(5, c), 0.85 * (1 - c), 0.0, (0.0, 0.0)


def travel_left(u: float, rng: np.random.Generator) -> tuple[np.ndarray, float, float, tuple]:
    """Flat hand travelling leftwards — the signature is the wrist trajectory."""
    travel = _sigmoid(u, 0.5, 0.1)
    return np.full(5, 0.1), 0.7, -12.0 * travel, (0.30 - 0.60 * travel, 0.0)


def travel_right(u: float, rng: np.random.Generator) -> tuple[np.ndarray, float, float, tuple]:
    travel = _sigmoid(u, 0.5, 0.1)
    return np.full(5, 0.1), 0.7, 12.0 * travel, (-0.30 + 0.60 * travel, 0.0)


def raise_index(u: float, rng: np.random.Generator) -> tuple[np.ndarray, float, float, tuple]:
    """Index finger extends while the others fold."""
    c = _sigmoid(u, 0.4, 0.08)
    curl = np.array([0.6 * c, 0.05, 0.9 * c, 0.9 * c, 0.9 * c])
    return curl, 0.4, 0.0, (0.0, -0.08 * c)


# Motion primitives, assigned to gesture names by position. There is
# deliberately no name -> motion mapping: the point of MotionKey is that the
# user picks both the name and the motion, and the pipeline never assumes a
# relationship between them.
MOTION_PRIMITIVES = [hold_open, close_fingers, travel_left, travel_right, raise_index]

# Cycled through when the caller does not say which action each gesture fires.
# These strings are opaque to the trainer; only the app interprets them, which is
# why nothing here validates them. They are kept in step with the app's catalog
# anyway, so a dataset synthesized for a demo produces gestures that actually do
# something when the model is installed — an id the app has retired would come
# home bound to nothing.
EXAMPLE_ACTIONS = [
    "TAKE_PHOTO",
    "TOGGLE_RECORDING",
    "TELEPROMPTER_NEXT",
]


def motion_for(index: int):
    """The motion primitive used for the gesture at position ``index``."""
    return MOTION_PRIMITIVES[index % len(MOTION_PRIMITIVES)]


def synth_demo(
    animation,
    rng: np.random.Generator,
    duration_s: float = 2.5,
    fps: int = FPS,
    drop_rate: float = 0.04,
) -> tuple[np.ndarray, np.ndarray]:
    """One demo recording. ``animation=None`` means background (mostly no hand).

    Returns (timestamps [n], frames [n, 64]) in the CSV/tensor channel order.
    """
    n = int(duration_s * fps)
    t = np.arange(n) / fps + rng.normal(0, 0.004, n).cumsum().clip(-0.02, 0.02)
    t = np.sort(t)
    frames = np.zeros((n, NUM_CHANNELS), dtype=np.float64)

    # Nuisance factors normalization must remove: where the hand is, how big it
    # looks (distance), and the framing.
    hand_size = rng.uniform(0.35, 0.75)
    center = np.array([rng.uniform(0.3, 0.7), rng.uniform(0.35, 0.65)])
    base_rotation = rng.normal(0, 8.0)
    speed = rng.uniform(0.85, 1.15)
    phase = rng.uniform(0.0, 0.25)

    if animation is None:
        # Background: hand absent most of the time; when present, a random
        # static pose drifting slowly (fidgeting, adjusting hair, holding a mug).
        present_from = rng.integers(0, max(n - 1, 1))
        present_to = min(n, present_from + rng.integers(0, n // 2 + 1))
        idle_curl = rng.uniform(0.0, 1.0, 5)
        drift = rng.normal(0, 0.05, 2)
    else:
        present_from, present_to = 0, n

    for i in range(n):
        if not (present_from <= i < present_to) or rng.random() < drop_rate:
            continue  # frame stays all-zero: no hand detected
        u = float(np.clip(phase + speed * i / max(n - 1, 1), 0.0, 1.0))
        if animation is None:
            curl = idle_curl
            spread, rotation = 0.5, base_rotation + 6.0 * np.sin(2 * np.pi * u)
            offset = drift * np.sin(2 * np.pi * u)
        else:
            curl, spread, rotation, offset = animation(u, rng)
            rotation += base_rotation
        pose = hand_pose(np.asarray(curl, dtype=np.float64), float(spread), float(rotation))
        pose[:, 1] *= -1.0  # hand-local y is up; image y grows downward
        pose *= hand_size
        pose[:, 0] += center[0] + offset[0] * hand_size
        pose[:, 1] += center[1] + offset[1] * hand_size
        pose += rng.normal(0, 0.004, pose.shape)  # landmark jitter
        frames[i, 0] = 1.0
        frames[i, 1:] = pose.reshape(-1)
    return t, frames.astype(np.float32)


def synthesize_dataset(
    out_dir: str | Path,
    gestures: list[str],
    demos_per_gesture: int = 10,
    background_demos: int = 20,
    seed: int = 42,
    actions: list[str] | None = None,
    display_names: list[str] | None = None,
) -> None:
    """Write a complete dataset for arbitrary gesture names.

    Each gesture directory also gets the ``gesture.json`` the app would upload,
    so the synthetic dataset exercises the same name/action metadata path as a
    real one.
    """
    rng = np.random.default_rng(seed)
    out_dir = Path(out_dir)
    for name in gestures:
        validate_gesture_name(name)
    if len(set(gestures)) != len(gestures):
        raise ValueError(f"gesture names must be unique, got {gestures}")
    for gi, name in enumerate(sorted(gestures)):
        original = gestures.index(name)
        gdir = out_dir / name
        gdir.mkdir(parents=True, exist_ok=True)
        action = (
            actions[original]
            if actions and original < len(actions)
            else EXAMPLE_ACTIONS[gi % len(EXAMPLE_ACTIONS)]
        )
        display = (
            display_names[original]
            if display_names and original < len(display_names)
            else name.replace("_", " ")
        )
        save_gesture_meta(gdir, display_name=display, action=action)
        animation = motion_for(gi)
        for d in range(demos_per_gesture):
            t, x = synth_demo(animation, rng)
            save_recording(gdir / f"demo_{d:03d}.csv", t, x)
    bdir = out_dir / BACKGROUND_LABEL
    bdir.mkdir(parents=True, exist_ok=True)
    for d in range(background_demos):
        t, x = synth_demo(None, rng)
        save_recording(bdir / f"demo_{d:03d}.csv", t, x)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True)
    parser.add_argument(
        "--gestures",
        nargs="+",
        default=["gesture_one", "gesture_two", "gesture_three"],
        help="any names you like; each gets a motion primitive by position",
    )
    parser.add_argument(
        "--actions",
        nargs="+",
        help=f"action per gesture, in --gestures order (default cycles {EXAMPLE_ACTIONS[:3]}...)",
    )
    parser.add_argument("--demos", type=int, default=10)
    parser.add_argument("--background-demos", type=int, default=20)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args(argv)
    synthesize_dataset(
        args.out,
        args.gestures,
        args.demos,
        args.background_demos,
        args.seed,
        actions=args.actions,
    )
    print(
        f"wrote {len(args.gestures)} gestures x {args.demos} demos "
        f"+ {args.background_demos} background demos to {args.out}"
    )


if __name__ == "__main__":
    main()
