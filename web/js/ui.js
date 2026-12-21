/**
 * Reactive 60fps Voice Orb renderer + UI components (subtitles, provider cards,
 * settings form, protocol inspector, and phone LAN connect modal).
 */
export class VoiceOrb {
  constructor(canvas) {
    this.canvas = canvas;
    this.ctx = canvas.getContext('2d');
    this.state = 'idle'; // idle | connecting | ready | listening | thinking | speaking | paused
    this.accent = '#38bdf8';
    this.inputLevel = 0;
    this.outputLevel = 0;
    this.phase = 0;
    this.raf = null;
    this._loop = this._loop.bind(this);
  }

  setState(state, accent) {
    this.state = state || 'idle';
    if (accent) this.accent = accent;
  }

  setLevels(inputLevel, outputLevel) {
    this.inputLevel = this.inputLevel * 0.7 + inputLevel * 0.3;
    this.outputLevel = this.outputLevel * 0.65 + outputLevel * 0.35;
  }

  start() {
    if (!this.raf) this.raf = requestAnimationFrame(this._loop);
  }

  stop() {
    if (this.raf) {
      cancelAnimationFrame(this.raf);
      this.raf = null;
    }
  }

  _loop() {
    const ctx = this.ctx;
    const w = this.canvas.width;
    const h = this.canvas.height;
    const cx = w / 2;
    const cy = h / 2;
    ctx.clearRect(0, 0, w, h);

    const energy =
      this.state === 'speaking'
        ? Math.max(0.28, this.outputLevel * 1.1)
        : this.state === 'listening'
        ? Math.max(0.2, this.inputLevel * 1.1)
        : this.state === 'connecting' || this.state === 'thinking'
        ? 0.22
        : 0.06;

    this.phase += 0.025 + energy * 0.07;

    // Outer ambient aura
    const baseR = 84 + energy * 24;
    const aura = ctx.createRadialGradient(cx, cy, baseR * 0.25, cx, cy, baseR * 1.48);
    const primary = this.state === 'speaking' ? '#38bdf8' : this.state === 'listening' ? '#34d399' : this.accent;
    aura.addColorStop(0, `${primary}55`);
    aura.addColorStop(0.55, '#818cf822');
    aura.addColorStop(1, 'rgba(7, 9, 17, 0)');
    ctx.fillStyle = aura;
    ctx.beginPath();
    ctx.arc(cx, cy, baseR * 1.48, 0, Math.PI * 2);
    ctx.fill();

    // Multi-layered fluid harmonic rings
    for (let layer = 0; layer < 3; layer++) {
      ctx.beginPath();
      const points = 72;
      for (let i = 0; i <= points; i++) {
        const angle = (i / points) * Math.PI * 2;
        const wobble =
          Math.sin(angle * (3 + layer) + this.phase * (1.2 + layer * 0.35)) * (5 + energy * 16) +
          Math.cos(angle * 2 - this.phase * 0.9) * (3 + energy * 10);
        const r = baseR - layer * 9 + wobble;
        const x = cx + Math.cos(angle) * r;
        const y = cy + Math.sin(angle) * r;
        if (i === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      }
      ctx.closePath();
      const grad = ctx.createLinearGradient(cx - baseR, cy - baseR, cx + baseR, cy + baseR);
      if (layer === 0) {
        grad.addColorStop(0, `${primary}cc`);
        grad.addColorStop(1, '#818cf8aa');
      } else if (layer === 1) {
        grad.addColorStop(0, '#34d39966');
        grad.addColorStop(1, `${primary}66`);
      } else {
        grad.addColorStop(0, '#e0f2fe44');
        grad.addColorStop(1, '#818cf844');
      }
      ctx.fillStyle = grad;
      ctx.fill();
    }

    // Core specular highlight
    const core = ctx.createRadialGradient(cx - 20, cy - 22, 6, cx, cy, baseR * 0.72);
    core.addColorStop(0, 'rgba(255,255,255,0.42)');
    core.addColorStop(0.55, `${primary}28`);
    core.addColorStop(1, 'rgba(7,9,17,0.12)');
    ctx.fillStyle = core;
    ctx.beginPath();
    ctx.arc(cx, cy, baseR * 0.72, 0, Math.PI * 2);
    ctx.fill();

    this.raf = requestAnimationFrame(this._loop);
  }
}

export class TranscriptRenderer {
  constructor(listEl, paneEl, emptyHintEl) {
    this.listEl = listEl;
    this.paneEl = paneEl;
    this.emptyHintEl = emptyHintEl;
    this.entries = new Map(); // key -> { el, textEl, role, text }
    this.seq = 0;
  }

