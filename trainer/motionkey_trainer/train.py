"""Train a personalized hand-gesture model from demo recordings.

Usage:
    python -m motionkey_trainer.train --data <dir> --out <model_dir>

``<dir>`` holds one subdirectory per gesture full of demo CSVs of hand
landmarks, plus a ``_background`` directory of no-command footage (hand absent,
hand resting, ordinary fidgeting). See data.py for the recording format.

Every class must meet the per-class minimum in ``data.dataset_readiness``
before training runs. The no-command class is not optional: without it the
model has no way to say "nothing is happening" and classifies an empty frame as
whatever gesture it was given.

Gesture directory names are chosen by the user, not by this package — there is
no built-in gesture vocabulary. Each gesture directory may carry a
``gesture.json`` with the user's display name for it and the action it should
trigger; both are copied into labels.json so the phone can name the gesture and
fire the right action without knowing anything in advance.

Outputs into <model_dir>:
    model.keras       fp32 model
    labels.json       label order + preprocessing params (Android reads this)
    holdout.npz       normalized+standardized held-out sequences
                      (benchmark + quantization representative data)
    train_report.json timing + accuracy, incl. host arch (Arm64 story)
"""

from __future__ import annotations

import argparse
import json
import platform
import time
from pathlib import Path

import numpy as np

from . import data as D
from .model import build_model, freeze_backbone, load_backbone_weights


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", required=True, help="directory of <gesture>/*.csv demos")
    parser.add_argument("--out", required=True, help="output model directory")
    parser.add_argument("--epochs", type=int, default=60)
    parser.add_argument("--batch", type=int, default=16)
    parser.add_argument("--frames", type=int, default=D.SEQUENCE_FRAMES)
    parser.add_argument("--stride", type=int, default=D.STRIDE_FRAMES)
    parser.add_argument("--fps", type=int, default=D.FPS)
    parser.add_argument("--val-frac", type=float, default=0.25)
    parser.add_argument("--augment", type=int, default=4, help="augmented copies per sequence")
    parser.add_argument("--backbone", help="pretrained model to copy+freeze backbone from")
    parser.add_argument("--seed", type=int, default=7)
    parser.add_argument(
        "--allow-incomplete",
        action="store_true",
        help="skip the per-class minimum-demo check (diagnostics only — the "
        "resulting model is not safe to install)",
    )
    args = parser.parse_args(argv)

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    rng = np.random.default_rng(args.seed)
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)

    # Checked before anything is loaded: a dataset that is short on demos — above
    # all one with no no-command clips — trains "successfully" into a model that
    # fires on an empty frame. Failing here is the last chance to stop that.
    if not args.allow_incomplete:
        try:
            D.require_ready_dataset(args.data)
        except ValueError as err:
            raise SystemExit(str(err)) from err

    try:
        x, y, label_map = D.load_dataset(args.data, args.frames, args.stride, args.fps)
    except (ValueError, FileNotFoundError) as err:
        raise SystemExit(str(err)) from err

    # load_dataset only makes a class out of a directory that has recordings, so
    # an index present in the map but absent from y has no examples at all.
    missing = sorted(set(label_map.values()) - set(np.unique(y).tolist()))
    if missing:
        names = [n for n, i in sorted(label_map.items(), key=lambda kv: kv[1]) if i in missing]
        raise SystemExit(f"classes {names} have no training sequences — every class needs demos")
    classes = D.build_class_table(args.data, label_map)
    print(f"loaded {len(x)} sequences, {len(classes)} classes:")
    for c in classes:
        print(f"  [{c['index']}] {c['name']} — {c['display_name']!r} → {c['action']}")

    x_tr, y_tr, x_ho, y_ho = D.split_holdout(x, y, args.val_frac, rng)
    x_tr, y_tr = D.augment_sequences(x_tr, y_tr, rng, factor=args.augment)
    mean, std = D.compute_stats(x_tr)
    x_tr = D.standardize(x_tr, mean, std)
    x_ho = D.standardize(x_ho, mean, std)
    print(f"train sequences after augmentation: {len(x_tr)}, holdout: {len(x_ho)}")

    model = build_model(len(label_map), args.frames)
    if args.backbone:
        load_backbone_weights(model, args.backbone)
        freeze_backbone(model)
        print("loaded pretrained backbone; training head only")
    model.compile(
        optimizer=tf.keras.optimizers.Adam(1e-3),
        loss="sparse_categorical_crossentropy",
        metrics=["accuracy"],
    )

    start = time.perf_counter()
    history = model.fit(
        x_tr,
        y_tr,
        validation_data=(x_ho, y_ho),
        epochs=args.epochs,
        batch_size=args.batch,
        verbose=2,
        callbacks=[
            tf.keras.callbacks.EarlyStopping(
                monitor="val_accuracy", patience=10, restore_best_weights=True
            )
        ],
    )
    train_seconds = time.perf_counter() - start
    _, val_acc = model.evaluate(x_ho, y_ho, verbose=0)

    model.save(out_dir / "model.keras")
    D.save_metadata(out_dir / "labels.json", classes, mean, std, args.frames, args.stride, args.fps)
    np.savez_compressed(out_dir / "holdout.npz", x=x_ho, y=y_ho)
    report = {
        "train_seconds": round(train_seconds, 2),
        "epochs_run": len(history.history["loss"]),
        "holdout_accuracy": round(float(val_acc), 4),
        "num_sequences_train": int(len(x_tr)),
        "num_sequences_holdout": int(len(x_ho)),
        "num_classes": len(classes),
        # What the model was actually trained on, per class — so a model that
        # misbehaves in the field can be traced back to a thin dataset.
        "demos_per_class": D.count_demos(args.data),
        "sequences_per_class": {
            name: int((y == index).sum()) for name, index in sorted(label_map.items())
        },
        # display_name travels too: the phone shows this report in its build
        # timeline, and the user's own words for a class are what they recognize
        # there — a slug like "wave_hello" is our internal name, not theirs.
        "classes": [
            {
                "index": c["index"],
                "name": c["name"],
                "display_name": c["display_name"],
                "action": c["action"],
            }
            for c in classes
        ],
        "sequence_frames": args.frames,
        "channels": D.NUM_CHANNELS,
        "params": int(model.count_params()),
        "machine": platform.machine(),
        "platform": platform.platform(),
        "python": platform.python_version(),
        "tensorflow": tf.__version__,
    }
    (out_dir / "train_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2))
    print(f"saved model + metadata to {out_dir}")


if __name__ == "__main__":
    main()
