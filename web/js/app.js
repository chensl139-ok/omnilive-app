import { AudioEngine } from './audio-engine.js';
import { LiveClient } from './live-client.js';
import { VideoEngine } from './video-engine.js';
import {
  TranscriptRenderer,
  VoiceOrb,
  escapeHtml,
  formatDuration,
  renderPhoneConnect,
  renderPhoneControlPanel,
  renderProviderCards,
  renderQuickProviderStrip,
  renderSettingsForm,
  showToast,
} from './ui.js';

const el = (id) => document.getElementById(id);

class OmniLiveApp {
  constructor() {
    this.providers = [];
    this.mossVoices = [];
    this.lanInfo = null;
    this.phoneStatus = null;
    this.activeProviderId = localStorage.getItem('omnilive.provider') || 'moss_live';
    this.settingsTabProviderId = this.activeProviderId;

    this.callState = 'idle'; // idle | connecting | live | closing
    this.micMuted = false;
    this.cameraActive = false;
    this.screenActive = false;
    this.androidMirrorActive = false;
    this.pendingConfirm = null;
    this.confirmCountdown = null;
    this.videoNegotiated = null;
    this.sessionCaps = {};
    this.callStartMs = 0;
    this.timerHandle = null;
    this.levelHandle = null;

    this.orb = new VoiceOrb(el('orbCanvas'));
    this.transcript = new TranscriptRenderer(
      el('transcriptList'),
      el('transcriptPane'),
      el('emptyHint')
    );

    this.audio = new AudioEngine({
      onAudioChunk: (pcmUint8) => {
        if (this.callState === 'live' && this.client?.connected) {
          this.client.sendAudioPcm16(pcmUint8);
        }
      },
      onChunkCompleted: (runId, turnId, chunkId) => {
        if (this.client?.connected) {
          this.client.sendJson({
            type: 'playback.chunk.completed',
            run_id: runId,
            turn_id: turnId,
            chunk_id: chunkId,
          });
        }
      },
      onPlaybackCompleted: (runId, turnId) => {
        if (this.client?.connected) {
          this.client.sendJson({
            type: 'playback.completed',
            run_id: runId,
            turn_id: turnId,
          });
        }
      },
      onPlaybackStopped: (runId, turnId, playedMs, reason) => {
        if (this.client?.connected) {
          this.client.sendJson({
            type: 'playback.stopped',
            run_id: runId,
            turn_id: turnId,
            played_audio_ms: playedMs,
            reason,
          });
        }
      },
    });

    this.video = new VideoEngine(el('cameraVideo'), el('mirrorCanvas'), {
      getCaptureSamples: () => this.audio.getCaptureSamples(),
      onEncodedFrame: (source, captureSamples, flags, bytes) => {
        if (this.callState === 'live' && this.client?.connected) {
          this.client.sendEncodedVideo(source, captureSamples, flags, bytes);
        }
      },
      onJpegFrame: (jpegBytes) => {
        if (this.callState === 'live' && this.client?.connected) {
          this.client.sendJpegFrame(jpegBytes);
        }
      },
      onScreenAudio: (captureSamples, pcmBytes) => {
        if (this.callState === 'live' && this.client?.connected) {
          this.client.sendScreenAudio(captureSamples, pcmBytes);
        }
      },
      onModeInfo: (label) => {
        el('videoModeBadge').textContent = label;
      },
      onEnded: () => {
        this._stopVisualSource(true);
        showToast(el('toast'), '屏幕共享已停止', 1600);
      },
    });

    this.client = null;
  }

  get activeProvider() {
    return this.providers.find((p) => p.id === this.activeProviderId) || this.providers[0];
  }

  async init() {
    this._bindEvents();
    this.orb.start();
    this._startLevelLoop();
    this._registerServiceWorker();

    await Promise.all([
      this.loadProviders(),
      this.loadLanInfo(),
      this.loadPhoneStatus(),
    ]);

    // Pre-fetch MOSS account voices in the background
    this.loadMossVoices(true);
  }

  _registerServiceWorker() {
    if ('serviceWorker' in navigator && (location.protocol === 'https:' || location.hostname === 'localhost')) {
      navigator.serviceWorker.register('/sw.js').catch(() => {});
    }
  }

  async loadProviders() {
    const res = await fetch('/api/providers');
    const data = await res.json();
    this.providers = data.providers || [];
    if (!this.providers.some((p) => p.id === this.activeProviderId) && this.providers.length > 0) {
      this.activeProviderId = this.providers[0].id;
    }
    this._syncHeaderAndStrip();
  }

