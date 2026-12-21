/**
 * AudioWorkletProcessor: downsamples native mic sampleRate (e.g. 48000 / 44100)
 * to 16,000 Hz mono PCM S16LE in 20ms (320-sample = 640-byte) frames.
 */
class Pcm16DownsamplerProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    this.targetRate = 16000;
    this.chunkSamples = 320; // 20ms @ 16kHz
    this.ratio = sampleRate / this.targetRate;
    this.phase = 0;
    this.outBuf = new Int16Array(this.chunkSamples);
    this.outPos = 0;
    this.totalSamples = 0;
    this.muted = false;
    this.port.onmessage = (ev) => {
      if (ev.data && typeof ev.data.muted === 'boolean') {
        this.muted = ev.data.muted;
      }
    };
  }

  process(inputs) {
    const input = inputs[0];
    if (!input || !input[0] || input[0].length === 0) {
      return true;
    }
    const ch = input[0];
    const len = ch.length;
    let sumSq = 0;

    while (this.phase < len) {
      const idx = Math.floor(this.phase);
      const frac = this.phase - idx;
      const s0 = ch[idx];
      const s1 = idx + 1 < len ? ch[idx + 1] : s0;
      const sample = this.muted ? 0 : (s0 + (s1 - s0) * frac);
      sumSq += sample * sample;

      const clamped = Math.max(-1, Math.min(1, sample));
      this.outBuf[this.outPos++] = clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff;

      if (this.outPos >= this.chunkSamples) {
        this.totalSamples += this.chunkSamples;
        const copy = new Int16Array(this.outBuf);
        const rms = Math.sqrt(sumSq / this.chunkSamples);
        this.port.postMessage(
          { pcm: copy.buffer, rms, captureSamples: this.totalSamples },
          [copy.buffer]
        );
        this.outPos = 0;
        sumSq = 0;
      }
      this.phase += this.ratio;
    }
    this.phase -= len;
    return true;
  }
}

registerProcessor('pcm16-downsampler', Pcm16DownsamplerProcessor);
