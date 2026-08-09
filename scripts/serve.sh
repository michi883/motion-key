#!/usr/bin/env bash
# Starts the MotionKey server from the trainer virtualenv.
#
#   ./scripts/serve.sh                     # listens on 127.0.0.1:8000
#   PORT=9000 ./scripts/serve.sh
#   BIND_HOST=0.0.0.0 ./scripts/serve.sh   # trusted LAN access (unauthenticated)
#
# Uses trainer/.venv directly, so the server always has the same trainer it will
# shell out to — no "which environment am I in?" ambiguity.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
VENV="$ROOT/trainer/.venv"
BIND_HOST="${BIND_HOST:-127.0.0.1}"
PORT="${PORT:-8000}"

if [ ! -x "$VENV/bin/uvicorn" ]; then
    echo "ERROR: $VENV is missing or incomplete. Run ./scripts/setup.sh first." >&2
    exit 1
fi

# Fail here with a clear message rather than on the first request.
"$VENV/bin/python" - <<'PY' || exit 1
import sys
try:
    import motionkey_trainer  # noqa: F401
except ImportError as err:
    sys.exit(f"ERROR: the trainer is not installed in this venv ({err}). Run ./scripts/setup.sh")
PY

echo "MotionKey server on http://$BIND_HOST:$PORT  (Ctrl-C to stop)"
echo "Pixel over USB: run ./scripts/connect_pixel.sh in another terminal,"
echo "then use http://127.0.0.1:$PORT as the server URL in the app."
cd "$ROOT/server"
exec "$VENV/bin/uvicorn" app:app --host "$BIND_HOST" --port "$PORT"