  async loadLanInfo() {
    try {
      const res = await fetch('/api/lan-info');
      this.lanInfo = await res.json();
    } catch (_) {}
  }

  async loadPhoneStatus() {
    try {
      const res = await fetch('/api/phone/status');
      this.phoneStatus = await res.json();
      el('phoneControlDot')?.classList.toggle('off', !this.phoneStatus.enabled);
      if (!el('phoneControlSheet').classList.contains('hidden')) {
        this._renderPhoneControlSheet();
      }
    } catch (_) {}
  }

  _renderPhoneControlSheet() {
    if (!this.phoneStatus) return;
    renderPhoneControlPanel(el('phoneControlBody'), this.phoneStatus, {
      onUpdateConfig: async (updates) => {
        const res = await fetch('/api/phone/config', {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(updates),
        });
        this.phoneStatus = await res.json();
        el('phoneControlDot')?.classList.toggle('off', !this.phoneStatus.enabled);
        this._renderPhoneControlSheet();
        showToast(el('toast'), '手机操控配置已更新', 1400);
      },
      onAdbConnect: async (address) => {
        if (!address.trim()) {
          showToast(el('toast'), '请输入 Android 无线调试 IP:端口');
          return;
        }
        const res = await fetch('/api/phone/adb/connect', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ address }),
        });
        const data = await res.json();
        if (data.status) this.phoneStatus = data.status;
        this._renderPhoneControlSheet();
        showToast(el('toast'), data.message || (data.ok ? 'ADB 已连接' : '连接失败'), 3000);
      },
      onManualAction: async (tool, args) => {
        const res = await fetch('/api/phone/manual-action', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ tool, args }),
        });
        const data = await res.json();
        const r = data.result || {};
        showToast(el('toast'), r.message || (r.ok ? '已执行' : '执行失败'), 2400);
        await this.loadPhoneStatus();
      },
      onStartAndroidMirror: async () => {
        this._closeSheet('phoneControlSheet');
        if (this.callState !== 'live') {
          showToast(el('toast'), '请先点击绿色按钮开始实时通话，再开启 Android 实况投屏');
          return;
        }
        await this.toggleAndroidMirror();
      },
      onClientAction: (action) => this._executeClientAction(action),
      onRefresh: () => this.loadPhoneStatus(),
    });
  }

  _executeClientAction(action) {
    if (!action) return;
    if (action.kind === 'copy_text') {
      navigator.clipboard?.writeText(action.text || '').catch(() => {});
      navigator.vibrate?.(40);
      showToast(el('toast'), '已复制到手机剪贴板', 1800);
      return;
    }
    if (action.kind === 'open_url' && action.url) {
      navigator.vibrate?.(40);
      if (action.url.startsWith('http://') || action.url.startsWith('https://')) {
        window.open(action.url, '_blank', 'noopener');
      } else {
        window.location.href = action.url;
      }
      showToast(el('toast'), `已唤起：${action.label || action.url}`, 2000);
    }
  }

  async loadMossVoices(silent = false) {
    try {
      const res = await fetch(silent ? '/api/voices/moss' : '/api/voices/moss?refresh=1');
      const data = await res.json();
      if (Array.isArray(data.voices)) {
        this.mossVoices = data.voices;
        if (!silent) {
          showToast(el('toast'), `已同步 ${this.mossVoices.length} 个 MOSS 音色`);
          if (!el('settingsSheet').classList.contains('hidden') && this.settingsTabProviderId === 'moss_live') {
            this._renderSettingsTab('moss_live');
          }
        }
      }
    } catch (err) {
      if (!silent) showToast(el('toast'), `获取音色失败: ${err.message}`);
    }
  }

  _syncHeaderAndStrip() {
    const p = this.activeProvider;
    if (!p) return;
    el('activeProviderName').textContent = p.name;
    el('activeModelName').textContent = p.config?.model || p.vendor;
    el('providerDot').style.background = p.color;
    el('providerDot').style.boxShadow = `0 0 10px ${p.color}`;
    this.orb.setState(this.callState === 'idle' ? 'idle' : this.orb.state, p.color);

    renderQuickProviderStrip(
      el('quickProviderStrip'),
      this.providers,
      this.activeProviderId,
      (pid) => this.selectProvider(pid)
    );
  }

  selectProvider(providerId) {
    if (this.callState !== 'idle') {
      showToast(el('toast'), '请先挂断当前通话再切换模型厂商');
      return;
    }
    this.activeProviderId = providerId;
    localStorage.setItem('omnilive.provider', providerId);
    this._syncHeaderAndStrip();
    this._closeSheet('providerSheet');

    const p = this.activeProvider;
    if (p && !p.configured) {
      showToast(el('toast'), `${p.name} 尚未配置 API Key，已为你打开设置`);
      this.openSettings(p.id);
    } else if (p) {
      showToast(el('toast'), `已切换到 ${p.name}`);
    }
  }

  _bindEvents() {
    el('btnCall').addEventListener('click', () => {
      if (this.callState === 'idle') {
        this.startCall();
      } else {
        this.endCall();
      }
    });

    el('btnMic').addEventListener('click', () => this.toggleMic());
    el('btnCamera').addEventListener('click', () => this.toggleCamera());
    el('btnScreenShare').addEventListener('click', () => this.toggleScreenShare());
    el('btnAndroidMirror').addEventListener('click', () => this.toggleAndroidMirror());
    el('btnQuickControl').addEventListener('click', () => this.openPhoneControl());
    el('btnPhoneControl').addEventListener('click', () => this.openPhoneControl());
    el('btnEmergencyStop').addEventListener('click', () => this.triggerEmergencyStop());
    el('btnConfirmApprove').addEventListener('click', () => this._replyConfirm(true));
    el('btnConfirmDeny').addEventListener('click', () => this._replyConfirm(false));
    el('btnFlipCamera').addEventListener('click', () => this.video.switchCamera());
    el('btnSnapshot').addEventListener('click', () => this.sendCameraSnapshot());
    el('btnInterrupt').addEventListener('click', () => this.manualInterrupt());
    el('btnTextToggle').addEventListener('click', () => {
      const comp = el('textComposer');
      comp.classList.toggle('hidden');
      if (!comp.classList.contains('hidden')) el('textInput').focus();
    });

    el('textComposer').addEventListener('submit', (ev) => {
      ev.preventDefault();
      const input = el('textInput');
      const text = input.value.trim();
      if (!text || !this.client?.connected) return;
      this.client.sendJson({ type: 'text.send', text });
      input.value = '';
    });

    el('btnProviderPicker').addEventListener('click', () => {
      renderProviderCards(
        el('providerCardList'),
        this.providers,
        this.activeProviderId,
        (pid) => this.selectProvider(pid)
      );
      this._openSheet('providerSheet');
    });

    el('btnSettings').addEventListener('click', () => this.openSettings(this.activeProviderId));
    el('btnRefreshVoices').addEventListener('click', () => this.loadMossVoices(false));
    el('btnSaveSettings').addEventListener('click', () => this.saveSettings());

    el('btnDebugToggle').addEventListener('click', () => this._openSheet('debugSheet'));
    el('btnClearLogs').addEventListener('click', () => {
      el('debugLogList').innerHTML = '';
    });

    el('btnPhoneConnect').addEventListener('click', () => {
      if (this.lanInfo) {
        renderPhoneConnect(el('phoneConnectBody'), this.lanInfo, async (url) => {
          try {
            await navigator.clipboard.writeText(url);
            showToast(el('toast'), '已复制手机 HTTPS 地址');
          } catch (_) {
            showToast(el('toast'), url);
          }
        });
      }
      this._openSheet('phoneSheet');
    });

    // Close modals by button or backdrop click
    document.querySelectorAll('[data-close]').forEach((btn) => {
      btn.addEventListener('click', () => this._closeSheet(btn.getAttribute('data-close')));
    });
    document.querySelectorAll('.sheet-backdrop').forEach((backdrop) => {
      backdrop.addEventListener('click', (ev) => {
        if (ev.target === backdrop) backdrop.classList.add('hidden');
      });
    });
  }

  _openSheet(id) {
    el(id).classList.remove('hidden');
  }

  _closeSheet(id) {
    el(id).classList.add('hidden');
  }

  async openPhoneControl() {
    await this.loadPhoneStatus();
    this._renderPhoneControlSheet();
    this._openSheet('phoneControlSheet');
  }

  async triggerEmergencyStop() {
    this._hideConfirmCard();
    if (this.client?.connected) {
      this.client.sendJson({ type: 'phone.emergency_stop' });
    }
    try {
      const res = await fetch('/api/phone/emergency-stop', { method: 'POST' });
      this.phoneStatus = await res.json();
      el('phoneControlDot')?.classList.toggle('off', true);
    } catch (_) {}
    this.audio.stopPlayback(null, null, 'emergency_stop', !!this.sessionCaps.playback_ack);
    showToast(el('toast'), '已急停：AI 手机操控权限已暂停', 2600);
  }

  _showConfirmCard(req) {
    this._hideConfirmCard();
    this.pendingConfirm = req;
    el('confirmDriverBadge').textContent =
      req.driver === 'android_adb' ? 'Android ADB 操控请求' : 'iPhone 快捷指令 / 唤起请求';
    el('confirmSummary').textContent = req.summary || req.tool;
    el('confirmArgs').textContent = JSON.stringify(req.args || {});
    let left = Number(req.timeout_s || 25);
    el('confirmTimer').textContent = `${left}s`;
    el('confirmCard').classList.remove('hidden');
    navigator.vibrate?.([40, 30, 40]);

    this.confirmCountdown = setInterval(() => {
      left -= 1;
      el('confirmTimer').textContent = `${Math.max(0, left)}s`;
      if (left <= 0) this._hideConfirmCard();
    }, 1000);
  }

  _hideConfirmCard() {
    if (this.confirmCountdown) {
      clearInterval(this.confirmCountdown);
      this.confirmCountdown = null;
    }
    this.pendingConfirm = null;
    el('confirmCard').classList.add('hidden');
  }

  _replyConfirm(approved) {
    const req = this.pendingConfirm;
    if (!req) return;
    // Execute iOS URL Scheme / Shortcut synchronously inside the user tap gesture!
    if (approved && req.client_action) {
      this._executeClientAction(req.client_action);
    }
    if (this.client?.connected) {
      this.client.sendJson({
        type: 'phone.confirm_reply',
        request_id: req.request_id,
        approved: !!approved,
      });
    }
    this._hideConfirmCard();
    showToast(el('toast'), approved ? `已允许：${req.summary}` : '已拒绝本次手机操作', 1800);
  }

  _showActionBanner(action) {
    const banner = el('actionBanner');
    const icon = action.status === 'done' ? '✓' : action.status === 'denied' ? '✕' : '!';
    banner.textContent = `${icon} 手机操控 · ${action.summary}`;
    banner.classList.remove('hidden');
    clearTimeout(this._actionBannerTimer);
    this._actionBannerTimer = setTimeout(() => banner.classList.add('hidden'), 4500);
  }

  openSettings(providerId) {
    this.settingsTabProviderId = providerId || this.activeProviderId;
    const tabsEl = el('settingsProviderTabs');
    tabsEl.innerHTML = '';
    for (const p of this.providers) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `tab-pill ${p.id === this.settingsTabProviderId ? 'active' : ''}`;
      btn.textContent = p.name;
      btn.addEventListener('click', () => {
        this.settingsTabProviderId = p.id;
        tabsEl.querySelectorAll('.tab-pill').forEach((b) => b.classList.remove('active'));
        btn.classList.add('active');
        this._renderSettingsTab(p.id);
      });
      tabsEl.appendChild(btn);
    }
    this._renderSettingsTab(this.settingsTabProviderId);
    this._openSheet('settingsSheet');
  }

  _renderSettingsTab(providerId) {
    const provider = this.providers.find((p) => p.id === providerId);
    if (!provider) return;
    el('settingsTitle').textContent = `${provider.name} 配置`;
    el('btnRefreshVoices').classList.toggle('hidden', provider.id !== 'moss_live');
    renderSettingsForm(el('settingsForm'), provider, this.mossVoices);
  }

  async saveSettings() {
    const providerId = this.settingsTabProviderId;
    const form = el('settingsForm');
    const fd = new FormData(form);
    const payload = {};
    for (const [k, v] of fd.entries()) {
      const val = String(v).trim();
      if (k === 'api_key' && val === '') continue; // preserve stored key
      payload[k] = val;
    }

    try {
      const res = await fetch(`/api/providers/${encodeURIComponent(providerId)}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const data = await res.json();
      if (!res.ok) throw new Error(data.error || '保存失败');

      await this.loadProviders();

      // If currently in an active MOSS-Live call, hot-apply voice & instructions!
      if (this.callState === 'live' && providerId === this.activeProviderId && this.client?.connected) {
        if (payload.voice_id && this.sessionCaps.dynamic_voices) {
          this.client.sendJson({ type: 'voice.change', voice_id: payload.voice_id });
        }
        this.client.sendJson({
          type: 'session.update',
          instructions: payload.instructions,
          persona_name: payload.persona_name,
          reply_language: payload.reply_language,
          scenario_preset: payload.scenario_preset,
        });
        showToast(el('toast'), '已保存并实时应用到当前通话');
      } else {
        showToast(el('toast'), '配置已保存');
      }

      if (providerId === 'moss_live') {
        this.loadMossVoices(true);
      }
      this._closeSheet('settingsSheet');
    } catch (err) {
      showToast(el('toast'), `保存失败: ${err.message}`, 3500);
    }
  }

  async startCall() {
    const provider = this.activeProvider;
    if (!provider) return;
    if (!provider.configured) {
      showToast(el('toast'), `请先填写 ${provider.name} 的 API Key`);
      this.openSettings(provider.id);
      return;
    }

    // Unlock Web Audio synchronously inside user tap gesture (iOS Safari requirement!)
    this.audio.unlock();

    this.callState = 'connecting';
    this.micMuted = false;
    this.cameraActive = false;
    this.videoNegotiated = null;
    this.sessionCaps = {};
    el('usageBanner').classList.add('hidden');
    this.transcript.clear();
    this._updateCallControls();
    this._setStatus('connecting', `正在连接 ${provider.name}...`);

    try {
      const supportedCodecs = await VideoEngine.detectSupportedCodecs();
      this.appendDebug({
        dir: 'sys',
        event: 'media.codecs',
        summary: supportedCodecs.length ? `WebCodecs: ${supportedCodecs.join(', ')}` : '无 WebCodecs，支持拍照识图/JPEG流',
      });

      this.client = new LiveClient({
        onEvent: (msg) => this._handleServerEvent(msg),
        onAudio: (pcmBuf, meta) => this.audio.enqueuePcm16(pcmBuf, meta),
        onClose: () => {
          if (this.callState !== 'idle') {
            this._cleanupLocalCall('连接已关闭');
          }
        },
      });
      await this.client.connect();

      // Try to open microphone; if permission denied or missing mic, degrade gracefully to text+speaker mode
      try {
        await this.audio.startCapture();
      } catch (micErr) {
        this.micMuted = true;
        this.audio.setMuted(true);
        const reason =
          micErr?.name === 'NotAllowedError'
            ? '未授权麦克风，已切换为静音/文字模式（可点麦克风重试授权）'
            : micErr?.name === 'NotFoundError'
            ? '未检测到麦克风设备，已切换为文字/收听模式'
            : `麦克风暂不可用 (${micErr?.message || micErr})，已切换为文字/收听模式`;
        this.appendDebug({ dir: 'sys', event: 'mic.fallback', summary: reason });
        showToast(el('toast'), reason, 4000);
        el('textComposer').classList.remove('hidden');
      }

      const tz = Intl.DateTimeFormat().resolvedOptions().timeZone || 'Asia/Shanghai';
      this.client.sendJson({
        type: 'session.start',
        provider: provider.id,
        video_codecs: supportedCodecs.length ? supportedCodecs : ['vp8'],
        time_zone: tz,
      });
    } catch (err) {
      showToast(el('toast'), err.message || '启动通话失败', 4000);
      this.appendDebug({ dir: 'err', event: 'start.error', summary: String(err.message || err) });
      this._cleanupLocalCall('连接失败');
    }
  }

  _handleServerEvent(msg) {
    const t = msg.type;
    if (t === 'debug') {
      this.appendDebug(msg);
      return;
    }
    if (t === 'pong') return;

    if (t === 'session.ready') {
      this.callState = 'live';
      this.videoNegotiated = msg.video_negotiated || null;
      this.sessionCaps = msg.capabilities || {};
      this.callStartMs = Date.now();
      this._startTimer();
      this._updateCallControls();

      el('latencyBadge').classList.remove('hidden');
      el('audioFormatBadge').classList.remove('hidden');
      el('audioFormatBadge').textContent = `${Math.round((msg.input_sample_rate || 16000) / 1000)}k↑ / ${Math.round((msg.output_sample_rate || 48000) / 1000)}k↓`;
      if (this.micMuted && this.client?.connected) {
        this.client.sendJson({ type: 'mic.state', enabled: false });
        this._setStatus('ready', `${this.activeProvider?.name} 已连通（文字/收听模式，可点麦克风授权）`);
      } else {
        this._setStatus('ready', `${this.activeProvider?.name} 已连通 · 直接开口说话`);
      }
      return;
    }

    if (t === 'status') {
      this._setStatus(msg.state, msg.detail);
      if (msg.state === 'closed' && this.callState !== 'idle') {
        this._cleanupLocalCall(msg.detail || '通话已结束');
      }
      return;
    }

    if (t === 'transcript') {
      this.transcript.upsert(msg);
      return;
    }

    if (t === 'audio.done') {
      this.audio.markAudioDone(msg.run_id || '', msg.turn_id || '', !!this.sessionCaps.playback_ack);
      return;
    }

    if (t === 'audio.stop') {
      this.audio.stopPlayback(msg.run_id || null, msg.turn_id || null, msg.reason || 'interrupted', !!this.sessionCaps.playback_ack);
      return;
    }

    if (t === 'voice.changed') {
      showToast(el('toast'), '音色已切换，下一句生效');
      return;
    }

    if (t === 'session.usage') {
      const u = msg.usage || {};
      const audSec = ((u.audio_duration_ms || 0) / 1000).toFixed(1);
      const vidSec = ((u.video_duration_ms || 0) / 1000).toFixed(1);
      const banner = el('usageBanner');
      banner.textContent = `本次用量回执 · 语音 ${audSec}s · 视频 ${vidSec}s${u.web_search_count ? ` · 搜索 ${u.web_search_count} 次` : ''}`;
      banner.classList.remove('hidden');
      return;
    }

    if (t === 'phone.confirm_request') {
      this._showConfirmCard(msg);
      return;
    }

    if (t === 'phone.client_action') {
      this._executeClientAction(msg.action);
      return;
    }

    if (t === 'phone.action_log' && msg.action) {
      this._showActionBanner(msg.action);
      this.appendDebug({ dir: 'sys', event: `phone.${msg.action.tool}`, summary: `${msg.action.status}: ${msg.action.summary}` });
      return;
    }

    if (t === 'phone.status_changed' && msg.settings) {
      el('phoneControlDot')?.classList.toggle('off', !msg.settings.enabled);
      return;
    }

    if (t === 'error') {
      this.appendDebug({ dir: 'err', event: msg.code || 'error', summary: msg.message || '' });
      showToast(el('toast'), `${msg.code || '错误'}: ${msg.message || ''}`, 4200);
    }
  }

  async toggleMic() {
    if (this.callState !== 'live') return;
    if (!this.audio.capturing) {
      try {
        await this.audio.startCapture();
        this.micMuted = false;
        this.audio.setMuted(false);
        if (this.client?.connected) this.client.sendJson({ type: 'mic.state', enabled: true });
        this._updateCallControls();
        showToast(el('toast'), '麦克风已开启', 1600);
      } catch (err) {
        showToast(el('toast'), `无法开启麦克风：${err?.message || err}`, 3500);
      }
      return;
    }
    this.micMuted = !this.micMuted;
    this.audio.setMuted(this.micMuted);
    if (this.client?.connected) {
      this.client.sendJson({ type: 'mic.state', enabled: !this.micMuted });
    }
    this._updateCallControls();
    showToast(el('toast'), this.micMuted ? '麦克风已静音' : '麦克风已开启', 1400);
  }

  _stopVisualSource(notifyServer = true) {
    const prevSource = this.video.mossSource;
    const wasActive = this.cameraActive || this.screenActive || this.androidMirrorActive;
    this.video.stop();
    this.cameraActive = false;
    this.screenActive = false;
    this.androidMirrorActive = false;
    el('cameraStage').classList.add('hidden');
    el('app').classList.remove('video-active');
    if (notifyServer && wasActive && this.client?.connected) {
      this.client.sendJson({ type: 'video.state', source: prevSource, enabled: false });
    }
    this._updateCallControls();
  }

  async toggleCamera() {
    if (this.callState !== 'live') return;
    if (this.cameraActive) {
      this._stopVisualSource(true);
      return;
    }
    this._stopVisualSource(true);
    try {
      await this.video.startCamera(this.videoNegotiated);
      this.cameraActive = true;
      el('btnFlipCamera').classList.remove('hidden');
      el('cameraStage').classList.remove('hidden');
      el('app').classList.add('video-active');
      if (this.client?.connected && this.video.mode === 'webcodecs') {
        this.client.sendJson({
          type: 'video.state',
          source: 'camera',
          enabled: true,
          codec: this.videoNegotiated?.codec,
          mode: 'stream',
        });
        this.client.sendJson({ type: 'video.focus', source: 'camera' });
      }
      this._updateCallControls();
    } catch (err) {
      showToast(el('toast'), err.message || '打开摄像头失败', 3500);
    }
  }

  async toggleScreenShare() {
    if (this.callState !== 'live') return;
    if (this.screenActive) {
      this._stopVisualSource(true);
      return;
    }
    this._stopVisualSource(true);
    try {
      const { hasAudio } = await this.video.startScreen(this.videoNegotiated);
      this.screenActive = true;
      el('btnFlipCamera').classList.add('hidden');
      el('cameraStage').classList.remove('hidden');
      el('app').classList.add('video-active');
      if (this.client?.connected && this.video.mode === 'webcodecs') {
        this.client.sendJson({
          type: 'video.state',
          source: 'screen',
          enabled: true,
          audio: !!hasAudio,
          codec: this.videoNegotiated?.codec,
          mode: 'stream',
        });
        this.client.sendJson({ type: 'video.focus', source: 'screen' });
      }
      this._updateCallControls();
      showToast(el('toast'), hasAudio ? '已开启屏幕共享（含系统声音）' : '已开启屏幕共享', 2000);
    } catch (err) {
      showToast(el('toast'), err.message || '开启屏幕共享失败', 4500);
    }
  }

  async toggleAndroidMirror() {
    if (this.callState !== 'live') return;
    if (this.androidMirrorActive) {
      this._stopVisualSource(true);
      return;
    }
    this._stopVisualSource(true);
    try {
      await this.video.startAndroidMirror(this.videoNegotiated);
      this.androidMirrorActive = true;
      el('btnFlipCamera').classList.add('hidden');
      el('cameraStage').classList.remove('hidden');
      el('app').classList.add('video-active');
      if (this.client?.connected && this.video.mode === 'webcodecs') {
        this.client.sendJson({
          type: 'video.state',
          source: 'screen',
          enabled: true,
          audio: false,
          codec: this.videoNegotiated?.codec,
          mode: 'stream',
        });
        this.client.sendJson({ type: 'video.focus', source: 'screen' });
      }
      this._updateCallControls();
      showToast(el('toast'), '已开启 Android 手机实况投屏给 AI', 2200);
    } catch (err) {
      showToast(el('toast'), err.message || '启动 Android 投屏失败', 4000);
    }
  }

  sendCameraSnapshot() {
    if (!(this.cameraActive || this.screenActive || this.androidMirrorActive) || !this.client?.connected) return;
    const dataUrl = this.video.captureSnapshotDataUrl();
    if (!dataUrl) {
      showToast(el('toast'), '画面尚未就绪');
      return;
    }
    const label = this.screenActive || this.androidMirrorActive ? '屏幕画面' : '拍摄画面';
    this.client.sendJson({
      type: 'image.send',
      mime_type: 'image/jpeg',
      data: dataUrl,
      prompt: `请看我发给你的${label}，简短告诉我你看到了什么。`,
    });
    showToast(el('toast'), `已发送当前${label}给 AI`, 1600);
  }

  manualInterrupt() {
    if (this.callState !== 'live') return;
    this.audio.stopPlayback(null, null, 'user_button', !!this.sessionCaps.playback_ack);
    if (this.client?.connected) {
      this.client.sendJson({ type: 'response.cancel' });
    }
    this._setStatus('listening', '已手动打断，请继续说...');
  }

  async endCall() {
    if (this.callState === 'idle') return;
    this.callState = 'closing';
    this._setStatus('closing', '正在挂断并获取用量回执...');
    this._updateCallControls();

    // Immediately stop media capture & playback
    this.video.stop();
    this.cameraActive = false;
    el('cameraStage').classList.add('hidden');
    el('app').classList.remove('video-active');
    this.audio.stopAll();

    if (this.client?.connected) {
      this.client.sendJson({ type: 'session.stop' });
      // Allow up to 5s for MOSS session.closed usage receipt before force closing WS
      setTimeout(() => {
        if (this.callState === 'closing') {
          this._cleanupLocalCall('通话已结束');
        }
      }, 5200);
    } else {
      this._cleanupLocalCall('通话已结束');
    }
  }

  _cleanupLocalCall(statusLabel) {
    this.callState = 'idle';
    this.micMuted = false;
    this.cameraActive = false;
    this.screenActive = false;
    this.androidMirrorActive = false;
    this._hideConfirmCard();
    this._stopTimer();
    this.video.stop();
    this.audio.stopAll();
    if (this.client) {
      const c = this.client;
      this.client = null;
      c.close();
    }
    el('cameraStage').classList.add('hidden');
    el('app').classList.remove('video-active');
    el('textComposer').classList.add('hidden');
    el('latencyBadge').classList.add('hidden');
    el('audioFormatBadge').classList.add('hidden');
    this._updateCallControls();
    this._setStatus('idle', statusLabel || '准备就绪 · 点击下方通话');
  }

  _setStatus(state, detail) {
    const chip = el('statusBadge');
    chip.classList.remove('live', 'speaking', 'connecting');
    if (state === 'connecting' || state === 'closing') chip.classList.add('connecting');
    else if (state === 'speaking') chip.classList.add('speaking', 'live');
    else if (['ready', 'listening', 'thinking', 'paused'].includes(state)) chip.classList.add('live');

    el('statusText').textContent = detail || state;
    const labelMap = {
      idle: 'LIVE',
      connecting: '连接中',
      ready: '在线',
      listening: '聆听中',
      thinking: '思考中',
      speaking: '回复中',
      paused: '待机',
      closing: '挂断中',
    };
    el('orbCenterLabel').textContent = labelMap[state] || 'LIVE';
    this.orb.setState(state, this.activeProvider?.color);
  }

  _updateCallControls() {
    const isIdle = this.callState === 'idle';
    const isLive = this.callState === 'live';
    const isConn = this.callState === 'connecting' || this.callState === 'closing';

    const btnCall = el('btnCall');
    btnCall.classList.toggle('in-call', isLive);
    btnCall.classList.toggle('connecting', isConn);
    el('iconCallStart').classList.toggle('hidden', !isIdle);
    el('iconCallEnd').classList.toggle('hidden', isIdle);

    el('btnMic').disabled = !isLive;
    el('btnMic').classList.toggle('muted', this.micMuted);
    el('iconMicOn').classList.toggle('hidden', this.micMuted);
    el('iconMicOff').classList.toggle('hidden', !this.micMuted);

    el('btnCamera').disabled = !isLive;
    el('btnCamera').classList.toggle('active', this.cameraActive);
    el('btnInterrupt').disabled = !isLive;
    el('btnTextToggle').disabled = !isLive;

    el('liveExtraBar').classList.toggle('hidden', !isLive);
    el('btnScreenShare').classList.toggle('active', this.screenActive);
    el('labelScreenShare').textContent = this.screenActive ? '停止共享' : '共享屏幕';
    el('btnAndroidMirror').classList.toggle('active', this.androidMirrorActive);
    el('labelAndroidMirror').textContent = this.androidMirrorActive ? '停止投屏' : 'Android投屏';
  }

  _startTimer() {
    this._stopTimer();
    const timerEl = el('callTimer');
    timerEl.classList.remove('hidden');
    timerEl.textContent = '00:00';
    this.timerHandle = setInterval(() => {
      const sec = Math.floor((Date.now() - this.callStartMs) / 1000);
      timerEl.textContent = formatDuration(sec);
    }, 1000);
  }

  _stopTimer() {
    if (this.timerHandle) {
      clearInterval(this.timerHandle);
      this.timerHandle = null;
    }
    el('callTimer').classList.add('hidden');
  }

  _startLevelLoop() {
    this.levelHandle = setInterval(() => {
      this.orb.setLevels(this.audio.getInputLevel(), this.audio.getOutputLevel());
    }, 45);
  }

  appendDebug({ dir = 'sys', event = '', summary = '' }) {
    const list = el('debugLogList');
    const row = document.createElement('div');
    row.className = 'log-row';
    const t = new Date().toTimeString().slice(0, 8);
    const safeDir = ['in', 'out', 'sys', 'err'].includes(dir) ? dir : 'sys';
    row.innerHTML = `<span class="log-dir ${safeDir}">${safeDir.toUpperCase()}</span><span>[${t}] <strong>${escapeHtml(event)}</strong> ${escapeHtml(summary)}</span>`;
    list.appendChild(row);
    while (list.children.length > 180) {
      list.removeChild(list.firstChild);
    }
    list.scrollTop = list.scrollHeight;
  }
}

const app = new OmniLiveApp();
app.init();
