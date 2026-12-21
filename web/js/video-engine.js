/**
 * Unified mobile & desktop visual engine:
 * 1) Camera stream (front/rear): WebCodecs VP8/H.264 (MOSS-Live 0x05) or JPEG 1fps (Gemini/Qwen)
 * 2) Screen sharing (getDisplayMedia + optional screen audio): MOSS-Live 0x06 + 0x07 or JPEG 1fps
 * 3) Android ADB live screen mirroring (/api/phone/screen.png -> preview canvas -> WebCodecs 0x06 / JPEG)
 * 4) Universal 1-tap snapshot JPEG capture
 */
export class VideoEngine {
  constructor(videoEl, mirrorCanvasEl, callbacks = {}) {
    this.videoEl = videoEl;
    this.mirrorCanvasEl = mirrorCanvasEl;
    this.mirrorCtx = mirrorCanvasEl ? mirrorCanvasEl.getContext('2d') : null;
    this.getCaptureSamples = callbacks.getCaptureSamples || (() => 0);
    this.onEncodedFrame = callbacks.onEncodedFrame || (() => {});
    this.onJpegFrame = callbacks.onJpegFrame || (() => {});
    this.onScreenAudio = callbacks.onScreenAudio || (() => {});
    this.onModeInfo = callbacks.onModeInfo || (() => {});
    this.onEnded = callbacks.onEnded || (() => {});

    this.stream = null;
    this.facingMode = 'environment';
    this.active = false;
    this.source = null; // 'camera' | 'screen' | 'android_mirror'
    this.hasScreenAudio = false;
    this.mode = 'snapshot'; // 'webcodecs' | 'jpeg' | 'snapshot'
    this.negotiated = null;

    this.encoder = null;
    this.frameTimer = null;
    this.mirrorTimer = null;
    this.mirrorBusy = false;
    this.screenAudioCtx = null;
    this.screenAudioWorklet = null;

    this.canvas = document.createElement('canvas');
    this.ctx2d = this.canvas.getContext('2d', { willReadFrequently: false });
    this.frameCounter = 0;
    this.lastKeyframeMs = 0;
  }

  static async detectSupportedCodecs() {
    if (typeof VideoEncoder === 'undefined' || typeof VideoFrame === 'undefined') {
      return [];
    }
    const candidates = [
      { id: 'vp8', codec: 'vp8' },
      { id: 'h264', codec: 'avc1.42001f', avc: { format: 'annexb' } },
      { id: 'vp9', codec: 'vp09.00.10.08' },
    ];
    const supported = [];
    for (const c of candidates) {
      try {
        const cfg = {
          codec: c.codec,
          width: 640,
          height: 360,
          bitrate: 500_000,
          framerate: 10,
          ...(c.avc ? { avc: c.avc } : {}),
        };
        const res = await VideoEncoder.isConfigSupported(cfg);
        if (res && res.supported) supported.push(c.id);
      } catch (_) {}
    }
    return supported;
  }

