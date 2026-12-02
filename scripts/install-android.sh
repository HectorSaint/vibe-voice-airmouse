#!/bin/bash
set -euo pipefail

# Zero-leak installer & hardware-keystore pairer for VibeVoice Android App
# Usage: ./scripts/install-android.sh [adb_serial_or_ip:port]

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
RELEASE_APK="$PROJECT_DIR/android/app/build/outputs/apk/release/app-release.apk"
DEBUG_APK="$PROJECT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"
CFG_PATH="${VIBE_CONFIG_PATH:-$HOME/.config/vibe-voice-button/config.json}"
PKG="com.vibecoding.voice"

SERIAL="${1:-}"
if [ -n "$SERIAL" ] && [[ "$SERIAL" == *:* ]]; then
  adb connect "$SERIAL"
fi

if [ -z "$SERIAL" ]; then
  SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
fi

if [ -z "$SERIAL" ]; then
  echo "[install-android] No connected ADB device found." >&2
  exit 2
fi

MODEL="$(adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r')"
DEVICE="$(adb -s "$SERIAL" shell getprop ro.product.device | tr -d '\r')"
ANDROID_VER="$(adb -s "$SERIAL" shell getprop ro.build.version.release | tr -d '\r')"
echo "[install-android] Target verified: $MODEL ($DEVICE, Android $ANDROID_VER) [$SERIAL]"

HAS_ROOT=0
if adb -s "$SERIAL" shell "su -c id" 2>/dev/null | grep -q "uid=0"; then
  HAS_ROOT=1
fi

if [ "$HAS_ROOT" -eq 1 ] && [ -f "$RELEASE_APK" ]; then
  APK_PATH="$RELEASE_APK"
  echo "[install-android] Root detected -> installing R8-optimized 120Hz Release APK..."
else
  APK_PATH="$DEBUG_APK"
  echo "[install-android] Installing Debug APK..."
fi

if [ "$HAS_ROOT" -eq 1 ]; then
  adb -s "$SERIAL" push "$APK_PATH" /data/local/tmp/VibeVoice-install.apk
  adb -s "$SERIAL" shell "su -c 'pm install -r /data/local/tmp/VibeVoice-install.apk && rm -f /data/local/tmp/VibeVoice-install.apk'"
else
  adb -s "$SERIAL" install -r --no-streaming "$APK_PATH"
fi

echo "[install-android] Granting RECORD_AUDIO permission..."
adb -s "$SERIAL" shell pm grant "$PKG" android.permission.RECORD_AUDIO || true

if [ -f "$CFG_PATH" ]; then
  echo "[install-android] Provisioning pairing config into private app sandbox (zero logcat/stdout exposure)..."
  gen_pair_json() {
    python3 - "$CFG_PATH" <<'PY'
import json, os, subprocess, sys
from urllib.parse import urlparse

cfg = json.load(open(os.path.expanduser(sys.argv[1]), encoding="utf-8"))
targets = cfg.get("targets") or []
default_url = targets[0]["url"] if targets else ""

# Dynamically discover tailnet 100.x IPs for target hostnames (avoids Funnel public DNS trap)
host_hints = {}
ts_bins = ["/Applications/Tailscale.app/Contents/MacOS/Tailscale", "tailscale"]
for b in ts_bins:
    try:
        raw = subprocess.check_output([b, "status", "--json"], stderr=subprocess.DEVNULL, text=True, timeout=3)
        st = json.loads(raw)
        nodes = [st.get("Self") or {}] + list((st.get("Peer") or {}).values())
        for n in nodes:
            dns = (n.get("DNSName") or "").rstrip(".").lower()
            ips = [ip for ip in (n.get("TailscaleIPs") or []) if ip.startswith("100.")]
            if dns and ips:
                host_hints[dns] = ips[0]
        break
    except Exception:
        pass

filtered_hints = {}
for t in targets:
    h = (urlparse(t.get("url", "")).hostname or "").lower()
    if h and h in host_hints:
        filtered_hints[h] = host_hints[h]

sys.stdout.write(json.dumps({
    "authToken": cfg["authToken"],
    "targetUrl": default_url,
    "targets": targets,
    "hostHints": filtered_hints,
}))
PY
  }

  if [ "$HAS_ROOT" -eq 1 ]; then
    APP_UG="$(adb -s "$SERIAL" shell "su -c 'stat -c %u:%g /data/data/$PKG'" | tr -d '\r')"
    gen_pair_json | adb -s "$SERIAL" shell "su -c 'mkdir -p /data/data/$PKG/files && cat > /data/data/$PKG/files/pending_pair.json && chown -R $APP_UG /data/data/$PKG/files && chmod 700 /data/data/$PKG/files && chmod 600 /data/data/$PKG/files/pending_pair.json && restorecon -FR /data/data/$PKG/files'"
  else
    gen_pair_json | adb -s "$SERIAL" shell "run-as $PKG sh -c 'mkdir -p files && umask 077 && cat > files/pending_pair.json'"
  fi
fi

echo "[install-android] Launching VibeVoice..."
adb -s "$SERIAL" shell am start -n "$PKG/.MainActivity" >/dev/null
echo "[install-android] Done! App installed, paired, and running on $MODEL."
