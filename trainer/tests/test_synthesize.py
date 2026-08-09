import numpy as np
import pytest

from motionkey_trainer import data as D
from motionkey_trainer.synthesize import (
    EXAMPLE_ACTIONS,
    MOTION_PRIMITIVES,
    hand_pose,
    motion_for,
    synth_demo,
    synthesize_dataset,
)


def test_hand_pose_is_a_21_landmark_skeleton():
    pose = hand_pose(np.zeros(5), spread=1.0, rotation_deg=0.0)
    assert pose.shape == (D.NUM_LANDMARKS, 3)
    assert np.allclose(pose[D.WRIST], 0.0)  # wrist at the origin
    fingertips = pose[[4, 8, 12, 16, 20]]
    assert np.all(fingertips[:, 1] > 0)  # extended fingers point away from the wrist


def test_curl_pulls_fingertips_toward_the_wrist():
    extended = hand_pose(np.zeros(5), 1.0, 0.0)
    folded = hand_pose(np.ones(5), 0.0, 0.0)
    reach = lambda p: np.linalg.norm(p[[8, 12, 16, 20]], axis=1).mean()  # noqa: E731
    assert reach(folded) < 0.7 * reach(extended)


def test_synth_demo_shapes_and_channels():
    rng = np.random.default_rng(0)
    t, frames = synth_demo(MOTION_PRIMITIVES[0], rng)
    assert frames.shape[1] == D.NUM_CHANNELS
    assert np.all(np.diff(t) > 0)
    assert set(np.unique(frames[:, D.PRESENT_CHANNEL])) <= {0.0, 1.0}
    present = frames[:, D.PRESENT_CHANNEL] > 0.5
    assert present.mean() > 0.8  # a gesture demo is mostly hand-present
    coords = frames[present, 1:]
    assert np.all((coords[:, ::3] > -0.5) & (coords[:, ::3] < 1.5))  # plausible image space


def test_background_demos_are_mostly_handless():
    rng = np.random.default_rng(1)
    presence = [synth_demo(None, rng)[1][:, D.PRESENT_CHANNEL].mean() for _ in range(10)]
    assert np.mean(presence) < 0.5


def test_motion_primitives_are_assigned_by_position_not_by_name():
    # Names carry no meaning here: position picks the motion, and it wraps.
    assert motion_for(0) is MOTION_PRIMITIVES[0]
    assert motion_for(1) is not motion_for(0)
    assert motion_for(len(MOTION_PRIMITIVES)) is motion_for(0)


def test_synthesize_and_load_dataset(tmp_path):
    synthesize_dataset(
        tmp_path,
        ["banana_twist", "q", "my_secret_sign"],
        demos_per_gesture=3,
        background_demos=4,
    )
    x, y, label_map = D.load_dataset(tmp_path)
    assert label_map == {
        D.BACKGROUND_LABEL: 0,
        "banana_twist": 1,
        "my_secret_sign": 2,
        "q": 3,
    }
    assert x.shape[1:] == (D.SEQUENCE_FRAMES, D.NUM_CHANNELS)
    assert set(np.unique(y)) == {0, 1, 2, 3}
    assert x.dtype == np.float32
    # load_dataset normalizes, so hand-present coordinates are in hand-size units.
    present = x[:, :, D.PRESENT_CHANNEL] > 0.5
    assert np.abs(x[:, :, 1:][present]).max() < 10.0


def test_synthesize_writes_gesture_metadata(tmp_path):
    synthesize_dataset(
        tmp_path,
        ["banana_twist", "q"],
        demos_per_gesture=1,
        background_demos=1,
        actions=["TAKE_PHOTO", "AN_ACTION_ONLY_THE_APP_KNOWS"],
        display_names=["Banana twist", "Q sign"],
    )
    assert D.load_gesture_meta(tmp_path / "banana_twist") == {
        "name": "banana_twist",
        "display_name": "Banana twist",
        "action": "TAKE_PHOTO",
    }
    # Written through verbatim: the trainer never interprets an action id, so an
    # id it has never seen has to survive the round trip unchanged.
    assert D.load_gesture_meta(tmp_path / "q")["action"] == "AN_ACTION_ONLY_THE_APP_KNOWS"
    # The no-command class is system-managed and never carries an action.
    assert D.load_gesture_meta(tmp_path / D.BACKGROUND_LABEL)["action"] is None


def test_synthesize_defaults_actions_and_display_names(tmp_path):
    synthesize_dataset(tmp_path, ["some_sign"], demos_per_gesture=1, background_demos=1)
    meta = D.load_gesture_meta(tmp_path / "some_sign")
    assert meta["display_name"] == "some sign"
    assert meta["action"] in EXAMPLE_ACTIONS


def test_synthesize_rejects_reserved_and_duplicate_names(tmp_path):
    with pytest.raises(ValueError, match="reserved"):
        synthesize_dataset(tmp_path, ["nocommand"], demos_per_gesture=1, background_demos=1)
    with pytest.raises(ValueError, match="unique"):
        synthesize_dataset(tmp_path, ["a_sign", "a_sign"], demos_per_gesture=1, background_demos=1)


def test_gesture_classes_are_separable_after_normalization():
    """A linear probe on normalized sequences should tell the classes apart —
    otherwise the normalization has thrown away the signal, not the nuisance."""
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        synthesize_dataset(
            tmp, ["one_sign", "two_sign", "three_sign"], demos_per_gesture=6, background_demos=8
        )
        x, y, _ = D.load_dataset(tmp)
    flat = x.reshape(len(x), -1)
    flat = (flat - flat.mean(0)) / (flat.std(0) + 1e-6)
    # Nearest class centroid, leave-nothing-out: crude but enough to catch a
    # normalization that flattens every class into the same thing.
    centroids = np.stack([flat[y == c].mean(0) for c in np.unique(y)])
    pred = np.argmin(((flat[:, None, :] - centroids[None]) ** 2).sum(-1), axis=1)
    assert (pred == y).mean() > 0.8
