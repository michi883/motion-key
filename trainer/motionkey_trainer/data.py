"""Hand-landmark recording parsing, normalization, sequencing, and augmentation.

Recording format: CSV with header ``t,present,x0,y0,z0,...,x20,y20,z20``
(1 + 1 + 63 = 65 columns).

- ``t`` is seconds (float, monotonic) since the start of the recording.
- ``present`` is 1.0 when MediaPipe found a hand in that frame, else 0.0.
- ``x{i},y{i},z{i}`` are the 21 MediaPipe Hand Landmarker landmarks in
  *square-space* image coordinates: x and y are image-relative (0..1 across the
  frame) with x already multiplied by the frame aspect ratio so one unit means
  the same distance horizontally and vertically; z is MediaPipe's relative
  depth, in the same scale as x. Frames with ``present == 0`` carry zeros.

The 64 model channels are ``[present, x0, y0, z0, ..., x20, y20, z20]`` — the
CSV column order minus ``t`` — so file layout and tensor layout match.

Everything here is pure numpy so it is testable without TensorFlow. The
normalization in :func:`normalize_sequence` is mirrored exactly by
``android/.../inference/LandmarkNormalizer.kt``; change both together.
"""

from __future__ import annotations

import json
import re
from pathlib import Path

import numpy as np

FPS = 15
SEQUENCE_FRAMES = 24  # 1.6 s at 15 fps
STRIDE_FRAMES = 5  # ~333 ms
NUM_LANDMARKS = 21
NUM_COORDS = 3
NUM_CHANNELS = 1 + NUM_LANDMARKS * NUM_COORDS  # presence + 63 coords
PRESENT_CHANNEL = 0
WRIST = 0  # MediaPipe landmark 0
BACKGROUND_LABEL = "_background"
# What the user sees. ``_background`` is the wire name and stays internal; on the
# phone this class is presented as the ordinary movements that must *not* fire an
# action, because "no command" told users nothing about what to record.
BACKGROUND_DISPLAY_NAME = "Everyday movements"
FORMAT_VERSION = "landmarks_v2"

# Gesture names are chosen by the user, so the only rules are the ones that keep
# them usable as directory names and unambiguous against the system class.
GESTURE_NAME_RE = re.compile(r"^[a-z0-9][a-z0-9_]{0,39}$")
RESERVED_NAMES = frozenset(
    {
        BACKGROUND_LABEL,
        "background",
        "no_command",
        "nocommand",
        "none",
        "unmapped",
        "everyday_movements",
        "everydaymovements",
    }
)
GESTURE_META_FILE = "gesture.json"
UNMAPPED_ACTION = "UNMAPPED"
# Scope limit of this version, enforced by the app and the server. The trainer
# itself will happily train more classes.
MAX_CUSTOM_GESTURES = 3

# Minimum demos a class needs before training is allowed. These are the single
# source of truth: the server refuses to train below them and the app renders
# them as per-class readiness, so a user can never reach a model that was
# trained on a class with too little (or no) data.
#
# The no-command minimum is the load-bearing one. `build_label_map` pins
# ``_background`` at index 0 whether or not it has demos, so without this check
# a dataset with no no-command clips still trains — producing a model whose
# class 0 has zero examples and which therefore classifies an *empty* window as
# a real gesture with ~1.0 confidence. That is a guaranteed false-trigger storm.
MIN_DEMOS_PER_GESTURE = 4
MIN_NO_COMMAND_DEMOS = 3

# What the app asks the user for, as opposed to what training refuses to run
# without. Advisory: nothing is ever blocked on these. They live here so the
# readiness report the server returns quotes the same numbers the phone shows
# (mirrored in ``training/TrainingRequirements.kt``, pinned by both test suites).
RECOMMENDED_DEMOS_PER_GESTURE = 8
RECOMMENDED_NO_COMMAND_DEMOS = 6

CSV_HEADER = "t,present," + ",".join(
    f"{axis}{i}" for i in range(NUM_LANDMARKS) for axis in ("x", "y", "z")
)


