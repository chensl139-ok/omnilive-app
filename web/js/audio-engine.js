/**
 * Full-duplex Web Audio Engine:
 * - Capture: 16 kHz mono PCM16 S16LE with AEC/NS/AGC + exact 16kHz sample counter
 * - Playback: gapless AudioBufferSourceNode scheduling with real speaker-completion
 *   callbacks (MOSS-Live playback.chunk.completed / playback.completed / playback.stopped)
 */
export class AudioEngine {
  constructor(callbacks = {}) {
    this.onAudioChunk = callbacks.onAudioChunk || (() => {});
    this.onChunkCompleted = callbacks.onChunkCompleted || (() => {});
    this.onPlaybackCompleted = callbacks.onPlaybackCompleted || (() => {});
    this.onPlaybackStopped = callbacks.onPlaybackStopped || (() => {});

    this.ctx = null;
    this.micStream = null;
    this.micSource = null;
    this.workletNode = null;
    this.fallbackProcessor = null;
    this.silentGain = null;
    this.outAnalyser = null;
    this.outFreqData = null;

    this.muted = false;
    this.capturing = false;
    this.captureSamples = 0;
    this.inputRms = 0;

    // Playback queue tracking
    this.nextPlayTime = 0;
    this.activeChunks = []; // { source, runId, turnId, chunkId, startTime, durationSec, completed, stopped, requireAck }
    this.doneTurns = new Set(); // key: `${runId}|${turnId}`
  }

