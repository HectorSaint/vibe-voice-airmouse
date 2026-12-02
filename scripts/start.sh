#!/bin/bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
LABEL="com.vibecoding.vibe-voice-bridge"
TEMPLATE="$PROJECT_DIR/launchd/$LABEL.plist.template"
DEST_PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
APP_BIN="$PROJECT_DIR/VibeVoiceBridge.app/Contents/MacOS/VibeVoiceBridge"
LOG_FILE="$HOME/Library/Logs/vibe-voice-bridge.log"
UID_NUM="$(id -u)"
PORT="${VIBE_PORT:-2000}"
TS_HTTPS_PORT="${VIBE_TS_HTTPS_PORT:-8444}"
TS_BIN="/Applications/Tailscale.app/Contents/MacOS/Tailscale"
[ -x "$TS_BIN" ] || TS_BIN="$(command -v tailscale || true)"

if [ ! -x "$APP_BIN" ] || [ ! -x "$PROJECT_DIR/cgevent_key" ]; then
  "$PROJECT_DIR/scripts/build.sh"
fi

mkdir -p "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"

sed \
  -e "s|__APP_BIN__|$APP_BIN|g" \
  -e "s|__PROJECT_DIR__|$PROJECT_DIR|g" \
  -e "s|__LOG_FILE__|$LOG_FILE|g" \
  "$TEMPLATE" > "$DEST_PLIST"
chmod 644 "$DEST_PLIST"

launchctl bootout "gui/$UID_NUM/$LABEL" >/dev/null 2>&1 || true
for _ in {1..15}; do
  if ! launchctl print "gui/$UID_NUM/$LABEL" >/dev/null 2>&1; then
    break
  fi
  sleep 0.2
done
launchctl bootstrap "gui/$UID_NUM" "$DEST_PLIST"
launchctl kickstart -k "gui/$UID_NUM/$LABEL"

for _ in {1..20}; do
  if curl -fsS --max-time 2 "http://127.0.0.1:$PORT/health" 2>/dev/null | grep -qx 'ok'; then
    break
  fi
  sleep 0.4
done

if [ -n "${TS_BIN:-}" ] && [ -x "$TS_BIN" ]; then
  "$TS_BIN" serve --bg --https="$TS_HTTPS_PORT" "http://127.0.0.1:$PORT" >/dev/null 2>&1 || true
fi

"$PROJECT_DIR/scripts/status.sh"
