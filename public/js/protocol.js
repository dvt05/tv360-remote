/**
 * Giao thức điều khiển Box Viettel TV360 qua MQTT (v2)
 * Dùng chung giữa:
 *  - Phần 1: Web App / PWA Remote + Box Giả lập (simulator.html)
 *  - Phần 2: App Cầu Nối TV360-Bridge (.apk) cài trên Box Viettel thật
 */

export const PROTOCOL_VERSION = 'v1';
export const COMMAND_SCHEMA_VERSION = 2;
export const MIN_PIN_LENGTH = 4;
export const STORAGE_KEY = 'tv360_remote_config_v1';

const textEncoder = new TextEncoder();

const SHA256_K = [
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

const ALLOWED_YOUTUBE_HOSTS = new Set([
  'youtube.com',
  'www.youtube.com',
  'm.youtube.com',
  'music.youtube.com',
  'youtu.be',
]);

export const BROKER_PRESETS = [
  {
    id: 'emqx-public',
    label: 'EMQX Cloud Miễn phí (Khuyên dùng test nhanh)',
    url: 'wss://broker.emqx.io:8084/mqtt',
    note: 'Miễn phí, chạy ngay lập tức qua 4G/WiFi. Nên đặt thêm Mã PIN bên dưới.',
  },
  {
    id: 'hivemq-public',
    label: 'HiveMQ Public Cloud (Dự phòng)',
    url: 'wss://broker.hivemq.com:8884/mqtt',
    note: 'Máy chủ công cộng dự phòng khi EMQX bận.',
  },
  {
    id: 'custom',
    label: 'Broker Riêng (HiveMQ Cloud / Mosquitto cá nhân)',
    url: '',
    note: 'Bảo mật tuyệt đối với URL wss://, Username & Password riêng của bạn.',
  },
];

/**
 * Bảng mã phím Android TV KeyEvent (dùng với `adb shell input keyevent <code>`)
 */
export const ANDROID_KEYS = {
  POWER: { code: 26, label: 'Nguồn' },
  WAKEUP: { code: 224, label: 'Bật màn hình' },
  SLEEP: { code: 223, label: 'Tắt màn hình (Ngủ)' },
  VOLUME_UP: { code: 24, label: 'Tăng âm lượng' },
  VOLUME_DOWN: { code: 25, label: 'Giảm âm lượng' },
  VOLUME_MUTE: { code: 164, label: 'Tắt tiếng' },
  DPAD_UP: { code: 19, label: 'Lên' },
  DPAD_DOWN: { code: 20, label: 'Xuống' },
  DPAD_LEFT: { code: 21, label: 'Trái' },
  DPAD_RIGHT: { code: 22, label: 'Phải' },
  DPAD_CENTER: { code: 23, label: 'OK' },
  BACK: { code: 4, label: 'Quay lại' },
  HOME: { code: 3, label: 'Trang chủ' },
  MENU: { code: 82, label: 'Menu' },
  SETTINGS: { code: 176, label: 'Cài đặt' },
  CHANNEL_UP: { code: 166, label: 'Kênh +' },
  CHANNEL_DOWN: { code: 167, label: 'Kênh -' },
  TV: { code: 170, label: 'Truyền hình' },
  GUIDE: { code: 172, label: 'Lịch phát sóng' },
  INFO: { code: 165, label: 'Thông tin' },
  MEDIA_PLAY_PAUSE: { code: 85, label: 'Phát / Tạm dừng' },
  MEDIA_REWIND: { code: 89, label: 'Tua lùi' },
  MEDIA_FAST_FORWARD: { code: 90, label: 'Tua tới' },
  DIGIT_0: { code: 7, label: '0' },
  DIGIT_1: { code: 8, label: '1' },
  DIGIT_2: { code: 9, label: '2' },
  DIGIT_3: { code: 10, label: '3' },
  DIGIT_4: { code: 11, label: '4' },
  DIGIT_5: { code: 12, label: '5' },
  DIGIT_6: { code: 13, label: '6' },
  DIGIT_7: { code: 14, label: '7' },
  DIGIT_8: { code: 15, label: '8' },
  DIGIT_9: { code: 16, label: '9' },
};

export const QUICK_APPS = [
  {
    id: 'tv360',
    name: 'TV360',
    accent: '#ee0033',
    packageName: 'com.viettel.tv360.tv',
    fallbackPackages: ['com.viettel.tv360', 'vn.viettel.tv360'],
  },
  {
    id: 'youtube',
    name: 'YouTube',
    accent: '#ff1f1f',
    packageName: 'com.google.android.youtube.tv',
    fallbackPackages: ['com.google.android.youtube'],
  },
  {
    id: 'vtvgo',
    name: 'VTVgo',
    accent: '#0ea5e9',
    packageName: 'com.vtv.vtvgo.tv',
    fallbackPackages: ['vn.vtv.vtvgo'],
  },
  {
    id: 'netflix',
    name: 'Netflix',
    accent: '#e50914',
    packageName: 'com.netflix.ninja',
    fallbackPackages: ['com.netflix.mediaclient'],
  },
  {
    id: 'settings',
    name: 'Cài đặt',
    accent: '#64748b',
    packageName: 'com.android.tv.settings',
    fallbackPackages: ['com.android.settings'],
  },
];

export const DEFAULT_CHANNELS = [
  { name: 'VTV1', number: '1' },
  { name: 'VTV2', number: '2' },
  { name: 'VTV3', number: '3' },
  { name: 'VTV5', number: '5' },
  { name: 'HTV7', number: '15' },
  { name: 'VTV Cần Thơ', number: '6' },
];

export const DEFAULT_YOUTUBE_PRESETS = [
  { name: 'VTV24 Trực tiếp', input: 'https://www.youtube.com/@vtv24/live', mode: 'autoplay' },
  { name: 'Thời sự VTV1 hôm nay', input: 'Thời sự VTV1 hôm nay', mode: 'autoplay' },
  { name: 'Nhạc Bolero xưa chọn lọc', input: 'Nhạc Bolero xưa chọn lọc', mode: 'autoplay' },
  { name: 'Cải lương Hồ Quảng', input: 'Cải lương Hồ Quảng', mode: 'autoplay' },
];

export function buildTopics(roomId) {
  const safeRoom = sanitizeRoomId(roomId);
  const base = `tv360/${PROTOCOL_VERSION}/${safeRoom}`;
  return {
    base,
    cmd: `${base}/cmd`,
    state: `${base}/state`,
    ack: `${base}/ack`,
  };
}

export function sanitizeRoomId(raw) {
  const cleaned = String(raw || '')
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9_-]/g, '');
  return cleaned || 'tv360-demo';
}

