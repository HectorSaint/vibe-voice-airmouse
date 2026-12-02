'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const dgram = require('dgram');
const crypto = require('crypto');
const { spawn } = require('child_process');

const PROJECT_DIR = path.resolve(__dirname, '..');
const TEST_TOKEN = 't'.repeat(64);

function makeTempEnv(port) {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'vibe-voice-test-'));
  const keyLogPath = path.join(tmpDir, 'key-commands.log');
  const mockKeyBin = path.join(tmpDir, 'cgevent_key');

  const mockSoxBin = path.join(tmpDir, 'mock_sox');
  const soxBytesPath = path.join(tmpDir, 'sox-bytes.count');
  fs.writeFileSync(
    mockSoxBin,
    `#!${process.execPath}
const fs = require('fs');
let total = 0;
process.stdin.on('data', chunk => {
  total += chunk.length;
  fs.writeFileSync(${JSON.stringify(soxBytesPath)}, String(total));
});
process.stdin.resume();
`,
    { mode: 0o755 }
  );

  // Copy server.js into temp dir or use VIBE_KEY_BIN override if supported
  fs.writeFileSync(
    mockKeyBin,
    `#!${process.execPath}
const fs = require('fs');
const readline = require('readline');
process.stderr.write('[cgevent_key] Keyboard ready (key=fn ax=1 post=1)\\n');
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', line => {
  if (line === 'status') {
    process.stderr.write('[cgevent_key] status ax=1 post=1 key=fn\\n');
    return;
  }
  fs.appendFileSync(${JSON.stringify(keyLogPath)}, line + '\\n');
});
`,
    { mode: 0o755 }
  );

  const cfgPath = path.join(tmpDir, 'config.json');
  fs.writeFileSync(
    cfgPath,
    JSON.stringify({
      host: '127.0.0.1',
      port,
      tls: false,
      deviceId: 'test-mac',
      deviceName: 'Test Mac',
      keyBackend: 'cgevent',
      triggerKey: 'fn',
      audioDevice: 'BlackHole 2ch',
      autoSwitchInput: false,
      soxBin: mockSoxBin,
      authToken: TEST_TOKEN,
      allowedOrigins: ['https://my-mac.example.ts.net:8444'],
      allowedClientIps: ['127.0.0.1'],
      targets: [],
    }),
    { mode: 0o600 }
  );

  return { tmpDir, cfgPath, mockKeyBin, keyLogPath, soxBytesPath };
}

function httpRequest(port, method, urlPath, bodyObj = null, token = TEST_TOKEN) {
  return new Promise((resolve, reject) => {
    const body = bodyObj ? Buffer.from(JSON.stringify(bodyObj), 'utf8') : null;
    const headers = {};
    if (token) headers['Authorization'] = `Bearer ${token}`;
    if (body) {
      headers['Content-Type'] = 'application/json';
      headers['Content-Length'] = body.length;
    }
    const req = http.request({ host: '127.0.0.1', port, method, path: urlPath, headers }, res => {
      const chunks = [];
      res.on('data', c => chunks.push(c));
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString('utf8');
        let json = null;
        try { json = JSON.parse(text); } catch {}
        resolve({ status: res.statusCode, text, json });
      });
    });
    req.on('error', reject);
    if (body) req.write(body);
    req.end();
  });
}

function maskWsFrame(opcode, payloadBuf) {
  const mask = crypto.randomBytes(4);
  const len = payloadBuf.length;
  let header;
  if (len < 126) {
    header = Buffer.alloc(6);
    header[0] = 0x80 | opcode;
    header[1] = 0x80 | len;
    mask.copy(header, 2);
  } else {
    header = Buffer.alloc(8);
    header[0] = 0x80 | opcode;
    header[1] = 0x80 | 126;
    header.writeUInt16BE(len, 2);
    mask.copy(header, 4);
  }
  const masked = Buffer.from(payloadBuf);
  for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i & 3];
  return Buffer.concat([header, masked]);
}