def load_recording(path: str | Path) -> tuple[np.ndarray, np.ndarray]:
    """Load one demo CSV. Returns (timestamps [n], frames [n, 64])."""
    raw = np.loadtxt(path, delimiter=",", skiprows=1, dtype=np.float64, ndmin=2)
    if raw.shape[1] != NUM_CHANNELS + 1:
        raise ValueError(
            f"{path}: expected {NUM_CHANNELS + 1} columns ({CSV_HEADER}), got {raw.shape[1]}"
        )
    return raw[:, 0], raw[:, 1:].astype(np.float32)


def save_recording(path: str | Path, timestamps: np.ndarray, frames: np.ndarray) -> None:
    rows = np.column_stack([timestamps, frames])
    np.savetxt(path, rows, delimiter=",", header=CSV_HEADER, comments="", fmt="%.6f")


def resample(timestamps: np.ndarray, frames: np.ndarray, fps: int = FPS) -> np.ndarray:
    """Resample irregular frame timestamps onto a uniform grid.

    Coordinates are linearly interpolated; the presence channel is thresholded
    back to 0/1 and absent frames are re-zeroed, so interpolation never blends a
    detected hand with the zeros of a dropped frame.
    """
    if len(timestamps) < 2:
        raise ValueError("need at least 2 frames to resample")
    duration = timestamps[-1] - timestamps[0]
    n_out = max(int(round(duration * fps)) + 1, 2)
    grid = timestamps[0] + np.arange(n_out) / fps
    out = np.empty((n_out, frames.shape[1]), dtype=np.float32)
    for c in range(frames.shape[1]):
        out[:, c] = np.interp(grid, timestamps, frames[:, c])
    present = out[:, PRESENT_CHANNEL] >= 0.5
    out[:, PRESENT_CHANNEL] = present
    out[~present, PRESENT_CHANNEL + 1 :] = 0.0
    return out


def normalize_sequence(sequence: np.ndarray, eps: float = 1e-6) -> np.ndarray:
    """Make one sequence invariant to hand position, distance, and framing.

    Reference position and hand size are computed *over the whole sequence*
    (not per frame): the wrist of every present frame is translated by the mean
    wrist position and divided by the mean hand size. Per-frame normalization
    would delete the hand's motion — a swipe would flatten into a constant
    sequence — so the reference has to be constant across the window.

    Sequences with no detected hand pass through as zeros.
    """
    out = np.array(sequence, dtype=np.float32, copy=True)
    present = out[:, PRESENT_CHANNEL] >= 0.5
    if not present.any():
        out[:, PRESENT_CHANNEL + 1 :] = 0.0
        return out

    coords = out[present, PRESENT_CHANNEL + 1 :].reshape(-1, NUM_LANDMARKS, NUM_COORDS)
    wrists = coords[:, WRIST, :]  # [k, 3]
    reference = wrists.mean(axis=0)
    # Hand size = mean over frames of the farthest landmark from that frame's wrist.
    spans = np.linalg.norm(coords - wrists[:, None, :], axis=2).max(axis=1)
    scale = float(spans.mean())
    if scale < eps:
        scale = 1.0

    coords = (coords - reference) / scale
    out[present, PRESENT_CHANNEL + 1 :] = coords.reshape(len(coords), -1)
    out[~present, PRESENT_CHANNEL + 1 :] = 0.0
    return out


def normalize_sequences(sequences: np.ndarray) -> np.ndarray:
    """:func:`normalize_sequence` applied to a [k, frames, 64] batch."""
    return np.stack([normalize_sequence(s) for s in sequences]).astype(np.float32)


def make_sequences(
    frames: np.ndarray,
    length: int = SEQUENCE_FRAMES,
    stride: int = STRIDE_FRAMES,
    pad: bool = True,
) -> np.ndarray:
    """Slice [n, ch] frames into [k, length, ch] sliding sequences.

    Recordings shorter than one sequence are edge-padded to exactly one
    sequence when ``pad`` is True (short demos are common), otherwise dropped.
    """
    n = len(frames)
    if n < length:
        if not pad or n == 0:
            return np.empty((0, length, frames.shape[1]), dtype=np.float32)
        deficit = length - n
        frames = np.concatenate([frames, np.repeat(frames[-1:], deficit, axis=0)])
        n = length
    count = (n - length) // stride + 1
    out = np.empty((count, length, frames.shape[1]), dtype=np.float32)
    for i in range(count):
        out[i] = frames[i * stride : i * stride + length]
    return out


