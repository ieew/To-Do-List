/* 最小 MQTT 3.1.1 over WebSocket 客户端：只做面板需要的 CONNECT/SUBSCRIBE/PUBLISH/PING。
 *
 * 走服务端同源的 /panel/mqtt 桥（Starlette WebSocket → amqtt external listener），
 * 鉴权沿用 dsh 设备票据：username=device_id、password=ticket。
 */
import { api, deviceId } from './core.js';

const CONNACK = 2;
const PUBLISH = 3;
const SUBACK = 9;
const PINGRESP = 13;

export async function registerPanelDevice() {
  return api.post('/v1/dsh/devices/register', {
    name: 'Web 面板',
    platform: 'web',
    device_id: deviceId(),
  });
}

function encodeUtf8(text) {
  return new TextEncoder().encode(text);
}

function encodeString(text) {
  const body = encodeUtf8(text);
  const out = new Uint8Array(2 + body.length);
  new DataView(out.buffer).setUint16(0, body.length);
  out.set(body, 2);
  return out;
}

function encodeRemainingLength(length) {
  const bytes = [];
  let value = length;
  do {
    let byte = value % 128;
    value = Math.floor(value / 128);
    if (value > 0) byte |= 0x80;
    bytes.push(byte);
  } while (value > 0);
  return new Uint8Array(bytes);
}

function frame(type, flags, body) {
  const header = new Uint8Array([(type << 4) | flags]);
  const len = encodeRemainingLength(body.length);
  const out = new Uint8Array(1 + len.length + body.length);
  out.set(header, 0);
  out.set(len, 1);
  out.set(body, 1 + len.length);
  return out;
}

function concat(...parts) {
  const total = parts.reduce((sum, p) => sum + p.length, 0);
  const out = new Uint8Array(total);
  let offset = 0;
  for (const part of parts) {
    out.set(part, offset);
    offset += part.length;
  }
  return out;
}

function connectPacket({ clientId, username, password, keepalive = 60 }) {
  // protocol name "MQTT" + level 4 + flags(clean session|username|password) + keepalive
  const variable = concat(encodeString('MQTT'), new Uint8Array([4, 0xc2, 0, keepalive]));
  const payload = concat(encodeString(clientId), encodeString(username), encodeString(password));
  return frame(1, 0, concat(variable, payload));
}

function subscribePacket(topic, packetId = 1) {
  const body = concat(new Uint8Array([packetId >> 8, packetId & 0xff]), encodeString(topic), new Uint8Array([0]));
  return frame(8, 2, body);
}

function pingPacket() {
  return new Uint8Array([0xc0, 0x00]);
}

function parsePacket(bytes) {
  if (bytes.length < 2) return null;
  let multiplier = 1;
  let length = 0;
  let index = 1;
  let byte;
  do {
    if (index >= bytes.length) return null;
    byte = bytes[index++];
    length += (byte & 0x7f) * multiplier;
    multiplier *= 128;
    if (multiplier > 128 * 128 * 128) return null;
  } while (byte & 0x80);
  if (bytes.length < index + length) return null;
  return {
    type: (bytes[0] >> 4) & 0x0f,
    flags: bytes[0] & 0x0f,
    body: bytes.subarray(index, index + length),
    consumed: index + length,
  };
}

function decodePublish(body) {
  const view = new DataView(body.buffer, body.byteOffset, body.byteLength);
  const topicLength = view.getUint16(0);
  const topic = new TextDecoder().decode(body.subarray(2, 2 + topicLength));
  const payload = new TextDecoder().decode(body.subarray(2 + topicLength));
  return { topic, payload };
}

/**
 * 建立推送通道。
 * onState: 'connecting' | 'on' | 'off' | 'disabled'
 * onMessage: (json) => void —— 服务端 nudge/sync/clip 消息体
 */
export function createChannel({ onState, onMessage, onError }) {
  let socket = null;
  let stopped = false;
  let retryMs = 1000;
  let reconnectTimer = null;
  let pingTimer = null;
  let ticket = '';
  let topicIn = '';
  let buffer = new Uint8Array(0);
  let subscribed = false;

  const state = (value) => {
    try {
      onState?.(value);
    } catch {
      /* 回调异常不影响连接 */
    }
  };

  const scheduleReconnect = () => {
    if (stopped) return;
    state('off');
    reconnectTimer = window.setTimeout(open, retryMs);
    retryMs = Math.min(retryMs * 2, 30_000);
  };

  const cleanup = () => {
    window.clearInterval(pingTimer);
    pingTimer = null;
    buffer = new Uint8Array(0);
    subscribed = false;
  };

  const handlePacket = (packet) => {
    if (packet.type === CONNACK) {
      const code = packet.body[1];
      if (code !== 0) {
        // 票据失效：直接断开，下次重连前会重新注册拿新票据。
        socket?.close();
        return;
      }
      retryMs = 1000;
      if (topicIn) {
        socket.send(subscribePacket(topicIn));
      }
      state('on');
      return;
    }
    if (packet.type === SUBACK) {
      subscribed = true;
      return;
    }
    if (packet.type === PINGRESP) return;
    if (packet.type === PUBLISH) {
      const qos = (packet.flags >> 1) & 0x03;
      try {
        const { payload } = decodePublish(packet.body.subarray(qos > 0 ? 2 : 0));
        const json = JSON.parse(payload);
        onMessage?.(json);
      } catch {
        /* 非法 JSON 忽略 */
      }
    }
  };

  const onData = (data) => {
    const chunk = new Uint8Array(data);
    buffer = concat(buffer, chunk);
    for (;;) {
      const packet = parsePacket(buffer);
      if (!packet) break;
      buffer = buffer.subarray(packet.consumed);
      handlePacket(packet);
    }
  };

  async function open() {
    if (stopped) return;
    reconnectTimer = null;
    state('connecting');
    let endpoint;
    try {
      endpoint = await registerPanelDevice();
    } catch (err) {
      onError?.(err);
      scheduleReconnect();
      return;
    }
    if (!endpoint?.mqtt?.enabled) {
      state('disabled');
      return;
    }
    ticket = endpoint.ticket || '';
    topicIn = endpoint.mqtt.topic_in || '';
    const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const url = `${scheme}//${location.host}/panel/mqtt`;
    let ws;
    try {
      ws = new WebSocket(url, 'mqtt');
    } catch (err) {
      onError?.(err);
      scheduleReconnect();
      return;
    }
    ws.binaryType = 'arraybuffer';
    socket = ws;
    ws.onopen = () => {
      ws.send(connectPacket({ clientId: deviceId(), username: deviceId(), password: ticket }));
      pingTimer = window.setInterval(() => {
        try {
          ws.send(pingPacket());
        } catch {
          /* 断开由 onclose 处理 */
        }
      }, 30_000);
    };
    ws.onmessage = (event) => {
      if (event.data instanceof ArrayBuffer) onData(event.data);
    };
    ws.onclose = () => {
      cleanup();
      if (!stopped) scheduleReconnect();
    };
    ws.onerror = () => {
      ws.close();
    };
  }

  void open();

  return {
    /** 供 UI 判断是否已订阅成功（用于状态提示）。 */
    isSubscribed: () => subscribed,
    close() {
      stopped = true;
      window.clearTimeout(reconnectTimer);
      cleanup();
      try {
        socket?.close();
      } catch {
        /* 忽略 */
      }
    },
  };
}

export { PUBLISH };
