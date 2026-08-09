#!/usr/bin/env bash
# Points the Pixel at the server running on this machine, over the USB cable.
#
#   ./scripts/connect_pixel.sh
#
# `adb reverse` makes the phone's 127.0.0.1:8000 reach this machine's
# 127.0.0.1:8000, so the app needs no IP address and works even when the phone
# and laptop are on different networks (or none). Re-run after unplugging.
set -euo pipefail

PORT="${PORT:-8000}"

command -v adb >/dev/null 2>&1 || {
    cat >&2 <<'EOF'
ERROR: adb not found. Install Android platform-tools and put them on PATH:
  macOS:  brew install --cask android-platform-tools
  or:     export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"
EOF
    exit 1
}

devices="$(adb devices | awk 'NR>1 && $2 == "device" {print $1}')"
count="$(printf '%s' "$devices" | grep -c . || true)"
if [ "$count" -eq 0 ]; then
    cat >&2 <<'EOF'
ERROR: no authorized device. Check that:
  - the Pixel is plugged in with a data-capable cable
  - Developer options -> USB debugging is ON
  - the "Allow USB debugging?" prompt on the phone has been accepted
Then run: adb devices
EOF
    exit 1
fi
if [ "$count" -gt 1 ]; then
    echo "ERROR: more than one device attached; unplug the others:" >&2
    echo "$devices" >&2
    exit 1
fi

adb reverse --remove-all >/dev/null 2>&1 || true
adb reverse "tcp:$PORT" "tcp:$PORT"
echo "Connected: the phone's http://127.0.0.1:$PORT now reaches this machine."
echo "Use that URL as the Server URL in the app (it is the default)."

if command -v curl >/dev/null 2>&1; then
    if curl -sf "http://127.0.0.1:$PORT/health" >/dev/null; then
        echo "Server health check: OK"
    else
        echo "NOTE: nothing is serving port $PORT yet — start it with ./scripts/serve.sh"
    fi
fi
