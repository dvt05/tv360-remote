import { MqttWsClient } from './mqtt-client.js';
import {
  ANDROID_KEYS,
  BROKER_PRESETS,
  DEFAULT_YOUTUBE_PRESETS,
  MIN_PIN_LENGTH,
  QUICK_APPS,
  buildTopics,
  commandToAdbPreview,
  createCommandPayload,
  decodeShareConfig,
  encodeShareConfig,
  generatePin,
  generateRoomId,
  loadConfig,
  normalizeYouTubeInput,
  pushRecentYouTube,
  sanitizeRoomId,
  sanitizeUiMode,
  saveConfig,
} from './protocol.js';

// Đăng ký Service Worker để cài ra màn hình chính như app thật (PWA)
if ('serviceWorker' in navigator) {
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('./sw.js').catch(() => {});
  });
}

const ENGINE_LABELS = {
  atv_remote_v2: 'Remote v2',
  adb: 'ADB',
  overlay: 'Vượt chạy ngầm',
  accessibility: 'Trợ năng',
  basic: 'Cơ bản',
  simulator: 'Giả lập',
};

let config = loadConfig();
applyConfigFromUrlHash();

let mqtt = null;
let topics = buildTopics(config.roomId);
let boxState = null;
const pendingCommands = new Map(); // cmdId -> { sentAt, label, type }
let dialBuffer = '';
let dialAutoTimer = null;
let toastTimer = null;

// DOM Elements
const elAppShell = document.getElementById('appShell');
const elDeviceTitle = document.getElementById('deviceTitle');
const elMqttDot = document.getElementById('mqttDot');
const elMqttStatusText = document.getElementById('mqttStatusText');
const elBoxBadge = document.getElementById('boxBadge');
const elBoxDetail = document.getElementById('boxDetail');
const elBoxScreenTitle = document.getElementById('boxScreenTitle');
const elBtnPingBox = document.getElementById('btnPingBox');
const elPairRemoteBanner = document.getElementById('pairRemoteBanner');
const elPairBannerTitle = document.getElementById('pairBannerTitle');
const elPairBannerDesc = document.getElementById('pairBannerDesc');
const elBtnPairStart = document.getElementById('btnPairStart');
const elBtnPairDismiss = document.getElementById('btnPairDismiss');
const elPairCodeForm = document.getElementById('pairCodeForm');
const elPairCodeInput = document.getElementById('pairCodeInput');
const elBtnPairCancel = document.getElementById('btnPairCancel');
const elVolLabel = document.getElementById('volLabel');
const elCompactVolLabel = document.getElementById('compactVolLabel');
const elCompactQuickApps = document.getElementById('compactQuickApps');
const elQuickApps = document.getElementById('quickAppsStrip');
const elFavChannels = document.getElementById('favChannelsStrip');
const elYtPlayForm = document.getElementById('ytPlayForm');
const elYtInput = document.getElementById('ytInput');
const elYtAutoplayCheck = document.getElementById('ytAutoplayCheck');
const elYtRecentWrap = document.getElementById('ytRecentWrap');
const elYtRecentChips = document.getElementById('ytRecentChips');
const elBtnClearRecentYt = document.getElementById('btnClearRecentYt');
const elBtnQuickEditYt = document.getElementById('btnQuickEditYt');
const elYtPresetsGrid = document.getElementById('ytPresetsGrid');
const elChkChannelEnsureApp = document.getElementById('chkChannelEnsureApp');
const elDialDigits = document.getElementById('dialDigits');
const elLogBox = document.getElementById('logBox');
const elTopicSummary = document.getElementById('topicSummary');
const elSimLink = document.getElementById('openSimulatorLink');
const elToast = document.getElementById('toast');

// Settings Modal DOM
const elModal = document.getElementById('settingsModal');
const elCfgDeviceName = document.getElementById('cfgDeviceName');
const elCfgRoomId = document.getElementById('cfgRoomId');
const elCfgPin = document.getElementById('cfgPin');
const elCfgBrokerPreset = document.getElementById('cfgBrokerPreset');
const elBrokerPresetNote = document.getElementById('brokerPresetNote');
const elCustomBrokerFields = document.getElementById('customBrokerFields');
const elCfgBrokerUrl = document.getElementById('cfgBrokerUrl');
const elCfgUsername = document.getElementById('cfgUsername');
const elCfgPassword = document.getElementById('cfgPassword');
const elCfgChannelConfirmOk = document.getElementById('cfgChannelConfirmOk');
const elChannelEditorList = document.getElementById('channelEditorList');
const elYtEditorList = document.getElementById('ytEditorList');
const elCfgShareIncludePw = document.getElementById('cfgShareIncludePassword');