  clear() {
    this.entries.clear();
    this.listEl.innerHTML = '';
    if (this.emptyHintEl) this.emptyHintEl.classList.remove('hidden');
  }

  upsert({ role, mode = 'replace', text = '', final = false, turn_id, run_id }) {
    if (!text && !final) return;
    if (this.emptyHintEl) this.emptyHintEl.classList.add('hidden');

    const key =
      role === 'user'
        ? `u:${turn_id || 'latest'}`
        : `a:${run_id || turn_id || 'latest'}`;

    let entry = this.entries.get(key);
    if (!entry && (mode === 'revise')) {
      // Fallback: create revised entry
      entry = null;
    }

    if (!entry) {
      const el = document.createElement('div');
      el.className = `msg-bubble ${role} ${final ? '' : 'partial'}`;
      const roleSpan = document.createElement('span');
      roleSpan.className = 'msg-role';
      roleSpan.textContent = role === 'user' ? '我' : 'AI';
      const textEl = document.createElement('div');
      el.appendChild(roleSpan);
      el.appendChild(textEl);
      this.listEl.appendChild(el);
      entry = { el, textEl, role, text: '' };
      this.entries.set(key, entry);
    }

    if (mode === 'delta') {
      entry.text += text;
    } else {
      entry.text = text;
    }

    entry.textEl.textContent = entry.text;
    entry.el.classList.toggle('partial', !final);

    // Keep list trimmed to last 60 bubbles
    while (this.listEl.children.length > 60) {
      this.listEl.removeChild(this.listEl.firstChild);
    }
    this.paneEl.scrollTop = this.paneEl.scrollHeight;
  }
}

export function showToast(toastEl, message, durationMs = 2600) {
  toastEl.textContent = message;
  toastEl.classList.remove('hidden');
  clearTimeout(showToast._timer);
  showToast._timer = setTimeout(() => {
    toastEl.classList.add('hidden');
  }, durationMs);
}

export function formatDuration(totalSec) {
  const m = String(Math.floor(totalSec / 60)).padStart(2, '0');
  const s = String(totalSec % 60).padStart(2, '0');
  return `${m}:${s}`;
}

export function renderProviderCards(container, providers, activeId, onSelect) {
  container.innerHTML = '';
  for (const p of providers) {
    const card = document.createElement('div');
    card.className = `provider-card ${p.id === activeId ? 'selected' : ''}`;
    const caps = [];
    if (p.capabilities?.audio) caps.push('全双工语音');
    if (p.capabilities?.video_stream) caps.push('实时视频流');
    if (p.capabilities?.screen_share) caps.push('共享屏幕');
    if (p.capabilities?.phone_control) caps.push('AI控手机');
    if (p.capabilities?.video_snapshot) caps.push('拍照识图');
    if (p.capabilities?.dynamic_voices) caps.push('动态音色库');
    if (p.capabilities?.barge_in) caps.push('随时打断');

    card.innerHTML = `
      <div class="provider-card-top">
        <div class="provider-card-title">
          <span class="status-dot" style="background:${p.color};box-shadow:0 0 8px ${p.color}"></span>
          <span>${escapeHtml(p.name)}</span>
        </div>
        <span class="provider-badge ${p.configured ? 'ready' : ''}">
          ${p.configured ? '已配置 · 可直连' : '待填 Key'}
        </span>
      </div>
      <div class="provider-card-desc">${escapeHtml(p.description)}</div>
      <div class="provider-caps">${caps.map((c) => `<span class="cap-tag">${c}</span>`).join('')}</div>
    `;
    card.addEventListener('click', () => onSelect(p.id));
    container.appendChild(card);
  }
}

export function renderQuickProviderStrip(container, providers, activeId, onSelect) {
  container.innerHTML = '';
  for (const p of providers) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `quick-chip ${p.id === activeId ? 'active' : ''}`;
    btn.innerHTML = `<span class="dot" style="background:${p.color}"></span>${escapeHtml(p.name)}`;
    btn.addEventListener('click', () => onSelect(p.id));
    container.appendChild(btn);
  }
}