test('POST /key/action and WebSocket key actions dispatch delete, word-delete, line-delete, clear-all, and undo', async t => {
  const port = 29400 + Math.floor(Math.random() * 400);
  const { tmpDir, cfgPath, mockKeyBin, keyLogPath } = makeTempEnv(port);

  const proc = spawn(process.execPath, [path.join(PROJECT_DIR, 'server.js')], {
    env: {
      ...process.env,
      VIBE_CONFIG_PATH: cfgPath,
      VIBE_KEY_BIN: mockKeyBin,
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  t.after(async () => {
    try { proc.kill('SIGTERM'); } catch {}
    await new Promise(r => setTimeout(r, 220));
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  // Wait for server readiness
  for (let i = 0; i < 40; i++) {
    try {
      const h = await httpRequest(port, 'GET', '/health', null, null);
      if (h.status === 200) break;
    } catch {}
    await new Promise(r => setTimeout(r, 50));
  }

  // 1. Check /api/status capabilities include delete_v1 & ws_key
  const st = await httpRequest(port, 'GET', '/api/status');
  assert.equal(st.status, 200);
  assert.ok(Array.isArray(st.json?.capabilities), 'status must expose capabilities array');
  assert.ok(st.json.capabilities.includes('delete_v1'));
  assert.ok(st.json.capabilities.includes('ws_key'));

  // 2. Reject invalid action
  const bad = await httpRequest(port, 'POST', '/key/action', { action: 'rm_rf' });
  assert.equal(bad.status, 400);

  // 3. Test HTTP delete actions + count clamping
  for (const reqBody of [
    { action: 'backspace', count: 1 },
    { action: 'backspace', count: 99 }, // must clamp to 25
    { action: 'delete_word', count: 2 },
    { action: 'delete_line' },
    { action: 'clear_all' },
    { action: 'undo' },
  ]) {
    const r = await httpRequest(port, 'POST', '/key/action', reqBody);
    assert.equal(r.status, 200);
    assert.equal(r.json?.ok, true);
  }

  // 4. Test low-latency WebSocket key action
  await new Promise((resolve, reject) => {
    const req = http.request({
      host: '127.0.0.1',
      port,
      path: '/ws/audio',
      headers: {
        Connection: 'Upgrade',
        Upgrade: 'websocket',
        'Sec-WebSocket-Version': '13',
        'Sec-WebSocket-Key': crypto.randomBytes(16).toString('base64'),
      },
    });
    req.on('upgrade', (_res, socket) => {
      let buf = Buffer.alloc(0);
      socket.on('data', chunk => {
        buf = Buffer.concat([buf, chunk]);
        while (buf.length >= 2) {
          const len = buf[1] & 0x7f;
          if (buf.length < 2 + len) return;
          const payload = buf.subarray(2, 2 + len).toString('utf8');
          buf = buf.subarray(2 + len);
          const msg = JSON.parse(payload);
          if (msg.type === 'ready') {
            socket.write(
              maskWsFrame(0x01, Buffer.from(JSON.stringify({ type: 'key', action: 'backspace', count: 3, id: 'k1' })))
            );
            socket.write(
              maskWsFrame(0x01, Buffer.from(JSON.stringify({ t: 'm', x: 14.5, y: -6.25 })))
            );
            socket.write(
              maskWsFrame(0x01, Buffer.from(JSON.stringify({ t: 's', x: 0, y: -32 })))
            );
            socket.write(
              maskWsFrame(0x01, Buffer.from(JSON.stringify({ t: 'c', b: 'click' })))
            );
          } else if (msg.type === 'key_ack' && msg.id === 'k1') {
            assert.equal(msg.ok, true);
            assert.equal(msg.action, 'backspace');
            assert.equal(msg.count, 3);
            socket.end();
            resolve();
          }
        }
      });
      socket.write(
        maskWsFrame(0x01, Buffer.from(JSON.stringify({ type: 'auth', token: TEST_TOKEN, sampleRate: 16000 })))
      );
    });
    req.on('error', reject);
    req.end();
  });

  await new Promise(r => setTimeout(r, 80));
  const logged = fs.readFileSync(keyLogPath, 'utf8').trim().split('\n');
  assert.deepEqual(logged, [
    'backspace 1',
    'backspace 25',
    'delete_word 2',
    'delete_line',
    'clear_all',
    'undo',
    'move 14.50 -6.25',
    'scroll 0 -32',
    'click',
    'backspace 3',
  ]);

  // 5. Test zero-wait WS start + immediate t=0ms pre-roll audio frames (zero dropped bytes!)
  const stopMsg = await new Promise((resolve, reject) => {
    const req = http.request({
      host: '127.0.0.1',
      port,
      path: '/ws/audio',
      headers: {
        Connection: 'Upgrade',
        Upgrade: 'websocket',
        'Sec-WebSocket-Version': '13',
        'Sec-WebSocket-Key': crypto.randomBytes(16).toString('base64'),
      },
    });
    req.on('upgrade', (_res, socket) => {
      let buf = Buffer.alloc(0);
      socket.on('data', chunk => {
        buf = Buffer.concat([buf, chunk]);
        while (buf.length >= 2) {
          let payloadLen = buf[1] & 0x7f;
          let off = 2;
          if (payloadLen === 126) {
            if (buf.length < 4) return;
            payloadLen = buf.readUInt16BE(2);
            off = 4;
          }
          if (buf.length < off + payloadLen) return;
          const payload = buf.subarray(off, off + payloadLen).toString('utf8');
          buf = buf.subarray(off + payloadLen);
          const msg = JSON.parse(payload);
          if (msg.type === 'ready') {
            // Fire WS start AND immediately push 3 binary PCM frames (6144 bytes) at t=0ms
            // BEFORE startRecording finishes its ~330ms sleep!
            socket.write(
              maskWsFrame(0x01, Buffer.from(JSON.stringify({ type: 'start', sessionId: 'preroll-1', sampleRate: 16000 })))
            );
            for (let i = 0; i < 3; i++) {
              socket.write(maskWsFrame(0x02, Buffer.alloc(2048, i + 1)));
            }
          } else if (msg.type === 'started') {
            // Push 1 more frame after started, then stop
            socket.write(maskWsFrame(0x02, Buffer.alloc(2048, 9)));
            socket.write(maskWsFrame(0x01, Buffer.from(JSON.stringify({ type: 'stop', sessionId: 'preroll-1' }))));
          } else if (msg.type === 'stopped') {
            socket.end();
            resolve(msg);
          }
        }
      });
      socket.write(
        maskWsFrame(0x01, Buffer.from(JSON.stringify({ type: 'auth', token: TEST_TOKEN, sampleRate: 16000 })))
      );
    });
    req.on('error', reject);
    req.end();
  });

  // All 4 frames (4 * 2048 = 8192 bytes) MUST be preserved with zero pre-roll loss!
  assert.equal(stopMsg.ok, true);
  assert.equal(stopMsg.audioBytes, 8192);
});

function buildUdpPacket({ op, btnCode = 0, clientNonce = 0x12345678, seq = 1, tsSec = Math.floor(Date.now() / 1000), dx = 0, dy = 0, token = TEST_TOKEN }) {
  const pkt = Buffer.alloc(32);
  pkt[0] = 0x56;
  pkt[1] = 0x56;
  pkt[2] = op & 0xff;
  pkt[3] = btnCode & 0xff;
  pkt.writeUInt32BE(clientNonce >>> 0, 4);
  pkt.writeUInt32BE(seq >>> 0, 8);
  pkt.writeUInt32BE(tsSec >>> 0, 12);
  pkt.writeFloatBE(dx, 16);
  pkt.writeFloatBE(dy, 20);
  const mac = crypto.createHmac('sha256', Buffer.from(token, 'utf8')).update(pkt.subarray(0, 24)).digest();
  mac.copy(pkt, 24, 0, 8);
  return pkt;
}

test('UDP fast pointer channel authenticates HMAC, answers PING->PONG, coalesces bursts, and rejects replays', async t => {
  const port = 29850 + Math.floor(Math.random() * 400);
  const udpPort = port + 1000;
  const { tmpDir, cfgPath, mockKeyBin, keyLogPath } = makeTempEnv(port);

  const proc = spawn(process.execPath, [path.join(PROJECT_DIR, 'server.js')], {
    env: {
      ...process.env,
      VIBE_CONFIG_PATH: cfgPath,
      VIBE_KEY_BIN: mockKeyBin,
      VIBE_UDP_HOST: '127.0.0.1',
      VIBE_UDP_PORT: String(udpPort),
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  t.after(async () => {
    try { proc.kill('SIGTERM'); } catch {}
    await new Promise(r => setTimeout(r, 220));
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  for (let i = 0; i < 40; i++) {
    try {
      const h = await httpRequest(port, 'GET', '/health', null, null);
      if (h.status === 200) break;
    } catch {}
    await new Promise(r => setTimeout(r, 50));
  }

  const st = await httpRequest(port, 'GET', '/api/status');
  assert.equal(st.status, 200);
  assert.ok(st.json?.capabilities.includes('udp_mouse_v1'), 'status must include udp_mouse_v1');
  assert.equal(st.json?.udpPort, udpPort);
  assert.equal(st.json?.tailscaleIp, '127.0.0.1');

  const client = dgram.createSocket('udp4');
  t.after(() => { try { client.close(); } catch {} });

  // 1. Verify PING -> 12-byte PONG
  const pongBuf = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('UDP PONG timeout')), 1500);
    client.once('message', msg => {
      clearTimeout(timer);
      resolve(msg);
    });
    const pingPkt = buildUdpPacket({ op: 0, clientNonce: 0xAABBCCDD, seq: 1 });
    client.send(pingPkt, udpPort, '127.0.0.1', err => { if (err) reject(err); });
  });
  assert.equal(pongBuf.length, 12);
  assert.equal(pongBuf[0], 0x56);
  assert.equal(pongBuf[1], 0x56);
  assert.equal(pongBuf[2], 0x80);
  assert.equal(pongBuf.readUInt32BE(4), 0xAABBCCDD);
  assert.equal(pongBuf.readUInt32BE(8), 1);

  // 2. Bad HMAC & expired timestamp must be ignored
  client.send(buildUdpPacket({ op: 1, clientNonce: 0xAABBCCDD, seq: 2, dx: 99, dy: 99, token: 'x'.repeat(64) }), udpPort, '127.0.0.1');
  client.send(buildUdpPacket({ op: 1, clientNonce: 0xAABBCCDD, seq: 3, tsSec: Math.floor(Date.now() / 1000) - 300, dx: 88, dy: 88 }), udpPort, '127.0.0.1');

  // 3. Valid moves + duplicate replay + button click flush ordering
  client.send(buildUdpPacket({ op: 1, clientNonce: 0xAABBCCDD, seq: 4, dx: 10.5, dy: -2.0 }), udpPort, '127.0.0.1');
  client.send(buildUdpPacket({ op: 1, clientNonce: 0xAABBCCDD, seq: 5, dx: 4.5, dy: 6.0 }), udpPort, '127.0.0.1');
  // Duplicate seq=5 replay must be ignored!
  client.send(buildUdpPacket({ op: 1, clientNonce: 0xAABBCCDD, seq: 5, dx: 4.5, dy: 6.0 }), udpPort, '127.0.0.1');
  // Button click (btnCode=1 -> click) must flush accumulated move before click!
  client.send(buildUdpPacket({ op: 3, btnCode: 1, clientNonce: 0xAABBCCDD, seq: 6 }), udpPort, '127.0.0.1');

  await new Promise(r => setTimeout(r, 120));
  const lines = fs.readFileSync(keyLogPath, 'utf8').trim().split('\n');
  // Total dx must equal 15.00, total dy must equal 4.00 (either coalesced into 1 move or 2 moves), followed by click!
  assert.equal(lines[lines.length - 1], 'click');
  let sumDx = 0;
  let sumDy = 0;
  for (const l of lines.slice(0, -1)) {
    assert.ok(l.startsWith('move '), `unexpected command: ${l}`);
    const [, sx, sy] = l.split(' ');
    sumDx += Number(sx);
    sumDy += Number(sy);
  }
  assert.equal(sumDx, 15);
  assert.equal(sumDy, 4);
});
