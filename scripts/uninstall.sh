#!/bin/bash
set -euo pipefail

LABEL="com.vibecoding.vibe-voice-bridge"
UID_NUM="$(id -u)"
DEST_PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
TS_HTTPS_PORT="${VIBE_TS_HTTPS_PORT:-8444}"
TS_BIN="/Applications/Tailscale.app/Contents/MacOS/Tailscale"
[ -x "$TS_BIN" ] || TS_BIN="$(command -v tailscale || true)"

echo "[uninstall] Stopping and removing LaunchAgent..."
launchctl bootout "gui/$UID_NUM/$LABEL" >/dev/null 2>&1 || true
rm -f "$DEST_PLIST"

if [ -n "${TS_BIN:-}" ] && [ -x "$TS_BIN" ]; then
  echo "[uninstall] Disabling Tailscale Serve :$TS_HTTPS_PORT..."
  "$TS_BIN" serve --https="$TS_HTTPS_PORT" off >/dev/null 2>&1 || true
fi

echo "[uninstall] Done. Config preserved at ~/.config/vibe-voice-button/config.json (remove manually if desired)."