export function renderSettingsForm(formEl, provider, mossVoices = []) {
  formEl.innerHTML = '';
  const cfg = provider.config || {};

  for (const field of provider.fields || []) {
    const group = document.createElement('div');
    group.className = 'field-group';
    const label = document.createElement('label');
    label.setAttribute('for', `f_${field.key}`);
    label.textContent = field.label;

    if (field.key === 'api_key' && cfg.has_api_key) {
      const hint = document.createElement('span');
      hint.className = 'field-hint';
      hint.textContent = `已保存: ${cfg.api_key_masked}`;
      label.appendChild(hint);
    }
    group.appendChild(label);

    let inputEl;
    if (field.type === 'select') {
      inputEl = document.createElement('select');
      for (const m of provider.models || []) {
        const opt = document.createElement('option');
        opt.value = m.id;
        opt.textContent = m.label;
        if (cfg[field.key] === m.id) opt.selected = true;
        inputEl.appendChild(opt);
      }
    } else if (field.type === 'select_static') {
      inputEl = document.createElement('select');
      for (const o of field.options || []) {
        const opt = document.createElement('option');
        opt.value = o.id;
        opt.textContent = o.label;
        if (String(cfg[field.key] ?? '') === String(o.id)) opt.selected = true;
        inputEl.appendChild(opt);
      }
    } else if (field.type === 'voice') {
      inputEl = document.createElement('select');
      const voiceList =
        provider.id === 'moss_live' && mossVoices.length > 0
          ? mossVoices
          : provider.default_voices || [];
      let matched = false;
      for (const v of voiceList) {
        const opt = document.createElement('option');
        opt.value = v.id;
        opt.textContent = v.name;
        if (cfg[field.key] === v.id) {
          opt.selected = true;
          matched = true;
        }
        inputEl.appendChild(opt);
      }
      if (cfg[field.key] && !matched) {
        const opt = document.createElement('option');
        opt.value = cfg[field.key];
        opt.textContent = `当前音色 (${cfg[field.key].slice(0, 12)}...)`;
        opt.selected = true;
        inputEl.appendChild(opt);
      }
    } else if (field.type === 'textarea') {
      inputEl = document.createElement('textarea');
      inputEl.value = cfg[field.key] || '';
      inputEl.placeholder = field.placeholder || '';
    } else {
      inputEl = document.createElement('input');
      inputEl.type = field.type === 'password' ? 'password' : 'text';
      inputEl.value = field.type === 'password' ? '' : (cfg[field.key] || '');
      inputEl.placeholder =
        field.type === 'password' && cfg.has_api_key
          ? '留空保持已保存密钥不变，或粘贴新 Key 覆盖'
          : (field.placeholder || '');
      inputEl.autocomplete = 'off';
    }

    inputEl.id = `f_${field.key}`;
    inputEl.name = field.key;
    group.appendChild(inputEl);
    formEl.appendChild(group);
  }
}

export function renderPhoneConnect(container, lanInfo, onCopy) {
  const httpsUrl = lanInfo.lan_https_url || lanInfo.lan_http_url;
  const apkUrl = `${lanInfo.lan_http_url || lanInfo.http_url}/download/OmniLive-android.apk`;
  container.innerHTML = `
    <div><strong>Android 独立安装包（无需连接电脑即可直连各家 Live 模型）：</strong></div>
    <div class="url-box">
      <span>${escapeHtml(apkUrl)}</span>
      <a class="btn-tiny" href="/download/OmniLive-android.apk" download style="text-decoration:none">下载 APK</a>
    </div>
    <div><strong>手机浏览器免安装 PWA（同 Wi-Fi）：</strong></div>
    <div class="url-box">
      <span>${escapeHtml(httpsUrl)}</span>
      <button type="button" class="btn-tiny" id="btnCopyLanUrl">复制</button>
    </div>
    <ol class="phone-steps">
      <li><strong>Android 手机安装 APK</strong>：在手机浏览器打开上方 <code>OmniLive-android.apk</code> 链接直接下载安装，安装后可完全脱离电脑独立运行（内置无障碍操控与系统级屏幕共享）。</li>
      <li><strong>iPhone (Safari)</strong>：打开上方 HTTPS 地址，点「显示详细信息 → 访问此网站」，再点底部「分享 → 添加到主屏幕」。</li>
      <li>本机电脑地址：<code>${escapeHtml(lanInfo.http_url)}</code></li>
    </ol>
  `;
  const copyBtn = container.querySelector('#btnCopyLanUrl');
  if (copyBtn) {
    copyBtn.addEventListener('click', () => onCopy(httpsUrl));
  }
}

