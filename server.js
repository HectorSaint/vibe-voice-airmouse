#!/usr/bin/env node
'use strict';

const http = require('http');
const https = require('https');
const dgram = require('dgram');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { spawn, execFileSync } = require('child_process');
const os = require('os');

// ─── Config ───
const HOME = os.homedir();
const CONFIG_DIR = process.env.VIBE_CONFIG_DIR || path.join(HOME, '.config', 'vibe-voice-button');
const CONFIG_PATH = process.env.VIBE_CONFIG_PATH || path.join(CONFIG_DIR, 'config.json');
const MAX_AUDIO_CHUNK_BYTES = 1024 * 1024; // 1 MB cap per POST /audio or WS frame
const ALLOWED_SAMPLE_RATES = new Set([16000, 24000, 44100, 48000]);

function loadConfig() {
  if (!fs.existsSync(CONFIG_PATH)) {
    console.error(`[Config] Missing config file: ${CONFIG_PATH}`);
    process.exit(1);
  }
  const raw = fs.readFileSync(CONFIG_PATH, 'utf8');
  const cfg = JSON.parse(raw);
  if (!cfg.authToken || typeof cfg.authToken !== 'string' || cfg.authToken.length < 32) {
    console.error('[Config] authToken must be at least 32 characters');
    process.exit(1);
  }
  return {
    host: cfg.host || '127.0.0.1',
    port: Number(cfg.port || 2000),
    udpPort: Number(cfg.udpPort !== undefined ? cfg.udpPort : (process.env.VIBE_UDP_PORT || 2001)),
    tls: Boolean(cfg.tls),
    certFile: cfg.certFile || path.join(__dirname, 'certs/cert.pem'),
    keyFile: cfg.keyFile || path.join(__dirname, 'certs/key.pem'),
    deviceId: cfg.deviceId || os.hostname(),
    deviceName: cfg.deviceName || os.hostname(),
    keyBackend: cfg.keyBackend || 'auto', // cgevent | vhid | auto
    triggerKey: cfg.triggerKey || 'fn',
    audioDevice: cfg.audioDevice || 'iFlyrecAudioDevice',
    autoSwitchInput: cfg.autoSwitchInput !== false,
    authToken: cfg.authToken,
    allowedOrigins: Array.isArray(cfg.allowedOrigins) ? cfg.allowedOrigins : [],
    allowedClientIps: Array.isArray(cfg.allowedClientIps) ? cfg.allowedClientIps : [],
    targets: Array.isArray(cfg.targets) ? cfg.targets : [],
    watchdogTimeoutMs: Number(cfg.watchdogTimeoutMs || 8000),
    maxRecordingMs: Number(cfg.maxRecordingMs || 180000),
    soxBin: cfg.soxBin || findBin(['/opt/homebrew/bin/sox', '/usr/local/bin/sox', 'sox']),
    switchAudioBin: cfg.switchAudioBin || findBin(['/opt/homebrew/bin/SwitchAudioSource', '/usr/local/bin/SwitchAudioSource', 'SwitchAudioSource']),
  };
}

function findBin(candidates) {
  for (const c of candidates) {
    if (c.includes('/')) {
      if (fs.existsSync(c)) return c;
    } else {
      return c;
    }
  }
  return candidates[candidates.length - 1];
}

const config = loadConfig();
const tokenBuf = Buffer.from(config.authToken, 'utf8');

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

// ─── Key Backend (cgevent default for Chatterfly; vhid optional for Typeless/Karabiner) ───
function resolveKeyBackend() {
  if (config.keyBackend === 'vhid') return 'vhid';
  if (config.keyBackend === 'cgevent') return 'cgevent';
  // auto: use vhid only if running as root and Karabiner vhidd_server exists
  if (process.getuid && process.getuid() === 0 &&
      fs.existsSync('/Library/Application Support/org.pqrs/tmp/rootonly/vhidd_server')) {
    return 'vhid';
  }
  return 'cgevent';
}

const activeKeyBackend = resolveKeyBackend();
let keyProc = null;
let keyReady = false;
let accessibilityStatus = { ax: activeKeyBackend === 'vhid', post: activeKeyBackend === 'vhid' };

function initKeyHelper() {
  if (keyProc && !keyProc.killed) return;
  keyReady = false;

  const bin = process.env.VIBE_KEY_BIN || (activeKeyBackend === 'vhid'
    ? path.join(__dirname, 'vhid_key')
    : path.join(__dirname, 'cgevent_key'));
  const args = activeKeyBackend === 'vhid' ? [] : [config.triggerKey];

  keyProc = spawn(bin, args, { stdio: ['pipe', 'ignore', 'pipe'] });

  let stderrBuf = '';
  keyProc.stderr.on('data', d => {
    const text = d.toString();
    stderrBuf += text;
    while (stderrBuf.includes('\n')) {
      const idx = stderrBuf.indexOf('\n');
      const line = stderrBuf.slice(0, idx).trim();
      stderrBuf = stderrBuf.slice(idx + 1);
      if (line.includes('Keyboard ready')) {
        keyReady = true;
      }
      const m = line.match(/ax=(\d)\s+post=(\d)/);
      const isStatusPoll = line.startsWith('[cgevent_key] status ');
      if (m) {
        const nextAx = m[1] === '1';
        const nextPost = m[2] === '1';
        const changed = nextAx !== accessibilityStatus.ax || nextPost !== accessibilityStatus.post;
        accessibilityStatus = { ax: nextAx, post: nextPost };
        if (!isStatusPoll || changed) {
          process.stderr.write(`${line}\n`);
        }
      } else if (line) {
        process.stderr.write(`${line}\n`);
      }
    }
  });

  keyProc.on('error', e => {
    console.error(`[Key:${activeKeyBackend}] spawn error:`, e.message);
  });

  keyProc.on('close', code => {
    console.log(`[Key:${activeKeyBackend}] exited (${code})`);
    keyProc = null;
    keyReady = false;
  });
}

async function waitForKeyReady(timeoutMs = 5000) {
  initKeyHelper();
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (keyReady && keyProc && keyProc.stdin.writable) return true;
    if (!keyProc || keyProc.killed) initKeyHelper();
    await sleep(50);
  }
  console.warn(`[Key:${activeKeyBackend}] ready timeout`);
  return false;
}

