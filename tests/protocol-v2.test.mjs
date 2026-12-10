import test from 'node:test';
import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import * as protocol from '../public/js/protocol.js';
import { MqttWsClient } from '../public/js/mqtt-client.js';

const PINNED_VN_VECTOR_HEX = '9984c502a054cc4c31276624ab813232';

test('Protocol v2 exports & defaults', () => {
  assert.equal(protocol.PROTOCOL_VERSION, 'v1');
  assert.equal(protocol.COMMAND_SCHEMA_VERSION, 2);
  assert.equal(protocol.MIN_PIN_LENGTH, 4);
  assert.ok(Array.isArray(protocol.DEFAULT_YOUTUBE_PRESETS));
  assert.equal(protocol.DEFAULT_YOUTUBE_PRESETS.length, 4);

  const cfg = protocol.getDefaultConfig();
  assert.equal(cfg.channelEnsureApp, true);
  assert.equal(cfg.channelConfirmOk, false);
  assert.ok(Array.isArray(cfg.youtubePresets));
  assert.equal(cfg.youtubePresets.length, 4);
});

test('hmacSha256Hex matches RFC 4231 Test Case 1, Test Case 2, and long keys (>64 bytes)', () => {
  assert.equal(typeof protocol.hmacSha256Hex, 'function');

  // RFC 4231 Test Case 1
  const tc1Key = '\x0b'.repeat(20);
  const tc1Msg = 'Hi There';
  assert.equal(
    protocol.hmacSha256Hex(tc1Key, tc1Msg),
    'b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7'
  );

  // RFC 4231 Test Case 2
  assert.equal(
    protocol.hmacSha256Hex('Jefe', 'what do ya want for nothing?'),
    '5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843'
  );

  // Key longer than 64-byte SHA-256 block size (RFC 2104 key hashing)
  const longKey = 'k'.repeat(131);
  const longMsg = 'Test using larger than block-size key - TV360 v2';
  const expectedLong = createHmac('sha256', Buffer.from(longKey, 'utf8'))
    .update(Buffer.from(longMsg, 'utf8'))
    .digest('hex');
  assert.equal(protocol.hmacSha256Hex(longKey, longMsg), expectedLong);
});

test('signCommand matches pinned shared Vietnamese UTF-8 vector for Kotlin Task 3', () => {
  const cmd = {
    v: 2,
    id: 'cmd-vn-1',
    ts: 1765180000000,
    type: 'YOUTUBE',
    input: 'Thời sự VTV1 hôm nay',
    mode: 'autoplay',
  };
  const sig = protocol.signCommand(cmd, 'tv360-4829', '123456');
  const expectedFromCrypto = createHmac('sha256', Buffer.from('tv360-4829:123456', 'utf8'))
    .update(Buffer.from('v2|cmd-vn-1|1765180000000|YOUTUBE|Thời sự VTV1 hôm nay|autoplay', 'utf8'))
    .digest('hex')
    .slice(0, 32);

  assert.equal(sig.length, 32);
  assert.equal(sig, expectedFromCrypto);
  assert.equal(sig, PINNED_VN_VECTOR_HEX);
});

test('buildCanonicalArgs normalizes optional booleans to 0/1 consistently', () => {
  assert.equal(
    protocol.buildCanonicalArgs({ type: 'CHANNEL', number: '5' }),
    '5|0|0'
  );
  assert.equal(
    protocol.buildCanonicalArgs({ type: 'CHANNEL', number: '5', ensureApp: true, confirmOk: false }),
    '5|1|0'
  );
  assert.equal(
    protocol.buildCanonicalArgs({ type: 'TEXT', text: 'VTV1' }),
    'VTV1|0'
  );
  assert.equal(
    protocol.buildCanonicalArgs({ type: 'TEXT', text: 'VTV1', submit: true }),
    'VTV1|1'
  );
});

