import assert from 'node:assert/strict';
import {
  ANDROID_KEYS,
  COMMAND_SCHEMA_VERSION,
  buildTopics,
  createCommandPayload,
  createReplayGuard,
  decodeShareConfig,
  encodeShareConfig,
  hmacSha256Hex,
  normalizeYouTubeInput,
  sha256Hex,
  verifyCommandSignature,
} from '../public/js/protocol.js';
import { MqttWsClient } from '../public/js/mqtt-client.js';

const TEST_ROOM = 'tv360-selftest';
const TEST_PIN = '123456';

// 1. Kiểm tra SHA-256 & HMAC-SHA256 chuẩn (tương thích Kotlin Protocol.kt)
assert.equal(
  sha256Hex('abc'),
  'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
  'SHA-256 test vector failed'
);
assert.equal(
  hmacSha256Hex('Jefe', 'what do ya want for nothing?'),
  '5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843',
  'HMAC-SHA256 RFC 4231 vector failed'
);
console.log('[OK] SHA-256 & HMAC-SHA256 pure-JS khớp chuẩn RFC (tương thích Kotlin)');

// 2. Kiểm tra ký & xác thực Protocol v2 với roomId + pin + replay guard
const localGuard = createReplayGuard();
const keyCmd = createCommandPayload(
  { type: 'KEY', key: 'DPAD_UP', keycode: ANDROID_KEYS.DPAD_UP.code },
  TEST_ROOM,
  TEST_PIN
);
assert.equal(keyCmd.v, COMMAND_SCHEMA_VERSION);
assert.equal(verifyCommandSignature(keyCmd, TEST_ROOM, TEST_PIN, localGuard).ok, true, 'Valid v2 command should pass');
assert.equal(
  verifyCommandSignature(keyCmd, TEST_ROOM, TEST_PIN, localGuard).ok,
  false,
  'Replayed command with same id must fail'
);
assert.equal(verifyCommandSignature(keyCmd, 'tv360-other', TEST_PIN).ok, false, 'Wrong roomId must fail');
assert.equal(verifyCommandSignature(keyCmd, TEST_ROOM, '999999').ok, false, 'Wrong PIN must fail');

const ytNorm = normalizeYouTubeInput('https://youtu.be/dQw4w9WgXcQ?si=123');
assert.equal(ytNorm.ok, true);
assert.equal(ytNorm.normalized, 'https://www.youtube.com/watch?v=dQw4w9WgXcQ');
console.log('[OK] Xác thực Protocol v2 (roomId + PIN + replay guard) & chuẩn hóa YouTube chuẩn');

// 3. Kiểm tra mã hóa / giải mã link chia sẻ (mặc định ẩn mật khẩu broker)
const sampleCfg = {
  brokerPreset: 'custom',
  brokerUrl: 'wss://example.hivemq.cloud:8884/mqtt',
  username: 'family',
  password: 'secret-broker-password',
  roomId: 'tv360-phongkhach',
  pin: '654321',
  deviceName: 'Box Viettel Phòng Khách',
};
const decodedDefault = decodeShareConfig(encodeShareConfig(sampleCfg));
assert.equal(decodedDefault.roomId, sampleCfg.roomId);
assert.equal(decodedDefault.pin, sampleCfg.pin);
assert.equal(decodedDefault.deviceName, sampleCfg.deviceName);
assert.equal(decodedDefault.password, '');
const decodedWithPw = decodeShareConfig(encodeShareConfig(sampleCfg, { includeBrokerPassword: true }));
assert.equal(decodedWithPw.password, sampleCfg.password);
console.log('[OK] Encode/Decode link chia sẻ cho người nhà chuẩn & ẩn mật khẩu mặc định');

// 4. Kiểm tra gửi-nhận MQTT Protocol v2 thật qua EMQX Cloud WebSocket
const room = `tv360-selftest-${Math.random().toString(36).slice(2, 8)}`;
const topics = buildTopics(room);
const brokerUrl = 'wss://broker.emqx.io:8084/mqtt';
const boxReplayGuard = createReplayGuard();

const boxClient = new MqttWsClient({ url: brokerUrl, clientId: `test_box_${Date.now()}`, reconnect: false });
const remoteClient = new MqttWsClient({ url: brokerUrl, clientId: `test_rem_${Date.now()}`, reconnect: false });

