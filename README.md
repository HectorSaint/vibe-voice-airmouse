# 🎙️ Vibe Voice & Air-Mouse Bridge

> **Turn your phone into an eyes-free 0ms Wireless Voice Microphone, Physical Volume-Key Controller, Multi-Gesture Glass Touchpad, and 100Hz Gyro Air-Mouse for macOS — over Wi-Fi or Tailscale.**
>
> **把手机变成 Mac 的「零等待无线语音麦克风 + 物理音量键盲操器 + 暗黑玻璃触控板 + 100Hz 陀螺仪空中飞鼠」——纯软件免外接声卡、免 Root、支持跨网 Tailscale 低延迟流式直连。**

---

## ✨ Highlights / 核心特性

- **⚡ 0ms Pre-Roll Instant Voice Capture（零等待瞬录，首尾零吞字）**
  - Native Android `AudioRecord` (`16kHz` 16-bit mono PCM + hardware DSP `NoiseSuppressor` / `AEC` / `AGC`) starts buffering at **`t = 0ms`** on button click, streaming over a persistent `TCP_NODELAY` WebSocket (`/ws/audio`).
  - Server-side `preRollChunks` + exact CoreAudio playhead drain (`audioPlayheadEndTime`) ensure zero clipped syllables at both the start and end of speech — even across `300–500ms` Tailscale DERP relays.
- **🎛️ Eyes-Free Dual Volume-Key Blind Operation（物理双音量键全闭环盲操）**
  - Keep your eyes on your Mac monitor / IDE (`Cursor` / `Claude Code` / `Codex`):
    - **Volume Down (`Vol-`)**: Single-click = **Start / Stop Recording** (no need to hold!); Double-click = **`⏎ Enter` (Submit)**.
    - **Volume Up (`Vol+`)**: Single-click = **`⌫ Backspace`** (or `⌥⌫` Delete Word); Hold = **Accelerating Backspace Repeat** with linear haptic ticks; Double-click = **`⌘⌫` Delete Line**; Triple-click = **`⌘Z` Undo**; Click while recording = **`✕ Escape` Cancel Speech**.
- **🖱️ Obsidian Glass Touchpad + Knurled Scroll Strip + 100Hz Gyro Air-Mouse（触控板 + 侧边刻度滚轮 + 离合器空中飞鼠）**
  - **Glass Touchpad**: KDE Connect–inspired non-linear pointer acceleration (pixel-precise slow aim with sub-pixel residual carry, fast flick across 4K Retina multi-monitors), 1-tap Left Click, Double-tap-and-slide One-Thumb Drag, Stationary Hold / 2-finger Right Click, and a dedicated **Right-Edge Haptic Scroll Strip**.
  - **100Hz Gyro Air-Mouse**: Thumb-touch clutch engages `TYPE_GYROSCOPE` laser pointing with tremor deadband filtering — release thumb to freeze cursor in place with zero drift (plus an optional Free-Lock toggle).
  - **⚡ 32-Byte HMAC-UDP Fast Pointer Channel (`:2001`)**: Self-verifying `PING/PONG` WireGuard-inside-Tailnet UDP datagram channel (`HMAC-SHA256` + 24-packet sliding anti-replay bitmap + ~83Hz leading-edge coalescing + non-blocking `cgevent_key` pipe drain) eliminates TCP Nagle stalls and head-of-line blocking on cellular/DERP links, with seamless `TCP_NODELAY` WebSocket fallback and a click-through `NSPanel` visible cursor overlay for virtual displays (e.g. ToDesk / Screen Sharing).
- **🔌 Pure Software Loopback & Non-Root macOS Injection（免硬件回环线、免 Root）**
  - Works out-of-the-box with `BlackHole 2ch` (or `iFlyrecAudioDevice`) + `cgevent_key` (`CoreGraphics` user-space key & pointer injector) for macOS voice IMEs like **Tencent Chatterfly (`闪电说/ChatFly`)** or macOS Dictation.
  - Retains optional `vhid_key` (Karabiner VirtualHID) for apps like Typeless that require kernel-level HID.