  /**
   * MUST be called synchronously inside a user gesture (click/tap) on iOS Safari.
   */
  unlock() {
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!this.ctx || this.ctx.state === 'closed') {
      this.ctx = new AudioCtx({ latencyHint: 'interactive' });
      this.outAnalyser = this.ctx.createAnalyser();
      this.outAnalyser.fftSize = 256;
      this.outFreqData = new Uint8Array(this.outAnalyser.frequencyBinCount);
      this.outAnalyser.connect(this.ctx.destination);
    }
    if (this.ctx.state === 'suspended') {
      this.ctx.resume().catch(() => {});
    }
  }

  async startCapture() {
    if (this.capturing) return;
    this.unlock();
    await this.ctx.resume();

    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      throw new Error('当前浏览器环境不支持麦克风（手机局域网请使用 HTTPS 地址访问）');
    }

    this.micStream = await navigator.mediaDevices.getUserMedia({
      audio: {
        echoCancellation: true,
        noiseSuppression: true,
        autoGainControl: true,
        channelCount: 1,
      },
      video: false,
    });

    this.captureSamples = 0;
    this.capturing = true;
    this.micSource = this.ctx.createMediaStreamSource(this.micStream);
    this.silentGain = this.ctx.createGain();
    this.silentGain.gain.value = 0;

    if (this.ctx.audioWorklet) {
      try {
        await this.ctx.audioWorklet.addModule('/js/audio-worklet.js');
        this.workletNode = new AudioWorkletNode(this.ctx, 'pcm16-downsampler');
        this.workletNode.port.postMessage({ muted: this.muted });
        this.workletNode.port.onmessage = (ev) => {
          if (!this.capturing) return;
          const { pcm, rms, captureSamples } = ev.data;
          this.captureSamples = captureSamples;
          this.inputRms = this.muted ? 0 : rms;
          this.onAudioChunk(new Uint8Array(pcm), captureSamples);
        };
        this.micSource.connect(this.workletNode);
        this.workletNode.connect(this.silentGain);
        this.silentGain.connect(this.ctx.destination);
        return;
      } catch (err) {
        console.warn('AudioWorklet fallback to ScriptProcessor:', err);
      }
    }

    // Fallback for WebViews without AudioWorklet
    const ratio = this.ctx.sampleRate / 16000;
    const proc = this.ctx.createScriptProcessor(2048, 1, 1);
    let phase = 0;
    proc.onaudioprocess = (ev) => {
      if (!this.capturing) return;
      const input = ev.inputBuffer.getChannelData(0);
      const out = [];
      let sumSq = 0;
      while (phase < input.length) {
        const idx = Math.floor(phase);
        const s = this.muted ? 0 : input[idx];
        sumSq += s * s;
        const clamped = Math.max(-1, Math.min(1, s));
        out.push(clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff);
        phase += ratio;
      }
      phase -= input.length;
      if (out.length > 0) {
        const i16 = new Int16Array(out);
        this.captureSamples += i16.length;
        this.inputRms = this.muted ? 0 : Math.sqrt(sumSq / i16.length);
        this.onAudioChunk(new Uint8Array(i16.buffer), this.captureSamples);
      }
    };
    this.fallbackProcessor = proc;
    this.micSource.connect(proc);
    proc.connect(this.silentGain);
    this.silentGain.connect(this.ctx.destination);
  }

  setMuted(muted) {
    this.muted = !!muted;
    if (this.workletNode) {
      this.workletNode.port.postMessage({ muted: this.muted });
    }
    if (this.muted) {
      this.inputRms = 0;
    }
  }

  getCaptureSamples() {
    return this.captureSamples;
  }

  enqueuePcm16(pcmBuffer, meta) {
    if (!this.ctx || this.ctx.state === 'closed') {
      this.unlock();
    }
    if (this.ctx.state === 'suspended') {
      this.ctx.resume().catch(() => {});
    }

    const sampleRate = Number(meta.sample_rate || 48000);
    const runId = meta.run_id || 'run';
    const turnId = meta.turn_id || runId;
    const chunkId = meta.chunk_id || '';
    const requireAck = !!meta.require_ack;

    const byteLen = pcmBuffer.byteLength - (pcmBuffer.byteLength % 2);
    if (byteLen <= 0) {
      if (requireAck) {
        this.onChunkCompleted(runId, turnId, chunkId);
      }
      return;
    }

    const view = new DataView(pcmBuffer, 0, byteLen);
    const numSamples = byteLen / 2;
    const audioBuf = this.ctx.createBuffer(1, numSamples, sampleRate);
    const chData = audioBuf.getChannelData(0);
    for (let i = 0; i < numSamples; i++) {
      chData[i] = view.getInt16(i * 2, true) / 32768.0;
    }

    const source = this.ctx.createBufferSource();
    source.buffer = audioBuf;
    source.connect(this.outAnalyser || this.ctx.destination);

    const now = this.ctx.currentTime;
    const startTime = Math.max(now + 0.02, this.nextPlayTime);
    const durationSec = audioBuf.duration;
    this.nextPlayTime = startTime + durationSec;

    const entry = {
      source,
      runId,
      turnId,
      chunkId,
      startTime,
      durationSec,
      completed: false,
      stopped: false,
      requireAck,
    };
    this.activeChunks.push(entry);

    source.onended = () => {
      if (entry.stopped) return;
      entry.completed = true;
      const idx = this.activeChunks.indexOf(entry);
      if (idx !== -1) this.activeChunks.splice(idx, 1);

      if (entry.requireAck && entry.chunkId) {
        this.onChunkCompleted(entry.runId, entry.turnId, entry.chunkId);
      }
      this._checkTurnDrained(entry.runId, entry.turnId, entry.requireAck);
    };

    try {
      source.start(startTime);
    } catch (err) {
      console.warn('AudioBufferSource start error:', err);
    }
  }

  markAudioDone(runId, turnId, requireAck = true) {
    const key = `${runId}|${turnId}`;
    this.doneTurns.add(key);
    this._checkTurnDrained(runId, turnId, requireAck);
  }

  _checkTurnDrained(runId, turnId, requireAck) {
    const key = `${runId}|${turnId}`;
    if (!this.doneTurns.has(key)) return;
    const remaining = this.activeChunks.some(
      (c) => !c.completed && !c.stopped && c.runId === runId && c.turnId === turnId
    );
    if (!remaining) {
      this.doneTurns.delete(key);
      if (requireAck) {
        this.onPlaybackCompleted(runId, turnId);
      }
    }
  }

  /**
   * Immediately halt playback on barge-in / interrupt and compute exact played_audio_ms
   * of the head unfinished chunk per MOSS-Live spec.
   */
  stopPlayback(runId = null, turnId = null, reason = 'interrupted', emitAck = true) {
    const now = this.ctx ? this.ctx.currentTime : 0;
    const matching = [];
    const remaining = [];

    for (const c of this.activeChunks) {
      const match = !runId || (c.runId === runId && (!turnId || c.turnId === turnId));
      if (match) {
        matching.push(c);
      } else {
        remaining.push(c);
      }
    }

    let playedMs = 0;
    let ackRunId = runId;
    let ackTurnId = turnId;
    let needsAck = false;

    for (const c of matching) {
      if (!ackRunId) ackRunId = c.runId;
      if (!ackTurnId) ackTurnId = c.turnId;
      if (c.requireAck) needsAck = true;

      if (!c.completed && !c.stopped) {
        if (now >= c.startTime + c.durationSec) {
          // Already finished physically before stop arrived
          c.completed = true;
          if (c.requireAck && c.chunkId) {
            this.onChunkCompleted(c.runId, c.turnId, c.chunkId);
          }
        } else {
          if (playedMs === 0 && now > c.startTime) {
            playedMs = Math.max(0, Math.round((now - c.startTime) * 1000));
          }
          c.stopped = true;
          try {
            c.source.onended = null;
            c.source.stop();
            c.source.disconnect();
          } catch (_) {}
        }
      }
    }

    this.activeChunks = remaining;
    if (remaining.length === 0) {
      this.nextPlayTime = 0;
    }
    if (runId && turnId) {
      this.doneTurns.delete(`${runId}|${turnId}`);
    } else {
      this.doneTurns.clear();
    }

    if (emitAck && (needsAck || runId)) {
      this.onPlaybackStopped(ackRunId || '', ackTurnId || '', playedMs, reason);
    }
  }

  getOutputLevel() {
    if (!this.outAnalyser || !this.outFreqData || this.activeChunks.length === 0) {
      return 0;
    }
    this.outAnalyser.getByteTimeDomainData(this.outFreqData);
    let sum = 0;
    for (let i = 0; i < this.outFreqData.length; i++) {
      const v = (this.outFreqData[i] - 128) / 128;
      sum += v * v;
    }
    return Math.min(1, Math.sqrt(sum / this.outFreqData.length) * 2.8);
  }

  getInputLevel() {
    return Math.min(1, this.inputRms * 4.5);
  }

  isSpeaking() {
    return this.activeChunks.length > 0;
  }

  stopAll() {
    this.capturing = false;
    this.inputRms = 0;
    this.stopPlayback(null, null, 'hangup', false);

    if (this.workletNode) {
      try { this.workletNode.disconnect(); } catch (_) {}
      this.workletNode = null;
    }
    if (this.fallbackProcessor) {
      try { this.fallbackProcessor.disconnect(); } catch (_) {}
      this.fallbackProcessor = null;
    }
    if (this.micSource) {
      try { this.micSource.disconnect(); } catch (_) {}
      this.micSource = null;
    }
    if (this.silentGain) {
      try { this.silentGain.disconnect(); } catch (_) {}
      this.silentGain = null;
    }
    if (this.micStream) {
      this.micStream.getTracks().forEach((t) => t.stop());
      this.micStream = null;
    }
  }
}