export function renderPhoneControlPanel(container, status, handlers) {
  const androidDev = status.active_android;
  const driverLabel =
    status.effective_driver === 'android_adb'
      ? `Android ADB (${androidDev?.model || '已连接'})`
      : 'iPhone 快捷指令 / Deep Link';

  const recentLogs = (status.recent_actions || [])
    .slice()
    .reverse()
    .map(
      (a) => `
      <div class="pc-log-item">
        <span>${escapeHtml(a.summary)}</span>
        <span class="pc-status-tag ${escapeHtml(a.status)}">${escapeHtml(a.status)}</span>
      </div>`
    )
    .join('');

  container.innerHTML = `
    <div class="pc-card">
      <h3>
        <span>AI 语音操控手机</span>
        <span class="provider-badge ${status.enabled ? 'ready' : ''}">${status.enabled ? '已开启' : '已暂停'}</span>
      </h3>
      <div class="pc-row">
        <span>当前生效通道：<strong>${escapeHtml(driverLabel)}</strong></span>
        <button type="button" class="btn-tiny" id="pcToggleEnabled">${status.enabled ? '暂停操控' : '开启操控'}</button>
      </div>
      <div class="pc-hint">说话时可直接下达指令，例如「帮我打开微信」「往下滑一下」「运行快捷指令回家导航」「看看我手机屏幕上有什么」。</div>
    </div>

    <div class="pc-card">
      <h3><span>手机平台模式</span></h3>
      <div class="seg-group">
        <button type="button" class="seg-btn ${status.mode === 'auto' ? 'active' : ''}" data-mode="auto">自动识别</button>
        <button type="button" class="seg-btn ${status.mode === 'android_adb' ? 'active' : ''}" data-mode="android_adb">Android ADB</button>
        <button type="button" class="seg-btn ${status.mode === 'ios_shortcuts' ? 'active' : ''}" data-mode="ios_shortcuts">iPhone 快捷指令</button>
      </div>
      <h3 style="margin-top:4px"><span>安全确认策略</span></h3>
      <div class="seg-group">
        <button type="button" class="seg-btn ${status.safety_mode === 'tiered' ? 'active' : ''}" data-safety="tiered">分级确认</button>
        <button type="button" class="seg-btn ${status.safety_mode === 'confirm_all' ? 'active' : ''}" data-safety="confirm_all">全部确认</button>
        <button type="button" class="seg-btn ${status.safety_mode === 'auto_all' ? 'active' : ''}" data-safety="auto_all">全自动</button>
      </div>
      <div class="pc-hint">${
        status.safety_mode === 'confirm_all'
          ? '全部确认：AI 发起的所有手机操作在执行前都会在屏幕上弹窗等待你的确认。'
          : status.safety_mode === 'auto_all'
          ? '全自动：所有手机操作自动执行不弹窗；通话栏保留红色「急停」按钮随时一键暂停。'
          : '分级确认：查屏/滑动/返回自动执行；点击/打字/打开应用/运行快捷指令会在屏幕上弹出确认框。'
      }</div>
    </div>

    <div class="pc-card">
      <h3>
        <span>Android ADB 真机连接</span>
        <span class="provider-badge ${androidDev ? 'ready' : ''}">${androidDev ? `${androidDev.width}×${androidDev.height} · ${androidDev.battery ?? '--'}%` : (status.adb_installed ? '未连设备' : '未装 adb')}</span>
      </h3>
      ${
        status.adb_installed
          ? `
        <div class="pc-inline-form">
          <input id="adbAddressInput" type="text" placeholder="无线调试 IP:端口 (如 192.168.1.50:5555)" />
          <button type="button" id="btnAdbConnect">连接</button>
        </div>
        <div class="pc-btn-grid">
          <button type="button" class="pc-action-btn" data-manual="phone_key" data-args='{"key":"back"}'>← 返回</button>
          <button type="button" class="pc-action-btn" data-manual="phone_key" data-args='{"key":"home"}'>⌂ 主屏</button>
          <button type="button" class="pc-action-btn" data-manual="phone_swipe" data-args='{"direction":"up"}'>↑ 上滑</button>
          <button type="button" class="pc-action-btn" data-manual="phone_swipe" data-args='{"direction":"down"}'>↓ 下滑</button>
          <button type="button" class="pc-action-btn" data-manual="phone_open_app" data-args='{"app_name":"设置"}'>打开设置</button>
          <button type="button" class="pc-action-btn" id="btnStartMirrorFromPanel">实况投屏</button>
        </div>`
          : `<div class="pc-hint">若要控制 Android 真机，请在 Mac 终端运行：<br/><code>brew install --cask android-platform-tools</code><br/>安装后用 USB 或开启 Android「无线调试」即可零配置控制屏幕并投屏给 AI。</div>`
      }
    </div>

    <div class="pc-card">
      <h3><span>iPhone 快捷指令 & 屏幕共享</span></h3>
      <div class="pc-inline-form">
        <input id="iosShortcutInput" type="text" placeholder="输入快捷指令名称（如 回家导航）" />
        <button type="button" id="btnTestShortcut">测试运行</button>
      </div>
      <div class="pc-btn-grid">
        <button type="button" class="pc-action-btn" data-ios-url="weixin://">打开微信</button>
        <button type="button" class="pc-action-btn" data-ios-url="iosamap://">高德地图</button>
        <button type="button" class="pc-action-btn" data-ios-url="shortcuts://">快捷指令</button>
      </div>
      <div class="pc-hint">iPhone 屏幕共享：在 Mac 打开系统自带「iPhone 镜像」或 QuickTime 录屏，然后在电脑浏览器版 OmniLive 中点击通话栏的「共享屏幕」选中 iPhone 窗口，即可让 MOSS-Live 实时看懂你的 iPhone 屏幕（含画面与声音）。</div>
    </div>

    <div class="pc-card">
      <h3>
        <span>最近 AI 操控记录</span>
        <button type="button" class="btn-tiny" id="btnRefreshPhoneStatus">刷新状态</button>
      </h3>
      <div class="pc-log-list">${recentLogs || '<div class="pc-hint">暂无操作记录，开始通话后对 AI 说「帮我打开高德地图」试试。</div>'}</div>
    </div>
  `;

  container.querySelector('#pcToggleEnabled')?.addEventListener('click', () => {
    handlers.onUpdateConfig({ enabled: !status.enabled });
  });
  container.querySelectorAll('[data-mode]').forEach((b) => {
    b.addEventListener('click', () => handlers.onUpdateConfig({ mode: b.getAttribute('data-mode') }));
  });
  container.querySelectorAll('[data-safety]').forEach((b) => {
    b.addEventListener('click', () => handlers.onUpdateConfig({ safety_mode: b.getAttribute('data-safety') }));
  });
  container.querySelector('#btnAdbConnect')?.addEventListener('click', () => {
    const addr = container.querySelector('#adbAddressInput')?.value || '';
    handlers.onAdbConnect(addr);
  });
  container.querySelectorAll('[data-manual]').forEach((b) => {
    b.addEventListener('click', () => {
      const tool = b.getAttribute('data-manual');
      const args = JSON.parse(b.getAttribute('data-args') || '{}');
      handlers.onManualAction(tool, args);
    });
  });
  container.querySelector('#btnStartMirrorFromPanel')?.addEventListener('click', () => {
    handlers.onStartAndroidMirror();
  });
  container.querySelector('#btnTestShortcut')?.addEventListener('click', () => {
    const name = (container.querySelector('#iosShortcutInput')?.value || '').trim();
    if (!name) return;
    handlers.onClientAction({
      kind: 'open_url',
      url: `shortcuts://run-shortcut?name=${encodeURIComponent(name)}`,
      label: `运行快捷指令「${name}」`,
    });
  });
  container.querySelectorAll('[data-ios-url]').forEach((b) => {
    b.addEventListener('click', () => {
      handlers.onClientAction({
        kind: 'open_url',
        url: b.getAttribute('data-ios-url'),
        label: b.textContent,
      });
    });
  });
  container.querySelector('#btnRefreshPhoneStatus')?.addEventListener('click', () => {
    handlers.onRefresh();
  });
}

export function escapeHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}