function applyConfigFromUrlHash() {
  const hash = window.location.hash || '';
  const match = hash.match(/cfg=([^&]+)/);
  if (!match) return;
  const imported = decodeShareConfig(match[1]);
  if (!imported) return;
  const keepLocalPw =
    !imported.password &&
    config.password &&
    imported.roomId === config.roomId &&
    imported.brokerUrl === config.brokerUrl;
  config = {
    ...config,
    ...imported,
    password: keepLocalPw ? config.password : imported.password,
  };
  saveConfig(config);
  history.replaceState(null, '', window.location.pathname + window.location.search);
  setTimeout(() => showToast(`Đã nhập cấu hình: ${config.deviceName}`), 350);
}

function hasValidPin(pin = config.pin) {
  return String(pin ?? '').trim().length >= MIN_PIN_LENGTH;
}

function vibrate(ms = 16) {
  if (config.haptics && navigator.vibrate) {
    try {
      navigator.vibrate(ms);
    } catch {
      // ignore
    }
  }
}

function showToast(msg) {
  elToast.textContent = msg;
  elToast.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => elToast.classList.remove('show'), 2400);
}

function formatTime(date = new Date()) {
  return date.toTimeString().slice(0, 8);
}

function escapeHtml(str) {
  return String(str ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

function appendLog(type, summary, adbLine = '') {
  const item = document.createElement('div');
  item.className = 'log-item';
  const cls = type === 'ok' ? 'log-ok' : type === 'err' ? 'log-err' : 'log-cmd';
  item.innerHTML =
    `<span class="log-time">${formatTime()}</span>` +
    `<span class="${cls}">${escapeHtml(summary)}</span>` +
    (adbLine ? `<span class="log-adb">$ ${escapeHtml(adbLine)}</span>` : '');
  elLogBox.prepend(item);
  while (elLogBox.children.length > 60) {
    elLogBox.removeChild(elLogBox.lastChild);
  }
}

function updateSimulatorLink() {
  const encoded = encodeShareConfig(config);
  elSimLink.href = `./simulator.html#cfg=${encoded}`;
}

function renderQuickApps() {
  elQuickApps.innerHTML = '';
  elCompactQuickApps.innerHTML = '';
  for (const app of QUICK_APPS) {
    const makeBtn = (extraClass = '') => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `r-btn pill-btn${app.id === 'tv360' ? ' app-tv360' : ''}${extraClass ? ` ${extraClass}` : ''}`;
      btn.textContent = app.name;
      btn.addEventListener('click', () => {
        vibrate(20);
        sendCommand(
          {
            type: 'APP',
            app: app.id,
            name: app.name,
            packageName: app.packageName,
            fallbackPackages: app.fallbackPackages,
          },
          `Mở ${app.name}`
        );
      });
      return btn;
    };
    elQuickApps.appendChild(makeBtn());
    if (app.id === 'tv360' || app.id === 'youtube' || app.id === 'vtvgo') {
      elCompactQuickApps.appendChild(makeBtn('compact-app-btn'));
    }
  }
  const homeBtn = document.createElement('button');
  homeBtn.type = 'button';
  homeBtn.className = 'r-btn pill-btn compact-app-btn';
  homeBtn.textContent = 'Trang chủ';
  homeBtn.addEventListener('click', () => sendKey('HOME'));
  elCompactQuickApps.appendChild(homeBtn);
}

function sendChannelCommand(number, name = '') {
  const cleanNum = String(number || '').trim();
  if (!cleanNum) return false;
  const label = name ? `Chuyển kênh ${name} (${cleanNum})` : `Chuyển tới kênh ${cleanNum}`;
  return sendCommand(
    {
      type: 'CHANNEL',
      number: cleanNum,
      ...(name ? { name } : {}),
      ensureApp: Boolean(config.channelEnsureApp),
      confirmOk: Boolean(config.channelConfirmOk),
    },
    label
  );
}

function renderFavChannels() {
  elFavChannels.innerHTML = '';
  for (const ch of config.channels) {
    const btn = document.createElement('button');
    btn.className = 'r-btn pill-btn ch-pill';
    btn.innerHTML = `<span>${escapeHtml(ch.name)}</span><span class="ch-num">${escapeHtml(ch.number)}</span>`;
    btn.addEventListener('click', () => {
      vibrate(18);
      sendChannelCommand(ch.number, ch.name);
    });
    elFavChannels.appendChild(btn);
  }
}

function recordRecentYouTube(title, input, mode) {
  config.recentYouTube = pushRecentYouTube(config.recentYouTube, { title, input, mode }, 5);
  saveConfig(config);
  renderRecentYouTube();
}

function renderRecentYouTube() {
  const items = Array.isArray(config.recentYouTube) ? config.recentYouTube : [];
  elYtRecentChips.innerHTML = '';
  if (!items.length) {
    elYtRecentWrap.style.display = 'none';
    return;
  }
  elYtRecentWrap.style.display = 'flex';
  for (const item of items) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'r-btn yt-recent-chip';
    btn.textContent = item.title || item.input;
    btn.addEventListener('click', () => {
      const norm = normalizeYouTubeInput(item.input);
      if (!norm.ok) {
        showToast(norm.error || 'Mục YouTube không hợp lệ');
        return;
      }
      const mode = item.mode === 'browse' ? 'browse' : 'autoplay';
      vibrate(20);
      const ok = sendCommand(
        {
          type: 'YOUTUBE',
          input: norm.normalized,
          mode,
          title: item.title || norm.normalized,
        },
        `YouTube: ${item.title || norm.normalized}`
      );
      if (ok) {
        recordRecentYouTube(item.title || norm.normalized, norm.normalized, mode);
        showToast(`Đang mở YouTube: ${item.title || norm.normalized}`);
      }
    });
    elYtRecentChips.appendChild(btn);
  }
}

