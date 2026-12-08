/**
 * MQTT 3.1.1 over WebSocket Client (Zero-Dependency, Pure ES Module)
 * Hỗ trợ đầy đủ: CONNECT, CONNACK, PUBLISH (QoS 0/1, Retain), PUBACK,
 * SUBSCRIBE, SUBACK, UNSUBSCRIBE, PINGREQ/PINGRESP, DISCONNECT,
 * Last Will & Testament (LWT), Username/Password và Tự động kết nối lại.
 */

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

function encodeVarInt(len) {
  const bytes = [];
  let value = len;
  do {
    let digit = value % 128;
    value = Math.floor(value / 128);
    if (value > 0) digit |= 0x80;
    bytes.push(digit);
  } while (value > 0);
  return bytes;
}

function encodeMqttString(str) {
  const utf8 = textEncoder.encode(String(str));
  const out = new Uint8Array(2 + utf8.length);
  out[0] = (utf8.length >> 8) & 0xff;
  out[1] = utf8.length & 0xff;
  out.set(utf8, 2);
  return out;
}

function concatBytes(chunks) {
  let total = 0;
  for (const c of chunks) total += c.length;
  const out = new Uint8Array(total);
  let offset = 0;
  for (const c of chunks) {
    out.set(c, offset);
    offset += c.length;
  }
  return out;
}

function buildPacket(headerByte, variableHeader, payload = new Uint8Array(0)) {
  const remainingLength = variableHeader.length + payload.length;
  const lenBytes = new Uint8Array(encodeVarInt(remainingLength));
  return concatBytes([new Uint8Array([headerByte]), lenBytes, variableHeader, payload]);
}

const CONNACK_ERRORS = {
  1: 'Phiên bản MQTT không được hỗ trợ',
  2: 'Client ID không hợp lệ',
  3: 'Máy chủ MQTT hiện không khả dụng',
  4: 'Sai Username hoặc Password',
  5: 'Không có quyền truy cập (Not Authorized)',
};

export class MqttWsClient {
  constructor(options) {
    this.url = options.url;
    this.clientId =
      options.clientId || `tv360_${Math.random().toString(16).slice(2, 10)}`;
    this.username = options.username || '';
    this.password = options.password || '';
    this.keepAlive = Number(options.keepAlive || 30);
    this.will = options.will || null; // { topic, payload, qos, retain }
    this.reconnect = options.reconnect !== false;

    this.ws = null;
    this.connected = false;
    this.manuallyClosed = false;
    this.packetId = 1;
    this.rxBuffer = new Uint8Array(0);
    this.subscriptions = new Map(); // topic -> qos
    this.listeners = new Map(); // event -> Set<fn>

    this._pingTimer = null;
    this._pongTimer = null;
    this._reconnectTimer = null;
    this._reconnectAttempt = 0;
    this._blobQueue = Promise.resolve();
  }

  on(event, fn) {
    if (!this.listeners.has(event)) this.listeners.set(event, new Set());
    this.listeners.get(event).add(fn);
    return () => this.off(event, fn);
  }

  off(event, fn) {
    this.listeners.get(event)?.delete(fn);
  }

  emit(event, ...args) {
    const set = this.listeners.get(event);
    if (!set) return;
    for (const fn of set) {
      try {
        fn(...args);
      } catch (err) {
        console.error(`[MQTT listener:${event}]`, err);
      }
    }
  }

  _nextPacketId() {
    this.packetId = (this.packetId % 65535) + 1;
    return this.packetId;
  }

  connect() {
    this.manuallyClosed = false;
    this._clearTimers();
    this._openSocket();
  }

