/**
 * Binary + JSON WebSocket client communicating with OmniLive gateway `/ws/live`.
 */
const BIN_UP_AUDIO_PCM16 = 0x01;
const BIN_UP_VIDEO_ENCODED = 0x02;
const BIN_UP_VIDEO_JPEG = 0x03;
const BIN_UP_SCREEN_AUDIO = 0x04;

export class LiveClient {
  constructor(handlers = {}) {
    this.handlers = handlers;
    this.ws = null;
    this.pendingAudioMeta = null;
    this.pingTimer = null;
  }

  get connected() {
    return this.ws && this.ws.readyState === WebSocket.OPEN;
  }

  connect() {
    return new Promise((resolve, reject) => {
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const url = `${proto}//${location.host}/ws/live`;
      const ws = new WebSocket(url);
      ws.binaryType = 'arraybuffer';
      this.ws = ws;

      let settled = false;
      ws.onopen = () => {
        settled = true;
        this.pingTimer = setInterval(() => {
          if (this.connected) {
            this.sendJson({ type: 'ping', ts: Date.now() });
          }
        }, 20000);
        resolve();
      };

      ws.onerror = () => {
        if (!settled) {
          settled = true;
          reject(new Error('无法连接到 OmniLive 本地网关 WebSocket'));
        }
      };

      ws.onclose = (ev) => {
        if (this.pingTimer) {
          clearInterval(this.pingTimer);
          this.pingTimer = null;
        }
        this.pendingAudioMeta = null;
        if (this.handlers.onClose) this.handlers.onClose(ev);
      };

      ws.onmessage = (ev) => {
        if (typeof ev.data === 'string') {
          let msg;
          try {
            msg = JSON.parse(ev.data);
          } catch (_) {
            return;
          }
          if (msg.type === 'audio.meta') {
            this.pendingAudioMeta = msg;
            return;
          }
          if (this.handlers.onEvent) this.handlers.onEvent(msg);
        } else if (ev.data instanceof ArrayBuffer) {
          const meta = this.pendingAudioMeta || { sample_rate: 48000, require_ack: false };
          this.pendingAudioMeta = null;
          if (this.handlers.onAudio) this.handlers.onAudio(ev.data, meta);
        }
      };
    });
  }

  sendJson(obj) {
    if (!this.connected) return;
    this.ws.send(JSON.stringify(obj));
  }

  sendAudioPcm16(uint8Pcm) {
    if (!this.connected || !uint8Pcm || uint8Pcm.byteLength === 0) return;
    const frame = new Uint8Array(1 + uint8Pcm.byteLength);
    frame[0] = BIN_UP_AUDIO_PCM16;
    frame.set(uint8Pcm, 1);
    this.ws.send(frame.buffer);
  }

  sendEncodedVideo(source, captureSamples, flags, encodedBytes) {
    if (!this.connected || !encodedBytes || encodedBytes.byteLength === 0) return;
    // [0x02][source:1B][captureSamples:u64LE][flags:1B][encoded...]
    const frame = new Uint8Array(1 + 10 + encodedBytes.byteLength);
    const dv = new DataView(frame.buffer);
    frame[0] = BIN_UP_VIDEO_ENCODED;
    frame[1] = source === 'screen' ? 1 : 0;
    const bigSamples = BigInt(Math.max(0, Math.floor(captureSamples)));
    dv.setBigUint64(2, bigSamples, true);
    frame[10] = flags & 0xff;
    frame.set(encodedBytes, 11);
    this.ws.send(frame.buffer);
  }

  sendJpegFrame(jpegBytes) {
    if (!this.connected || !jpegBytes || jpegBytes.byteLength === 0) return;
    const frame = new Uint8Array(1 + jpegBytes.byteLength);
    frame[0] = BIN_UP_VIDEO_JPEG;
    frame.set(jpegBytes, 1);
    this.ws.send(frame.buffer);
  }

  sendScreenAudio(captureSamples, uint8Pcm) {
    if (!this.connected || !uint8Pcm || uint8Pcm.byteLength === 0) return;
    const frame = new Uint8Array(1 + 8 + uint8Pcm.byteLength);
    const dv = new DataView(frame.buffer);
    frame[0] = BIN_UP_SCREEN_AUDIO;
    dv.setBigUint64(1, BigInt(Math.max(0, Math.floor(captureSamples))), true);
    frame.set(uint8Pcm, 9);
    this.ws.send(frame.buffer);
  }

  close() {
    if (this.pingTimer) {
      clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
    if (this.ws) {
      try { this.ws.close(); } catch (_) {}
      this.ws = null;
    }
  }
}