def compute_stats(sequences: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Per-channel mean/std over all sequences, for standardization."""
    flat = sequences.reshape(-1, sequences.shape[-1])
    mean = flat.mean(axis=0)
    std = flat.std(axis=0)
    std[std < 1e-6] = 1.0
    return mean.astype(np.float32), std.astype(np.float32)


def standardize(sequences: np.ndarray, mean: np.ndarray, std: np.ndarray) -> np.ndarray:
    return ((sequences - mean) / std).astype(np.float32)


def augment_sequences(
    sequences: np.ndarray,
    labels: np.ndarray,
    rng: np.random.Generator,
    factor: int = 4,
    jitter_sigma: float = 0.04,
    scale_range: float = 0.12,
    shift_sigma: float = 0.06,
    max_time_shift_frac: float = 0.15,
) -> tuple[np.ndarray, np.ndarray]:
    """Return originals plus ``factor`` perturbed copies of each *normalized* sequence.

    Perturbations are the ones a camera actually produces: landmark jitter,
    a global size change (hand nearer/further), a global position shift
    (residual framing error), and a time shift (gesture earlier/later in the
    window). The presence channel and the zeros of absent frames are never
    touched, and no mirroring is applied — mirroring would swap left/right
    gestures.
    """
    if factor <= 0:
        return sequences, labels
    n, length, channels = sequences.shape
    max_shift = int(length * max_time_shift_frac)
    coord_slice = slice(PRESENT_CHANNEL + 1, channels)
    copies = [sequences]
    for _ in range(factor):
        aug = sequences.copy()
        coords = aug[:, :, coord_slice]
        present = aug[:, :, PRESENT_CHANNEL : PRESENT_CHANNEL + 1] >= 0.5

        coords += rng.normal(0, jitter_sigma, coords.shape).astype(np.float32)
        coords *= rng.uniform(1 - scale_range, 1 + scale_range, (n, 1, 1)).astype(np.float32)
        offset = rng.normal(0, shift_sigma, (n, 1, 1, NUM_COORDS)).astype(np.float32)
        coords += np.tile(offset, (1, 1, NUM_LANDMARKS, 1)).reshape(n, 1, -1)
        coords *= present  # absent frames stay zero

        if max_shift > 0:
            shifts = rng.integers(-max_shift, max_shift + 1, n)
            aug = np.stack([np.roll(s, k, axis=0) for s, k in zip(aug, shifts, strict=True)])
        copies.append(aug.astype(np.float32))
    x = np.concatenate(copies)
    y = np.tile(labels, factor + 1)
    return x, y


def validate_gesture_name(name: str) -> str:
    """Check one user-chosen gesture name. Returns it, or raises ValueError.

    Nothing here knows what any gesture *means* — the only requirements are that
    the name works as a directory name and cannot be confused with the
    system-managed no-command class.
    """
    if name in RESERVED_NAMES:
        raise ValueError(f"{name!r} is reserved for the system no-command class; pick another name")
    if not GESTURE_NAME_RE.match(name):
        raise ValueError(
            f"{name!r} is not a usable gesture name: use 1-40 characters of "
            "a-z, 0-9 and _, starting with a letter or digit"
        )
    return name


def save_gesture_meta(
    gesture_dir: str | Path, display_name: str, action: str = UNMAPPED_ACTION
) -> None:
    """Write ``<gesture_dir>/gesture.json`` — the user's name for this gesture
    and the action it should trigger.

    Kept next to the demos rather than in a central registry so a gesture
    directory is self-describing: copy it somewhere else and its meaning travels
    with it.
    """
    gesture_dir = Path(gesture_dir)
    gesture_dir.mkdir(parents=True, exist_ok=True)
    (gesture_dir / GESTURE_META_FILE).write_text(
        json.dumps({"display_name": display_name, "action": action}, indent=2)
    )


def load_gesture_meta(gesture_dir: str | Path) -> dict:
    """Read one gesture's user-facing name + action, with sane fallbacks.

    A gesture directory without a ``gesture.json`` still trains; it just gets a
    display name derived from the directory and no action mapping.
    """
    gesture_dir = Path(gesture_dir)
    name = gesture_dir.name
    if name == BACKGROUND_LABEL:
        return {"name": name, "display_name": BACKGROUND_DISPLAY_NAME, "action": None}
    meta = {}
    path = gesture_dir / GESTURE_META_FILE
    if path.exists():
        meta = json.loads(path.read_text())
    display = str(meta.get("display_name") or "").strip() or name.replace("_", " ")
    action = str(meta.get("action") or "").strip() or UNMAPPED_ACTION
    return {"name": name, "display_name": display, "action": action}


def build_label_map(gesture_names: list[str]) -> dict[str, int]:
    """No-command class is always index 0; user gestures follow, sorted by name.

    Sorting by name (not by discovery order) makes class indices reproducible
    across training runs on the same dataset.
    """
    names = sorted(n for n in gesture_names if n != BACKGROUND_LABEL)
    for name in names:
        validate_gesture_name(name)
    return {BACKGROUND_LABEL: 0, **{n: i + 1 for i, n in enumerate(names)}}


def build_class_table(data_dir: str | Path, label_map: dict[str, int]) -> list[dict]:
    """Index-ordered class table: what the model's output neuron *i* means.

    This is the record that carries user-chosen names and their actions from
    training through to the phone, so nothing downstream has to guess.
    """
    data_dir = Path(data_dir)
    table = []
    for name, index in sorted(label_map.items(), key=lambda kv: kv[1]):
        meta = load_gesture_meta(data_dir / name)
        table.append(
            {
                "index": index,
                "name": name,
                "display_name": meta["display_name"],
                "action": meta["action"],
            }
        )
    return table


def count_demos(data_dir: str | Path) -> dict[str, int]:
    """How many demo recordings each class directory actually holds.

    Counts files, not directories: an empty directory left behind by a rename
    is not a class, and must never become one.
    """
    data_dir = Path(data_dir)
    if not data_dir.is_dir():
        return {}
    return {d.name: len(list(d.glob("*.csv"))) for d in sorted(data_dir.iterdir()) if d.is_dir()}


def required_demos(name: str) -> int:
    """The minimum this class needs before training may run."""
    return MIN_NO_COMMAND_DEMOS if name == BACKGROUND_LABEL else MIN_DEMOS_PER_GESTURE


def recommended_demos(name: str) -> int:
    """How many demos this class *should* have. Advisory: never blocks training."""
    if name == BACKGROUND_LABEL:
        return RECOMMENDED_NO_COMMAND_DEMOS
    return RECOMMENDED_DEMOS_PER_GESTURE


def dataset_readiness(data_dir: str | Path) -> dict:
    """Per-class readiness report — the contract the server and app both render.

    Structured rather than a bare bool so the UI can say exactly *which* class
    is short and by how much, which is the only useful thing to tell a user
    standing in front of a tripod.
    """
    counts = count_demos(data_dir)
    classes = []
    for name in sorted(counts, key=lambda n: (n != BACKGROUND_LABEL, n)):
        meta = load_gesture_meta(Path(data_dir) / name)
        required = required_demos(name)
        recommended = recommended_demos(name)
        classes.append(
            {
                "name": name,
                "display_name": meta["display_name"],
                "action": meta["action"],
                "demos": counts[name],
                "required": required,
                "recommended": recommended,
                "ready": counts[name] >= required,
                "is_no_command": name == BACKGROUND_LABEL,
            }
        )

    problems = []
    gestures = [c for c in classes if not c["is_no_command"]]
    if not gestures:
        problems.append("no gestures yet — create one and record demos for it")
    if BACKGROUND_LABEL not in counts:
        problems.append(
            f"no {BACKGROUND_DISPLAY_NAME!r} clips at all — record at least "
            f"{MIN_NO_COMMAND_DEMOS}, or the model will fire on an empty frame"
        )
    if len(gestures) > MAX_CUSTOM_GESTURES:
        problems.append(
            f"{len(gestures)} gestures, but this version supports {MAX_CUSTOM_GESTURES}"
        )
    for c in classes:
        if not c["ready"]:
            problems.append(f"{c['display_name']!r}: {c['demos']} of {c['required']} demos")
        if not c["is_no_command"] and c["action"] in (None, "", UNMAPPED_ACTION):
            problems.append(f"{c['display_name']!r} has no action assigned")

    return {
        "ready": not problems,
        "classes": classes,
        "problems": problems,
        "min_demos_per_gesture": MIN_DEMOS_PER_GESTURE,
        "min_no_command_demos": MIN_NO_COMMAND_DEMOS,
        "recommended_demos_per_gesture": RECOMMENDED_DEMOS_PER_GESTURE,
        "recommended_no_command_demos": RECOMMENDED_NO_COMMAND_DEMOS,
        "max_custom_gestures": MAX_CUSTOM_GESTURES,
    }


def require_ready_dataset(data_dir: str | Path) -> dict:
    """Raise :class:`ValueError` unless every class meets its minimum.

    Training is the last place this can be caught before a user ends up with a
    model that cannot work, so it is checked here as well as in the app and the
    server — the trainer outlives any particular client.
    """
    report = dataset_readiness(data_dir)
    if not report["ready"]:
        raise ValueError(
            "dataset is not ready for training:\n  - " + "\n  - ".join(report["problems"])
        )
    return report


def load_dataset(
    data_dir: str | Path,
    length: int = SEQUENCE_FRAMES,
    stride: int = STRIDE_FRAMES,
    fps: int = FPS,
) -> tuple[np.ndarray, np.ndarray, dict[str, int]]:
    """Load ``<data_dir>/<gesture>/*.csv`` into (sequences, labels, label_map).

    Each recording is resampled to a uniform ``fps`` grid, cut into sequences,
    then normalized *per sequence* — exactly what the device does per inference
    window.

    Only directories that actually contain recordings become classes. An empty
    directory would otherwise claim an output index it has no examples for, and
    the model would learn to never predict it.
    """
    data_dir = Path(data_dir)
    gesture_dirs = sorted(p for p in data_dir.iterdir() if p.is_dir() and any(p.glob("*.csv")))
    if not gesture_dirs:
        raise FileNotFoundError(f"no gesture directories with recordings under {data_dir}")
    label_map = build_label_map([p.name for p in gesture_dirs])
    xs, ys = [], []
    for gdir in gesture_dirs:
        idx = label_map[gdir.name]
        for csv in sorted(gdir.glob("*.csv")):
            t, frames = load_recording(csv)
            uniform = resample(t, frames, fps)
            seqs = normalize_sequences(make_sequences(uniform, length, stride))
            xs.append(seqs)
            ys.append(np.full(len(seqs), idx, dtype=np.int64))
    x = np.concatenate(xs)
    y = np.concatenate(ys)
    return x, y, label_map


def split_holdout(
    x: np.ndarray, y: np.ndarray, frac: float, rng: np.random.Generator
) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """Stratified train/holdout split; every class keeps at least one holdout sequence."""
    train_idx, hold_idx = [], []
    for cls in np.unique(y):
        idx = np.flatnonzero(y == cls)
        rng.shuffle(idx)
        k = max(1, int(round(len(idx) * frac)))
        hold_idx.append(idx[:k])
        train_idx.append(idx[k:])
    tr = np.concatenate(train_idx)
    ho = np.concatenate(hold_idx)
    rng.shuffle(tr)
    return x[tr], y[tr], x[ho], y[ho]


def save_metadata(
    path: str | Path,
    classes: list[dict],
    mean: np.ndarray,
    std: np.ndarray,
    length: int,
    stride: int,
    fps: int,
) -> None:
    """Write labels.json — everything the phone needs to preprocess identically
    *and* to know what each output class means.

    ``classes`` is the index-ordered table from :func:`build_class_table`: the
    user's own name for each gesture and the action it triggers travel with the
    model, so the app never has to hardcode a gesture vocabulary.
    """
    classes = sorted(classes, key=lambda c: c["index"])
    expected = list(range(len(classes)))
    if [c["index"] for c in classes] != expected:
        raise ValueError(f"class indices must be {expected}, got {[c['index'] for c in classes]}")
    meta = {
        "format": FORMAT_VERSION,
        "classes": classes,
        "fps": fps,
        "sequence_frames": length,
        "stride_frames": stride,
        "num_landmarks": NUM_LANDMARKS,
        "channels": NUM_CHANNELS,
        "mean": [float(v) for v in mean],
        "std": [float(v) for v in std],
    }
    Path(path).write_text(json.dumps(meta, indent=2))