async function sendKeyCommand(cmd) {
  const ready = await waitForKeyReady();
  if (!ready || !keyProc || !keyProc.stdin.writable) {
    console.error(`[Key:${activeKeyBackend}] unable to send ${cmd}`);
    return false;
  }
  keyProc.stdin.write(`${cmd}\n`);
  return true;
}

function isKeyTrusted() {
  if (activeKeyBackend === 'vhid') return true;
  return Boolean(accessibilityStatus.ax && accessibilityStatus.post);
}

// ─── Audio Routing (Virtual Input Auto-Switch + Idle-Exit SoX) ───
let savedOriginalInput = null;
let restoreInputTimer = null;
let stopSoxTimer = null;
let soxProc = null;
let soxSampleRate = 16000;
let sessionSampleRate = 16000;
let sessionAudioBytes = 0;

function parseSampleRate(raw, fallback = 48000) {
  const n = Number(raw);
  return ALLOWED_SAMPLE_RATES.has(n) ? n : fallback;
}

function getCurrentInputDevice() {
  try {
    return execFileSync(config.switchAudioBin, ['-c', '-t', 'input'], { encoding: 'utf8', timeout: 2000 }).trim();
  } catch (e) {
    console.warn('[Audio] Failed to read current input device:', e.message);
    return null;
  }
}

function setInputDevice(deviceName) {
  try {
    execFileSync(config.switchAudioBin, ['-t', 'input', '-s', deviceName], { encoding: 'utf8', timeout: 2000 });
    return true;
  } catch (e) {
    console.error(`[Audio] Failed to switch input to "${deviceName}":`, e.message);
    return false;
  }
}

function switchToVirtualInput() {
  if (!config.autoSwitchInput) return true;
  if (restoreInputTimer) {
    clearTimeout(restoreInputTimer);
    restoreInputTimer = null;
  }
  const cur = getCurrentInputDevice();
  if (cur && cur !== config.audioDevice) {
    savedOriginalInput = cur;
  }
  if (cur === config.audioDevice) return true;
  const ok = setInputDevice(config.audioDevice);
  if (ok) {
    console.log(`[Audio] Input switched: "${savedOriginalInput || 'unknown'}" -> "${config.audioDevice}"`);
  }
  return ok;
}

function scheduleRestoreInput(delayMs = 700) {
  if (!config.autoSwitchInput) return;
  if (restoreInputTimer) clearTimeout(restoreInputTimer);
  restoreInputTimer = setTimeout(() => {
    restoreInputTimer = null;
    if (recording) return;
    if (savedOriginalInput && savedOriginalInput !== config.audioDevice) {
      const ok = setInputDevice(savedOriginalInput);
      if (ok) {
        console.log(`[Audio] Input restored -> "${savedOriginalInput}"`);
      }
      savedOriginalInput = null;
    }
  }, delayMs);
}

function restoreInputImmediately() {
  if (!config.autoSwitchInput) return;
  if (restoreInputTimer) {
    clearTimeout(restoreInputTimer);
    restoreInputTimer = null;
  }
  if (savedOriginalInput && savedOriginalInput !== config.audioDevice) {
    setInputDevice(savedOriginalInput);
    console.log(`[Audio] Input restored immediately -> "${savedOriginalInput}"`);
    savedOriginalInput = null;
  }
}

function ensureAudio(sampleRate = sessionSampleRate) {
  if (stopSoxTimer) {
    clearTimeout(stopSoxTimer);
    stopSoxTimer = null;
  }
  const rate = parseSampleRate(sampleRate, 16000);
  if (soxProc && !soxProc.killed && soxProc.stdin.writable) {
    if (soxSampleRate === rate) return;
    stopSox();
  }
  soxSampleRate = rate;
  const bufSize = rate <= 16000 ? '2048' : '4096';
  soxProc = spawn(config.soxBin, [
    '-q',
    '--buffer', bufSize,
    '-t', 'raw', '-r', String(rate), '-e', 'signed-integer', '-b', '16', '-c', '1',
    '-', '-t', 'coreaudio', config.audioDevice
  ], { stdio: ['pipe', 'ignore', 'pipe'] });

  soxProc.stderr.on('data', d => {
    const m = d.toString().trim();
    if (m && !m.startsWith('In:')) console.log('[sox]', m);
  });
  soxProc.on('error', e => {
    console.error('[sox] error:', e.message);
    soxProc = null;
  });
  soxProc.on('close', () => {
    console.log('[sox] exited (idle)');
    soxProc = null;
  });
  console.log(`[Audio] sox started -> "${config.audioDevice}" (${rate}Hz)`);
}

function stopSox() {
  if (stopSoxTimer) {
    clearTimeout(stopSoxTimer);
    stopSoxTimer = null;
  }
  if (soxProc) {
    try { soxProc.stdin.end(); } catch {}
    try { soxProc.kill('SIGTERM'); } catch {}
    soxProc = null;
  }
}

function scheduleStopSox(delayMs = 5000) {
  if (stopSoxTimer) clearTimeout(stopSoxTimer);
  stopSoxTimer = setTimeout(() => {
    stopSoxTimer = null;
    if (!recording) {
      stopSox();
    }
  }, delayMs);
}

// ─── Recording State Machine, Pre-Roll Buffer & Playhead Drain ───
let recording = false;
let activeSessionId = null;
let startingSessionId = null;
let preRollChunks = [];
let preRollBytes = 0;
let audioPlayheadEndTime = 0;
let recordingStartedAt = 0;
let lastActivityAt = 0;
let opLock = Promise.resolve();
const MAX_PREROLL_BYTES = 16000 * 2 * 6; // 6s pre-roll cap (192 KB)

function serialized(fn) {
  const next = opLock.then(fn, fn);
  opLock = next.catch(() => {});
  return next;
}

function clearPreRoll() {
  startingSessionId = null;
  preRollChunks = [];
  preRollBytes = 0;
}