export function generateRoomId() {
  const chars = 'abcdefghjkmnpqrstuvwxyz23456789';
  let out = 'tv360-';
  const arr = new Uint8Array(10);
  if (globalThis.crypto && globalThis.crypto.getRandomValues) {
    globalThis.crypto.getRandomValues(arr);
  } else {
    for (let i = 0; i < arr.length; i++) arr[i] = Math.floor(Math.random() * 256);
  }
  for (let i = 0; i < arr.length; i++) {
    out += chars[arr[i] % chars.length];
  }
  return out;
}

export function generatePin() {
  const arr = new Uint32Array(1);
  if (globalThis.crypto && globalThis.crypto.getRandomValues) {
    globalThis.crypto.getRandomValues(arr);
  } else {
    arr[0] = Math.floor(Math.random() * 1000000);
  }
  return String(arr[0] % 1000000).padStart(6, '0');
}

export function generateCmdId() {
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 7)}`;
}

function bytesToHex(bytes) {
  let hex = '';
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, '0');
  }
  return hex;
}

function toUtf8Bytes(input) {
  return input instanceof Uint8Array ? input : textEncoder.encode(String(input ?? ''));
}

/**
 * SHA-256 thuần JS trên Uint8Array (không lệ thuộc crypto.subtle, chạy trên cả HTTP LAN & Node.js)
 */
export function sha256Bytes(input) {
  const data = toUtf8Bytes(input);
  const H = [
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
    0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
  ];

  const bitLen = data.length * 8;
  const paddedLen = Math.ceil((data.length + 9) / 64) * 64;
  const bytes = new Uint8Array(paddedLen);
  bytes.set(data);
  bytes[data.length] = 0x80;
  const view = new DataView(bytes.buffer);
  view.setUint32(paddedLen - 8, Math.floor(bitLen / 0x100000000), false);
  view.setUint32(paddedLen - 4, bitLen >>> 0, false);

  const W = new Uint32Array(64);
  const rotr = (x, n) => (x >>> n) | (x << (32 - n));

  for (let offset = 0; offset < paddedLen; offset += 64) {
    for (let i = 0; i < 16; i++) W[i] = view.getUint32(offset + i * 4, false);
    for (let i = 16; i < 64; i++) {
      const s0 = rotr(W[i - 15], 7) ^ rotr(W[i - 15], 18) ^ (W[i - 15] >>> 3);
      const s1 = rotr(W[i - 2], 17) ^ rotr(W[i - 2], 19) ^ (W[i - 2] >>> 10);
      W[i] = (W[i - 16] + s0 + W[i - 7] + s1) >>> 0;
    }

    let [a, b, c, d, e, f, g, h] = H;
    for (let i = 0; i < 64; i++) {
      const S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
      const ch = (e & f) ^ (~e & g);
      const temp1 = (h + S1 + ch + SHA256_K[i] + W[i]) >>> 0;
      const S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const temp2 = (S0 + maj) >>> 0;

      h = g; g = f; f = e;
      e = (d + temp1) >>> 0;
      d = c; c = b; b = a;
      a = (temp1 + temp2) >>> 0;
    }

    H[0] = (H[0] + a) >>> 0;
    H[1] = (H[1] + b) >>> 0;
    H[2] = (H[2] + c) >>> 0;
    H[3] = (H[3] + d) >>> 0;
    H[4] = (H[4] + e) >>> 0;
    H[5] = (H[5] + f) >>> 0;
    H[6] = (H[6] + g) >>> 0;
    H[7] = (H[7] + h) >>> 0;
  }

  const out = new Uint8Array(32);
  const outView = new DataView(out.buffer);
  for (let i = 0; i < 8; i++) outView.setUint32(i * 4, H[i], false);
  return out;
}

/**
 * SHA-256 thuần JS trả về chuỗi hex 64 ký tự
 */
export function sha256Hex(message) {
  return bytesToHex(sha256Bytes(textEncoder.encode(String(message))));
}

/**
 * HMAC-SHA256 chuẩn RFC 2104 thuần JS trên Uint8Array (trả về 64 ký tự hex lowercase)
 */
export function hmacSha256Hex(key, message) {
  const blockSize = 64;
  let keyBytes = toUtf8Bytes(key);
  if (keyBytes.length > blockSize) {
    keyBytes = sha256Bytes(keyBytes);
  }

  const paddedKey = new Uint8Array(blockSize);
  paddedKey.set(keyBytes);

  const msgBytes = toUtf8Bytes(message);
  const innerInput = new Uint8Array(blockSize + msgBytes.length);
  const outerInput = new Uint8Array(blockSize + 32);

  for (let i = 0; i < blockSize; i++) {
    innerInput[i] = paddedKey[i] ^ 0x36;
    outerInput[i] = paddedKey[i] ^ 0x5c;
  }

  innerInput.set(msgBytes, blockSize);
  const innerHash = sha256Bytes(innerInput);
  outerInput.set(innerHash, blockSize);

  return bytesToHex(sha256Bytes(outerInput));
}

function timingSafeEqualStr(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length || a.length === 0) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

/**
 * Chuẩn hóa danh sách tham số thực thi thành chuỗi canonical khớp byte-for-byte với Kotlin Protocol.kt
 */
export function buildCanonicalArgs(cmd) {
  if (!cmd || typeof cmd !== 'object') return '';
  switch (cmd.type) {
    case 'PING':
    case 'PAIR_TV_START':
    case 'PAIR_TV_CANCEL':
      return '';
    case 'KEY':
      return `${cmd.key ?? ''}|${cmd.keycode ?? ''}`;
    case 'CHANNEL':
      return `${cmd.number ?? ''}|${cmd.ensureApp ? 1 : 0}|${cmd.confirmOk ? 1 : 0}`;
    case 'APP':
      return `${cmd.packageName ?? ''}|${Array.isArray(cmd.fallbackPackages) ? cmd.fallbackPackages.join(',') : ''}`;
    case 'YOUTUBE':
      return `${cmd.input ?? ''}|${cmd.mode ?? ''}`;
    case 'TEXT':
      return `${cmd.text ?? ''}|${cmd.submit ? 1 : 0}`;
    case 'PAIR_TV_FINISH':
      return `${cmd.code ?? ''}`;
    default:
      return '';
  }
}

/**
 * Ký gói lệnh Protocol v2 bằng HMAC-SHA256 toàn bộ canonical payload (128-bit = 32 hex chars)
 */
export function signCommand(cmd, roomId, pin) {
  const cleanPin = String(pin ?? '').trim();
  if (!cmd || cleanPin.length < MIN_PIN_LENGTH) return '';
  const safeRoom = sanitizeRoomId(roomId);
  const canonical = `v${COMMAND_SCHEMA_VERSION}|${cmd.id}|${cmd.ts}|${cmd.type}|${buildCanonicalArgs(cmd)}`;
  return hmacSha256Hex(`${safeRoom}:${cleanPin}`, canonical).slice(0, 32);
}

/**
 * Bộ nhớ đệm chống replay gói tin trong cửa sổ TTL (mặc định tối đa 200 lệnh / 180s)
 */
export function createReplayGuard(maxSize = 200, ttlMs = 180_000) {
  const seen = new Map();
  return {
    seenOrAdd(id, now = Date.now()) {
      for (const [k, ts] of seen) {
        if (now - ts > ttlMs) seen.delete(k);
      }
      const key = String(id || '');
      if (!key) return true;
      if (seen.has(key)) return true;
      while (seen.size >= maxSize && seen.size > 0) {
        seen.delete(seen.keys().next().value);
      }
      if (maxSize > 0) seen.set(key, now);
      return false;
    },
  };
}

/**
 * Xác thực gói lệnh Protocol v2: kiểm tra version, độ dài PIN >= 4, cửa sổ 120s, HMAC-SHA256 & replay
 */
export function verifyCommandSignature(cmd, roomId, pin, replayGuard, now) {
  if (!cmd || typeof cmd !== 'object') {
    return { ok: false, error: 'Gói lệnh không hợp lệ' };
  }
  if (cmd.v !== COMMAND_SCHEMA_VERSION) {
    return { ok: false, error: 'Phiên bản giao thức không khớp, hãy tải lại Web Remote' };
  }
  const cleanPin = String(pin ?? '').trim();
  if (cleanPin.length < MIN_PIN_LENGTH) {
    return { ok: false, error: 'Mã PIN phải có ít nhất 4 ký tự' };
  }
  if (
    !cmd.id ||
    typeof cmd.id !== 'string' ||
    !cmd.type ||
    typeof cmd.type !== 'string' ||
    !cmd.sig ||
    typeof cmd.sig !== 'string'
  ) {
    return { ok: false, error: 'Thiếu trường xác thực trong gói lệnh' };
  }
  const hasValidTsType =
    typeof cmd.ts === 'number' || (typeof cmd.ts === 'string' && cmd.ts.trim() !== '');
  const ts = hasValidTsType ? Number(cmd.ts) : NaN;
  if (!Number.isFinite(ts)) {
    return { ok: false, error: 'Timestamp không hợp lệ' };
  }
  const nowMs = typeof now === 'number' && Number.isFinite(now) ? now : Date.now();
  if (Math.abs(nowMs - ts) > 120_000) {
    return { ok: false, error: 'Gói lệnh đã quá hạn (> 120s)' };
  }
  const expectedSig = signCommand(cmd, roomId, cleanPin);
  if (!expectedSig || !timingSafeEqualStr(cmd.sig, expectedSig)) {
    return { ok: false, error: 'Sai chữ ký xác thực (kiểm tra lại Mã PIN)' };
  }
  if (replayGuard && typeof replayGuard.seenOrAdd === 'function') {
    if (replayGuard.seenOrAdd(cmd.id, nowMs)) {
      return { ok: false, error: 'Gói lệnh trùng lặp (replay)' };
    }
  }
  return { ok: true };
}

export function createCommandPayload(body, roomId, pin) {
  const cmd = {
    id: generateCmdId(),
    ts: Date.now(),
    ...body,
    v: COMMAND_SCHEMA_VERSION,
  };
  const sig = signCommand(cmd, roomId, pin);
  if (sig) cmd.sig = sig;
  return cmd;
}

function isValidYouTubeId(id) {
  return typeof id === 'string' && /^[A-Za-z0-9_-]{6,32}$/.test(id);
}

function parseYouTubeUrl(url) {
  if (url.protocol !== 'https:') {
    return { ok: false, error: 'Chỉ hỗ trợ liên kết https:// từ YouTube' };
  }
  const host = url.hostname.toLowerCase();
  if (!ALLOWED_YOUTUBE_HOSTS.has(host)) {
    return { ok: false, error: 'Chỉ hỗ trợ liên kết từ YouTube (youtube.com / youtu.be)' };
  }

  const pathname = url.pathname;
  if (host === 'youtu.be') {
    const vid = pathname.replace(/^\/+/, '').split('/')[0];
    return isValidYouTubeId(vid)
      ? { ok: true, kind: 'video', normalized: `https://www.youtube.com/watch?v=${vid}` }
      : { ok: false, error: 'Link youtu.be thiếu mã video hợp lệ' };
  }

  const vParam = url.searchParams.get('v');
  if ((pathname === '/watch' || pathname === '/') && isValidYouTubeId(vParam)) {
    return { ok: true, kind: 'video', normalized: `https://www.youtube.com/watch?v=${vParam}` };
  }

  const directVideoMatch = pathname.match(/^\/(?:live|shorts|embed)\/([A-Za-z0-9_-]{6,32})(?:\/|$)/);
  if (directVideoMatch) {
    return { ok: true, kind: 'video', normalized: `https://www.youtube.com/watch?v=${directVideoMatch[1]}` };
  }

  const listParam = url.searchParams.get('list');
  if (pathname === '/playlist' && listParam && /^[A-Za-z0-9_-]{2,128}$/.test(listParam)) {
    return { ok: true, kind: 'playlist', normalized: `https://www.youtube.com/playlist?list=${listParam}` };
  }

  const handleMatch = pathname.match(/^\/(@[A-Za-z0-9_.-]{2,64})(\/live)?\/?$/i);
  if (handleMatch) {
    const liveSuffix = handleMatch[2] ? '/live' : '';
    return { ok: true, kind: 'live_channel', normalized: `https://www.youtube.com/${handleMatch[1]}${liveSuffix}` };
  }

  const channelMatch = pathname.match(/^\/channel\/([A-Za-z0-9_-]{4,64})(\/live)?\/?$/i);
  if (channelMatch) {
    const liveSuffix = channelMatch[2] ? '/live' : '';
    return { ok: true, kind: 'live_channel', normalized: `https://www.youtube.com/channel/${channelMatch[1]}${liveSuffix}` };
  }

  const legacyChannelMatch = pathname.match(/^\/(c|user)\/([A-Za-z0-9_.-]{2,64})(\/live)?\/?$/i);
  if (legacyChannelMatch) {
    const liveSuffix = legacyChannelMatch[3] ? '/live' : '';
    return {
      ok: true,
      kind: 'live_channel',
      normalized: `https://www.youtube.com/${legacyChannelMatch[1].toLowerCase()}/${legacyChannelMatch[2]}${liveSuffix}`,
    };
  }

  const searchQuery = url.searchParams.get('search_query');
  if (pathname === '/results' && searchQuery && searchQuery.trim()) {
    return { ok: true, kind: 'search', normalized: searchQuery.trim() };
  }

  return { ok: false, error: 'Link YouTube không được hỗ trợ hoặc thiếu ID' };
}