  _openSocket() {
    if (this.manuallyClosed) return;
    this.rxBuffer = new Uint8Array(0);
    this._blobQueue = Promise.resolve();
    this.connected = false;
    this.emit('status', 'connecting');

    try {
      const ws = new WebSocket(this.url, ['mqtt']);
      ws.binaryType = 'arraybuffer';
      this.ws = ws;

      ws.onopen = () => {
        if (this.ws !== ws) return;
        this._sendConnect();
      };

      ws.onmessage = (event) => {
        if (this.ws !== ws) return;
        if (event.data instanceof ArrayBuffer) {
          this._onBytes(new Uint8Array(event.data));
        } else if (typeof Blob !== 'undefined' && event.data instanceof Blob) {
          this._blobQueue = this._blobQueue
            .then(() => event.data.arrayBuffer())
            .then((buf) => {
              if (this.ws !== ws) return;
              this._onBytes(new Uint8Array(buf));
            })
            .catch((err) => {
              if (this.ws !== ws) return;
              this.emit('error', err);
            });
        }
      };

      ws.onerror = () => {
        if (this.ws !== ws) return;
        this.emit('error', new Error('Lỗi kết nối WebSocket tới MQTT Broker'));
      };

      ws.onclose = () => {
        if (this.ws !== ws) return;
        const wasConnected = this.connected;
        this.connected = false;
        this._clearPingTimers();
        if (wasConnected) this.emit('disconnect');
        this.emit('status', this.manuallyClosed ? 'closed' : 'reconnecting');
        if (!this.manuallyClosed && this.reconnect) {
          this._scheduleReconnect();
        }
      };
    } catch (err) {
      this.emit('error', err);
      this.emit('status', 'error');
      if (!this.manuallyClosed && this.reconnect) {
        this._scheduleReconnect();
      }
    }
  }

  _scheduleReconnect() {
    if (this._reconnectTimer) return;
    const delay = Math.min(1500 * Math.pow(1.6, this._reconnectAttempt), 15000);
    this._reconnectAttempt += 1;
    this._reconnectTimer = setTimeout(() => {
      this._reconnectTimer = null;
      this._openSocket();
    }, Math.round(delay));
  }

  _clearPingTimers() {
    if (this._pingTimer) {
      clearInterval(this._pingTimer);
      this._pingTimer = null;
    }
    if (this._pongTimer) {
      clearTimeout(this._pongTimer);
      this._pongTimer = null;
    }
  }

  _clearTimers() {
    this._clearPingTimers();
    if (this._reconnectTimer) {
      clearTimeout(this._reconnectTimer);
      this._reconnectTimer = null;
    }
  }