function renderYouTubePresets() {
  elYtPresetsGrid.innerHTML = '';
  const presets = Array.isArray(config.youtubePresets) ? config.youtubePresets : DEFAULT_YOUTUBE_PRESETS;
  if (!presets.length) {
    const empty = document.createElement('p');
    empty.className = 'hint';
    empty.style.gridColumn = '1 / -1';
    empty.textContent = 'Chưa có nút YouTube yêu thích. Bấm "+ Sửa kênh" để thêm nút bấm nhanh.';
    elYtPresetsGrid.appendChild(empty);
    return;
  }

  for (const preset of presets) {
    const mode = preset.mode === 'browse' ? 'browse' : 'autoplay';
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'r-btn yt-preset-btn';
    btn.innerHTML =
      `<span class="yt-preset-name">${escapeHtml(preset.name)}</span>` +
      `<span class="yt-preset-mode${mode === 'browse' ? ' is-browse' : ''}">${
        mode === 'browse' ? 'Mở tìm kiếm' : 'Phát thẳng'
      }</span>`;
    btn.addEventListener('click', () => {
      const norm = normalizeYouTubeInput(preset.input);
      if (!norm.ok) {
        showToast(norm.error || 'Preset YouTube không hợp lệ');
        return;
      }
      vibrate(20);
      const ok = sendCommand(
        {
          type: 'YOUTUBE',
          input: norm.normalized,
          mode,
          title: preset.name,
        },
        `YouTube: ${preset.name}`
      );
      if (ok) {
        recordRecentYouTube(preset.name, norm.normalized, mode);
        showToast(`Đang mở YouTube: ${preset.name}`);
      }
    });
    elYtPresetsGrid.appendChild(btn);
  }
}

function renderPairingBanner() {
  const isAwaiting = boxState?.pairingState === 'awaiting_code';
  const isYoutubeMode = sanitizeUiMode(config.uiMode) === 'youtube';
  const showBanner = Boolean(
    boxState?.online &&
      boxState.pairingState &&
      boxState.pairingState !== 'paired' &&
      boxState.pairingState !== 'unavailable' &&
      (isAwaiting || (!isYoutubeMode && !config.hidePairBanner))
  );

  if (!showBanner) {
    elPairRemoteBanner.style.display = 'none';
    elPairCodeForm.style.display = 'none';
    elPairCodeInput.value = '';
    return;
  }

  elPairRemoteBanner.style.display = 'flex';
  if (isAwaiting) {
    elPairBannerTitle.textContent = 'Nhập mã 6 ký tự trên màn hình TV';
    elPairBannerDesc.textContent = 'Kiểm tra màn hình TV đang hiện mã hex (VD: A1B2C3) rồi nhập vào ô dưới.';
    elBtnPairStart.style.display = 'none';
    elBtnPairDismiss.style.display = 'none';
    elPairCodeForm.style.display = 'flex';
  } else {
    elPairBannerTitle.textContent = 'Chưa ghép Remote v2 (Bất tử sau mất điện)';
    elPairBannerDesc.textContent = 'Ghép 1 lần qua mã 6 ký tự trên TV để điều khiển ổn định không cần ADB.';
    elBtnPairStart.style.display = 'inline-flex';
    elBtnPairDismiss.style.display = 'inline-grid';
    elPairCodeForm.style.display = 'none';
    elPairCodeInput.value = '';
  }
}