await new Promise((resolve, reject) => {
  let settled = false;
  const cleanup = () => {
    clearTimeout(timeout);
    boxClient.disconnect();
    remoteClient.disconnect();
  };
  const fail = (err) => {
    if (settled) return;
    settled = true;
    cleanup();
    reject(err);
  };
  const succeed = () => {
    if (settled) return;
    settled = true;
    cleanup();
    resolve();
  };

  const timeout = setTimeout(() => {
    fail(new Error('Timeout kết nối MQTT Cloud (có thể mạng đang offline)'));
  }, 15000);

  const channelCmd = createCommandPayload(
    {
      type: 'CHANNEL',
      number: '1',
      name: 'VTV1',
      ensureApp: true,
      confirmOk: false,
    },
    room,
    TEST_PIN
  );
  const youtubeCmd = createCommandPayload(
    {
      type: 'YOUTUBE',
      input: 'https://www.youtube.com/@vtv24/live',
      mode: 'autoplay',
      title: 'VTV24 Trực tiếp',
    },
    room,
    TEST_PIN
  );

  // Stages: 'channel' -> 'replay' -> 'youtube' -> done
  let stage = 'channel';
  let connectedCount = 0;

  const startTest = () => {
    connectedCount += 1;
    if (connectedCount < 2) return;
    boxClient.subscribe(topics.cmd, 0);
    remoteClient.subscribe(topics.ack, 0);
    setTimeout(() => {
      remoteClient.publish(topics.cmd, channelCmd, { qos: 0, retain: false });
    }, 350);
  };

  boxClient.on('connect', startTest);
  remoteClient.on('connect', startTest);

  boxClient.on('message', (topic, text) => {
    if (topic !== topics.cmd) return;
    try {
      const received = JSON.parse(text);
      const check = verifyCommandSignature(received, room, TEST_PIN, boxReplayGuard);

      if (received.id === channelCmd.id && stage === 'channel') {
        assert.equal(check.ok, true, `CHANNEL verify failed: ${check.error}`);
        assert.equal(received.v, 2);
        assert.equal(received.number, '1');
        assert.equal(received.ensureApp, true);
        assert.equal(received.confirmOk, false);
        boxClient.publish(topics.ack, { id: received.id, ok: true }, { qos: 0, retain: false });
        return;
      }

      if (received.id === channelCmd.id && stage === 'replay') {
        assert.equal(check.ok, false, 'Replay of CHANNEL command must be rejected');
        boxClient.publish(
          topics.ack,
          { id: received.id, ok: false, error: check.error || 'Replay rejected' },
          { qos: 0, retain: false }
        );
        return;
      }

      if (received.id === youtubeCmd.id && stage === 'youtube') {
        assert.equal(check.ok, true, `YOUTUBE verify failed: ${check.error}`);
        assert.equal(received.v, 2);
        assert.equal(received.input, 'https://www.youtube.com/@vtv24/live');
        assert.equal(received.mode, 'autoplay');
        boxClient.publish(topics.ack, { id: received.id, ok: true }, { qos: 0, retain: false });
        return;
      }

      fail(new Error(`Unexpected command in stage ${stage}: ${text}`));
    } catch (err) {
      fail(err);
    }
  });

  remoteClient.on('message', (topic, text) => {
    if (topic !== topics.ack) return;
    try {
      const ack = JSON.parse(text);
      if (stage === 'channel' && ack.id === channelCmd.id) {
        assert.equal(ack.ok, true);
        stage = 'replay';
        remoteClient.publish(topics.cmd, channelCmd, { qos: 0, retain: false });
        return;
      }

      if (stage === 'replay' && ack.id === channelCmd.id) {
        assert.equal(ack.ok, false);
        stage = 'youtube';
        remoteClient.publish(topics.cmd, youtubeCmd, { qos: 0, retain: false });
        return;
      }

      if (stage === 'youtube' && ack.id === youtubeCmd.id) {
        assert.equal(ack.ok, true);
        console.log(
          '[OK] Test vòng lặp MQTT Cloud v2 thật (CHANNEL + Replay Rejection + YOUTUBE -> EMQX -> Box -> ACK) thành công!'
        );
        succeed();
        return;
      }

      fail(new Error(`Unexpected ACK in stage ${stage}: ${text}`));
    } catch (err) {
      fail(err);
    }
  });

  boxClient.on('error', fail);
  remoteClient.on('error', fail);

  boxClient.connect();
  remoteClient.connect();
});
