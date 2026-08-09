import numpy as np
import pytest

tf = pytest.importorskip("tensorflow")

from motionkey_trainer import data as D  # noqa: E402
from motionkey_trainer.model import build_model, freeze_backbone  # noqa: E402


def test_model_input_shape_matches_the_landmark_contract():
    model = build_model(num_classes=4)
    assert model.input_shape == (None, D.SEQUENCE_FRAMES, D.NUM_CHANNELS)
    assert model.output_shape == (None, 4)


def test_model_output_shape_and_softmax():
    model = build_model(num_classes=3, frames=D.SEQUENCE_FRAMES)
    x = np.zeros((2, D.SEQUENCE_FRAMES, D.NUM_CHANNELS), dtype=np.float32)
    out = model.predict(x, verbose=0)
    assert out.shape == (2, 3)
    assert np.allclose(out.sum(axis=1), 1.0, atol=1e-5)


def test_model_is_small():
    model = build_model(num_classes=5)
    assert model.count_params() < 100_000


def test_model_accepts_a_custom_sequence_length():
    model = build_model(num_classes=2, frames=12)
    assert model.input_shape == (None, 12, D.NUM_CHANNELS)


def test_freeze_backbone_keeps_head_trainable():
    model = build_model(num_classes=3)
    freeze_backbone(model)
    frozen = {layer.name for layer in model.layers if not layer.trainable}
    assert all(name.startswith("backbone_") for name in frozen)
    assert any(layer.name.startswith("head_") and layer.trainable for layer in model.layers)
    assert model.get_layer("head_out").trainable
