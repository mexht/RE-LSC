#!/usr/bin/env bash
# XDG autostart wrapper for RE-LSC: waits for KWin/DBus/network, sends an explicit
# power-on signal to the startup device, runs the startup preset, and retries briefly
# if the desktop session or the light is not ready yet.
set -u
SOURCE="${BASH_SOURCE[0]}"
while [ -L "$SOURCE" ]; do
    LINK_DIR="$(cd -P "$(dirname "$SOURCE")" && pwd)"
    SOURCE="$(readlink "$SOURCE")"
    [[ "$SOURCE" != /* ]] && SOURCE="$LINK_DIR/$SOURCE"
done
DIR="$(cd -P "$(dirname "$SOURCE")/.." && pwd)"
STATE="${XDG_STATE_HOME:-$HOME/.local/state}/re-lsc"
LOG="$STATE/ambilight.log"
mkdir -p "$STATE" || exit 1
if [ -f "$LOG" ] && [ "$(stat -c%s "$LOG" 2>/dev/null || echo 0)" -gt 2097152 ]; then
    mv -f "$LOG" "$LOG.1" 2>/dev/null || true
fi
DELAY="${RE_LSC_STARTUP_DELAY:-5}"
if [ "$DELAY" != "0" ]; then
    sleep "$DELAY"
fi
cd "$DIR" || exit 1
# Reduce glibc heap fragmentation for the long-running capture loop.
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"
export MALLOC_TRIM_THRESHOLD_="${MALLOC_TRIM_THRESHOLD_:-131072}"
export MALLOC_MMAP_THRESHOLD_="${MALLOC_MMAP_THRESHOLD_:-131072}"
PY="$DIR/.venv/bin/python"
CLI="$DIR/linux/re_lsc.py"
attempt=0
while :; do
    # Explicit power-on signal first, so a lightstrip that is off when the PC boots turns on.
    "$PY" "$CLI" wake >>"$LOG" 2>&1
    rc=$?
    if [ "$rc" -eq 0 ]; then
        "$PY" "$CLI" startup >>"$LOG" 2>&1
        rc=$?
    fi
    # rc=0 means the ambilight loop ran and was stopped cleanly (or a static preset was applied).
    if [ "$rc" -eq 0 ]; then
        exit 0
    fi
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 18 ]; then
        echo "$(date -Is) re-lsc startup gave up after $attempt attempts (rc=$rc)" >>"$LOG"
        exit "$rc"
    fi
    echo "$(date -Is) re-lsc startup attempt $attempt failed (rc=$rc); retrying in 5s" >>"$LOG"
    sleep 5
done