test('createCommandPayload and verifyCommandSignature accept all 9 command types and reject tampering', () => {
  const roomId = 'tv360-4829';
  const pin = '123456';

  const bodies = [
    { type: 'PING' },
    { type: 'KEY', key: 'DPAD_CENTER', keycode: 23 },
    { type: 'CHANNEL', number: '1', ensureApp: true, confirmOk: false },
    { type: 'APP', packageName: 'com.viettel.tv360.tv', fallbackPackages: ['com.viettel.tv360'] },
    { type: 'YOUTUBE', input: 'https://www.youtube.com/@vtv24/live', mode: 'autoplay' },
    { type: 'TEXT', text: 'Thời sự', submit: true },
    { type: 'PAIR_TV_START' },
    { type: 'PAIR_TV_FINISH', code: 'A1B2C3' },
    { type: 'PAIR_TV_CANCEL' },
  ];

  for (const body of bodies) {
    const cmd = protocol.createCommandPayload(body, roomId, pin);
    assert.equal(cmd.v, 2);
    assert.equal(cmd.sig.length, 32);
    const res = protocol.verifyCommandSignature(cmd, roomId, pin);
    assert.equal(res.ok, true, `Expected ${body.type} to verify, got: ${res.error}`);
  }

  // Tamper checks (1-char or boolean mutation on each parameter)
  const tamperCases = [
    [
      { type: 'KEY', key: 'DPAD_UP', keycode: 19 },
      (c) => { c.keycode = 20; },
    ],
    [
      { type: 'YOUTUBE', input: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ', mode: 'autoplay' },
      (c) => { c.input = 'https://www.youtube.com/watch?v=dQw4w9WgXcR'; },
    ],
    [
      { type: 'CHANNEL', number: '1', ensureApp: true, confirmOk: false },
      (c) => { c.number = '2'; },
    ],
    [
      { type: 'CHANNEL', number: '1', ensureApp: true, confirmOk: false },
      (c) => { c.ensureApp = false; },
    ],
    [
      { type: 'CHANNEL', number: '1', ensureApp: true, confirmOk: false },
      (c) => { c.confirmOk = true; },
    ],
    [
      { type: 'APP', packageName: 'com.viettel.tv360.tv', fallbackPackages: ['com.viettel.tv360'] },
      (c) => { c.packageName = 'com.viettel.tv360.tw'; },
    ],
    [
      { type: 'PAIR_TV_FINISH', code: 'A1B2C3' },
      (c) => { c.code = 'A1B2C4'; },
    ],
    [
      { type: 'TEXT', text: 'VTV1', submit: true },
      (c) => { c.submit = false; },
    ],
  ];

  for (const [body, mutate] of tamperCases) {
    const cmd = protocol.createCommandPayload(body, roomId, pin);
    mutate(cmd);
    const res = protocol.verifyCommandSignature(cmd, roomId, pin);
    assert.equal(res.ok, false, `Tampered ${body.type} should fail verification`);
  }

  // Wrong roomId or wrong PIN fails
  const validCmd = protocol.createCommandPayload({ type: 'PING' }, roomId, pin);
  assert.equal(protocol.verifyCommandSignature(validCmd, 'tv360-9999', pin).ok, false);
  assert.equal(protocol.verifyCommandSignature(validCmd, roomId, '654321').ok, false);
});

test('verifyCommandSignature rejects wrong version, short/empty PIN, stale timestamp, and replays', () => {
  const roomId = 'tv360-4829';
  const pin = '123456';
  const now = 1765180000000;

  // v !== 2 rejected
  const cmdV1 = { v: 1, id: 'cmd-1', ts: now, type: 'PING' };
  cmdV1.sig = protocol.signCommand(cmdV1, roomId, pin);
  assert.equal(protocol.verifyCommandSignature(cmdV1, roomId, pin, undefined, now).ok, false);

  // Empty or < 4-char PIN rejected
  assert.equal(protocol.signCommand({ v: 2, id: 'cmd-2', ts: now, type: 'PING' }, roomId, ''), '');
  assert.equal(protocol.signCommand({ v: 2, id: 'cmd-2', ts: now, type: 'PING' }, roomId, '123'), '');
  const shortPinCmd = { v: 2, id: 'cmd-2', ts: now, type: 'PING', sig: 'deadbeef' };
  assert.equal(protocol.verifyCommandSignature(shortPinCmd, roomId, '', undefined, now).ok, false);
  assert.equal(protocol.verifyCommandSignature(shortPinCmd, roomId, '123', undefined, now).ok, false);

  // Timestamp skewed > 120_000 ms or non-numeric ts rejected, boundary 120_000 ms accepted
  const freshCmd = protocol.createCommandPayload({ id: 'cmd-ts', ts: now, type: 'PING' }, roomId, pin);
  assert.equal(protocol.verifyCommandSignature(freshCmd, roomId, pin, undefined, now + 120_000).ok, true);
  assert.equal(protocol.verifyCommandSignature(freshCmd, roomId, pin, undefined, now + 120_001).ok, false);
  assert.equal(protocol.verifyCommandSignature(freshCmd, roomId, pin, undefined, now - 120_001).ok, false);
  for (const badTs of [null, '', false, 'not-a-number']) {
    const badTsCmd = { v: 2, id: 'cmd-bad-ts', ts: badTs, type: 'PING' };
    badTsCmd.sig = protocol.signCommand(badTsCmd, roomId, pin);
    assert.equal(protocol.verifyCommandSignature(badTsCmd, roomId, pin, undefined, 0).ok, false);
  }

  // Replay guard rejects duplicate id, allows after TTL, and isn't poisoned by invalid sig
  const guard = protocol.createReplayGuard(200, 180_000);
  const forged = { v: 2, id: 'cmd-replay-1', ts: now, type: 'PING', sig: '0'.repeat(32) };
  assert.equal(protocol.verifyCommandSignature(forged, roomId, pin, guard, now).ok, false);

  const genuine = protocol.createCommandPayload({ id: 'cmd-replay-1', ts: now, type: 'PING' }, roomId, pin);
  assert.equal(protocol.verifyCommandSignature(genuine, roomId, pin, guard, now).ok, true);
  assert.equal(protocol.verifyCommandSignature(genuine, roomId, pin, guard, now + 5_000).ok, false);

  // Direct replay guard TTL & maxSize checks
  const smallGuard = protocol.createReplayGuard(2, 5_000);
  assert.equal(smallGuard.seenOrAdd('a', 1000), false);
  assert.equal(smallGuard.seenOrAdd('a', 2000), true);
  assert.equal(smallGuard.seenOrAdd('b', 3000), false);
  assert.equal(smallGuard.seenOrAdd('c', 4000), false); // evicts 'a'
  assert.equal(smallGuard.seenOrAdd('a', 4500), false); // 'a' was evicted
  assert.equal(smallGuard.seenOrAdd('c', 9500), false); // 'c' expired after > 5000ms
});

test('normalizeYouTubeInput extracts valid links, preserves Vietnamese search, and blocks unsafe URLs', () => {
  const shareRes = protocol.normalizeYouTubeInput('Xem clip https://youtu.be/dQw4w9WgXcQ?si=123');
  assert.equal(shareRes.ok, true);
  assert.equal(shareRes.kind, 'video');
  assert.equal(shareRes.normalized, 'https://www.youtube.com/watch?v=dQw4w9WgXcQ');

  const watchRes = protocol.normalizeYouTubeInput('https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=30s');
  assert.equal(watchRes.ok, true);
  assert.equal(watchRes.kind, 'video');
  assert.equal(watchRes.normalized, 'https://www.youtube.com/watch?v=dQw4w9WgXcQ');

  const liveVideoRes = protocol.normalizeYouTubeInput('https://www.youtube.com/live/dQw4w9WgXcQ?feature=share');
  assert.equal(liveVideoRes.ok, true);
  assert.equal(liveVideoRes.kind, 'video');
  assert.equal(liveVideoRes.normalized, 'https://www.youtube.com/watch?v=dQw4w9WgXcQ');

  const shortsRes = protocol.normalizeYouTubeInput('https://www.youtube.com/shorts/dQw4w9WgXcQ');
  assert.equal(shortsRes.ok, true);
  assert.equal(shortsRes.kind, 'video');
  assert.equal(shortsRes.normalized, 'https://www.youtube.com/watch?v=dQw4w9WgXcQ');

  const playlistRes = protocol.normalizeYouTubeInput('https://www.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sg');
  assert.equal(playlistRes.ok, true);
  assert.equal(playlistRes.kind, 'playlist');
  assert.equal(playlistRes.normalized, 'https://www.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sg');

  const handleLiveRes = protocol.normalizeYouTubeInput('@vtv24/live');
  assert.equal(handleLiveRes.ok, true);
  assert.equal(handleLiveRes.kind, 'live_channel');
  assert.equal(handleLiveRes.normalized, 'https://www.youtube.com/@vtv24/live');

  const urlLiveRes = protocol.normalizeYouTubeInput('https://www.youtube.com/@vtv24/live');
  assert.equal(urlLiveRes.ok, true);
  assert.equal(urlLiveRes.kind, 'live_channel');
  assert.equal(urlLiveRes.normalized, 'https://www.youtube.com/@vtv24/live');

  const searchRes = protocol.normalizeYouTubeInput('nhạc bolero & trữ tình 100%');
  assert.equal(searchRes.ok, true);
  assert.equal(searchRes.kind, 'search');
  assert.equal(searchRes.normalized, 'nhạc bolero & trữ tình 100%');

  for (const unsafe of [
    '',
    '   ',
    'javascript:alert(1)',
    'file:///etc/passwd',
    'http://youtube.com/watch?v=dQw4w9WgXcQ',
    'https://evil.com/watch?v=1',
    'https://evil.com/?q=https://www.youtube.com/watch?v=dQw4w9WgXcQ',
    'https://www.youtube.com/',
  ]) {
    const blocked = protocol.normalizeYouTubeInput(unsafe);
    assert.equal(blocked.ok, false, `Expected unsafe input "${unsafe}" to be blocked`);
  }
});

test('commandToAdbPreview formats YOUTUBE, PAIR_TV_* and CHANNEL confirmOk properly', () => {
  const ytSearchPreview = protocol.commandToAdbPreview({
    type: 'YOUTUBE',
    input: 'nhạc bolero & trữ tình 100%',
    mode: 'autoplay',
  });
  assert.ok(ytSearchPreview.includes('nh%E1%BA%A1c%20bolero%20%26%20tr%E1%BB%AF%20t%C3%ACnh%20100%25'));

  const ytUrlPreview = protocol.commandToAdbPreview({
    type: 'YOUTUBE',
    input: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
    mode: 'autoplay',
  });
  assert.ok(ytUrlPreview.includes('https://www.youtube.com/watch?v=dQw4w9WgXcQ'));

  assert.ok(protocol.commandToAdbPreview({ type: 'PAIR_TV_START' }).length > 0);
  assert.ok(protocol.commandToAdbPreview({ type: 'PAIR_TV_FINISH', code: 'A1B2C3' }).includes('A1B2C3'));
  assert.ok(protocol.commandToAdbPreview({ type: 'PAIR_TV_CANCEL' }).length > 0);

  const chNoOk = protocol.commandToAdbPreview({ type: 'CHANNEL', number: '1', confirmOk: false });
  assert.ok(!chNoOk.includes(' 23'));
  const chWithOk = protocol.commandToAdbPreview({ type: 'CHANNEL', number: '1', confirmOk: true });
  assert.ok(chWithOk.includes(' 23'));
});

test('encodeShareConfig strips broker password by default and preserves only when opted in', () => {
  const cfg = {
    brokerPreset: 'custom',
    brokerUrl: 'wss://example.hivemq.cloud:8884/mqtt',
    username: 'myuser',
    password: 'super-secret-password',
    roomId: 'tv360-4829',
    pin: '123456',
    deviceName: 'Box Quê',
  };

  const defaultEncoded = protocol.encodeShareConfig(cfg);
  const defaultDecoded = protocol.decodeShareConfig(defaultEncoded);
  assert.equal(defaultDecoded.password, '');
  assert.equal(defaultDecoded.username, 'myuser');
  assert.equal(defaultDecoded.roomId, 'tv360-4829');
  assert.equal(defaultDecoded.pin, '123456');

  const withPwEncoded = protocol.encodeShareConfig(cfg, { includeBrokerPassword: true });
  const withPwDecoded = protocol.decodeShareConfig(withPwEncoded);
  assert.equal(withPwDecoded.password, 'super-secret-password');
});

test('MqttWsClient._onBytes rejects malformed >4-byte VarInt, resets rxBuffer, and closes socket', () => {
  const client = new MqttWsClient({ url: 'wss://broker.emqx.io:8084/mqtt', reconnect: false });
  let closed = false;
  client.ws = { close() { closed = true; } };

  const errors = [];
  client.on('error', (err) => errors.push(err));

  // 4 continuation bytes with 0x80 set -> invalid MQTT VarInt (> 4 bytes)
  client._onBytes(new Uint8Array([0x30, 0x80, 0x80, 0x80, 0x80, 0x01]));

  assert.equal(errors.length, 1);
  assert.equal(client.rxBuffer.length, 0);
  assert.equal(closed, true);

  // Partial 3-byte VarInt across split chunks must NOT error prematurely
  const errors2 = [];
  const client2 = new MqttWsClient({ url: 'wss://broker.emqx.io:8084/mqtt', reconnect: false });
  client2.on('error', (err) => errors2.push(err));
  client2._onBytes(new Uint8Array([0xd0, 0x80])); // partial VarInt
  assert.equal(errors2.length, 0);
  assert.equal(client2.rxBuffer.length, 2);
});

test('MqttWsClient processes Blob messages sequentially via promise queue', async () => {
  const client = new MqttWsClient({ url: 'wss://broker.emqx.io:8084/mqtt', reconnect: false });
  const receivedOrder = [];
  client.on('message', (topic, payload) => {
    receivedOrder.push(`${topic}:${payload}`);
  });

  // Simulate open socket handler wiring using Blob-like objects with out-of-order resolution times
  const OriginalWebSocket = globalThis.WebSocket;
  const OriginalBlob = globalThis.Blob;

  class FakeBlob {
    constructor(bytes, delayMs) {
      this.bytes = bytes;
      this.delayMs = delayMs;
    }
    arrayBuffer() {
      return new Promise((resolve) => {
        setTimeout(() => resolve(this.bytes.buffer.slice(0)), this.delayMs);
      });
    }
  }

  let socketInstance = null;
  class FakeWebSocket {
    constructor() {
      this.readyState = 1;
      socketInstance = this;
    }
    send() {}
    close() {}
  }
  FakeWebSocket.OPEN = 1;

  const makePublish = (topic, text) => {
    const t = new TextEncoder().encode(topic);
    const p = new TextEncoder().encode(text);
    const bodyLen = 2 + t.length + p.length;
    const out = new Uint8Array(2 + bodyLen);
    out[0] = 0x30;
    out[1] = bodyLen;
    out[2] = (t.length >> 8) & 0xff;
    out[3] = t.length & 0xff;
    out.set(t, 4);
    out.set(p, 4 + t.length);
    return out;
  };

  try {
    globalThis.WebSocket = FakeWebSocket;
    globalThis.Blob = FakeBlob;

    client.connect();
    // First blob resolves slower (40ms) than second blob (5ms), order must still be first then second
    socketInstance.onmessage({ data: new FakeBlob(makePublish('t/1', 'first'), 40) });
    socketInstance.onmessage({ data: new FakeBlob(makePublish('t/2', 'second'), 5) });

    await new Promise((resolve) => setTimeout(resolve, 90));
    assert.deepEqual(receivedOrder, ['t/1:first', 't/2:second']);
  } finally {
    client.disconnect();
    globalThis.WebSocket = OriginalWebSocket;
    globalThis.Blob = OriginalBlob;
  }
});

test('YouTube-first UI mode config defaults, sanitization, and recent YouTube deduplication', () => {
  const defaults = protocol.getDefaultConfig();
  assert.equal(defaults.uiMode, 'youtube');
  assert.equal(defaults.hidePairBanner, false);
  assert.deepEqual(defaults.recentYouTube, []);

  assert.equal(protocol.sanitizeUiMode('full'), 'full');
  assert.equal(protocol.sanitizeUiMode('youtube'), 'youtube');
  assert.equal(protocol.sanitizeUiMode('invalid'), 'youtube');
  assert.equal(protocol.sanitizeUiMode(null), 'youtube');

  let recents = [];
  recents = protocol.pushRecentYouTube(recents, { title: 'VTV24', input: 'thời sự vtv24', mode: 'autoplay' }, 3);
  recents = protocol.pushRecentYouTube(recents, { title: 'Bolero', input: 'nhạc bolero xưa', mode: 'autoplay' }, 3);
  recents = protocol.pushRecentYouTube(recents, { title: 'Cải lương', input: 'cải lương hồ quảng', mode: 'browse' }, 3);
  recents = protocol.pushRecentYouTube(recents, { title: 'VTV24 mới', input: 'Thời Sự VTV24', mode: 'autoplay' }, 3);
  assert.equal(recents.length, 3);
  assert.equal(recents[0].title, 'VTV24 mới');
  assert.equal(recents[1].title, 'Cải lương');
  assert.equal(recents[2].title, 'Bolero');

  // Adding a 4th unique item evicts oldest
  recents = protocol.pushRecentYouTube(recents, { title: 'VTV1', input: '@vtv1/live', mode: 'autoplay' }, 3);
  assert.equal(recents.length, 3);
  assert.equal(recents[0].title, 'VTV1');
  assert.equal(recents[2].title, 'Cải lương');

  // Empty/invalid input ignored
  const unchanged = protocol.pushRecentYouTube(recents, { title: 'Empty', input: '   ' }, 3);
  assert.equal(unchanged.length, 3);
});