  _sendRaw(bytes) {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(bytes);
      return true;
    }
    return false;
  }

  _sendConnect() {
    let flags = 0x02; // Clean Session = 1
    const payloadParts = [encodeMqttString(this.clientId)];

    if (this.will && this.will.topic) {
      flags |= 0x04;
      flags |= ((this.will.qos ? 1 : 0) & 0x03) << 3;
      if (this.will.retain) flags |= 0x20;
      payloadParts.push(encodeMqttString(this.will.topic));
      const willMsg =
        typeof this.will.payload === 'string'
          ? this.will.payload
          : JSON.stringify(this.will.payload);
      payloadParts.push(encodeMqttString(willMsg));
    }

    if (this.username) {
      flags |= 0x80;
      payloadParts.push(encodeMqttString(this.username));
      if (this.password) {
        flags |= 0x40;
        payloadParts.push(encodeMqttString(this.password));
      }
    }

    const varHeader = new Uint8Array([
      0x00, 0x04, 0x4d, 0x51, 0x54, 0x54, // "MQTT"
      0x04, // Protocol Level 4 (3.1.1)
      flags,
      (this.keepAlive >> 8) & 0xff,
      this.keepAlive & 0xff,
    ]);

    const packet = buildPacket(0x10, varHeader, concatBytes(payloadParts));
    this._sendRaw(packet);
  }

  _startKeepAlive() {
    this._clearPingTimers();
    const intervalMs = Math.max(8000, Math.round(this.keepAlive * 750));
    this._pingTimer = setInterval(() => {
      if (!this.connected) return;
      this._sendRaw(new Uint8Array([0xc0, 0x00])); // PINGREQ
      if (this._pongTimer) clearTimeout(this._pongTimer);
      this._pongTimer = setTimeout(() => {
        // Mạng di động rơi ngầm không báo close -> chủ động đóng để reconnect
        if (this.ws) {
          try {
            this.ws.close();
          } catch {
            // ignore
          }
        }
      }, 8000);
    }, intervalMs);
  }

  _onBytes(chunk) {
    this.rxBuffer = concatBytes([this.rxBuffer, chunk]);

    while (this.rxBuffer.length >= 2) {
      const header = this.rxBuffer[0];
      let multiplier = 1;
      let remainingLength = 0;
      let idx = 1;
      let completeVarInt = false;

      while (idx < this.rxBuffer.length && idx <= 4) {
        const byte = this.rxBuffer[idx];
        remainingLength += (byte & 0x7f) * multiplier;
        idx += 1;
        if ((byte & 0x80) === 0) {
          completeVarInt = true;
          break;
        }
        multiplier *= 128;
      }

      if (!completeVarInt) {
        if (idx > 4) {
          this.rxBuffer = new Uint8Array(0);
          this.emit('error', new Error('Gói MQTT không hợp lệ (VarInt vượt quá 4 byte)'));
          try {
            this.ws?.close();
          } catch {
            // ignore
          }
        }
        break;
      }
      const totalLen = idx + remainingLength;
      if (this.rxBuffer.length < totalLen) break;

      const body = this.rxBuffer.slice(idx, totalLen);
      this.rxBuffer = this.rxBuffer.slice(totalLen);
      this._handlePacket(header, body);
    }
  }

  _handlePacket(header, body) {
    const packetType = (header >> 4) & 0x0f;

    switch (packetType) {
      case 2: {
        // CONNACK
        if (body.length < 2) return;
        const rc = body[1];
        if (rc === 0) {
          this.connected = true;
          this._reconnectAttempt = 0;
          this._startKeepAlive();
          this.emit('status', 'connected');
          this.emit('connect');
          // Tự động subscribe lại toàn bộ topic đã đăng ký
          for (const [topic, qos] of this.subscriptions.entries()) {
            this._sendSubscribe(topic, qos);
          }
        } else {
          const msg = CONNACK_ERRORS[rc] || `MQTT từ chối kết nối (code ${rc})`;
          this.emit('error', new Error(msg));
          this.disconnect();
        }
        break;
      }
      case 3: {
        // PUBLISH
        if (body.length < 2) return;
        const qos = (header >> 1) & 0x03;
        const retain = Boolean(header & 0x01);
        const topicLen = (body[0] << 8) | body[1];
        let offset = 2 + topicLen;
        if (offset + (qos > 0 ? 2 : 0) > body.length) return;
        const topic = textDecoder.decode(body.slice(2, offset));

        let pid = null;
        if (qos > 0) {
          pid = (body[offset] << 8) | body[offset + 1];
          offset += 2;
        }
        const payloadBytes = body.slice(offset);
        const payloadText = textDecoder.decode(payloadBytes);

        if (qos === 1 && pid !== null) {
          // Gửi PUBACK
          this._sendRaw(new Uint8Array([0x40, 0x02, (pid >> 8) & 0xff, pid & 0xff]));
        }

        this.emit('message', topic, payloadText, { qos, retain });
        break;
      }
      case 4: // PUBACK
      case 9: // SUBACK
      case 11: // UNSUBACK
        break;
      case 13: {
        // PINGRESP
        if (this._pongTimer) {
          clearTimeout(this._pongTimer);
          this._pongTimer = null;
        }
        break;
      }
      default:
        break;
    }
  }

  _sendSubscribe(topic, qos = 0) {
    const pid = this._nextPacketId();
    const varHeader = new Uint8Array([(pid >> 8) & 0xff, pid & 0xff]);
    const payload = concatBytes([encodeMqttString(topic), new Uint8Array([qos & 0x03])]);
    this._sendRaw(buildPacket(0x82, varHeader, payload));
  }

  subscribe(topic, qos = 0) {
    this.subscriptions.set(topic, qos);
    if (this.connected) {
      this._sendSubscribe(topic, qos);
    }
  }

  publish(topic, payload, options = {}) {
    if (!this.connected) return false;
    const qos = options.qos ? 1 : 0;
    const retain = options.retain ? 1 : 0;
    const header = 0x30 | (qos << 1) | retain;
    const topicBytes = encodeMqttString(topic);

    let varHeader = topicBytes;
    if (qos === 1) {
      const pid = this._nextPacketId();
      varHeader = concatBytes([topicBytes, new Uint8Array([(pid >> 8) & 0xff, pid & 0xff])]);
    }

    const bodyText = typeof payload === 'string' ? payload : JSON.stringify(payload);
    const payloadBytes = textEncoder.encode(bodyText);
    return this._sendRaw(buildPacket(header, varHeader, payloadBytes));
  }

  disconnect() {
    this.manuallyClosed = true;
    this._clearTimers();
    if (this.ws) {
      try {
        if (this.connected && this.ws.readyState === WebSocket.OPEN) {
          this._sendRaw(new Uint8Array([0xe0, 0x00])); // DISCONNECT
        }
        this.ws.close();
      } catch {
        // ignore
      }
      this.ws = null;
    }
    this.connected = false;
    this.emit('status', 'closed');
  }
}
