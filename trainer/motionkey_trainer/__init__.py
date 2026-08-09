"""MotionKey trainer: personalized hand-gesture models, quantized for Arm edge inference."""

import sys

__version__ = "0.2.0"

# MotionKey pins Python 3.11 (see .python-version and requires-python). Fail on
# import rather than deep inside a TensorFlow stack trace.
# ruff assumes 3.11 is guaranteed because of target-version; that is exactly the
# assumption this guard exists to check, for anyone who bypassed pip's metadata.
if sys.version_info < (3, 11):  # noqa: UP036
    raise RuntimeError(
        f"motionkey_trainer needs Python 3.11, found {sys.version.split()[0]}. "
        "Run ./scripts/setup.sh, which builds trainer/.venv on the right interpreter."
    )