function writeAudioToSox(buf, sampleRate = sessionSampleRate, countAsUserAudio = true) {
  if (!buf || !buf.length) return;
  lastActivityAt = Date.now();
  if (countAsUserAudio) {
    sessionAudioBytes += buf.length;
  }
  ensureAudio(sampleRate);
  if (soxProc && soxProc.stdin.writable) {
    try {
      soxProc.stdin.write(buf);
      const durMs = (buf.length / (soxSampleRate * 2)) * 1000;
      audioPlayheadEndTime = Math.max(Date.now(), audioPlayheadEndTime) + durMs;
    } catch {}
  }
}

function acceptAudioChunk(buf, sid, sampleRate) {
  if (!buf || !buf.length) return false;
  if (recording) {
    if (sid && activeSessionId && sid !== activeSessionId) return false;
    writeAudioToSox(buf, sampleRate, true);
    return true;
  }
  if (startingSessionId && (!sid || sid === startingSessionId)) {
    lastActivityAt = Date.now();
    if (preRollBytes + buf.length <= MAX_PREROLL_BYTES) {
      preRollChunks.push(Buffer.from(buf));
      preRollBytes += buf.length;
    }
    return true;
  }
  return false;
}

function beginSessionPreRoll(sid) {
  if (!recording && !startingSessionId && sid) {
    startingSessionId = sid;
    preRollChunks = [];
    preRollBytes = 0;
  }
}

async function startRecording(sessionId, sampleRate = 48000) {
  const targetSid = sessionId || crypto.randomUUID();
  if (!recording) {
    startingSessionId = targetSid;
  }

  if (activeKeyBackend === 'cgevent' && !isKeyTrusted()) {
    await sendKeyCommand('status');
    await sleep(25);
    if (!isKeyTrusted()) {
      clearPreRoll();
      return {
        ok: false,
        status: 503,
        error: 'accessibility_required',
        message: '请在 Mac 系统设置 → 隐私与安全性 → 辅助功能中允许 VibeVoiceBridge，然后重启服务。'
      };
    }
  }

  if (recording) {
    console.log('[State] Previous session still active, cancelling before new start');
    await sendKeyCommand('escape');
    recording = false;
    audioPlayheadEndTime = 0;
    startingSessionId = targetSid;
    await sleep(90);
  }

  sessionSampleRate = parseSampleRate(sampleRate, 48000);
  sessionAudioBytes = 0;
  // Warm up sox before switching input so CoreAudio stream is ready immediately
  ensureAudio(sessionSampleRate);

  if (!switchToVirtualInput()) {
    clearPreRoll();
    return {
      ok: false,
      status: 500,
      error: 'audio_device_error',
      message: `无法切换到虚拟音频设备: ${config.audioDevice}`
    };
  }

  // Give Chatterfly time to bind to the switched default input device
  await sleep(130);

  const ok = await sendKeyCommand('tap');
  if (!ok) {
    clearPreRoll();
    scheduleRestoreInput(200);
    return { ok: false, status: 500, error: 'key_helper_unavailable', message: '按键注入进程未就绪' };
  }

  // Wait briefly for Chatterfly's audio capture session to open
  await sleep(180);

  recording = true;
  activeSessionId = targetSid;
  recordingStartedAt = Date.now();
  lastActivityAt = Date.now();
  audioPlayheadEndTime = Date.now();

  const buffered = preRollChunks;
  const bufferedBytes = preRollBytes;
  clearPreRoll();

  if (buffered.length > 0) {
    // 70ms clean leading silence gives ASR VAD a clean noise-floor onset before pre-buffered syllables
    const leadSilence = Buffer.alloc(Math.round(sessionSampleRate * 2 * 0.07));
    writeAudioToSox(leadSilence, sessionSampleRate, false);
    writeAudioToSox(Buffer.concat(buffered), sessionSampleRate, true);
  }

  console.log(`[Key] START session=${activeSessionId} sr=${sessionSampleRate}Hz preRollBytes=${bufferedBytes}`);
  return { ok: true, recording: true, sessionId: activeSessionId, sampleRate: sessionSampleRate };
}

async function stopRecording(sessionId) {
  if (!recording) {
    clearPreRoll();
    scheduleRestoreInput(300);
    return { ok: true, recording: false, note: 'already_stopped' };
  }
  if (sessionId && activeSessionId && sessionId !== activeSessionId) {
    console.log(`[Key] Ignoring stale STOP for session=${sessionId} (active=${activeSessionId})`);
    return { ok: true, recording: true, ignored: true };
  }

  // Wait for any pre-buffered / queued audio still playing out through sox into CoreAudio,
  // plus 260ms trailing silence so Chatterfly never clips the last word.
  const remainingPlayheadMs = Math.min(3000, Math.max(0, Math.ceil(audioPlayheadEndTime - Date.now())));
  if (soxProc && soxProc.stdin.writable) {
    try {
      const silenceBytes = Math.round(soxSampleRate * 2 * 0.26);
      soxProc.stdin.write(Buffer.alloc(silenceBytes));
    } catch {}
  }
  await sleep(remainingPlayheadMs + 300);
  await sendKeyCommand('tap');
  const durMs = recordingStartedAt ? Date.now() - recordingStartedAt : 0;
  const finalBytes = sessionAudioBytes;
  console.log(`[Key] STOP session=${activeSessionId} dur=${durMs}ms drainWait=${remainingPlayheadMs}ms audioBytes=${finalBytes}`);
  recording = false;
  activeSessionId = null;
  recordingStartedAt = 0;
  audioPlayheadEndTime = 0;
  scheduleRestoreInput(850);
  scheduleStopSox(12000);
  return { ok: true, recording: false, audioBytes: finalBytes };
}

async function cancelRecording({ onlyIfRecording = false, reason = 'user' } = {}) {
  clearPreRoll();
  if (onlyIfRecording && !recording) {
    return { ok: true, recording: false, skipped: true };
  }
  console.log(`[Key] CANCEL/ESCAPE reason=${reason} wasRecording=${recording}`);
  await sendKeyCommand('escape');
  recording = false;
  activeSessionId = null;
  recordingStartedAt = 0;
  audioPlayheadEndTime = 0;
  // Drop any buffered audio so old speech cannot leak into next session
  stopSox();
  scheduleRestoreInput(350);
  return { ok: true, recording: false };
}

