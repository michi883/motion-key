"""End-to-end: synthesize → train → quantize → benchmark, on a tiny dataset.

Slower than the pure-numpy tests (it actually trains), but it is the only check
that the whole chain agrees on shapes and that the exported LiteRT models take
the input the Android app feeds them.

The gesture names here are deliberately arbitrary and unlike anything the code
knows about: if any layer had a built-in vocabulary, these would not survive.
"""

import csv
import json
import shutil

import numpy as np
import pytest

tf = pytest.importorskip("tensorflow")

from motionkey_trainer import benchmark, quantize, train  # noqa: E402
from motionkey_trainer import data as D  # noqa: E402
from motionkey_trainer.synthesize import synthesize_dataset  # noqa: E402

# Names a user might invent, in an order that is not the sorted order, bound to
# actions that are not in the trainer's default cycle order.
GESTURES = ["zebra_wiggle", "banana_twist"]
DISPLAY_NAMES = ["Zebra wiggle", "Banana twist 🍌"]
ACTIONS = ["TELEPROMPTER_NEXT", "TOGGLE_RECORDING"]


@pytest.fixture(scope="module")
def trained(tmp_path_factory):
    root = tmp_path_factory.mktemp("pipeline")
    data_dir, model_dir = root / "data", root / "model"
    synthesize_dataset(
        data_dir,
        GESTURES,
        demos_per_gesture=4,
        background_demos=6,
        seed=11,
        actions=ACTIONS,
        display_names=DISPLAY_NAMES,
    )
    train.main(
        ["--data", str(data_dir), "--out", str(model_dir), "--epochs", "6", "--augment", "2"]
    )
    quantize.main(["--model", str(model_dir)])
    return model_dir


def test_train_writes_every_artifact(trained):
    for name in ("model.keras", "labels.json", "holdout.npz", "train_report.json"):
        assert (trained / name).exists(), name


def test_train_report_records_environment_and_shape(trained):
    report = json.loads((trained / "train_report.json").read_text())
    assert report["num_classes"] == len(GESTURES) + 1  # + no-command
    assert report["sequence_frames"] == D.SEQUENCE_FRAMES
    assert report["channels"] == D.NUM_CHANNELS
    assert report["train_seconds"] > 0
    assert report["machine"] and report["tensorflow"]  # provenance for benchmarks


def test_custom_names_and_actions_reach_the_model_metadata(trained):
    """The whole point: the user's names and action choices come out the far end."""
    meta = json.loads((trained / "labels.json").read_text())
    assert meta["format"] == D.FORMAT_VERSION
    classes = meta["classes"]

    # Index order is the model's output order: no-command first, then sorted names.
    assert [c["index"] for c in classes] == [0, 1, 2]
    assert [c["name"] for c in classes] == [D.BACKGROUND_LABEL, "banana_twist", "zebra_wiggle"]

    by_name = {c["name"]: c for c in classes}
    assert by_name["banana_twist"]["display_name"] == "Banana twist 🍌"
    assert by_name["banana_twist"]["action"] == "TOGGLE_RECORDING"
    assert by_name["zebra_wiggle"]["display_name"] == "Zebra wiggle"
    assert by_name["zebra_wiggle"]["action"] == "TELEPROMPTER_NEXT"

    # The no-command class stays system-managed: no action to dispatch.
    assert by_name[D.BACKGROUND_LABEL]["action"] is None
    assert by_name[D.BACKGROUND_LABEL]["display_name"] == D.BACKGROUND_DISPLAY_NAME


def test_train_report_lists_the_class_bindings(trained):
    report = json.loads((trained / "train_report.json").read_text())
    bindings = {c["name"]: c["action"] for c in report["classes"]}
    assert bindings == {
        D.BACKGROUND_LABEL: None,
        "banana_twist": "TOGGLE_RECORDING",
        "zebra_wiggle": "TELEPROMPTER_NEXT",
    }


def test_holdout_matches_the_model_input(trained):
    holdout = np.load(trained / "holdout.npz")
    model = tf.keras.models.load_model(trained / "model.keras")
    assert holdout["x"].shape[1:] == model.input_shape[1:]
    assert holdout["x"].dtype == np.float32
    assert len(holdout["x"]) == len(holdout["y"])


def test_exported_tflite_models_take_the_device_input(trained):
    classes = json.loads((trained / "labels.json").read_text())["classes"]
    for name in ("model_fp32.tflite", "model_int8.tflite"):
        interpreter = tf.lite.Interpreter(model_path=str(trained / name))
        interpreter.allocate_tensors()
        inp = interpreter.get_input_details()[0]
        out = interpreter.get_output_details()[0]
        # The app feeds one normalized+standardized sequence of float32 and reads
        # float32 scores — true for the int8 model too (weights/activations only).
        assert list(inp["shape"]) == [1, D.SEQUENCE_FRAMES, D.NUM_CHANNELS], name
        assert inp["dtype"] == np.float32, name
        assert out["dtype"] == np.float32, name
        # One output neuron per class in the metadata table, so an index from the
        # model always resolves to a name and an action.
        assert list(out["shape"]) == [1, len(classes)], name