- **🔒 Hardened Security & Tailscale Funnel DNS Bypass**
  - Loopback-only server (`127.0.0.1:2000`) behind **Tailscale Serve TLS (`tailnet only`)**, 256-bit `crypto.timingSafeEqual` Bearer Token, strict IP & CORS allowlists, Android Hardware Keystore (`AES/GCM/NoPadding`), and built-in `TailnetSmartDns` (`100.100.100.100:53` MagicDNS resolver that avoids Tailscale Funnel public IP hijacking).

---

## 🏗️ Architecture / 架构原理

```text
Android Native App (2.3 MB, Kotlin + Compose)          macOS Bridge (User LaunchAgent)
┌────────────────────────────────────────────┐        ┌──────────────────────────────────────────┐
│ • 16kHz DSP AudioRecord (0ms pre-roll)     │  WSS   │ Tailscale Serve (:8444 TLS, tailnet only)│
│ • Dual Volume-Key Rocker State Machine     │ ─────► │   └─► Node.js Server (127.0.0.1:2000)    │
│ • Non-linear Touchpad + Edge Scroll Wheel  │  UDP   │   ┌─► Tailnet HMAC-UDP (:2001 Fast Path) │
│ • 100Hz Gyroscope Air-Mouse (Touch Clutch) │ ─────► │   │     ├─► sox -> BlackHole 2ch -> ASR  │
│ • Four-Key Delete / Word / Line / Undo Bar │ :2001  │   └─────┴─► cgevent_key (CoreGraphics    │
└────────────────────────────────────────────┘        │             Coalesced Keys, Mouse & Halo)│
                                                      └──────────────────────────────────────────┘
```

*(A zero-install Web/PWA client at `public/index.html` is also included for iOS Safari / desktop browsers.)*

---

## 🚀 Quick Start / 快速部署

### 1. macOS Prerequisites / Mac 端依赖

```bash
brew install node sox switchaudio-osx blackhole-2ch
```

*(Install your preferred macOS voice input method such as ChatFly / Chatterfly or enable macOS Dictation with trigger key `Fn`.)*

### 2. Configure & Start Mac Bridge / 配置并启动服务端

```bash
git clone https://github.com/HectorSaint/vibe-voice-airmouse.git
cd vibe-voice-airmouse

mkdir -p ~/.config/vibe-voice-button
cp config.example.json ~/.config/vibe-voice-button/config.json
chmod 600 ~/.config/vibe-voice-button/config.json

# Generate a 256-bit random token and edit ~/.config/vibe-voice-button/config.json
openssl rand -hex 32
```

Compile the native macOS helpers, grant Accessibility permission once, and start the LaunchAgent + Tailscale Serve:

```bash
./scripts/build.sh
./scripts/grant-accessibility.sh   # Enable VibeVoiceBridge.app in System Settings -> Privacy & Security -> Accessibility
./scripts/start.sh
./scripts/status.sh
```

### 3. Build & Install Native Android App / 编译并安装原生安卓端

Requires JDK 17+ and Android SDK (`compileSdk 35`):

```bash
cd android
./gradlew testDebugUnitTest assembleRelease
cd ..

# One-step ADB install + zero-logcat hardware-Keystore pairing:
./scripts/install-android.sh <device_serial_or_tailscale_ip:5555>
```

---

## 🧪 Running Tests / 运行测试

```bash
# macOS server unit tests (delete actions, WS pointer fast-path, 0-loss audio pre-roll)
node --test test/server-delete.test.js

# Android JVM unit tests (VolumeKeyController, PointerAcceleration, TailnetSmartDns, WS client)
cd android && ./gradlew testDebugUnitTest
```

---

## 🙏 Credits & License

Originally inspired by and forked from [schummiking/vibe-coding-magic-button](https://github.com/schummiking/vibe-coding-magic-button), substantially re-architected with non-root CoreGraphics injection, WebSocket 16kHz pre-roll streaming, security hardening, multi-granularity editing, native Android Jetpack Compose client, touchpad acceleration (inspired by KDE Connect), and 100Hz gyro air-mouse.

Released under the [MIT License](LICENSE).