const KEY_ACTION_MAX_COUNT = {
  backspace: 25,
  forward_delete: 1,
  delete_word: 10,
  delete_line: 1,
  clear_all: 1,
  undo: 1,
  redo: 1,
  ctrl_w: 1,
  ctrl_u: 1,
  enter: 1,
  escape: 1,
};

function normalizeKeyAction(rawAction, rawCount) {
  const action = typeof rawAction === 'string' ? rawAction.trim().toLowerCase() : '';
  const maxCount = KEY_ACTION_MAX_COUNT[action];
  if (!maxCount) return null;
  let count = 1;
  if (rawCount !== undefined && rawCount !== null && rawCount !== '') {
    const n = Math.floor(Number(rawCount));
    if (Number.isFinite(n)) {
      count = Math.max(1, Math.min(maxCount, n));
    }
  }
  return { action, count };
}

async function executeKeyAction(rawAction, rawCount) {
  const parsed = normalizeKeyAction(rawAction, rawCount);
  if (!parsed) {
    return { ok: false, status: 400, error: 'invalid_action', message: '不支持的按键操作' };
  }
  const { action, count } = parsed;

  if (action === 'escape') {
    return cancelRecording({ onlyIfRecording: false, reason: 'user_escape' });
  }

  if (activeKeyBackend === 'cgevent') {
    await sendKeyCommand('status');
    await sleep(20);
    if (!isKeyTrusted()) {
      return {
        ok: false,
        status: 503,
        error: 'accessibility_required',
        message: '请在 Mac 系统设置 → 隐私与安全性 → 辅助功能中允许 VibeVoiceBridge，然后重启服务。'
      };
    }
  }

  if (recording) {
    return { ok: false, status: 409, error: 'recording_in_progress', message: '请先停止录音再执行编辑或发送' };
  }

  const cmd = (action === 'backspace' || action === 'delete_word')
    ? `${action} ${count}`
    : action;

  console.log(`[Key] ACTION ${cmd}`);
  const ok = await sendKeyCommand(cmd);
  return ok
    ? { ok: true, action, count }
    : { ok: false, status: 500, error: 'key_helper_unavailable' };
}

const MOUSE_BUTTON_ACTIONS = new Set(['click', 'dblclick', 'rclick', 'ldown', 'lup']);
const UDP_BTN_CODES = {
  1: 'click',
  2: 'dblclick',
  3: 'rclick',
  4: 'ldown',
  5: 'lup',
};

function clampNumber(val, minVal, maxVal) {
  const n = Number(val);
  if (!Number.isFinite(n)) return 0;
  return Math.max(minVal, Math.min(maxVal, n));
}

let pendingMoveDx = 0;
let pendingMoveDy = 0;
let pendingScrollDx = 0;
let pendingScrollDy = 0;
let pointerFlushScheduled = false;

function flushPendingPointer() {
  pointerFlushScheduled = false;
  if (!keyReady || !keyProc || !keyProc.stdin.writable) {
    pendingMoveDx = 0;
    pendingMoveDy = 0;
    pendingScrollDx = 0;
    pendingScrollDy = 0;
    return;
  }
  if (pendingMoveDx !== 0 || pendingMoveDy !== 0) {
    const dx = clampNumber(pendingMoveDx, -2400, 2400);
    const dy = clampNumber(pendingMoveDy, -2400, 2400);
    pendingMoveDx = 0;
    pendingMoveDy = 0;
    if (dx !== 0 || dy !== 0) {
      keyProc.stdin.write(`move ${dx.toFixed(2)} ${dy.toFixed(2)}\n`);
    }
  }
  if (pendingScrollDx !== 0 || pendingScrollDy !== 0) {
    const sx = Math.round(clampNumber(pendingScrollDx, -3200, 3200));
    const sy = Math.round(clampNumber(pendingScrollDy, -3200, 3200));
    pendingScrollDx = 0;
    pendingScrollDy = 0;
    if (sx !== 0 || sy !== 0) {
      keyProc.stdin.write(`scroll ${sx} ${sy}\n`);
    }
  }
}

function schedulePointerFlush() {
  if (pointerFlushScheduled) return;
  pointerFlushScheduled = true;
  setImmediate(flushPendingPointer);
}

/**
 * Fast non-blocking pointer injector: coalesces same-tick move/scroll deltas and writes directly
 * to cgevent_key stdin without waiting behind the audio recording opLock.
 */
function dispatchPointerFast(rawType, xVal, yVal, btnVal) {
  if (!isKeyTrusted()) return false;
  initKeyHelper();
  if (!keyReady || !keyProc || !keyProc.stdin.writable) return false;

  if (rawType === 'm' || rawType === 'move') {
    const dx = clampNumber(xVal, -1200, 1200);
    const dy = clampNumber(yVal, -1200, 1200);
    if (dx === 0 && dy === 0) return true;
    pendingMoveDx += dx;
    pendingMoveDy += dy;
    schedulePointerFlush();
    return true;
  }
  if (rawType === 's' || rawType === 'scroll') {
    const dx = Math.round(clampNumber(xVal, -1600, 1600));
    const dy = Math.round(clampNumber(yVal, -1600, 1600));
    if (dx === 0 && dy === 0) return true;
    pendingScrollDx += dx;
    pendingScrollDy += dy;
    schedulePointerFlush();
    return true;
  }
  if (rawType === 'c' || rawType === 'btn') {
    const b = typeof btnVal === 'string' ? btnVal.trim().toLowerCase() : '';
    if (!MOUSE_BUTTON_ACTIONS.has(b)) return false;
    flushPendingPointer();
    keyProc.stdin.write(`${b}\n`);
    return true;
  }
  return false;
}

async function sendEnterKey() {
  return executeKeyAction('enter', 1);
}

// Watchdog: prevent stuck recording or stuck mic on network drop
setInterval(() => {
  if (!recording) return;
  const now = Date.now();
  const idleMs = now - lastActivityAt;
  const totalMs = now - recordingStartedAt;
  if (idleMs > config.watchdogTimeoutMs) {
    console.warn(`[Watchdog] No audio/heartbeat for ${idleMs}ms; auto-cancelling recording`);
    serialized(() => cancelRecording({ onlyIfRecording: true, reason: 'watchdog_idle' }));
  } else if (totalMs > config.maxRecordingMs) {
    console.warn(`[Watchdog] Max recording duration (${totalMs}ms) reached; auto-stopping`);
    serialized(() => stopRecording(activeSessionId));
  }
}, 1000).unref();

