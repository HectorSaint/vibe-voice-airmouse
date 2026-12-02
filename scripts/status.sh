#!/bin/bash
set -euo pipefail

LABEL="com.vibecoding.vibe-voice-bridge"
UID_NUM="$(id -u)"
PORT="${VIBE_PORT:-2000}"
CONFIG_PATH="${VIBE_CONFIG_PATH:-$HOME/.config/vibe-voice-button/config.json}"
TS_BIN="/Applications/Tailscale.app/Contents/MacOS/Tailscale"
[ -x "$TS_BIN" ] || TS_BIN="$(command -v tailscale || true)"

echo "=== LaunchAgent ==="
launchctl print "gui/$UID_NUM/$LABEL" 2>&1 | grep -E "state =|pid =|last exit code =" || echo "NOT LOADED"

echo "=== Local Health ==="
curl -fsS --max-time 2 "http://127.0.0.1:$PORT/health" 2>/dev/null && echo "" || echo "UNREACHABLE"

if [ -f "$CONFIG_PATH" ]; then
  TOKEN="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["authToken"])' "$CONFIG_PATH")"
  echo "=== Authenticated /api/status ==="
  curl -fsS --max-time 3 -H "Authorization: Bearer $TOKEN" "http://127.0.0.1:$PORT/api/status" 2>/dev/null || echo "FAILED"
  echo ""
fi

echo "=== Tailscale Serve ==="
if [ -n "${TS_BIN:-}" ] && [ -x "$TS_BIN" ]; then
  "$TS_BIN" serve status 2>&1 | grep -A 3 "8444" || echo "No :8444 serve route"
fi