function renderBoxState() {
  if (!boxState) {
    elBoxBadge.className = 'badge badge-wait';
    elBoxBadge.textContent = 'Chờ Box...';
    elBoxDetail.textContent = 'Chưa thấy Box online trong phòng này';
    elBoxScreenTitle.textContent = '';
    elBoxScreenTitle.style.display = 'none';
    elVolLabel.textContent = 'VOL';
    elCompactVolLabel.textContent = 'VOL';
    renderPairingBanner();
    return;
  }

  if (!boxState.online) {
    elBoxBadge.className = 'badge badge-offline';
    elBoxBadge.textContent = 'Box Offline';
    elBoxDetail.textContent = 'Box đang mất mạng hoặc chưa bật Bridge';
    elBoxScreenTitle.textContent = '';
    elBoxScreenTitle.style.display = 'none';
    renderPairingBanner();
    return;
  }

  elBoxBadge.className = 'badge badge-online';
  elBoxBadge.textContent = boxState.power === false ? 'Box Đang ngủ' : 'Box Online';

  const parts = [];
  if (boxState.currentApp) parts.push(boxState.currentApp);
  const onTv360 =
    !boxState.currentApp ||
    /tv360/i.test(boxState.currentApp) ||
    /tv360/i.test(boxState.currentPackage || '');
  if (onTv360 && (boxState.channelName || boxState.channelNumber)) {
    parts.push(
      boxState.channelName
        ? `Kênh ${boxState.channelNumber || ''} ${boxState.channelName}`.trim()
        : `Kênh ${boxState.channelNumber}`
    );
  }
  if (typeof boxState.volume === 'number') {
    const volText = boxState.muted ? 'MUTE' : `V${boxState.volume}`;
    elVolLabel.textContent = volText;
    elCompactVolLabel.textContent = boxState.muted ? 'Tắt tiếng' : `Âm ${boxState.volume}%`;
    parts.push(boxState.muted ? 'Tắt tiếng' : `Âm lượng ${boxState.volume}%`);
  }
  if (boxState.engine) {
    parts.push(`[${ENGINE_LABELS[boxState.engine] || boxState.engine}]`);
  }

  elBoxDetail.textContent = parts.join(' · ') || 'Sẵn sàng nhận lệnh';

  const screenTitle = typeof boxState.screenTitle === 'string' ? boxState.screenTitle.trim() : '';
  if (screenTitle) {
    elBoxScreenTitle.textContent = `📺 Đang hiện: ${screenTitle}`;
    elBoxScreenTitle.style.display = 'block';
  } else {
    elBoxScreenTitle.textContent = '';
    elBoxScreenTitle.style.display = 'none';
  }

  renderPairingBanner();
}

function setMqttUiStatus(status) {
  elMqttDot.className = 'dot';
  switch (status) {
    case 'connected':
      elMqttDot.classList.add('online');
      elMqttStatusText.textContent = `MQTT Cloud · Phòng ${config.roomId}`;
      break;
    case 'connecting':
    case 'reconnecting':
      elMqttDot.classList.add('connecting');
      elMqttStatusText.textContent =
        status === 'reconnecting' ? 'Đang kết nối lại MQTT...' : 'Đang kết nối MQTT Cloud...';
      break;
    default:
      elMqttDot.classList.add('offline');
      elMqttStatusText.textContent = 'Mất kết nối MQTT';
      break;
  }
}

function connectMqtt() {
  if (mqtt) {
    mqtt.disconnect();
    mqtt = null;
  }

  topics = buildTopics(config.roomId);
  boxState = null;
  renderBoxState();
  elDeviceTitle.textContent = config.deviceName;
  elTopicSummary.textContent = `Topic: ${topics.cmd}`;
  updateSimulatorLink();

  const clientId = `remote_${Math.random().toString(16).slice(2, 10)}`;
  mqtt = new MqttWsClient({
    url: config.brokerUrl,
    clientId,
    username: config.username,
    password: config.password,
    keepAlive: 25,
    reconnect: true,
  });

  mqtt.on('status', setMqttUiStatus);

  mqtt.on('connect', () => {
    appendLog('ok', `Đã kết nối ${config.brokerUrl} (Phòng: ${config.roomId})`);
    mqtt.subscribe(topics.state, 0);
    mqtt.subscribe(topics.ack, 0);
    // Hỏi trạng thái Box ngay khi vừa vào app
    sendCommand({ type: 'PING' }, 'Kiểm tra kết nối Box', { silentToast: true });
  });

  mqtt.on('message', (topic, payloadText) => {
    let data = null;
    try {
      data = JSON.parse(payloadText);
    } catch {
      return;
    }

    if (topic === topics.state) {
      boxState = data;
      renderBoxState();
      return;
    }

    if (topic === topics.ack) {
      const pending = pendingCommands.get(data.id);
      if (pending) {
        const rtt = Math.max(1, Date.now() - pending.sentAt);
        pendingCommands.delete(data.id);
        elBtnPingBox.textContent = `${rtt}ms`;
        if (data.ok) {
          const detailSuffix = data.detail ? ` — ${data.detail}` : '';
          appendLog('ok', `✓ Box đã thực thi: ${pending.label} (${rtt}ms)${detailSuffix}`);
          if (pending.type === 'PAIR_TV_FINISH') {
            elPairCodeInput.value = '';
            showToast('Ghép Remote v2 thành công!');
          }
        } else {
          appendLog('err', `✗ Box từ chối: ${data.error || 'Sai mã PIN'}`);
          showToast(data.error || 'Box từ chối lệnh (kiểm tra Mã PIN)');
        }
      }
    }
  });

  mqtt.on('error', (err) => {
    appendLog('err', err.message);
  });

  mqtt.connect();
}