def test_predicted_index_resolves_to_the_right_name_and_action(trained):
    """Inference side of the contract: argmax → class table → the user's action.

    This is what RecognitionEngine does on the phone, done here in Python.
    """
    classes = json.loads((trained / "labels.json").read_text())["classes"]
    holdout = np.load(trained / "holdout.npz")
    x, y = holdout["x"], holdout["y"]

    interpreter = tf.lite.Interpreter(model_path=str(trained / "model_int8.tflite"))
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]["index"]
    out = interpreter.get_output_details()[0]["index"]

    recognized = set()
    for i in range(len(x)):
        interpreter.set_tensor(inp, x[i : i + 1])
        interpreter.invoke()
        predicted = int(np.argmax(interpreter.get_tensor(out)))
        entry = classes[predicted]
        assert entry["index"] == predicted
        if predicted == int(y[i]):
            recognized.add(entry["name"])
        # A dispatchable action for every real gesture, none for no-command.
        if entry["name"] == D.BACKGROUND_LABEL:
            assert entry["action"] is None
        else:
            assert entry["action"] in ACTIONS

    # Both custom gestures were actually recognized, under their own names.
    assert recognized >= {"banana_twist", "zebra_wiggle"}


def test_int8_is_smaller_and_agrees_with_fp32(trained):
    report = json.loads((trained / "quantize_report.json").read_text())
    assert report["int8_bytes"] < report["fp32_bytes"]
    assert report["size_ratio"] > 1.0

    holdout = np.load(trained / "holdout.npz")
    x = holdout["x"]
    preds = {}
    for name in ("model_fp32.tflite", "model_int8.tflite"):
        interpreter = tf.lite.Interpreter(model_path=str(trained / name))
        interpreter.allocate_tensors()
        inp = interpreter.get_input_details()[0]["index"]
        out = interpreter.get_output_details()[0]["index"]
        got = []
        for i in range(len(x)):
            interpreter.set_tensor(inp, x[i : i + 1])
            interpreter.invoke()
            got.append(int(np.argmax(interpreter.get_tensor(out))))
        preds[name] = np.array(got)
    agreement = (preds["model_fp32.tflite"] == preds["model_int8.tflite"]).mean()
    assert agreement > 0.9, f"int8 diverged from fp32 on {1 - agreement:.0%} of the holdout"


def test_benchmark_writes_traceable_results(trained, tmp_path):
    out = tmp_path / "results"
    benchmark.main(
        [
            "--before",
            str(trained / "model_fp32.tflite"),
            "--after",
            str(trained / "model_int8.tflite"),
            "--holdout",
            str(trained / "holdout.npz"),
            "--out",
            str(out),
            "--runs",
            "20",
            "--env-label",
            "pytest",
        ]
    )
    rows = list(csv.DictReader((out / "results.csv").open()))
    assert len(rows) == 2
    for row in rows:
        assert float(row["size_kib"]) > 0
        assert float(row["latency_p50_ms"]) > 0
        assert row["machine"] and row["platform"] and row["timestamp"]  # provenance
    text = (out / "results.md").read_text()
    assert "fp32" in text and "int8" in text and "smaller" in text


def test_training_refuses_a_dataset_with_no_no_command_clips(tmp_path):
    """The regression that produced a model firing on an empty frame.

    `build_label_map` pins the no-command class at index 0 whether or not it has
    demos, so this dataset used to train "successfully" into a model whose class
    0 had zero examples.
    """
    data_dir = tmp_path / "data"
    synthesize_dataset(data_dir, ["quokka_flick"], demos_per_gesture=6, background_demos=6, seed=3)
    shutil.rmtree(data_dir / D.BACKGROUND_LABEL)

    with pytest.raises(SystemExit) as err:
        train.main(["--data", str(data_dir), "--out", str(tmp_path / "model"), "--epochs", "1"])
    assert D.BACKGROUND_DISPLAY_NAME in str(err.value)
    assert not (tmp_path / "model" / "labels.json").exists()


def test_training_refuses_a_gesture_below_the_demo_minimum(tmp_path):
    data_dir = tmp_path / "data"
    synthesize_dataset(data_dir, ["quokka_flick"], demos_per_gesture=6, background_demos=6, seed=3)
    for extra in sorted((data_dir / "quokka_flick").glob("*.csv"))[D.MIN_DEMOS_PER_GESTURE - 1 :]:
        extra.unlink()

    with pytest.raises(SystemExit) as err:
        train.main(["--data", str(data_dir), "--out", str(tmp_path / "model"), "--epochs", "1"])
    assert f"of {D.MIN_DEMOS_PER_GESTURE} demos" in str(err.value)


def test_a_trained_model_calls_an_empty_window_no_command(trained):
    """The behavioural half: with no-command data, "nothing there" wins class 0.

    An all-zero window is what the phone sees whenever no hand is in frame — by
    far the most common input. If it does not land on the no-command class the
    gate fires continuously at whatever gesture the model prefers.
    """
    labels = json.loads((trained / "labels.json").read_text())
    mean = np.array(labels["mean"], np.float32)
    std = np.array(labels["std"], np.float32)

    empty = np.zeros((D.SEQUENCE_FRAMES, D.NUM_CHANNELS), np.float32)
    x = ((D.normalize_sequence(empty) - mean) / std).astype(np.float32)[None]

    interpreter = tf.lite.Interpreter(model_path=str(trained / "model_int8.tflite"))
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]["index"]
    out = interpreter.get_output_details()[0]["index"]
    interpreter.set_tensor(inp, x)
    interpreter.invoke()
    scores = interpreter.get_tensor(out)[0]

    assert int(np.argmax(scores)) == 0, (
        f"an empty window scored {labels['classes'][int(np.argmax(scores))]['name']!r} "
        f"at {scores.max():.3f} — the no-command class is not doing its job"
    )


def test_train_report_records_what_each_class_was_trained_on(trained):
    report = json.loads((trained / "train_report.json").read_text())
    assert report["demos_per_class"][D.BACKGROUND_LABEL] == 6
    assert set(report["demos_per_class"]) == {D.BACKGROUND_LABEL, *GESTURES}
    # Every class has sequences: an index with none is the empty-class bug.
    assert all(n > 0 for n in report["sequences_per_class"].values())