/**
 * Chuẩn hóa đầu vào YouTube từ người dùng (link chia sẻ, URL trực tiếp, @handle/live, hoặc từ khóa tìm kiếm)
 * và chặn mọi scheme/host không an toàn.
 */
export function normalizeYouTubeInput(raw) {
  const trimmed = String(raw ?? '').trim();
  if (!trimmed) {
    return { ok: false, error: 'Vui lòng nhập link YouTube hoặc từ khóa tìm kiếm' };
  }

  if (
    /^(?:javascript|data|vbscript|file|intent|content|about|blob|ftp):/i.test(trimmed) ||
    /\b(?:javascript|data|vbscript|file|intent|content):[^\s]*/i.test(trimmed)
  ) {
    return { ok: false, error: 'URL không hợp lệ hoặc không được phép' };
  }

  let candidateUrl = null;
  const schemeMatch = trimmed.match(/([a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^\s"'<>()]+)/);
  if (schemeMatch) {
    candidateUrl = schemeMatch[1].replace(/[.,!?;:)\]]+$/, '');
  } else if (/^(?:www\.|m\.|music\.)?(?:youtube\.com|youtu\.be)\//i.test(trimmed)) {
    candidateUrl = `https://${trimmed}`;
  }

  if (candidateUrl) {
    let parsedUrl;
    try {
      parsedUrl = new URL(candidateUrl);
    } catch {
      return { ok: false, error: 'URL YouTube không hợp lệ' };
    }
    return parseYouTubeUrl(parsedUrl);
  }

  const handleMatch = trimmed.match(/^(@[A-Za-z0-9_.-]{2,64})(\/live)?$/i);
  if (handleMatch) {
    const liveSuffix = handleMatch[2] ? '/live' : '';
    return { ok: true, kind: 'live_channel', normalized: `https://www.youtube.com/${handleMatch[1]}${liveSuffix}` };
  }

  return { ok: true, kind: 'search', normalized: trimmed };
}

/**
 * Hiển thị câu lệnh ADB tương đương mà App Cầu Nối (Phần 2) sẽ chạy trên Box Viettel
 */
export function commandToAdbPreview(cmd) {
  if (!cmd) return '';
  switch (cmd.type) {
    case 'KEY':
      return `input keyevent ${cmd.keycode}  # ${cmd.key}`;
    case 'CHANNEL': {
      const digits = String(cmd.number || '').replace(/\D/g, '').split('');
      const codes = digits.map((d) => 7 + Number(d)).join(' ');
      const okPart = cmd.confirmOk ? ' 23' : '';
      return `input keyevent ${codes}${okPart}  # Kênh ${cmd.number}${cmd.name ? ` (${cmd.name})` : ''}`;
    }
    case 'APP':
      return `monkey -p ${cmd.packageName} -c android.intent.category.LEANBACK_LAUNCHER 1`;
    case 'YOUTUBE': {
      const rawInput = String(cmd.input || '').trim();
      const targetUrl = /^https:\/\//i.test(rawInput)
        ? rawInput
        : `https://www.youtube.com/results?search_query=${encodeURIComponent(rawInput)}`;
      return `am start -a android.intent.action.VIEW -d "${targetUrl}" com.google.android.youtube.tv`;
    }
    case 'TEXT': {
      const escaped = String(cmd.text || '').replace(/\s+/g, '%s');
      return `input text "${escaped}"${cmd.submit ? ' && input keyevent 66' : ''}`;
    }
    case 'PAIR_TV_START':
      return `# Remote v2 Pairing: khởi tạo ghép mã 6 ký tự (port 6467)`;
    case 'PAIR_TV_FINISH':
      return `# Remote v2 Pairing: gửi mã xác nhận ${cmd.code || ''}`;
    case 'PAIR_TV_CANCEL':
      return `# Remote v2 Pairing: hủy phiên ghép đôi`;
    case 'PING':
      return `# PING kiểm tra trạng thái Box`;
    default:
      return `# ${cmd.type}`;
  }
}

export function sanitizeUiMode(mode) {
  return mode === 'full' ? 'full' : 'youtube';
}

export function pushRecentYouTube(list, entry, max = 5) {
  const safeList = Array.isArray(list) ? list : [];
  const rawInput = String(entry?.input ?? '').trim();
  if (!rawInput) return safeList.slice(0, max);
  const title = String(entry?.title ?? rawInput).trim() || rawInput;
  const mode = entry?.mode === 'browse' ? 'browse' : 'autoplay';
  const key = rawInput.toLowerCase();
  const filtered = safeList.filter(
    (item) => item && typeof item.input === 'string' && item.input.trim().toLowerCase() !== key
  );
  return [{ title, input: rawInput, mode }, ...filtered].slice(0, Math.max(1, max));
}

export function getDefaultConfig() {
  return {
    brokerPreset: 'emqx-public',
    brokerUrl: BROKER_PRESETS[0].url,
    username: '',
    password: '',
    roomId: generateRoomId(),
    pin: generatePin(),
    deviceName: 'Box Viettel Phòng Khách',
    haptics: true,
    uiMode: 'youtube',
    hidePairBanner: false,
    channelEnsureApp: true,
    channelConfirmOk: false,
    channels: DEFAULT_CHANNELS.map((c) => ({ ...c })),
    youtubePresets: DEFAULT_YOUTUBE_PRESETS.map((p) => ({ ...p })),
    recentYouTube: [],
  };
}

export function loadConfig() {
  const defaults = getDefaultConfig();
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) {
      saveConfig(defaults);
      return defaults;
    }
    const parsed = JSON.parse(raw);
    return {
      ...defaults,
      ...parsed,
      roomId: sanitizeRoomId(parsed.roomId || defaults.roomId),
      uiMode: sanitizeUiMode(parsed.uiMode),
      hidePairBanner: Boolean(parsed.hidePairBanner),
      channels:
        Array.isArray(parsed.channels) && parsed.channels.length
          ? parsed.channels
          : defaults.channels,
      youtubePresets:
        Array.isArray(parsed.youtubePresets)
          ? parsed.youtubePresets
          : defaults.youtubePresets,
      recentYouTube: Array.isArray(parsed.recentYouTube)
        ? parsed.recentYouTube.filter((r) => r && typeof r.input === 'string' && r.input.trim()).slice(0, 5)
        : [],
    };
  } catch {
    return defaults;
  }
}