// ─── Security Helpers ───
function normalizeIp(ip) {
  if (!ip) return '';
  let s = String(ip).split(',')[0].trim();
  if (s.startsWith('::ffff:')) s = s.slice(7);
  if (s.startsWith('[') && s.includes(']')) s = s.slice(1, s.indexOf(']'));
  return s;
}

function getClientIp(req) {
  const remote = normalizeIp(req.socket.remoteAddress);
  const isLocalProxy = remote === '127.0.0.1' || remote === '::1';
  if (isLocalProxy && req.headers['x-forwarded-for']) {
    return normalizeIp(req.headers['x-forwarded-for']);
  }
  return remote;
}

function isIpAllowed(clientIp) {
  if (!config.allowedClientIps.length) return true;
  if (clientIp === '127.0.0.1' || clientIp === '::1') return true;
  return config.allowedClientIps.includes(clientIp);
}

function verifyTokenString(raw) {
  if (typeof raw !== 'string') return false;
  const provided = Buffer.from(raw.trim(), 'utf8');
  if (provided.length !== tokenBuf.length) return false;
  return crypto.timingSafeEqual(provided, tokenBuf);
}

function verifyBearerToken(req) {
  const auth = req.headers['authorization'] || '';
  if (!auth.startsWith('Bearer ')) return false;
  return verifyTokenString(auth.slice(7));
}

function applyCors(req, res) {
  const origin = req.headers.origin;
  if (!origin) return true;
  if (config.allowedOrigins.includes(origin)) {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Authorization, Content-Type, X-Session-Id, X-Sample-Rate');
    res.setHeader('Access-Control-Max-Age', '600');
    return true;
  }
  return false;
}

function sendJson(res, status, obj) {
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store'
  });
  res.end(JSON.stringify(obj));
}

