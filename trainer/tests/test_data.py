import numpy as np
import pytest

from motionkey_trainer import data as D


def make_frame(wrist=(0.5, 0.5, 0.0), size=0.2, present=True, spread=1.0):
    """One synthetic landmark frame: a fan of landmarks around ``wrist``."""
    frame = np.zeros(D.NUM_CHANNELS, dtype=np.float32)
    if not present:
        return frame
    frame[D.PRESENT_CHANNEL] = 1.0
    coords = np.zeros((D.NUM_LANDMARKS, 3), dtype=np.float32)
    for i in range(1, D.NUM_LANDMARKS):
        angle = 2 * np.pi * i / (D.NUM_LANDMARKS - 1)
        radius = size * (0.4 + 0.6 * (i / D.NUM_LANDMARKS)) * spread
        # z scales with the hand like every other coordinate, as MediaPipe's does.
        coords[i] = (radius * np.cos(angle), radius * np.sin(angle), 0.2 * radius)
    coords += np.array(wrist, dtype=np.float32)
    frame[1:] = coords.reshape(-1)
    return frame


def make_sequence(length=D.SEQUENCE_FRAMES, **kwargs):
    return np.stack([make_frame(**kwargs) for _ in range(length)])


def test_csv_header_matches_channel_count():
    assert len(D.CSV_HEADER.split(",")) == D.NUM_CHANNELS + 1
    assert D.CSV_HEADER.startswith("t,present,x0,y0,z0,")
    assert D.CSV_HEADER.endswith(",x20,y20,z20")