export function saveConfig(cfg) {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(cfg));
  } catch {
    // ignore storage quota errors
  }
}

export function encodeShareConfig(cfg, options = {}) {
  const minimal = {
    b: cfg.brokerPreset,
    u: cfg.brokerUrl,
    un: cfg.username || '',
    r: cfg.roomId,
    p: cfg.pin,
    n: cfg.deviceName,
  };
  if (options && options.includeBrokerPassword && cfg.password) {
    minimal.pw = cfg.password;
  }
  const json = JSON.stringify(minimal);
  const bytes = textEncoder.encode(json);
  let bin = '';
  for (const byte of bytes) bin += String.fromCharCode(byte);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function decodeShareConfig(encoded) {
  try {
    const b64 = encoded.replace(/-/g, '+').replace(/_/g, '/');
    const pad = b64.length % 4 ? '='.repeat(4 - (b64.length % 4)) : '';
    const bin = atob(b64 + pad);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    const data = JSON.parse(new TextDecoder().decode(bytes));
    if (!data || !data.r) return null;
    return {
      brokerPreset: data.b || 'emqx-public',
      brokerUrl: data.u || BROKER_PRESETS[0].url,
      username: data.un || '',
      password: data.pw || '',
      roomId: sanitizeRoomId(data.r),
      pin: String(data.p || ''),
      deviceName: String(data.n || 'Box Viettel TV360'),
    };
  } catch {
    return null;
  }
}