// ─── HTTP Server ───
const requestHandler = (req, res) => {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'no-referrer');

  const urlObj = new URL(req.url, 'http://localhost');
  const pathname = urlObj.pathname;
  const clientIp = getClientIp(req);

  if (!isIpAllowed(clientIp)) {
    console.warn(`[Security] Blocked unauthorized client IP: ${clientIp} ${req.method} ${pathname}`);
    sendJson(res, 403, { ok: false, error: 'ip_not_allowed' });
    return;
  }

  if (!applyCors(req, res)) {
    console.warn(`[Security] Blocked disallowed Origin: ${req.headers.origin} from ${clientIp}`);
    sendJson(res, 403, { ok: false, error: 'origin_not_allowed' });
    return;
  }

  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    res.end();
    return;
  }

  // Public local/tailnet static assets & liveness
  if (req.method === 'GET' && (pathname === '/' || pathname === '/index.html')) {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-cache' });
    res.end(fs.readFileSync(path.join(__dirname, 'public/index.html')));
    return;
  }
  if (req.method === 'GET' && pathname === '/manifest.webmanifest') {
    res.writeHead(200, { 'Content-Type': 'application/manifest+json; charset=utf-8', 'Cache-Control': 'no-cache' });
    res.end(fs.readFileSync(path.join(__dirname, 'public/manifest.webmanifest')));
    return;
  }
  if (req.method === 'GET' && pathname === '/icon.svg') {
    res.writeHead(200, { 'Content-Type': 'image/svg+xml', 'Cache-Control': 'public, max-age=86400' });
    res.end(fs.readFileSync(path.join(__dirname, 'public/icon.svg')));
    return;
  }
  if (req.method === 'GET' && pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' });
    res.end('ok');
    return;
  }

  // All API, key, session, audio routes require Bearer Token
  if (!verifyBearerToken(req)) {
    console.warn(`[Security] Unauthorized ${req.method} ${pathname} from ${clientIp}`);
    sendJson(res, 401, { ok: false, error: 'unauthorized' });
    return;
  }

  const sessionId = req.headers['x-session-id'] || '';

  if (req.method === 'GET' && (pathname === '/ping' || pathname === '/api/status')) {
    (async () => {
      if (activeKeyBackend === 'cgevent') {
        await sendKeyCommand('status');
        await sleep(25);
      }
      const caps = ['ws_audio', 'ws_key', 'ws_mouse', 'ws_session', 'preroll_v1', 'delete_v1'];
      if (udpBoundPort > 0) caps.push('udp_mouse_v1');
      sendJson(res, 200, {
        ok: true,
        version: '1.5.0',
        capabilities: caps,
        deviceId: config.deviceId,
        deviceName: config.deviceName,
        recording,
        sessionId: activeSessionId,
        keyBackend: activeKeyBackend,
        triggerKey: config.triggerKey,
        audioDevice: config.audioDevice,
        accessibilityTrusted: isKeyTrusted(),
        udpPort: udpBoundPort || 0,
        tailscaleIp: udpBoundHost || findTailscaleIpv4() || null,
        targets: config.targets,
      });
    })();
    return;
  }

  if (req.method === 'POST' && pathname === '/key/start') {
    const reqSampleRate = parseSampleRate(req.headers['x-sample-rate'], 48000);
    beginSessionPreRoll(sessionId);
    serialized(() => startRecording(sessionId, reqSampleRate)).then(result => {
      sendJson(res, result.status || 200, result);
    });
    return;
  }

  if (req.method === 'POST' && pathname === '/key/stop') {
    serialized(() => stopRecording(sessionId)).then(result => {
      sendJson(res, result.status || 200, result);
    });
    return;
  }

  if (req.method === 'POST' && (pathname === '/key/escape' || pathname === '/key/cancel')) {
    const onlyIfRecording = urlObj.searchParams.get('onlyIfRecording') === '1';
    const reason = pathname === '/key/cancel' ? 'client_cancel' : 'user_escape';
    serialized(() => cancelRecording({ onlyIfRecording, reason })).then(result => {
      sendJson(res, result.status || 200, result);
    });
    return;
  }

  if (req.method === 'POST' && pathname === '/key/enter') {
    serialized(() => sendEnterKey()).then(result => {
      sendJson(res, result.status || 200, result);
    });
    return;
  }

  if (req.method === 'POST' && (pathname === '/key/action' || pathname === '/key/backspace' || pathname === '/key/delete')) {
    let bodyBytes = 0;
    const chunks = [];
    let aborted = false;
    req.on('data', chunk => {
      bodyBytes += chunk.length;
      if (bodyBytes > 8192) {
        aborted = true;
        sendJson(res, 413, { ok: false, error: 'payload_too_large' });
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (aborted) return;
      let payload = {};
      if (chunks.length > 0) {
        try {
          payload = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        } catch {
          sendJson(res, 400, { ok: false, error: 'invalid_json' });
          return;
        }
      }
      const fallbackAction = pathname === '/key/backspace' ? 'backspace' : (urlObj.searchParams.get('action') || 'backspace');
      const action = payload.action || fallbackAction;
      const count = payload.count !== undefined ? payload.count : urlObj.searchParams.get('count');
      serialized(() => executeKeyAction(action, count)).then(result => {
        sendJson(res, result.status || 200, result);
      });
    });
    return;
  }

  if (req.method === 'POST' && pathname === '/session/heartbeat') {
    if (recording && (!sessionId || sessionId === activeSessionId)) {
      lastActivityAt = Date.now();
    }
    sendJson(res, 200, { ok: true, recording });
    return;
  }

  if (req.method === 'POST' && pathname === '/audio') {
    let totalBytes = 0;
    const chunks = [];
    let aborted = false;

    req.on('data', chunk => {
      totalBytes += chunk.length;
      if (totalBytes > MAX_AUDIO_CHUNK_BYTES) {
        aborted = true;
        sendJson(res, 413, { ok: false, error: 'chunk_too_large' });
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });

    req.on('end', () => {
      if (aborted) return;
      const reqRate = parseSampleRate(req.headers['x-sample-rate'], sessionSampleRate);
      const buf = Buffer.concat(chunks);
      const accepted = acceptAudioChunk(buf, sessionId, reqRate);
      sendJson(res, 200, accepted ? { ok: true } : { ok: true, dropped: true });
    });
    return;
  }

  sendJson(res, 404, { ok: false, error: 'not_found' });
};

const server = config.tls
  ? https.createServer({
      cert: fs.readFileSync(config.certFile),
      key: fs.readFileSync(config.keyFile),
    }, requestHandler)
  : http.createServer(requestHandler);

// ─── Zero-Dependency RFC 6455 WebSocket Audio Stream (/ws/audio) ───
function wsMakeFrame(opcode, payloadBuf) {
  const payload = Buffer.isBuffer(payloadBuf) ? payloadBuf : Buffer.from(payloadBuf || '');
  const len = payload.length;
  let header;
  if (len < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = len;
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([header, payload]);
}

function wsSendText(socket, obj) {
  if (!socket.writable) return;
  try { socket.write(wsMakeFrame(0x01, Buffer.from(JSON.stringify(obj), 'utf8'))); } catch {}
}

function wsClose(socket, code = 1000) {
  if (socket.writable) {
    const b = Buffer.alloc(2);
    b.writeUInt16BE(code, 0);
    try { socket.write(wsMakeFrame(0x08, b)); } catch {}
  }
  try { socket.end(); } catch {}
}

server.on('upgrade', (req, socket, head) => {
  const urlObj = new URL(req.url, 'http://localhost');
  const clientIp = getClientIp(req);
  const origin = req.headers.origin;

  if (urlObj.pathname !== '/ws/audio') {
    socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
    socket.destroy();
    return;
  }
  if (!isIpAllowed(clientIp)) {
    console.warn(`[Security] Blocked unauthorized WS IP: ${clientIp}`);
    socket.write('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
    socket.destroy();
    return;
  }
  if (origin && !config.allowedOrigins.includes(origin)) {
    console.warn(`[Security] Blocked disallowed WS Origin: ${origin} from ${clientIp}`);
    socket.write('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
    socket.destroy();
    return;
  }
  const wsKey = req.headers['sec-websocket-key'];
  if (!wsKey || (req.headers.upgrade || '').toLowerCase() !== 'websocket') {
    socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
    socket.destroy();
    return;
  }

  const accept = crypto
    .createHash('sha1')
    .update(wsKey + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11')
    .digest('base64');

  socket.setNoDelay(true);
  socket.write(
    'HTTP/1.1 101 Switching Protocols\r\n' +
    'Upgrade: websocket\r\n' +
    'Connection: Upgrade\r\n' +
    `Sec-WebSocket-Accept: ${accept}\r\n\r\n`
  );

  let wsAuthed = false;
  let wsSessionId = '';
  let wsSampleRate = 16000;
  let rxBuf = head && head.length ? Buffer.from(head) : Buffer.alloc(0);

  const authTimer = setTimeout(() => {
    if (!wsAuthed) wsClose(socket, 4401);
  }, 5000);
  authTimer.unref();

  function handleWsFrame(opcode, payload) {
    if (opcode === 0x08) {
      wsClose(socket, 1000);
      return;
    }
    if (opcode === 0x09) {
      if (socket.writable) try { socket.write(wsMakeFrame(0x0a, payload)); } catch {}
      return;
    }
    if (opcode === 0x0a) return;

    if (opcode === 0x01) {
      let msg;
      try { msg = JSON.parse(payload.toString('utf8')); } catch { return; }
      if (msg.type === 'auth') {
        if (!verifyTokenString(msg.token)) {
          console.warn(`[Security] Unauthorized WS auth from ${clientIp}`);
          wsClose(socket, 4401);
          return;
        }
        wsAuthed = true;
        clearTimeout(authTimer);
        if (msg.sessionId) wsSessionId = String(msg.sessionId);
        if (msg.sampleRate) wsSampleRate = parseSampleRate(msg.sampleRate, 16000);
        wsSendText(socket, { type: 'ready', sampleRate: wsSampleRate });
        return;
      }
      if (!wsAuthed) {
        wsClose(socket, 4401);
        return;
      }
      // Ultra-compact pointer frames: {"t":"m","x":12.5,"y":-4.2} | {"t":"s","x":0,"y":-18} | {"t":"c","b":"click"}
      if (msg.t === 'm' || msg.t === 's' || msg.t === 'c') {
        dispatchPointerFast(msg.t, msg.x, msg.y, msg.b);
        return;
      }
      if (msg.type === 'session') {
        wsSessionId = msg.sessionId ? String(msg.sessionId) : '';
        if (msg.sampleRate) wsSampleRate = parseSampleRate(msg.sampleRate, 16000);
        beginSessionPreRoll(wsSessionId);
        return;
      }
      if (msg.type === 'start') {
        wsSessionId = msg.sessionId ? String(msg.sessionId) : crypto.randomUUID();
        if (msg.sampleRate) wsSampleRate = parseSampleRate(msg.sampleRate, 16000);
        beginSessionPreRoll(wsSessionId);
        const sidSnap = wsSessionId;
        const rateSnap = wsSampleRate;
        serialized(() => startRecording(sidSnap, rateSnap)).then(result => {
          wsSendText(socket, {
            type: 'started',
            ok: Boolean(result.ok),
            sessionId: sidSnap,
            sampleRate: rateSnap,
            error: result.error || undefined,
            message: result.message || undefined,
          });
        });
        return;
      }
      if (msg.type === 'stop') {
        const sidSnap = msg.sessionId ? String(msg.sessionId) : wsSessionId;
        serialized(() => stopRecording(sidSnap)).then(result => {
          wsSendText(socket, {
            type: 'stopped',
            ok: Boolean(result.ok),
            sessionId: sidSnap,
            audioBytes: result.audioBytes || 0,
          });
        });
        return;
      }
      if (msg.type === 'cancel') {
        const onlyIfRec = Boolean(msg.onlyIfRecording);
        serialized(() => cancelRecording({ onlyIfRecording: onlyIfRec, reason: 'ws_cancel' })).then(result => {
          wsSendText(socket, {
            type: 'cancelled',
            ok: Boolean(result.ok),
          });
        });
        return;
      }
      if (msg.type === 'ping') {
        if (recording && (!wsSessionId || wsSessionId === activeSessionId)) {
          lastActivityAt = Date.now();
        }
        wsSendText(socket, { type: 'pong', ts: msg.ts || Date.now() });
        return;
      }
      if (msg.type === 'key') {
        const reqId = msg.id ? String(msg.id).slice(0, 48) : null;
        serialized(() => executeKeyAction(msg.action, msg.count)).then(result => {
          wsSendText(socket, {
            type: 'key_ack',
            id: reqId,
            ok: Boolean(result.ok),
            action: result.action || msg.action || '',
            count: result.count || 1,
            error: result.error || undefined,
          });
        });
        return;
      }
      return;
    }

    if (opcode === 0x02) {
      if (!wsAuthed) return;
      acceptAudioChunk(payload, wsSessionId, wsSampleRate);
    }
  }

  function processRxBuffer() {
    while (rxBuf.length >= 2) {
      const b0 = rxBuf[0];
      const b1 = rxBuf[1];
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let payloadLen = b1 & 0x7f;
      let offset = 2;

      if (payloadLen === 126) {
        if (rxBuf.length < 4) return;
        payloadLen = rxBuf.readUInt16BE(2);
        offset = 4;
      } else if (payloadLen === 127) {
        if (rxBuf.length < 10) return;
        const bigLen = rxBuf.readBigUInt64BE(2);
        if (bigLen > BigInt(MAX_AUDIO_CHUNK_BYTES)) {
          wsClose(socket, 1009);
          return;
        }
        payloadLen = Number(bigLen);
        offset = 10;
      }

      if (payloadLen > MAX_AUDIO_CHUNK_BYTES) {
        wsClose(socket, 1009);
        return;
      }

      const maskLen = masked ? 4 : 0;
      const frameTotal = offset + maskLen + payloadLen;
      if (rxBuf.length < frameTotal) return;

      let payload;
      if (masked) {
        const mask = rxBuf.subarray(offset, offset + 4);
        const data = Buffer.from(rxBuf.subarray(offset + 4, frameTotal));
        for (let i = 0; i < data.length; i++) {
          data[i] ^= mask[i & 3];
        }
        payload = data;
      } else {
        payload = Buffer.from(rxBuf.subarray(offset, frameTotal));
      }

      rxBuf = rxBuf.subarray(frameTotal);
      handleWsFrame(opcode, payload);
    }
  }

  socket.on('data', chunk => {
    rxBuf = rxBuf.length ? Buffer.concat([rxBuf, chunk]) : chunk;
    processRxBuffer();
  });
  socket.on('error', () => { clearTimeout(authTimer); });
  socket.on('close', () => { clearTimeout(authTimer); });

  if (rxBuf.length) processRxBuffer();
});

// ─── Authenticated UDP Fast Pointer Channel (Tailnet-Only, 32B HMAC-SHA256 + Anti-Replay) ───
let udpServer = null;
let udpBoundHost = null;
let udpBoundPort = 0;
const udpClientStates = new Map(); // clientNonce(uint32) -> { maxSeq, mask, lastPongAt }

function isTailscaleCgnatIpv4(ip) {
  if (!ip || typeof ip !== 'string') return false;
  const parts = ip.split('.').map(Number);
  if (parts.length !== 4 || parts.some(n => !Number.isInteger(n) || n < 0 || n > 255)) return false;
  return parts[0] === 100 && parts[1] >= 64 && parts[1] <= 127;
}

function findTailscaleIpv4() {
  if (process.env.VIBE_UDP_HOST) return process.env.VIBE_UDP_HOST.trim();
  const nets = os.networkInterfaces();
  const entries = Object.entries(nets);
  // Prefer utun* / tailscale* interfaces first
  entries.sort(([a], [b]) => {
    const aPri = a.startsWith('utun') || a.startsWith('tailscale') ? 0 : 1;
    const bPri = b.startsWith('utun') || b.startsWith('tailscale') ? 0 : 1;
    return aPri - bPri;
  });
  for (const [, addrs] of entries) {
    if (!Array.isArray(addrs)) continue;
    for (const info of addrs) {
      const fam = info.family === 4 || info.family === 'IPv4';
      if (fam && !info.internal && isTailscaleCgnatIpv4(info.address)) {
        return info.address;
      }
    }
  }
  return null;
}

function sendUdpPong(sock, rinfo, clientNonce, seq) {
  const pong = Buffer.alloc(12);
  pong[0] = 0x56;
  pong[1] = 0x56;
  pong[2] = 0x80;
  pong[3] = 0x00;
  pong.writeUInt32BE(clientNonce >>> 0, 4);
  pong.writeUInt32BE(seq >>> 0, 8);
  try { sock.send(pong, rinfo.port, rinfo.address); } catch {}
}

function checkAndRecordUdpSeq(clientNonce, seq) {
  let st = udpClientStates.get(clientNonce);
  if (!st) {
    if (udpClientStates.size >= 8) {
      const oldestKey = udpClientStates.keys().next().value;
      udpClientStates.delete(oldestKey);
    }
    st = { maxSeq: seq, mask: 1, lastPongAt: 0 };
    udpClientStates.set(clientNonce, st);
    return st;
  }
  if (seq > st.maxSeq) {
    const shift = seq - st.maxSeq;
    st.mask = shift >= 24 ? 1 : (((st.mask << shift) | 1) & 0xffffff);
    st.maxSeq = seq;
    return st;
  }
  const age = st.maxSeq - seq;
  // Drop packets older than 24 frames (~330ms) so delayed cellular bursts never cause rubber-banding
  if (age >= 24) return null;
  const bit = 1 << age;
  if ((st.mask & bit) !== 0) return null; // duplicate replay
  st.mask |= bit;
  return st;
}

function ensureUdpBound() {
  if (shuttingDown || config.udpPort <= 0) return;
  const targetHost = findTailscaleIpv4();
  if (!targetHost) return;
  if (udpServer && udpBoundHost === targetHost && udpBoundPort > 0) return;

  if (udpServer) {
    try { udpServer.close(); } catch {}
    udpServer = null;
    udpBoundHost = null;
    udpBoundPort = 0;
  }

  const sock = dgram.createSocket('udp4');
  sock.on('error', err => {
    console.warn(`[UDP] Socket error on ${targetHost}:${config.udpPort}:`, err.message);
    if (udpServer === sock) {
      udpServer = null;
      udpBoundHost = null;
      udpBoundPort = 0;
    }
    try { sock.close(); } catch {}
  });

  sock.on('message', (msg, rinfo) => {
    if (msg.length !== 32 || msg[0] !== 0x56 || msg[1] !== 0x56) return;
    const clientIp = normalizeIp(rinfo.address);
    if (!isIpAllowed(clientIp)) return;

    const tsSec = msg.readUInt32BE(12);
    const nowSec = Math.floor(Date.now() / 1000);
    if (Math.abs(nowSec - tsSec) > 60) return;

    const expectedMac = crypto.createHmac('sha256', tokenBuf).update(msg.subarray(0, 24)).digest();
    if (!crypto.timingSafeEqual(msg.subarray(24, 32), expectedMac.subarray(0, 8))) return;

    const op = msg[2];
    const btnCode = msg[3];
    const clientNonce = msg.readUInt32BE(4);
    const seq = msg.readUInt32BE(8);

    if (op === 0) {
      // Authenticated UDP reachability/RTT probe
      sendUdpPong(sock, rinfo, clientNonce, seq);
      return;
    }

    const st = checkAndRecordUdpSeq(clientNonce, seq);
    if (!st) return;

    const nowMs = Date.now();
    if (nowMs - st.lastPongAt > 2000) {
      st.lastPongAt = nowMs;
      sendUdpPong(sock, rinfo, clientNonce, seq);
    }

    if (op === 1) {
      dispatchPointerFast('m', msg.readFloatBE(16), msg.readFloatBE(20), null);
    } else if (op === 2) {
      dispatchPointerFast('s', msg.readFloatBE(16), msg.readFloatBE(20), null);
    } else if (op === 3) {
      const btnName = UDP_BTN_CODES[btnCode];
      if (btnName) dispatchPointerFast('c', 0, 0, btnName);
    }
  });

  sock.bind(config.udpPort, targetHost, () => {
    udpServer = sock;
    udpBoundHost = targetHost;
    udpBoundPort = sock.address().port;
    console.log(`⚡ UDP fast pointer channel bound on ${udpBoundHost}:${udpBoundPort}`);
  });
}

setInterval(ensureUdpBound, 15000).unref();

// ─── Startup & Graceful Shutdown ───
process.on('uncaughtException', err => {
  if (err && err.code === 'EPIPE') return;
  console.error('[Fatal]', err);
  cleanupAndExit(1);
});

let shuttingDown = false;
function cleanupAndExit(code) {
  if (shuttingDown) return;
  shuttingDown = true;
  console.log('[Shutdown] Cleaning up recording, keys, audio...');
  if (recording && keyProc && keyProc.stdin.writable) {
    try { keyProc.stdin.write('escape\n'); } catch {}
  } else if (keyProc && keyProc.stdin.writable) {
    try { keyProc.stdin.write('release\n'); } catch {}
  }
  stopSox();
  restoreInputImmediately();
  if (udpServer) {
    try { udpServer.close(); } catch {}
    udpServer = null;
  }
  setTimeout(() => {
    if (keyProc) { try { keyProc.kill('SIGTERM'); } catch {} }
    try { server.close(); } catch {}
    process.exit(code);
  }, 150);
}

process.on('SIGINT', () => cleanupAndExit(0));
process.on('SIGTERM', () => cleanupAndExit(0));

if (activeKeyBackend === 'vhid' && process.getuid && process.getuid() !== 0) {
  console.error('[Key] vhid backend requires root privileges; use keyBackend="cgevent" for non-root Chatterfly mode.');
  process.exit(1);
}

ensureUdpBound();
server.listen(config.port, config.host, () => {
  initKeyHelper();
  const proto = config.tls ? 'https' : 'http';
  console.log(`✅ Vibe Voice Bridge (${config.deviceName}) listening on ${proto}://${config.host}:${config.port}`);
  console.log(`⌨️  Key backend: ${activeKeyBackend} (trigger=${config.triggerKey})`);
  console.log(`🎤 Audio loopback device: ${config.audioDevice} (autoSwitchInput=${config.autoSwitchInput})`);
  console.log(`🔒 Auth: Bearer token + ${config.allowedClientIps.length} allowed IPs + ${config.allowedOrigins.length} allowed origins`);
});