function sendCommand(body, label, options = {}) {
  const cleanPin = String(config.pin ?? '').trim();
  if (cleanPin.length < MIN_PIN_LENGTH) {
    showToast(`Mã PIN phải có ít nhất ${MIN_PIN_LENGTH} ký tự — hãy đặt PIN trong Cài đặt`);
    if (!elModal.classList.contains('open')) {
      openSettings();
      elCfgPin.focus();
    }
    return false;
  }

  if (!mqtt || !mqtt.connected) {
    if (!options.silentToast) {
      showToast('Chưa kết nối được MQTT Cloud...');
    }
    return false;
  }

  const normalizedBody = { ...body };
  if (normalizedBody.type === 'CHANNEL') {
    normalizedBody.ensureApp = Boolean(normalizedBody.ensureApp);
    normalizedBody.confirmOk = Boolean(normalizedBody.confirmOk);
  } else if (normalizedBody.type === 'TEXT') {
    normalizedBody.submit = normalizedBody.submit !== false;
  }

  const payload = createCommandPayload(normalizedBody, config.roomId, cleanPin);
  if (!payload.sig) {
    showToast('Không thể ký gói lệnh (kiểm tra lại Mã PIN)');
    return false;
  }

  const ok = mqtt.publish(topics.cmd, payload, { qos: 0, retain: false });
  if (ok) {
    pendingCommands.set(payload.id, { sentAt: Date.now(), label, type: payload.type });
    // Dọn map chống rò rỉ bộ nhớ nếu Box offline không ACK
    if (pendingCommands.size > 40) {
      const firstKey = pendingCommands.keys().next().value;
      pendingCommands.delete(firstKey);
    }
    appendLog('cmd', `→ ${label}`, commandToAdbPreview(payload));
    if (!options.silentToast && boxState && !boxState.online) {
      showToast('Đã gửi lệnh (lưu ý: Box đang báo Offline)');
    }
  }
  return ok;
}

function sendKey(keyName) {
  const def = ANDROID_KEYS[keyName];
  if (!def) return;
  vibrate(16);
  sendCommand(
    {
      type: 'KEY',
      key: keyName,
      keycode: def.code,
    },
    def.label
  );
}

// Gắn sự kiện bấm & giữ lặp lại (press-and-hold) cho các nút remote
function bindRemoteButtons() {
  const buttons = document.querySelectorAll('[data-key]');
  for (const btn of buttons) {
    const keyName = btn.dataset.key;
    const allowRepeat = btn.dataset.repeat === 'true';

    let holdTimeout = null;
    let repeatInterval = null;
    let handledByPointer = false;

    const stopRepeat = () => {
      btn.classList.remove('is-pressed');
      if (holdTimeout) {
        clearTimeout(holdTimeout);
        holdTimeout = null;
      }
      if (repeatInterval) {
        clearInterval(repeatInterval);
        repeatInterval = null;
      }
    };

    btn.addEventListener('pointerdown', (e) => {
      if (e.button !== 0 && e.pointerType === 'mouse') return;
      handledByPointer = true;
      btn.classList.add('is-pressed');
      sendKey(keyName);

      if (allowRepeat) {
        holdTimeout = setTimeout(() => {
          repeatInterval = setInterval(() => sendKey(keyName), 155);
        }, 380);
      }
    });

    btn.addEventListener('pointerup', stopRepeat);
    btn.addEventListener('pointerleave', stopRepeat);
    btn.addEventListener('pointercancel', stopRepeat);

    // Hỗ trợ bàn phím / Enter cho accessibility
    btn.addEventListener('click', () => {
      if (handledByPointer) {
        handledByPointer = false;
        return;
      }
      sendKey(keyName);
    });
  }
}

// Ghép nối Android TV Remote v2 từ điện thoại
function bindPairingBanner() {
  elBtnPairStart.addEventListener('click', () => {
    vibrate(18);
    sendCommand({ type: 'PAIR_TV_START' }, 'Bắt đầu ghép Remote v2');
  });

  elPairCodeForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const code = elPairCodeInput.value.trim().toUpperCase();
    if (!/^[0-9A-F]{6}$/.test(code)) {
      showToast('Mã ghép đôi phải gồm đúng 6 ký tự hex (0-9, A-F)');
      elPairCodeInput.focus();
      return;
    }
    vibrate(20);
    sendCommand({ type: 'PAIR_TV_FINISH', code }, `Xác nhận mã ghép Remote v2 (${code})`);
  });

  elBtnPairCancel.addEventListener('click', () => {
    vibrate(14);
    elPairCodeInput.value = '';
    sendCommand({ type: 'PAIR_TV_CANCEL' }, 'Hủy ghép Remote v2');
  });

  elBtnPairDismiss.addEventListener('click', () => {
    config.hidePairBanner = true;
    saveConfig(config);
    renderPairingBanner();
    showToast('Đã ẩn thông báo ghép Remote v2');
  });
}

