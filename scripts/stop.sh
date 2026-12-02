#!/bin/bash
set -euo pipefail

LABEL="com.vibecoding.vibe-voice-bridge"
UID_NUM="$(id -u)"
PORT="${VIBE_PORT:-2000}"

launchctl bootout "gui/$UID_NUM/$LABEL" >/dev/null 2>&1 || true
sleep 0.5

if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "[stop] Warning: port $PORT is still listening."
  lsof -nP -iTCP:"$PORT" -sTCP:LISTEN
  exit 1
fi
echo "[stop] $LABEL stopped."