def test_make_sequences_count_and_shape():
    x = np.zeros((60, D.NUM_CHANNELS), dtype=np.float32)
    s = D.make_sequences(x, length=24, stride=5)
    assert s.shape == ((60 - 24) // 5 + 1, 24, D.NUM_CHANNELS)


def test_make_sequences_pads_short_recordings():
    x = np.arange(10 * D.NUM_CHANNELS, dtype=np.float32).reshape(10, D.NUM_CHANNELS)
    s = D.make_sequences(x, length=24, stride=5, pad=True)
    assert s.shape == (1, 24, D.NUM_CHANNELS)
    assert np.all(s[0, 9:] == s[0, 9])  # edge padding repeats the last frame

    empty = D.make_sequences(x, length=24, stride=5, pad=False)
    assert empty.shape == (0, 24, D.NUM_CHANNELS)


def test_normalize_is_invariant_to_position_and_scale():
    """The same gesture filmed nearer/further and off-centre must normalize alike."""
    near = np.stack([make_frame(wrist=(0.5, 0.5, 0.0), size=0.30) for _ in range(12)])
    far = np.stack([make_frame(wrist=(0.2, 0.8, 0.1), size=0.09) for _ in range(12)])
    a = D.normalize_sequence(near)
    b = D.normalize_sequence(far)
    assert np.allclose(a[:, 1:], b[:, 1:], atol=1e-4)


def test_normalize_puts_reference_wrist_at_origin_and_unit_scale():
    seq = make_sequence(size=0.25)
    out = D.normalize_sequence(seq)
    wrist = out[:, 1 + 3 * D.WRIST : 1 + 3 * D.WRIST + 3]
    assert np.allclose(wrist, 0.0, atol=1e-5)  # static hand: wrist == reference
    coords = out[:, 1:].reshape(len(out), D.NUM_LANDMARKS, 3)
    span = np.linalg.norm(coords - coords[:, D.WRIST : D.WRIST + 1, :], axis=2).max()
    assert 0.9 < span < 1.1  # scaled by mean hand size


def test_normalize_preserves_motion_within_the_sequence():
    """Position invariance must not erase the hand's motion — a swipe stays a swipe."""
    xs = np.linspace(0.2, 0.8, 12)
    seq = np.stack([make_frame(wrist=(x, 0.5, 0.0), size=0.2) for x in xs])
    out = D.normalize_sequence(seq)
    wrist_x = out[:, 1 + 3 * D.WRIST]
    assert np.all(np.diff(wrist_x) > 0)  # monotonic travel survives
    assert wrist_x[0] < 0 < wrist_x[-1]  # centred on the sequence mean
    assert np.ptp(wrist_x) > 1.0  # and it is a large motion in hand-size units


def test_normalize_handles_absent_frames():
    seq = make_sequence(length=6)
    seq[2] = make_frame(present=False)
    out = D.normalize_sequence(seq)
    assert out[2, D.PRESENT_CHANNEL] == 0.0
    assert np.all(out[2, 1:] == 0.0)
    assert np.any(out[0, 1:] != 0.0)

    all_absent = np.zeros((4, D.NUM_CHANNELS), dtype=np.float32)
    assert np.all(D.normalize_sequence(all_absent) == 0.0)


def test_normalization_pins_shared_fixture():
    """Shared numeric fixture, mirrored by Kotlin's
    ``LandmarkNormalizerTest.pins the shared cross-language fixture``.

    Landmark l sits at x = 0.1*l + offset, y = 0.2, so hand size is exactly 2.0
    and the mean wrist over the two frames is x = 0.2. Both implementations must
    produce these numbers or the device feeds the model something it never saw
    in training.
    """
    seq = np.zeros((2, D.NUM_CHANNELS), dtype=np.float32)
    for f, offset in enumerate([0.0, 0.4]):
        seq[f, D.PRESENT_CHANNEL] = 1.0
        for lm in range(D.NUM_LANDMARKS):
            c = 1 + lm * 3
            seq[f, c] = 0.1 * lm + offset
            seq[f, c + 1] = 0.2
    out = D.normalize_sequence(seq)

    wrist_x = out[:, 1 + 3 * D.WRIST]
    assert np.isclose(wrist_x[0], -0.1, atol=1e-6)
    assert np.isclose(wrist_x[1], 0.1, atol=1e-6)
    assert np.isclose(out[0, 1 + 3 * 20], 0.9, atol=1e-6)
    assert np.isclose(out[0, 1 + 3 * 20 + 1], 0.0, atol=1e-6)
    assert np.isclose(out[1, 1 + 3 * 20], 1.1, atol=1e-6)


def test_normalize_does_not_mutate_input():
    seq = make_sequence(length=4)
    before = seq.copy()
    D.normalize_sequence(seq)
    assert np.array_equal(seq, before)


def test_resample_uniform_grid_and_presence_gating():
    t = np.array([0.0, 0.05, 0.20, 0.28, 0.40])
    frames = np.stack([make_frame(wrist=(0.3 + 0.1 * i, 0.5, 0.0)) for i in range(5)])
    frames[3] = make_frame(present=False)
    out = D.resample(t, frames, fps=15)
    assert out.shape[1] == D.NUM_CHANNELS
    assert abs(len(out) - int(0.40 * 15) - 1) <= 1
    assert set(np.unique(out[:, D.PRESENT_CHANNEL])) <= {0.0, 1.0}
    absent = out[:, D.PRESENT_CHANNEL] < 0.5
    assert np.all(out[absent, 1:] == 0.0)  # no blending detected hands with dropped frames


@pytest.mark.xfail(
    strict=True,
    reason=(
        "KNOWN DEFECT: resample blends a present frame's coordinates with the "
        "zero row of a dropped frame whenever the grid point lands nearer the "
        "present side. The presence channel rounds back to 1, so the frame is "
        "kept and trained on, with the hand teleported partway to the image "
        "origin. resample's own docstring claims this cannot happen, and "
        "test_resample_uniform_grid_and_presence_gating only checks the frames "
        "marked *absent* — which is why it was never caught. The device never "
        "does this: SequenceBuffer holds the last frame rather than "
        "interpolating, so this is pure train/serve skew, and it corrupts the "
        "wrist, which is the normalization reference for the whole window. "
        "Remove this marker when resample stops interpolating across a "
        "presence boundary."
    ),
)
def test_resample_never_blends_a_detected_hand_with_a_dropped_frame():
    # One present frame, one dropped, one present — the commonest MediaPipe
    # pattern there is.
    t = np.array([0.0, 1 / 15, 2 / 15])
    frames = np.stack(
        [
            make_frame(wrist=(0.6, 0.6, 0.0)),
            make_frame(present=False),
            make_frame(wrist=(0.6, 0.6, 0.0)),
        ]
    )
    # A 30 fps grid puts a sample exactly halfway across each presence boundary.
    out = D.resample(t, frames, fps=30)
    present = out[:, D.PRESENT_CHANNEL] >= 0.5
    observed = {tuple(np.round(row[1:], 6)) for row in frames if row[D.PRESENT_CHANNEL] >= 0.5}
    for row in out[present]:
        assert tuple(np.round(row[1:], 6)) in observed, (
            f"resampled frame {row[1:4]} was never observed: it is a real hand "
            "averaged with the zeros of a dropped frame"
        )


def test_label_map_background_is_zero_and_sorted():
    m = D.build_label_map(["zzz_last", "aaa_first", D.BACKGROUND_LABEL, "mmm_middle"])
    assert m[D.BACKGROUND_LABEL] == 0
    assert m == {D.BACKGROUND_LABEL: 0, "aaa_first": 1, "mmm_middle": 2, "zzz_last": 3}


def test_label_map_accepts_any_user_invented_name():
    names = ["banana_twist", "q", "gesture7", "my_secret_sign_2"]
    m = D.build_label_map([*names, D.BACKGROUND_LABEL])
    assert set(m) == {*names, D.BACKGROUND_LABEL}
    assert sorted(m.values()) == list(range(len(names) + 1))


@pytest.mark.parametrize(
    "name",
    ["_background", "background", "no_command", "nocommand", "none", "unmapped"],
)
def test_reserved_names_are_rejected(name):
    with pytest.raises(ValueError, match="reserved"):
        D.validate_gesture_name(name)


@pytest.mark.parametrize(
    "name",
    ["", "Wave Hello", "wave hello", "wave-hello", "_leading", "9" * 41, "ünïcode"],
)
def test_unusable_names_are_rejected(name):
    with pytest.raises(ValueError, match="not a usable gesture name"):
        D.validate_gesture_name(name)


@pytest.mark.parametrize("name", ["a", "wave_hello", "gesture7", "q2", "x" * 40])
def test_usable_names_are_accepted(name):
    assert D.validate_gesture_name(name) == name


def test_build_label_map_rejects_a_reserved_gesture_directory():
    with pytest.raises(ValueError, match="reserved"):
        D.build_label_map([D.BACKGROUND_LABEL, "nocommand"])


def test_gesture_meta_roundtrip(tmp_path):
    gdir = tmp_path / "banana_twist"
    D.save_gesture_meta(gdir, display_name="Banana twist 🍌", action="TOGGLE_RECORDING")
    meta = D.load_gesture_meta(gdir)
    assert meta == {
        "name": "banana_twist",
        "display_name": "Banana twist 🍌",
        "action": "TOGGLE_RECORDING",
    }


def test_gesture_meta_defaults_when_missing(tmp_path):
    gdir = tmp_path / "my_sign"
    gdir.mkdir()
    meta = D.load_gesture_meta(gdir)
    assert meta["display_name"] == "my sign"  # derived, so a bare directory still trains
    assert meta["action"] == D.UNMAPPED_ACTION


def test_gesture_meta_for_the_no_command_class(tmp_path):
    gdir = tmp_path / D.BACKGROUND_LABEL
    gdir.mkdir()
    meta = D.load_gesture_meta(gdir)
    assert meta["display_name"] == D.BACKGROUND_DISPLAY_NAME
    assert meta["action"] is None  # system-managed: it triggers nothing


def test_class_table_binds_indices_to_names_and_actions(tmp_path):
    for name, action in [("zebra_sign", "TAKE_PHOTO"), ("alpha_sign", "TELEPROMPTER_NEXT")]:
        D.save_gesture_meta(tmp_path / name, display_name=name.replace("_", " "), action=action)
    (tmp_path / D.BACKGROUND_LABEL).mkdir()
    label_map = D.build_label_map([p.name for p in tmp_path.iterdir()])
    table = D.build_class_table(tmp_path, label_map)

    assert [c["index"] for c in table] == [0, 1, 2]
    assert [c["name"] for c in table] == [D.BACKGROUND_LABEL, "alpha_sign", "zebra_sign"]
    assert [c["action"] for c in table] == [None, "TELEPROMPTER_NEXT", "TAKE_PHOTO"]
    assert [c["display_name"] for c in table] == [
        D.BACKGROUND_DISPLAY_NAME,
        "alpha sign",
        "zebra sign",
    ]


def test_action_ids_are_opaque_to_the_trainer(tmp_path):
    """A new action on the phone must need no change here.

    Action ids travel phone -> upload -> labels.json -> phone, and only
    ``CreatorAction`` interprets them. If the trainer ever validated them against
    a list, shipping a new action would mean shipping a new trainer — and a
    mismatch would strand a gesture bound to something the pipeline dropped.
    """
    ids = ["TAKE_PHOTO", "TOGGLE_RECORDING", "SOMETHING_THIS_BUILD_HAS_NEVER_HEARD_OF"]
    for i, action in enumerate(ids):
        D.save_gesture_meta(tmp_path / f"gesture_{i}", display_name=f"Gesture {i}", action=action)
    (tmp_path / D.BACKGROUND_LABEL).mkdir()

    label_map = D.build_label_map([p.name for p in tmp_path.iterdir()])
    table = D.build_class_table(tmp_path, label_map)

    assert [c["action"] for c in table] == [None] + ids
    # And the no-command class is still bound to nothing, whatever else is here.
    assert table[0]["name"] == D.BACKGROUND_LABEL
    assert table[0]["action"] is None


def test_standardize_roundtrip():
    rng = np.random.default_rng(1)
    x = rng.normal(3.0, 2.0, (40, D.SEQUENCE_FRAMES, D.NUM_CHANNELS)).astype(np.float32)
    mean, std = D.compute_stats(x)
    z = D.standardize(x, mean, std)
    flat = z.reshape(-1, D.NUM_CHANNELS)
    assert np.allclose(flat.mean(axis=0), 0, atol=1e-3)
    assert np.allclose(flat.std(axis=0), 1, atol=1e-3)


def test_compute_stats_survives_constant_channels():
    x = np.ones((5, 4, D.NUM_CHANNELS), dtype=np.float32)
    mean, std = D.compute_stats(x)
    assert np.all(std == 1.0)  # e.g. presence when a hand is always visible
    assert np.all(np.isfinite(D.standardize(x, mean, std)))


def test_recording_roundtrip(tmp_path):
    t = np.arange(20) / D.FPS
    frames = np.stack([make_frame(wrist=(0.4, 0.5 + 0.01 * i, 0.0)) for i in range(20)])
    path = tmp_path / "demo.csv"
    D.save_recording(path, t, frames)
    assert path.read_text().splitlines()[0] == D.CSV_HEADER
    t2, frames2 = D.load_recording(path)
    assert np.allclose(t, t2, atol=1e-5)
    assert np.allclose(frames, frames2, atol=1e-5)


def test_load_recording_rejects_bad_columns(tmp_path):
    path = tmp_path / "bad.csv"
    path.write_text("t,ax,ay\n0.0,1.0,2.0\n")  # e.g. a leftover IMU recording
    with pytest.raises(ValueError, match="expected 65 columns"):
        D.load_recording(path)


def test_augment_sequences_shapes_and_labels():
    rng = np.random.default_rng(3)
    x = D.normalize_sequences(np.stack([make_sequence(length=24) for _ in range(10)]))
    y = np.arange(10) % 3
    xa, ya = D.augment_sequences(x, y, rng, factor=4)
    assert xa.shape == (50, 24, D.NUM_CHANNELS)
    assert np.array_equal(ya, np.tile(y, 5))
    assert np.array_equal(xa[:10], x)  # originals preserved


def test_augment_leaves_presence_and_absent_frames_alone():
    rng = np.random.default_rng(5)
    seq = make_sequence(length=24)
    seq[3] = make_frame(present=False)
    x = D.normalize_sequences(seq[None])
    xa, _ = D.augment_sequences(
        x, np.zeros(1, dtype=np.int64), rng, factor=3, max_time_shift_frac=0.0
    )
    assert set(np.unique(xa[:, :, D.PRESENT_CHANNEL])) <= {0.0, 1.0}
    for aug in xa:
        assert aug[3, D.PRESENT_CHANNEL] == 0.0
        assert np.all(aug[3, 1:] == 0.0)
    assert not np.allclose(xa[1, 0, 1:], x[0, 0, 1:])  # present frames did change


def test_split_holdout_stratified():
    rng = np.random.default_rng(4)
    x = np.zeros((30, D.SEQUENCE_FRAMES, D.NUM_CHANNELS), dtype=np.float32)
    y = np.repeat([0, 1, 2], 10)
    x_tr, y_tr, x_ho, y_ho = D.split_holdout(x, y, 0.25, rng)
    assert len(x_tr) + len(x_ho) == 30
    for cls in (0, 1, 2):
        assert np.sum(y_ho == cls) >= 1
        assert np.sum(y_tr == cls) >= 1


@pytest.mark.xfail(
    strict=True,
    reason=(
        "KNOWN DEFECT: split_holdout splits *windows*, not recordings. Windows "
        "are 24 frames at stride 5, so consecutive windows from one recording "
        "share up to 19 of their 24 frames. Every held-out window therefore has "
        "a near-duplicate sibling in the training set — measured on a real "
        "dataset: 100% of holdout windows come from a recording that is also in "
        "training, sharing 77% of their frames on average. train_report.json's "
        "holdout_accuracy is consequently close to a training accuracy and reads "
        "~1.0 whatever the model has learned, which is why the committed "
        "benchmarks show 1.0000 and the app misses in the room. Remove this "
        "marker when the split groups by recording."
    ),
)
def test_holdout_shares_no_recording_with_the_training_set():
    """A holdout that shares recordings with training cannot measure generalization."""
    rng = np.random.default_rng(0)
    # Six recordings per class, three windows each — the shape the app's
    # recommended counts actually produce.
    recording_of = np.repeat(np.arange(12), 3)
    y = np.repeat([0, 1], 18)
    x = rng.normal(size=(36, D.SEQUENCE_FRAMES, D.NUM_CHANNELS)).astype(np.float32)

    # split_holdout returns arrays, not indices, so identify rows by content.
    x_tr, _, x_ho, _ = D.split_holdout(x, y, 0.25, np.random.default_rng(1))
    index_of = {x[i].tobytes(): i for i in range(len(x))}
    train_recordings = {recording_of[index_of[r.tobytes()]] for r in x_tr}
    holdout_recordings = {recording_of[index_of[r.tobytes()]] for r in x_ho}
    assert not (train_recordings & holdout_recordings), (
        f"{len(train_recordings & holdout_recordings)} recordings appear in both "
        "halves of the split"
    )


def test_save_metadata_contract(tmp_path):
    import json

    classes = [
        {
            "index": 0,
            "name": D.BACKGROUND_LABEL,
            "display_name": D.BACKGROUND_DISPLAY_NAME,
            "action": None,
        },
        {"index": 1, "name": "q", "display_name": "Q", "action": "TELEPROMPTER_NEXT"},
        {
            "index": 2,
            "name": "banana_twist",
            "display_name": "Banana twist 🍌",
            "action": "TOGGLE_RECORDING",
        },
    ]
    mean = np.zeros(D.NUM_CHANNELS, dtype=np.float32)
    std = np.ones(D.NUM_CHANNELS, dtype=np.float32)
    path = tmp_path / "labels.json"
    D.save_metadata(path, classes, mean, std, 24, 5, 15)
    meta = json.loads(path.read_text())
    # Every key ModelMetadata.parse on the Android side reads.
    assert meta["format"] == D.FORMAT_VERSION
    assert meta["classes"] == classes
    assert meta["sequence_frames"] == 24
    assert meta["stride_frames"] == 5
    assert meta["fps"] == 15
    assert meta["channels"] == D.NUM_CHANNELS
    assert len(meta["mean"]) == len(meta["std"]) == D.NUM_CHANNELS


def test_save_metadata_rejects_a_class_table_that_would_mislabel_outputs(tmp_path):
    classes = [
        {"index": 0, "name": D.BACKGROUND_LABEL, "display_name": "No command", "action": None},
        {"index": 2, "name": "gap", "display_name": "Gap", "action": "TAKE_PHOTO"},
    ]
    mean = np.zeros(D.NUM_CHANNELS, dtype=np.float32)
    with pytest.raises(ValueError, match="class indices"):
        D.save_metadata(tmp_path / "labels.json", classes, mean, mean + 1, 24, 5, 15)


# --------------------------------------------------------------------------- #
# Training readiness
#
# The regression these pin: a dataset with no `_background` demos used to train
# happily, because build_label_map pins the no-command class at index 0 whether
# or not it has data. The resulting model had zero examples for class 0 and
# classified an empty frame as a real gesture at ~1.0 confidence.
# --------------------------------------------------------------------------- #


def write_demos(root, gesture, count, action="TAKE_PHOTO"):
    """`count` minimal but valid recordings for `gesture`."""
    gdir = root / gesture
    gdir.mkdir(parents=True, exist_ok=True)
    if gesture != D.BACKGROUND_LABEL:
        D.save_gesture_meta(gdir, display_name=gesture.replace("_", " "), action=action)
    frames = np.stack([make_frame(wrist=(0.5, 0.5 + 0.01 * i, 0.0)) for i in range(4)])
    for d in range(count):
        D.save_recording(gdir / f"demo_{d:03d}.csv", np.arange(4) / D.FPS, frames)
    return gdir


def test_readiness_reports_every_class_against_its_minimum(tmp_path):
    write_demos(tmp_path, "quokka_flick", D.MIN_DEMOS_PER_GESTURE)
    write_demos(tmp_path, D.BACKGROUND_LABEL, D.MIN_NO_COMMAND_DEMOS)
    report = D.dataset_readiness(tmp_path)

    assert report["ready"] is True
    assert report["problems"] == []
    # The no-command class sorts first so the UI can pin it at the top.
    assert [c["name"] for c in report["classes"]] == [D.BACKGROUND_LABEL, "quokka_flick"]
    assert report["classes"][0]["required"] == D.MIN_NO_COMMAND_DEMOS
    assert report["classes"][1]["required"] == D.MIN_DEMOS_PER_GESTURE
    assert all(c["ready"] for c in report["classes"])


def test_readiness_also_reports_the_recommended_counts(tmp_path):
    """Advisory counts, mirrored in ``training/TrainingRequirements.kt``.

    The app shows "5 recorded · 4 minimum · 8 recommended" per class, and both
    sides must quote the same numbers — so they live here next to the minimums
    rather than only on the phone.
    """
    write_demos(tmp_path, "quokka_flick", D.MIN_DEMOS_PER_GESTURE)
    write_demos(tmp_path, D.BACKGROUND_LABEL, D.MIN_NO_COMMAND_DEMOS)
    report = D.dataset_readiness(tmp_path)

    assert D.RECOMMENDED_DEMOS_PER_GESTURE == 8
    assert D.RECOMMENDED_NO_COMMAND_DEMOS == 6
    assert report["classes"][0]["recommended"] == D.RECOMMENDED_NO_COMMAND_DEMOS
    assert report["classes"][1]["recommended"] == D.RECOMMENDED_DEMOS_PER_GESTURE
    assert report["recommended_demos_per_gesture"] == D.RECOMMENDED_DEMOS_PER_GESTURE
    assert report["recommended_no_command_demos"] == D.RECOMMENDED_NO_COMMAND_DEMOS
    # A recommendation is never a gate: this dataset is at the minimum and ready.
    assert report["ready"] is True
    assert D.recommended_demos(D.BACKGROUND_LABEL) == D.RECOMMENDED_NO_COMMAND_DEMOS
    assert D.recommended_demos("anything_else") == D.RECOMMENDED_DEMOS_PER_GESTURE
    assert D.recommended_demos("anything_else") > D.required_demos("anything_else")


def test_the_background_class_is_presented_as_everyday_movements():
    """The wire name stays internal; the display name is what the user reads.

    "No command" described the model's output rather than the user's task, and
    users could not tell what to record for it.
    """
    assert D.BACKGROUND_LABEL == "_background"
    assert D.BACKGROUND_DISPLAY_NAME == "Everyday movements"
    # And a user cannot create a gesture that collides with it.
    for name in ("everyday_movements", "everydaymovements", "_background", "no_command"):
        assert name in D.RESERVED_NAMES
        with pytest.raises(ValueError):
            D.validate_gesture_name(name)


def test_a_dataset_with_no_no_command_clips_is_not_ready(tmp_path):
    write_demos(tmp_path, "quokka_flick", 10)
    report = D.dataset_readiness(tmp_path)

    assert report["ready"] is False
    assert any(D.BACKGROUND_DISPLAY_NAME in p for p in report["problems"])
    with pytest.raises(ValueError, match="not ready"):
        D.require_ready_dataset(tmp_path)


def test_readiness_names_the_short_class_and_the_shortfall(tmp_path):
    write_demos(tmp_path, "quokka_flick", 1)
    write_demos(tmp_path, D.BACKGROUND_LABEL, D.MIN_NO_COMMAND_DEMOS)
    report = D.dataset_readiness(tmp_path)

    assert report["ready"] is False
    assert f"1 of {D.MIN_DEMOS_PER_GESTURE} demos" in " ".join(report["problems"])
    assert report["classes"][1]["demos"] == 1
    assert report["classes"][1]["ready"] is False


def test_a_gesture_with_no_action_assigned_is_not_ready(tmp_path):
    write_demos(tmp_path, "quokka_flick", D.MIN_DEMOS_PER_GESTURE, action=D.UNMAPPED_ACTION)
    write_demos(tmp_path, D.BACKGROUND_LABEL, D.MIN_NO_COMMAND_DEMOS)
    report = D.dataset_readiness(tmp_path)

    assert report["ready"] is False
    assert any("no action assigned" in p for p in report["problems"])


def test_an_empty_directory_is_never_a_class(tmp_path):
    write_demos(tmp_path, "quokka_flick", D.MIN_DEMOS_PER_GESTURE)
    write_demos(tmp_path, D.BACKGROUND_LABEL, D.MIN_NO_COMMAND_DEMOS)
    (tmp_path / "renamed_away").mkdir()  # leftover of a rename: no recordings

    assert D.count_demos(tmp_path)["renamed_away"] == 0
    _, _, label_map = D.load_dataset(tmp_path)
    assert "renamed_away" not in label_map
    assert label_map == {D.BACKGROUND_LABEL: 0, "quokka_flick": 1}


def test_load_dataset_needs_at_least_one_directory_with_recordings(tmp_path):
    (tmp_path / "empty_one").mkdir()
    with pytest.raises(FileNotFoundError, match="with recordings"):
        D.load_dataset(tmp_path)
