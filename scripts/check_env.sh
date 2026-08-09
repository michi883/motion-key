#!/usr/bin/env bash
# Reports what MotionKey needs and what this machine actually has.
#
#   ./scripts/check_env.sh
#
# Never fails the shell: it prints one line per requirement with a fix hint, so
# a missing piece is obvious before it turns into a confusing build error.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
VENV="$ROOT/trainer/.venv"
missing=0

ok()   { printf '  \033[32m✓\033[0m %-28s %s\n' "$1" "$2"; }
bad()  { printf '  \033[31m✗\033[0m %-28s %s\n' "$1" "$2"; missing=$((missing + 1)); }
warn() { printf '  \033[33m!\033[0m %-28s %s\n' "$1" "$2"; }

echo "MotionKey environment check"
echo
echo "Trainer + server (needed for training):"

if [ -x "$VENV/bin/python" ]; then
    version="$("$VENV/bin/python" --version 2>&1)"
    case "$version" in
        "Python 3.11"*) ok "virtualenv" "$VENV ($version)" ;;
        *) bad "virtualenv" "$version — expected 3.11; delete trainer/.venv and re-run ./scripts/setup.sh" ;;
    esac
    if "$VENV/bin/python" -c 'import tensorflow' >/dev/null 2>&1; then
        ok "tensorflow" "$("$VENV/bin/python" -c 'import tensorflow as tf; print(tf.__version__)' 2>/dev/null)"
    else
        bad "tensorflow" "not importable — re-run ./scripts/setup.sh"
    fi
    if "$VENV/bin/python" -c 'import fastapi, uvicorn' >/dev/null 2>&1; then
        ok "server deps" "fastapi + uvicorn in the same venv"
    else
        bad "server deps" "missing — re-run ./scripts/setup.sh"
    fi
else
    bad "virtualenv" "not created — run ./scripts/setup.sh"
fi

echo
echo "Android build (needed for the phone):"

if command -v java >/dev/null 2>&1 && java -version >/dev/null 2>&1; then
    jver="$(java -version 2>&1 | head -1)"
    major="$(java -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+).*/\1/')"
    if [ "${major:-0}" -ge 17 ] 2>/dev/null; then
        ok "JDK 17+" "$jver"
    else
        bad "JDK 17+" "$jver — set JAVA_HOME to a JDK 17 (Temurin: https://adoptium.net)"
    fi
else
    bad "JDK 17+" "no runnable java — install Temurin 17 and export JAVA_HOME"
fi

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
if [ -d "$sdk/platforms" ]; then
    if [ -d "$sdk/platforms/android-35" ]; then
        ok "Android SDK 35" "$sdk"
    else
        bad "Android SDK 35" "$sdk has no android-35 — install it in Android Studio's SDK Manager"
    fi
else
    bad "Android SDK" "not found at $sdk — install Android Studio or set ANDROID_HOME"
fi

if [ -f "$ROOT/android/local.properties" ] || [ -n "${ANDROID_HOME:-}" ]; then
    ok "sdk.dir configured" "android/local.properties or ANDROID_HOME"
else
    bad "sdk.dir configured" "create android/local.properties with sdk.dir=$sdk"
fi

if [ -x "$ROOT/android/gradlew" ]; then
    ok "gradle wrapper" "android/gradlew (downloads Gradle on first run)"
else
    bad "gradle wrapper" "android/gradlew missing or not executable"
fi

asset="$ROOT/android/app/src/main/assets/hand_landmarker.task"
if [ -f "$asset" ]; then
    ok "MediaPipe model" "$(du -h "$asset" | cut -f1) in assets"
else
    warn "MediaPipe model" "not downloaded yet — the first ./gradlew build fetches it (needs network)"
fi

echo
echo "Phone (needed for the demo):"
if command -v adb >/dev/null 2>&1; then
    count="$(adb devices | awk 'NR>1 && $2 == "device"' | grep -c . || true)"
    if [ "$count" -ge 1 ]; then
        ok "adb device" "$(adb devices | awk 'NR>1 && $2 == "device" {printf "%s ", $1}')"
    else
        warn "adb device" "none attached — plug in the Pixel with USB debugging enabled"
    fi
else
    warn "adb" "not on PATH — export PATH=\"\$HOME/Library/Android/sdk/platform-tools:\$PATH\""
fi

echo
if [ "$missing" -eq 0 ]; then
    printf '\033[32mAll required components present.\033[0m\n'
else
    printf '\033[31m%d requirement(s) missing — see the ✗ lines above.\033[0m\n' "$missing"
fi
