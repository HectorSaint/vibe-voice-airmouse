#!/bin/bash
set -euo pipefail
PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_PATH="$PROJECT_DIR/VibeVoiceBridge.app"

echo "Triggering macOS Accessibility registration for: $APP_PATH"
# Use LaunchServices (open -n -a) so VibeVoiceBridge.app itself is the responsible process for TCC
open -n -a "$APP_PATH" --args --prompt-tcc || true
sleep 0.8
echo "Opening System Settings -> Privacy & Security -> Accessibility..."
open "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility" || true
echo "Revealing VibeVoiceBridge.app in Finder (you can drag it directly into the Accessibility list if not auto-listed)..."
open -R "$APP_PATH" || true
