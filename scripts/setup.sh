#!/usr/bin/env bash
# One-command setup for the MotionKey trainer + server.
#
#   ./scripts/setup.sh
#
# Creates trainer/.venv on Python 3.11, installs the trainer (with dev and
# server extras) into it, and runs the trainer test suite. Safe to re-run.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
VENV="$ROOT/trainer/.venv"
SKIP_TESTS="${SKIP_TESTS:-0}"

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
die() { printf '\n\033[31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }

# --- 1. find a Python 3.11 ---------------------------------------------------
# MotionKey pins 3.11 (see .python-version): TensorFlow 2.19 has no wheels for
# 3.13+, and 3.12 is untested here. Anything else fails now rather than halfway
# through a pip install.
find_python311() {
    local candidate
    for candidate in "${PYTHON:-}" python3.11 python3 python; do
        [ -n "$candidate" ] || continue
        command -v "$candidate" >/dev/null 2>&1 || continue
        if "$candidate" -c 'import sys; sys.exit(0 if sys.version_info[:2] == (3, 11) else 1)' \
            >/dev/null 2>&1; then
            command -v "$candidate"
            return 0
        fi
    done
    # pyenv keeps interpreters outside PATH until a shim is set up.
    if command -v pyenv >/dev/null 2>&1; then
        local root version
        root="$(pyenv root)"
        version="$(pyenv versions --bare 2>/dev/null | grep -E '^3\.11(\.[0-9]+)?$' | tail -1)"
        if [ -n "$version" ] && [ -x "$root/versions/$version/bin/python3" ]; then
            echo "$root/versions/$version/bin/python3"
            return 0
        fi
    fi
    return 1
}

say "Checking for Python 3.11"
if ! PY311="$(find_python311)"; then
    active="$(python3 --version 2>&1 || echo 'none found')"
    die "MotionKey needs Python 3.11 (active: $active).
  Install one, then re-run this script:
    pyenv:    pyenv install 3.11 && pyenv local 3.11
    macOS:    brew install python@3.11
    Debian:   sudo apt install python3.11 python3.11-venv
  Or point at an existing interpreter:  PYTHON=/path/to/python3.11 ./scripts/setup.sh"
fi
echo "using $PY311 ($("$PY311" --version))"

# --- 2. virtualenv -----------------------------------------------------------
say "Creating $VENV"
if [ -x "$VENV/bin/python" ] && \
   "$VENV/bin/python" -c 'import sys; sys.exit(0 if sys.version_info[:2] == (3, 11) else 1)'; then
    echo "existing 3.11 virtualenv reused"
else
    [ -e "$VENV" ] && { echo "replacing a virtualenv built on the wrong Python"; rm -rf "$VENV"; }
    "$PY311" -m venv "$VENV"
fi

# --- 3. dependencies ---------------------------------------------------------
say "Installing the trainer + server into the virtualenv"
"$VENV/bin/python" -m pip install --quiet --upgrade pip
# One environment for both: the server imports motionkey_trainer and runs it.
"$VENV/bin/python" -m pip install --quiet -e "$ROOT/trainer[dev,server]"

# --- 4. tests ----------------------------------------------------------------
if [ "$SKIP_TESTS" = "1" ]; then
    say "Skipping tests (SKIP_TESTS=1)"
else
    say "Running the trainer test suite"
    (cd "$ROOT/trainer" && "$VENV/bin/python" -m pytest -q)
fi

cat <<EOF

$(printf '\033[32mSetup complete.\033[0m') Everything below uses trainer/.venv — no activation needed.

  Start the server:      ./scripts/serve.sh
  Check the toolchain:   ./scripts/check_env.sh
  Whole pipeline, no phone needed:
                         ./benchmarks/run_host_pipeline.sh

To use the venv interactively:  source trainer/.venv/bin/activate
EOF