function activateDeckTab(target) {
  const tabBtns = document.querySelectorAll('.tab-btn');
  const panels = document.querySelectorAll('.tab-panel');
  tabBtns.forEach((b) => {
    const active = b.dataset.tab === target;
    b.classList.toggle('active', active);
    b.setAttribute('aria-selected', String(active));
  });
  panels.forEach((p) => p.classList.toggle('active', p.id === `tab-${target}`));
}

function applyUiMode(mode, { persist = true } = {}) {
  const safeMode = sanitizeUiMode(mode);
  config.uiMode = safeMode;
  if (persist) saveConfig(config);

  elAppShell.classList.toggle('mode-youtube', safeMode === 'youtube');
  elAppShell.classList.toggle('mode-full', safeMode === 'full');

  document.querySelectorAll('.mode-btn').forEach((btn) => {
    const active = btn.dataset.uiMode === safeMode;
    btn.classList.toggle('active', active);
    btn.setAttribute('aria-selected', String(active));
  });

  if (safeMode === 'youtube') {
    const activeTab = document.querySelector('.tab-btn.active')?.dataset.tab;
    if (activeTab !== 'youtube' && activeTab !== 'logs') {
      activateDeckTab('youtube');
    }
  }
  renderPairingBanner();
}

function bindUiModeSwitch() {
  document.querySelectorAll('.mode-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      vibrate(12);
      applyUiMode(btn.dataset.uiMode);
    });
  });
  applyUiMode(config.uiMode, { persist: false });
}

// Tab YouTube 1 chạm
function bindYouTube() {
  elYtPlayForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const norm = normalizeYouTubeInput(elYtInput.value);
    if (!norm.ok) {
      vibrate(10);
      showToast(norm.error || 'Vui lòng nhập link YouTube hoặc từ khóa hợp lệ');
      elYtInput.focus();
      return;
    }

    const mode = elYtAutoplayCheck.checked ? 'autoplay' : 'browse';
    vibrate(20);
    const body = {
      type: 'YOUTUBE',
      input: norm.normalized,
      mode,
    };
    if (norm.kind === 'search') {
      body.title = norm.normalized;
    }
    const ok = sendCommand(
      body,
      `YouTube (${mode === 'autoplay' ? 'phát thẳng' : 'tìm kiếm'}): ${norm.normalized}`
    );
    if (ok) {
      const displayTitle = norm.kind === 'search' ? norm.normalized : norm.normalized.replace(/^https:\/\/www\.youtube\.com\//i, '');
      recordRecentYouTube(displayTitle, norm.normalized, mode);
      elYtInput.value = '';
      showToast(mode === 'autoplay' ? 'Đang gửi lệnh phát thẳng YouTube...' : 'Đang mở trang tìm kiếm YouTube...');
    }
  });

  elBtnClearRecentYt.addEventListener('click', () => {
    config.recentYouTube = [];
    saveConfig(config);
    renderRecentYouTube();
  });

  elBtnQuickEditYt.addEventListener('click', () => {
    openSettings();
    setTimeout(() => {
      elYtEditorList.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }, 80);
  });
}

// Bàn phím số 0-9 chọn kênh
function bindNumpad() {
  elChkChannelEnsureApp.checked = config.channelEnsureApp !== false;
  elChkChannelEnsureApp.addEventListener('change', () => {
    config.channelEnsureApp = elChkChannelEnsureApp.checked;
    saveConfig(config);
  });

  const updatePreview = () => {
    elDialDigits.textContent = dialBuffer || '---';
  };

  const commitDial = () => {
    clearTimeout(dialAutoTimer);
    if (!dialBuffer) return;
    const num = dialBuffer;
    dialBuffer = '';
    updatePreview();
    sendChannelCommand(num);
  };

  document.querySelectorAll('[data-digit]').forEach((btn) => {
    btn.addEventListener('click', () => {
      vibrate(14);
      const digit = btn.dataset.digit;
      if (dialBuffer.length >= 4) dialBuffer = '';
      dialBuffer += digit;
      updatePreview();
      clearTimeout(dialAutoTimer);
      dialAutoTimer = setTimeout(commitDial, 1600);
    });
  });

  document.getElementById('btnDialClear').addEventListener('click', () => {
    vibrate(12);
    clearTimeout(dialAutoTimer);
    dialBuffer = dialBuffer.slice(0, -1);
    updatePreview();
  });

  document.getElementById('btnDialGo').addEventListener('click', () => {
    vibrate(20);
    commitDial();
  });
}

// Chuyển tab dưới cùng
function bindTabs() {
  const tabBtns = document.querySelectorAll('.tab-btn');
  tabBtns.forEach((btn) => {
    btn.addEventListener('click', () => {
      activateDeckTab(btn.dataset.tab);
    });
  });
}

