"""Small 1D-CNN over hand-landmark sequences, split into a backbone + few-shot head.

The temporal convolution structure is the same one the IMU version used — a
sequence of per-frame feature vectors is a sequence either way — but the input
is now 64 landmark channels per frame over a short sequence instead of 6 sensor
channels over a long window.

TensorFlow is imported lazily so data-only code paths (and their tests) never
pay the import cost.
"""

from __future__ import annotations

from .data import NUM_CHANNELS, SEQUENCE_FRAMES

BACKBONE_PREFIX = "backbone_"
HEAD_PREFIX = "head_"


def build_model(
    num_classes: int,
    frames: int = SEQUENCE_FRAMES,
    channels: int = NUM_CHANNELS,
):
    """~30k-parameter 1D-CNN. Backbone layers are prefixed so they can be frozen."""
    import tensorflow as tf

    # No BatchNorm: Keras 3 BN layers have crashed the TFLite MLIR converter
    # ("missing attribute 'value'" / LLVM ERROR), and at this scale it is not needed.
    inputs = tf.keras.Input(shape=(frames, channels), name="landmark_sequence")
    x = inputs
    # Sequences are short (24 frames), so only two temporal downsamples.
    for i, (filters, kernel, stride) in enumerate([(32, 5, 2), (48, 3, 2), (64, 3, 1)]):
        x = tf.keras.layers.Conv1D(
            filters,
            kernel,
            strides=stride,
            padding="same",
            activation="relu",
            name=f"{BACKBONE_PREFIX}conv{i}",
        )(x)
    x = tf.keras.layers.GlobalAveragePooling1D(name=f"{BACKBONE_PREFIX}gap")(x)
    x = tf.keras.layers.Dropout(0.3, name=f"{HEAD_PREFIX}dropout")(x)
    x = tf.keras.layers.Dense(64, activation="relu", name=f"{HEAD_PREFIX}dense")(x)
    outputs = tf.keras.layers.Dense(num_classes, activation="softmax", name=f"{HEAD_PREFIX}out")(x)
    return tf.keras.Model(inputs, outputs, name="motionkey")


def freeze_backbone(model) -> None:
    """Freeze backbone layers for few-shot fine-tuning of the head only."""
    for layer in model.layers:
        if layer.name.startswith(BACKBONE_PREFIX):
            layer.trainable = False


def load_backbone_weights(model, backbone_path: str) -> None:
    """Copy backbone weights from a pretrained model (by matching layer names)."""
    import tensorflow as tf

    source = tf.keras.models.load_model(backbone_path)
    for layer in model.layers:
        if not layer.name.startswith(BACKBONE_PREFIX):
            continue
        try:
            layer.set_weights(source.get_layer(layer.name).get_weights())
        except ValueError as err:
            raise ValueError(f"backbone layer mismatch for {layer.name}") from err
