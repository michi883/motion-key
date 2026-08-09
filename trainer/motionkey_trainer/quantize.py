"""Post-training int8 quantization + LiteRT (.tflite) export.

Usage:
    python -m motionkey_trainer.quantize --model <model_dir>

Reads model.keras + holdout.npz from <model_dir> (as written by train.py) and
writes model_fp32.tflite, model_int8.tflite, and quantize_report.json there.

The int8 model keeps float32 input/output tensors (weights + activations are
int8 internally), so the Android side feeds normalized+standardized landmark
sequences either way.
"""

from __future__ import annotations

import argparse
import json
import tempfile
from pathlib import Path

import numpy as np


def export_tflite(
    saved_model_dir: str, int8: bool, representative: np.ndarray | None = None
) -> bytes:
    """Convert an exported SavedModel dir to .tflite.

    Takes a SavedModel (not a Keras model): `from_keras_model` on Keras 3
    models crashes TF 2.16's MLIR converter ("missing attribute 'value'");
    `model.export()` + `from_saved_model` works on 2.16+.
    """
    import tensorflow as tf

    converter = tf.lite.TFLiteConverter.from_saved_model(saved_model_dir)
    if int8:
        if representative is None:
            raise ValueError("int8 export needs a representative dataset")
        converter.optimizations = [tf.lite.Optimize.DEFAULT]
        converter.representative_dataset = lambda: (
            [x[None].astype(np.float32)] for x in representative
        )
        converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8]
    return converter.convert()


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", required=True, help="model directory from train.py")
    args = parser.parse_args(argv)

    import tensorflow as tf

    model_dir = Path(args.model)
    model = tf.keras.models.load_model(model_dir / "model.keras")
    holdout = np.load(model_dir / "holdout.npz")
    rep = holdout["x"][:100]

    with tempfile.TemporaryDirectory() as saved_model_dir:
        model.export(saved_model_dir)
        fp32 = export_tflite(saved_model_dir, int8=False)
        int8 = export_tflite(saved_model_dir, int8=True, representative=rep)
    (model_dir / "model_fp32.tflite").write_bytes(fp32)
    (model_dir / "model_int8.tflite").write_bytes(int8)

    report = {
        "fp32_bytes": len(fp32),
        "int8_bytes": len(int8),
        "size_ratio": round(len(fp32) / len(int8), 2),
        "tensorflow": tf.__version__,
    }
    (model_dir / "quantize_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2))
    print(f"wrote model_fp32.tflite + model_int8.tflite to {model_dir}")


if __name__ == "__main__":
    main()