// Gửi văn bản tìm kiếm lên TV
function bindTextInput() {
  const form = document.getElementById('textSendForm');
  const input = document.getElementById('tvTextInput');
  form.addEventListener('submit', (e) => {
    e.preventDefault();
    const text = input.value.trim();
    if (!text) return;
    vibrate(18);
    sendCommand({ type: 'TEXT', text, submit: true }, `Gõ chữ: "${text}"`);
    input.value = '';
    showToast(`Đã gửi chữ lên TV: ${text}`);
  });
}

// Modal Cài đặt
function initBrokerPresets() {
  elCfgBrokerPreset.innerHTML = '';
  for (const preset of BROKER_PRESETS) {
    const opt = document.createElement('option');
    opt.value = preset.id;
    opt.textContent = preset.label;
    elCfgBrokerPreset.appendChild(opt);
  }
}

function syncBrokerPresetUi() {
  const preset = BROKER_PRESETS.find((p) => p.id === elCfgBrokerPreset.value) || BROKER_PRESETS[0];
  elBrokerPresetNote.textContent = preset.note;
  const isCustom = preset.id === 'custom';
  elCustomBrokerFields.style.display = isCustom ? 'flex' : 'none';
  if (!isCustom) {
    elCfgBrokerUrl.value = preset.url;
  }
}

function appendChannelEditorRow(ch = { name: '', number: '' }) {
  const row = document.createElement('div');
  row.className = 'channel-editor-row';
  row.innerHTML = `
    <input type="text" class="ch-edit-name" value="${escapeHtml(ch.name)}" placeholder="Tên kênh (VD: VTV1)" />
    <input type="text" class="ch-edit-num" value="${escapeHtml(ch.number)}" inputmode="numeric" placeholder="Số" />
    <button type="button" class="btn-danger-sm" title="Xóa">×</button>
  `;
  row.querySelector('.btn-danger-sm').addEventListener('click', () => {
    row.remove();
  });
  elChannelEditorList.appendChild(row);
}

function renderChannelEditor(channels) {
  elChannelEditorList.innerHTML = '';
  channels.forEach((ch) => appendChannelEditorRow(ch));
}

function appendYtEditorRow(preset = { name: '', input: '', mode: 'autoplay' }) {
  const mode = preset.mode === 'browse' ? 'browse' : 'autoplay';
  const row = document.createElement('div');
  row.className = 'yt-editor-row';
  row.innerHTML = `
    <div class="yt-editor-top">
      <input type="text" class="yt-edit-name" value="${escapeHtml(preset.name)}" placeholder="Tên nút (VD: VTV24 Live)" />
      <button type="button" class="btn-danger-sm" title="Xóa">×</button>
    </div>
    <div class="yt-editor-bottom">
      <input type="text" class="yt-edit-input" value="${escapeHtml(preset.input)}" placeholder="Link YouTube hoặc từ khóa" />
      <select class="yt-edit-mode" aria-label="Chế độ phát YouTube">
        <option value="autoplay"${mode === 'autoplay' ? ' selected' : ''}>Phát thẳng</option>
        <option value="browse"${mode === 'browse' ? ' selected' : ''}>Mở tìm kiếm</option>
      </select>
    </div>
  `;
  row.querySelector('.btn-danger-sm').addEventListener('click', () => {
    row.remove();
  });
  elYtEditorList.appendChild(row);
}

function renderYtEditor(presets) {
  elYtEditorList.innerHTML = '';
  presets.forEach((preset) => appendYtEditorRow(preset));
}

function openSettings() {
  elCfgDeviceName.value = config.deviceName;
  elCfgRoomId.value = config.roomId;
  elCfgPin.value = config.pin;
  elCfgBrokerPreset.value = config.brokerPreset || 'emqx-public';
  elCfgBrokerUrl.value = config.brokerUrl;
  elCfgUsername.value = config.username || '';
  elCfgPassword.value = config.password || '';
  elCfgChannelConfirmOk.checked = Boolean(config.channelConfirmOk);
  elCfgShareIncludePw.checked = false;
  syncBrokerPresetUi();
  renderChannelEditor(config.channels);
  renderYtEditor(Array.isArray(config.youtubePresets) ? config.youtubePresets : DEFAULT_YOUTUBE_PRESETS);
  elModal.classList.add('open');
}

function closeSettings() {
  elModal.classList.remove('open');
}

function copyShareLink(includeBrokerPassword = false) {
  const encoded = encodeShareConfig(config, { includeBrokerPassword });
  const url = `${window.location.origin}${window.location.pathname}#cfg=${encoded}`;
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard
      .writeText(url)
      .then(() =>
        showToast(
          includeBrokerPassword
            ? 'Đã sao chép link chia sẻ (có kèm mật khẩu Broker)!'
            : 'Đã sao chép link chia sẻ cấu hình!'
        )
      )
      .catch(() => prompt('Sao chép link này gửi cho người nhà:', url));
  } else {
    prompt('Sao chép link này gửi cho người nhà:', url);
  }
}

