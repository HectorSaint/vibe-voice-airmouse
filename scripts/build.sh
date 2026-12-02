#!/bin/bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_DIR"

echo "[build] Compiling vhid_key..."
cc -O2 -o vhid_key vhid_key.c

echo "[build] Compiling cgevent_key..."
cc -O2 -x objective-c -fobjc-arc -framework Cocoa -framework CoreGraphics -framework ApplicationServices -o cgevent_key cgevent_key.c

echo "[build] Building VibeVoiceBridge.app..."
APP_DIR="$PROJECT_DIR/VibeVoiceBridge.app"
mkdir -p "$APP_DIR/Contents/MacOS" "$APP_DIR/Contents/Resources"

cat > "$APP_DIR/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleExecutable</key>
  <string>VibeVoiceBridge</string>
  <key>CFBundleIdentifier</key>
  <string>com.vibecoding.vibe-voice-bridge</string>
  <key>CFBundleName</key>
  <string>VibeVoiceBridge</string>
  <key>CFBundleDisplayName</key>
  <string>VibeVoiceBridge</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>CFBundleShortVersionString</key>
  <string>1.1.0</string>
  <key>CFBundleVersion</key>
  <string>1</string>
  <key>LSUIElement</key>
  <true/>
</dict>
</plist>
PLIST

cc -O2 -framework ApplicationServices -framework CoreGraphics -o "$APP_DIR/Contents/MacOS/VibeVoiceBridge" launcher.c
codesign --force --deep --sign - "$APP_DIR" >/dev/null 2>&1 || true

echo "[build] Done:"
ls -lh "$PROJECT_DIR/vhid_key" "$PROJECT_DIR/cgevent_key" "$APP_DIR/Contents/MacOS/VibeVoiceBridge"