  static supportsDisplayMedia() {
    return !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);
  }

  get mossSource() {
    return this.source === 'camera' ? 'camera' : 'screen';
  }

  async start(negotiatedConfig = null) {
    return this.startCamera(negotiatedConfig);
  }

  async startCamera(negotiatedConfig = null) {
    this.stop();
    this.negotiated = negotiatedConfig;
    this.source = 'camera';
    this.hasScreenAudio = false;
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      throw new Error('当前浏览器环境不支持摄像头（手机局域网请使用 HTTPS 访问）');
    }
    this._showPreviewElement('video');
    await this._openCameraStream();
    this.active = true;
    await this._startPipeline();
  }

  async startScreen(negotiatedConfig = null) {
    this.stop();
    this.negotiated = negotiatedConfig;
    this.source = 'screen';
    this.hasScreenAudio = false;
    if (!VideoEngine.supportsDisplayMedia()) {
      throw new Error('当前手机浏览器不支持网页原生共享屏幕；Android 手机请点「手机投屏」或连接 ADB，iPhone 可在 Mac 上开启「iPhone 镜像」后在电脑浏览器共享该窗口。');
    }

    this._showPreviewElement('video');
    this.stream = await navigator.mediaDevices.getDisplayMedia({
      video: {
        frameRate: { ideal: 10, max: 15 },
        width: { ideal: 1280 },
        height: { ideal: 720 },
      },
      audio: true,
    });

    const vTrack = this.stream.getVideoTracks()[0];
    if (vTrack) {
      vTrack.onended = () => {
        if (this.active && this.source === 'screen') {
          this.stop();
          this.onEnded('screen');
        }
      };
    }

    const aTracks = this.stream.getAudioTracks();
    if (aTracks.length > 0) {
      this.hasScreenAudio = await this._startScreenAudioCapture(new MediaStream([aTracks[0]]));
    }

    this.videoEl.srcObject = this.stream;
    await this.videoEl.play().catch(() => {});
    this.active = true;
    await this._startPipeline();
    return { hasAudio: this.hasScreenAudio };
  }

  async startAndroidMirror(negotiatedConfig = null) {
    this.stop();
    this.negotiated = negotiatedConfig;
    this.source = 'android_mirror';
    this.hasScreenAudio = false;

    // Verify first frame loads cleanly before enabling
    const firstImg = await this._fetchAndroidFrame();
    this._showPreviewElement('canvas');
    this._drawMirrorImage(firstImg);
    this.active = true;

    await this._startPipeline(firstImg.naturalWidth, firstImg.naturalHeight);

    this.mirrorTimer = setInterval(async () => {
      if (!this.active || this.mirrorBusy) return;
      this.mirrorBusy = true;
      try {
        const img = await this._fetchAndroidFrame();
        if (this.active) this._drawMirrorImage(img);
      } catch (_) {
        // Ignore transient poll frame drops
      } finally {
        this.mirrorBusy = false;
      }
    }, 900);
  }

  async _fetchAndroidFrame() {
    const res = await fetch(`/api/phone/screen.png?t=${Date.now()}`, { cache: 'no-store' });
    if (!res.ok) {
      const err = await res.json().catch(() => ({}));
      throw new Error(err.error || '无法获取 Android 手机画面，请先通过 USB 或无线 ADB 连接手机');
    }
    const blob = await res.blob();
    const url = URL.createObjectURL(blob);
    try {
      const img = await new Promise((resolve, reject) => {
        const i = new Image();
        i.onload = () => resolve(i);
        i.onerror = () => reject(new Error('解析 Android 屏幕画面失败'));
        i.src = url;
      });
      return img;
    } finally {
      URL.revokeObjectURL(url);
    }
  }

  _drawMirrorImage(img) {
    if (!this.mirrorCanvasEl || !this.mirrorCtx) return;
    const maxLong = 720;
    const scale = Math.min(1, maxLong / Math.max(img.naturalWidth || 720, img.naturalHeight || 1280));
    const w = Math.max(128, Math.floor((img.naturalWidth * scale) / 2) * 2);
    const h = Math.max(128, Math.floor((img.naturalHeight * scale) / 2) * 2);
    if (this.mirrorCanvasEl.width !== w || this.mirrorCanvasEl.height !== h) {
      this.mirrorCanvasEl.width = w;
      this.mirrorCanvasEl.height = h;
    }
    this.mirrorCtx.drawImage(img, 0, 0, w, h);
  }

  _showPreviewElement(kind) {
    if (this.videoEl) this.videoEl.classList.toggle('hidden', kind !== 'video');
    if (this.mirrorCanvasEl) this.mirrorCanvasEl.classList.toggle('hidden', kind !== 'canvas');
  }

  async _startScreenAudioCapture(audioStream) {
    try {
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      this.screenAudioCtx = new AudioCtx({ latencyHint: 'interactive' });
      await this.screenAudioCtx.resume();
      await this.screenAudioCtx.audioWorklet.addModule('/js/audio-worklet.js');
      const src = this.screenAudioCtx.createMediaStreamSource(audioStream);
      const worklet = new AudioWorkletNode(this.screenAudioCtx, 'pcm16-downsampler');
      const silent = this.screenAudioCtx.createGain();
      silent.gain.value = 0;
      worklet.port.onmessage = (ev) => {
        if (!this.active || this.source !== 'screen') return;
        const { pcm } = ev.data;
        this.onScreenAudio(this.getCaptureSamples(), new Uint8Array(pcm));
      };
      src.connect(worklet);
      worklet.connect(silent);
      silent.connect(this.screenAudioCtx.destination);
      this.screenAudioWorklet = worklet;
      return true;
    } catch (err) {
      console.warn('Screen audio capture skipped:', err);
      return false;
    }
  }

  async _openCameraStream() {
    if (this.stream) {
      this.stream.getTracks().forEach((t) => t.stop());
      this.stream = null;
    }
    try {
      this.stream = await navigator.mediaDevices.getUserMedia({
        video: {
          facingMode: { ideal: this.facingMode },
          width: { ideal: 960 },
          height: { ideal: 720 },
        },
        audio: false,
      });
    } catch (_) {
      this.stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: false });
    }
    this.videoEl.srcObject = this.stream;
    await this.videoEl.play().catch(() => {});
  }

  async switchCamera() {
    if (this.source !== 'camera') return;
    this.facingMode = this.facingMode === 'environment' ? 'user' : 'environment';
    if (!this.active) return;
    this._stopPipeline();
    await this._openCameraStream();
    await this._startPipeline();
  }

  _getCurrentFrameSource() {
    if (this.source === 'android_mirror') {
      return this.mirrorCanvasEl && this.mirrorCanvasEl.width > 0 ? this.mirrorCanvasEl : null;
    }
    return this.videoEl && this.videoEl.readyState >= 2 ? this.videoEl : null;
  }

  async _startPipeline(overrideW = 0, overrideH = 0) {
    this._stopPipeline();
    const neg = this.negotiated;
    const prefix =
      this.source === 'screen'
        ? (this.hasScreenAudio ? '屏幕共享+声音' : '屏幕共享')
        : this.source === 'android_mirror'
        ? 'Android 实况投屏'
        : '摄像头';

    if (neg && neg.codec && typeof VideoEncoder !== 'undefined' && typeof VideoFrame !== 'undefined') {
      const ok = await this._initWebCodecs(neg, overrideW, overrideH);
      if (ok) {
        this.mode = 'webcodecs';
        const targetFps = this.source === 'android_mirror' ? 2 : Math.min(10, Number(neg.fps || 8));
        this.onModeInfo(`${prefix} · ${neg.codec.toUpperCase()} (${targetFps}fps)`);
        return;
      }
    }

    if (neg && neg.mode === 'jpeg') {
      this.mode = 'jpeg';
      const fps = Math.max(0.5, Math.min(2, Number(neg.fps || 1)));
      this.onModeInfo(`${prefix} · JPEG ${fps}fps`);
      this.frameTimer = setInterval(() => this._sendJpegTick(), Math.round(1000 / fps));
      return;
    }

    this.mode = 'snapshot';
    this.onModeInfo(`${prefix}预览 · 点「发当前画面」识图`);
  }

  async _initWebCodecs(neg, overrideW = 0, overrideH = 0) {
    const codecMap = {
      vp8: { codec: 'vp8' },
      vp9: { codec: 'vp09.00.10.08' },
      h264: { codec: 'avc1.42001f', avc: { format: 'annexb' } },
    };
    const spec = codecMap[String(neg.codec).toLowerCase()];
    if (!spec) return false;

    const maxLong = Math.min(this.source === 'screen' ? 960 : 640, Number(neg.max_long_side || 640));
    const vw = overrideW || (this.source === 'android_mirror' ? this.mirrorCanvasEl?.width : this.videoEl?.videoWidth) || 640;
    const vh = overrideH || (this.source === 'android_mirror' ? this.mirrorCanvasEl?.height : this.videoEl?.videoHeight) || 480;
    const scale = Math.min(1, maxLong / Math.max(vw, vh));
    const width = Math.max(128, Math.floor((vw * scale) / 2) * 2);
    const height = Math.max(128, Math.floor((vh * scale) / 2) * 2);
    const fps = this.source === 'android_mirror' ? 2 : Math.max(2, Math.min(10, Number(neg.fps || 8)));
    const bitrate = Math.min(900_000, Number(neg.bitrate_kbps || 600) * 1000);
    const keyframeMs = Math.max(2000, Math.min(10000, Number(neg.keyframe_interval_ms || 4000)));

    this.canvas.width = width;
    this.canvas.height = height;

    const pendingSamples = [];
    const outSource = this.mossSource;
    try {
      this.encoder = new VideoEncoder({
        output: (chunk) => {
          const buf = new Uint8Array(chunk.byteLength);
          chunk.copyTo(buf);
          const captureSamples = pendingSamples.length > 0 ? pendingSamples.shift() : this.getCaptureSamples();
          const keyFrame = chunk.type === 'key';
          this.onEncodedFrame(outSource, captureSamples, keyFrame ? 1 : 0, buf);
        },
        error: (err) => console.warn('VideoEncoder error:', err),
      });

      this.encoder.configure({
        codec: spec.codec,
        width,
        height,
        bitrate,
        framerate: fps,
        latencyMode: 'realtime',
        ...(spec.avc ? { avc: spec.avc } : {}),
      });
    } catch (err) {
      console.warn('Failed to init VideoEncoder:', err);
      this.encoder = null;
      return false;
    }

    this.frameCounter = 0;
    this.lastKeyframeMs = 0;
    const intervalMs = Math.round(1000 / fps);

    this.frameTimer = setInterval(() => {
      if (!this.active || !this.encoder || this.encoder.state !== 'configured') return;
      if (this.encoder.encodeQueueSize > 3) return;
      const srcEl = this._getCurrentFrameSource();
      if (!srcEl) return;

      try {
        this.ctx2d.drawImage(srcEl, 0, 0, width, height);
        const now = performance.now();
        const isFirst = this.frameCounter === 0;
        const needKey = isFirst || (now - this.lastKeyframeMs >= keyframeMs);
        if (needKey) this.lastKeyframeMs = now;

        const tsUs = Math.round(now * 1000);
        const vf = new VideoFrame(this.canvas, { timestamp: tsUs });
        pendingSamples.push(this.getCaptureSamples());
        if (pendingSamples.length > 16) pendingSamples.shift();
        this.encoder.encode(vf, { keyFrame: needKey });
        vf.close();
        this.frameCounter++;
      } catch (err) {
        console.warn('Video frame encode skipped:', err);
      }
    }, intervalMs);

    return true;
  }

  _sendJpegTick() {
    const srcEl = this._getCurrentFrameSource();
    if (!this.active || !srcEl) return;
    const vw = srcEl.videoWidth || srcEl.width || 640;
    const vh = srcEl.videoHeight || srcEl.height || 480;
    const scale = Math.min(1, 640 / Math.max(vw, vh));
    this.canvas.width = Math.max(128, Math.round(vw * scale));
    this.canvas.height = Math.max(128, Math.round(vh * scale));
    this.ctx2d.drawImage(srcEl, 0, 0, this.canvas.width, this.canvas.height);
    this.canvas.toBlob(
      async (blob) => {
        if (!blob || !this.active) return;
        const ab = await blob.arrayBuffer();
        this.onJpegFrame(new Uint8Array(ab));
      },
      'image/jpeg',
      0.72
    );
  }

  captureSnapshotDataUrl(maxSide = 768, quality = 0.8) {
    const srcEl = this._getCurrentFrameSource();
    if (!this.active || !srcEl) return null;
    const vw = srcEl.videoWidth || srcEl.width || 640;
    const vh = srcEl.videoHeight || srcEl.height || 480;
    const scale = Math.min(1, maxSide / Math.max(vw, vh));
    this.canvas.width = Math.max(128, Math.round(vw * scale));
    this.canvas.height = Math.max(128, Math.round(vh * scale));
    this.ctx2d.drawImage(srcEl, 0, 0, this.canvas.width, this.canvas.height);
    return this.canvas.toDataURL('image/jpeg', quality);
  }

  _stopPipeline() {
    if (this.frameTimer) {
      clearInterval(this.frameTimer);
      this.frameTimer = null;
    }
    if (this.encoder) {
      try { this.encoder.close(); } catch (_) {}
      this.encoder = null;
    }
  }

  stop() {
    this.active = false;
    this.hasScreenAudio = false;
    this._stopPipeline();
    if (this.mirrorTimer) {
      clearInterval(this.mirrorTimer);
      this.mirrorTimer = null;
    }
    this.mirrorBusy = false;
    if (this.screenAudioWorklet) {
      try { this.screenAudioWorklet.disconnect(); } catch (_) {}
      this.screenAudioWorklet = null;
    }
    if (this.screenAudioCtx) {
      try { this.screenAudioCtx.close(); } catch (_) {}
      this.screenAudioCtx = null;
    }
    if (this.stream) {
      this.stream.getTracks().forEach((t) => t.stop());
      this.stream = null;
    }
    if (this.videoEl) {
      this.videoEl.srcObject = null;
    }
    this.source = null;
  }
}