function bindSettings() {
  initBrokerPresets();

  document.getElementById('btnOpenSettings').addEventListener('click', openSettings);
  document.getElementById('btnCloseSettings').addEventListener('click', closeSettings);
  document.getElementById('btnCancelSettings').addEventListener('click', closeSettings);
  document.getElementById('btnShareQuick').addEventListener('click', () => copyShareLink(false));
  document.getElementById('btnCopyShareLink').addEventListener('click', () => {
    copyShareLink(Boolean(elCfgShareIncludePw.checked));
  });

  elModal.addEventListener('click', (e) => {
    if (e.target === elModal) closeSettings();
  });

  elCfgBrokerPreset.addEventListener('change', syncBrokerPresetUi);

  document.getElementById('btnGenRoom').addEventListener('click', () => {
    elCfgRoomId.value = generateRoomId();
  });

  document.getElementById('btnGenPin').addEventListener('click', () => {
    elCfgPin.value = generatePin();
  });

  document.getElementById('btnAddChannel').addEventListener('click', () => {
    appendChannelEditorRow({ name: '', number: '' });
  });

  document.getElementById('btnAddYtPreset').addEventListener('click', () => {
    appendYtEditorRow({ name: '', input: '', mode: 'autoplay' });
  });

  document.getElementById('btnSaveSettings').addEventListener('click', () => {
    const pin = elCfgPin.value.trim();
    if (pin.length < MIN_PIN_LENGTH) {
      showToast(`Mã PIN bảo mật phải có ít nhất ${MIN_PIN_LENGTH} ký tự!`);
      elCfgPin.focus();
      return;
    }

    const presetId = elCfgBrokerPreset.value;
    const preset = BROKER_PRESETS.find((p) => p.id === presetId);
    const brokerUrl =
      presetId === 'custom' ? elCfgBrokerUrl.value.trim() : preset?.url || BROKER_PRESETS[0].url;

    if (!brokerUrl.startsWith('ws://') && !brokerUrl.startsWith('wss://')) {
      showToast('URL Broker phải bắt đầu bằng wss:// hoặc ws://');
      return;
    }

    const editedChannels = [];
    elChannelEditorList.querySelectorAll('.channel-editor-row').forEach((row) => {
      const name = row.querySelector('.ch-edit-name').value.trim();
      const number = row.querySelector('.ch-edit-num').value.trim();
      if (name && number) editedChannels.push({ name, number });
    });

    const editedYtPresets = [];
    const ytRows = elYtEditorList.querySelectorAll('.yt-editor-row');
    for (const row of ytRows) {
      const name = row.querySelector('.yt-edit-name').value.trim();
      const rawInput = row.querySelector('.yt-edit-input').value.trim();
      const mode = row.querySelector('.yt-edit-mode').value === 'browse' ? 'browse' : 'autoplay';
      if (!name && !rawInput) continue;
      if (!name || !rawInput) {
        showToast('Mỗi nút YouTube yêu thích cần có đủ Tên nút và Link/Từ khóa');
        return;
      }
      const norm = normalizeYouTubeInput(rawInput);
      if (!norm.ok) {
        showToast(`Nút "${name}": ${norm.error}`);
        return;
      }
      editedYtPresets.push({ name, input: norm.normalized, mode });
    }

    config = {
      ...config,
      deviceName: elCfgDeviceName.value.trim() || 'Box Viettel TV360',
      roomId: sanitizeRoomId(elCfgRoomId.value),
      pin,
      brokerPreset: presetId,
      brokerUrl,
      username: presetId === 'custom' ? elCfgUsername.value.trim() : '',
      password: presetId === 'custom' ? elCfgPassword.value : '',
      channelConfirmOk: Boolean(elCfgChannelConfirmOk.checked),
      channels: editedChannels.length ? editedChannels : config.channels,
      youtubePresets: editedYtPresets,
    };

    saveConfig(config);
    renderFavChannels();
    renderYouTubePresets();
    closeSettings();
    connectMqtt();
    showToast('Đã lưu cài đặt & kết nối lại MQTT!');
  });

  elBtnPingBox.addEventListener('click', () => {
    vibrate(14);
    elBtnPingBox.textContent = '...';
    sendCommand({ type: 'PING' }, 'Ping đo độ trễ');
  });

  document.getElementById('btnClearLogs').addEventListener('click', () => {
    elLogBox.innerHTML = '';
  });
}

// Khởi chạy ứng dụng
renderQuickApps();
renderFavChannels();
renderYouTubePresets();
renderRecentYouTube();
bindUiModeSwitch();
bindRemoteButtons();
bindPairingBanner();
bindYouTube();
bindNumpad();
bindTabs();
bindTextInput();
bindSettings();
connectMqtt();

if (!hasValidPin()) {
  setTimeout(() => {
    if (!elModal.classList.contains('open')) {
      showToast(`Mã PIN hiện tại dưới ${MIN_PIN_LENGTH} ký tự — vui lòng đặt PIN mới`);
      openSettings();
      elCfgPin.focus();
    }
  }, 400);
}
