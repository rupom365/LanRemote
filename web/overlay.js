import { deviceLogin, isMeshOrigin } from './trust.js';
import { api } from './api.js';
import { getLanguage, t } from './i18n.js';

export const $ = (id) => document.getElementById(id);

const redactToken = (s) => String(s ?? '').replace(/\btoken=[^\s&'"`,;)\]]+/gi, 'token=<redacted>');

async function copyTextToClipboard(text) {
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {}
  }
  const ta = document.createElement('textarea');
  ta.value = text;
  ta.setAttribute('readonly', '');
  ta.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0';
  document.body.appendChild(ta);
  ta.select();
  let ok = false;
  try { ok = document.execCommand('copy'); } catch {}
  ta.remove();
  return ok;
}

const TOUCH_CURSORS = {
  default: {
    cx: 3.8, cy: 2.3,
    svg: '<path d="M4 2.5L4 19.2L8.4 14.9L11.6 21.4L14.2 20.1L11 13.7L17.2 13.7Z" fill="#111114" stroke="#ffffff" stroke-width="1.65" stroke-linejoin="round"/>',
  },
  pointer: {
    cx: 9.2, cy: 2.2,
    svg: '<path d="M8.2 11.2V3.3a1.45 1.45 0 0 1 2.9 0v5.1h.6a1.35 1.35 0 0 1 2.4.7h.5a1.35 1.35 0 0 1 2.3.8h.3a1.35 1.35 0 0 1 2.3 1v3.7c0 3.7-2.4 6.2-5.9 6.2H11c-2.1 0-3.7-1-4.8-2.9l-2.3-3.8a1.45 1.45 0 0 1 2.4-1.6l1.9 2.2Z" fill="#ffffff" stroke="#111114" stroke-width="1.2" stroke-linejoin="round"/><path d="M11.3 9.2v2.9M14.1 9.8v2.5M16.9 10.6v2" fill="none" stroke="#111114" stroke-width="0.95" stroke-linecap="round"/>',
  },
  text: {
    cx: 12, cy: 12,
    svg: '<path d="M9 4h6M9 20h6M12 4v16" fill="none" stroke="#ffffff" stroke-width="3.4" stroke-linecap="round"/><path d="M9 4h6M9 20h6M12 4v16" fill="none" stroke="#111114" stroke-width="1.6" stroke-linecap="round"/>',
  },
  grab: {
    cx: 12, cy: 11,
    svg: '<path d="M7.8 11.8V6.1a1.35 1.35 0 0 1 2.7 0v3.7h.3V4.9a1.35 1.35 0 0 1 2.7 0v4.9h.3V5.8a1.35 1.35 0 0 1 2.7 0v4.4h.3V7.6a1.35 1.35 0 0 1 2.6 0v6.6c0 3.5-2.3 6-5.8 6h-2.4c-2.1 0-3.7-1-4.8-2.8l-1.9-3.1a1.4 1.4 0 0 1 2.3-1.6l1 1.3Z" fill="#ffffff" stroke="#111114" stroke-width="1.15" stroke-linejoin="round"/><path d="M10.6 9.8v2.4M13.6 9.8v2.4M16.6 10.2v2.2" fill="none" stroke="#111114" stroke-width="0.9" stroke-linecap="round"/>',
  },
  grabbing: {
    cx: 12, cy: 12,
    svg: '<path d="M7.5 11.4V9.3a1.35 1.35 0 0 1 2.7 0v-.5a1.35 1.35 0 0 1 2.7 0v.2a1.35 1.35 0 0 1 2.7 0v.6a1.35 1.35 0 0 1 2.6 0v4.8c0 3.2-2.2 5.4-5.5 5.4h-2.4c-2.1 0-3.6-1-4.6-2.7l-1.3-2.3a1.35 1.35 0 0 1 2.3-1.4l.8 1Z" fill="#ffffff" stroke="#111114" stroke-width="1.15" stroke-linejoin="round"/><path d="M10.3 9.8v2.2M13 9.8v2.2M15.7 10.2v2" fill="none" stroke="#111114" stroke-width="0.9" stroke-linecap="round"/>',
  },
  'ew-resize': {
    cx: 12, cy: 12,
    svg: '<path d="M3 12l4-3.5V11h10V8.5L21 12l-4 3.5V13H7v2.5Z" fill="#111114" stroke="#ffffff" stroke-width="1.4" stroke-linejoin="round"/>',
  },
  'ns-resize': {
    cx: 12, cy: 12,
    svg: '<path d="M12 3l3.5 4H13v10h2.5L12 21l-3.5-4H11V7H8.5Z" fill="#111114" stroke="#ffffff" stroke-width="1.4" stroke-linejoin="round"/>',
  },
  'nwse-resize': {
    cx: 12, cy: 12,
    svg: '<g transform="rotate(45 12 12)"><path d="M3 12l4-3.5V11h10V8.5L21 12l-4 3.5V13H7v2.5Z" fill="#111114" stroke="#ffffff" stroke-width="1.4" stroke-linejoin="round"/></g>',
  },
  'nesw-resize': {
    cx: 12, cy: 12,
    svg: '<g transform="rotate(-45 12 12)"><path d="M3 12l4-3.5V11h10V8.5L21 12l-4 3.5V13H7v2.5Z" fill="#111114" stroke="#ffffff" stroke-width="1.4" stroke-linejoin="round"/></g>',
  },
  move: {
    cx: 12, cy: 12,
    svg: '<path d="M12 2.5l3 3.2h-2v4.3h4.3V8l3.2 3-3.2 3v-2H13v4.3h2L12 21.5l-3-3.2h2V14H6.7v2L3.5 13l3.2-3v2H11V5.7H9Z" fill="#111114" stroke="#ffffff" stroke-width="1.25" stroke-linejoin="round"/>',
  },
  crosshair: {
    cx: 12, cy: 12,
    svg: '<path d="M12 4v16M4 12h16" stroke="#ffffff" stroke-width="3.2" stroke-linecap="round"/><path d="M12 4v16M4 12h16" stroke="#111114" stroke-width="1.5" stroke-linecap="round"/>',
  },
  'not-allowed': {
    cx: 12, cy: 12,
    svg: '<circle cx="12" cy="12" r="7.5" fill="rgba(17,17,20,0.85)" stroke="#ffffff" stroke-width="1.7"/><path d="M7.2 7.2l9.6 9.6" stroke="#f87171" stroke-width="2" stroke-linecap="round"/>',
  },
};

export let refreshHud;
export let showConnection;
export let clearSlowConnect;
export let startSlowConnectDiag;
export let showAuth;
export let setTouchCursorShape;
export let resetRemoteCursor;


export function initOverlay({
  getHost,
  getPrefs,
  getPanels,
  getTransfer,
  getCurrent,
  getConnStates,
  getRtcStats,
  refreshRtcStats,
  recordRtcStats,
  clearConnectOverlay,
  reveal,
  load,
}) {
  const stage = $('stage');
  const touchCursor = $('touchCursor');
  let hudTimer;
  let hudPrev = null;
  let hudPath = '';
  let hudPathSession = null;
  let hudPathFetchedAt = 0;
  let lastAIDiag = null;
  let aiCopyResetTimer = null;
  let slowConnectTimer;
  let slowConnectPoll;
  let activeTouchCursorShape = 'default';


  function setRevealNetState(state) {
    const bar = $('revealBar');
    if (!bar) return;
    if (!state || state === 'ok') delete bar.dataset.net;
    else bar.dataset.net = state;
  }


  refreshHud = () => {
    clearInterval(hudTimer);
    hudPrev = null;
    const hud = $('statsHud');
    const showHud = Boolean(getPrefs()?.hud);
    hud.hidden = !showHud;
    if (showHud) {
      $('statsHudText').textContent = t('hud.connecting');
      $('statsHudDot').className = 'hudDot';
    }
    const sampleHud = async () => {
      if (document.visibilityState !== 'visible') return;
      const session = getCurrent();
      if (!session) {
        setRevealNetState('ok');
        hudPath = '';
        hudPathSession = null;
        return;
      }
      if (session.pc.connectionState === 'disconnected' || session.pc.connectionState === 'failed') {
        setRevealNetState('err');
        return;
      }
      if (session.id) {
        const nowMs = Date.now();
        if (hudPathSession !== session || nowMs - hudPathFetchedAt >= 5000) {
          hudPathSession = session;
          hudPathFetchedAt = nowMs;
          api('/api/sessions/' + encodeURIComponent(session.id) + '/stats')
            .then((rec) => {
              if (getCurrent() !== session) return;
              hudPath = rec.networkPath || '';
            })
            .catch(() => {});
        }
      }
      try {
        const report = await session.pc.getStats();
        if (session !== getCurrent()) return;
        recordRtcStats?.(report, session.pc);
        let videoIn, codec, pair;
        for (const s of report.values()) {
          if (s.type === 'inbound-rtp' && s.kind === 'video') videoIn = s;
          if (s.type === 'candidate-pair' && s.nominated && s.state === 'succeeded') pair = s;
        }
        if (videoIn?.codecId) codec = report.get(videoIn.codecId);
        if (!videoIn) return;
        const now = videoIn.timestamp;
        const bytes = videoIn.bytesReceived ?? 0;
        const recv = videoIn.packetsReceived ?? 0;
        const lost = videoIn.packetsLost ?? 0;
        let mbps = null, lossPct = 0;
        if (hudPrev && hudPrev.session === session && now > hudPrev.now) {
          const dt = (now - hudPrev.now) / 1000;
          mbps = ((bytes - hudPrev.bytes) * 8) / (dt * 1e6);
          const dRecv = Math.max(0, recv - hudPrev.recv);
          const dLost = Math.max(0, lost - hudPrev.lost);
          lossPct = dRecv + dLost > 0 ? (dLost * 100) / (dRecv + dLost) : 0;
        }
        hudPrev = { session, now, bytes, recv, lost };
        const fps = Number.isFinite(videoIn.framesPerSecond) ? Math.round(videoIn.framesPerSecond) : null;
        const rtt = Number.isFinite(pair?.currentRoundTripTime) ? Math.round(pair.currentRoundTripTime * 1000) : null;
        const barState =
          (rtt !== null && rtt >= 260) || lossPct >= 4
            ? 'err'
            : (rtt !== null && rtt >= 120) || lossPct >= 1
              ? 'warn'
              : 'ok';
        setRevealNetState(barState);
        if (!getPrefs()?.hud) return;
        const parts = [
          codec?.mimeType ? codec.mimeType.split('/')[1]?.toUpperCase() : null,
          fps !== null ? fps + ' fps' : null,
          rtt !== null ? rtt + ' ms' : null,
          mbps !== null ? mbps.toFixed(1) + ' Mbps' : null,
          lossPct >= 0.1 ? t('hud.loss', { pct: lossPct.toFixed(1) }) : t('hud.loss', { pct: '0' }),
        ].filter(Boolean);
        $('statsHudText').textContent = parts.join(' · ') || t('hud.waiting');
        const state =
          (rtt !== null && rtt >= 100) || lossPct >= 3
            ? 'err'
            : (rtt !== null && rtt >= 40) || lossPct >= 1
              ? 'warn'
              : 'ok';
        $('statsHudDot').className = 'hudDot ' + state;
      } catch {
        // Ignore transient stats errors while reconnecting.
      }
    };
    if (document.visibilityState !== 'visible') return;
    sampleHud();
    hudTimer = setInterval(sampleHud, 1000);
  };

  function buildAIPrompt(diag, rtcStats = null) {
    const lang = getLanguage();
    const isZh = lang === 'zh-Hans' || lang === 'zh-Hant';
    const host = getHost();
    const prefs = getPrefs();
    const platform = `Web Viewer (${navigator.userAgent})`;
    const version = host?.update?.current || host?.version || 'unknown';
    const ctx = redactToken(diag.context || 'Web Viewer');
    const err = redactToken(diag.error || 'Unknown error');
    const session = getCurrent();
    const { ice, conn } = getConnStates();
    const statusParts = [
      `url=${redactToken(location.href)}`,
      `hostPlatform=${host?.platform || 'unknown'}`,
      `ice=${session?.pc?.iceConnectionState || ice}`,
      `conn=${session?.pc?.connectionState || conn}`,
    ];
    if (prefs) statusParts.push(`codec=${prefs.codec}, fps=${prefs.fps}, mode=${prefs.dataSaver ? 'dataSaver' : 'auto'}`);
    if (host?.networkPath) statusParts.push(`path=${host.networkPath}`);
    if (rtcStats) statusParts.push(rtcStats);
    const status = redactToken(statusParts.join(', '));
    if (isZh) {
      return `排查以下问题：\n平台: ${platform}\n版本: ${version}\n场景: ${ctx}\n错误: ${err}\n状态: ${status}`;
    }
    return `LanRemote diagnostics:\nPlatform: ${platform}\nVersion: ${version}\nContext: ${ctx}\nError: ${err}\nStatus: ${status}`;
  }

  showConnection = (title, failed = false, aiDiag = null) => {
    $('connectionSub').hidden = true;
    clearConnectOverlay();
    $('connection').hidden = false;
    $('connection').classList.toggle('failed', failed);
    $('connectionTitle').textContent = title;
    $('authForm').hidden = true;
    $('authError').hidden = true;
    $('addVirtualButton').hidden = true;
    $('fallbackH264Button').hidden = true;
    $('reconnect').hidden = !failed;
    const copyBtn = $('copyForAI');
    clearTimeout(aiCopyResetTimer);
    aiCopyResetTimer = null;
    copyBtn.classList.remove('copied');
    copyBtn.textContent = t('ai.copy');
    if (failed && aiDiag) {
      lastAIDiag = aiDiag;
      copyBtn.hidden = false;
      void refreshRtcStats?.();
    } else {
      lastAIDiag = null;
      copyBtn.hidden = true;
    }
    if (failed) clearSlowConnect();
    reveal();
  };

  clearSlowConnect = () => {
    clearTimeout(slowConnectTimer);
    clearInterval(slowConnectPoll);
    slowConnectTimer = null;
    slowConnectPoll = null;
    $('fallbackH264Button').hidden = true;
  };

  startSlowConnectDiag = (session) => {
    clearSlowConnect();
    const updateDiag = async () => {
      if (getCurrent() !== session || $('connection').hidden || $('connection').classList.contains('failed')) {
        clearSlowConnect();
        return;
      }
      const ice = session.pc.iceConnectionState || 'new';
      let pkts = 0;
      let decoded = 0;
      try {
        const report = await session.pc.getStats();
        recordRtcStats?.(report, session.pc);
        for (const s of report.values()) {
          if (s.type === 'inbound-rtp' && s.kind === 'video') {
            pkts = s.packetsReceived || 0;
            decoded = s.framesDecoded || 0;
            break;
          }
        }
      } catch {}
      if (getCurrent() !== session || $('connection').hidden || $('connection').classList.contains('failed')) return;
      const sub = $('connectionSub');
      if (ice !== 'connected' && ice !== 'completed') {
        sub.textContent = t('conn.diagIce', { state: ice });
      } else if (pkts === 0) {
        sub.textContent = t('conn.diagNoVideo');
      } else {
        sub.textContent = t('conn.diagDecode', { pkts, decoded });
      }
      sub.hidden = false;
      const host = getHost();
      const prefs = getPrefs();
      const hostCodecs = Array.isArray(host?.codecs) ? host.codecs : [];
      const canH264 = hostCodecs.length === 0 || hostCodecs.includes('H264');
      $('fallbackH264Button').hidden = !(prefs && canH264 && (prefs.codec !== 'H264' || !prefs.dataSaver));
    };
    slowConnectTimer = setTimeout(() => {
      slowConnectTimer = null;
      updateDiag();
      slowConnectPoll = setInterval(updateDiag, 1000);
    }, 4000);
  };

  showAuth = (message = '') => {
    const mesh = isMeshOrigin();
    if (mesh && /LanRemoteAndroid/.test(navigator.userAgent)) {
      showConnection('Mesh session ended. Return to Computers to reconnect.', true);
      return;
    }
    document.body.classList.toggle('mesh-login', mesh);
    $('password').required = !mesh;
    $('password').disabled = mesh;
    $('meshHint').hidden = !mesh;
    showConnection((mesh ? 'Pair with ' : 'Sign in to ') + location.hostname, true);
    api('/api/hello').then(info => {
      $('pairDevice').hidden = !info.deviceTrust || /LanRemoteAndroid/.test(navigator.userAgent);
      const canSignIn = !mesh || info.meshPassword === true;
      document.body.classList.toggle('mesh-login', !canSignIn);
      $('password').required = canSignIn;
      $('password').disabled = !canSignIn;
      if (mesh) $('meshHint').textContent = canSignIn
        ? 'Sign in once with the PC password or pair for future access.' + (location.protocol === 'https:' ? '' : ' HTTP inside Mesh. Use only on a trusted network.')
        : 'Pair with the host, or ask the host to enable password sign-in for Mesh.';
      if (!$('authForm').hidden && info.name) $('connectionTitle').textContent = (!canSignIn ? 'Pair with ' : 'Sign in to ') + info.name;
    }).catch(() => {});
    $('reconnect').hidden = true;
    $('authForm').hidden = false;
    $('authError').textContent = message;
    $('authError').hidden = !message;
    $('authSubmit').disabled = false;
    if (!mesh) setTimeout(() => $('password').focus(), 0);
  };

  setTouchCursorShape = (shape) => {
    if (!touchCursor) return;
    const key = TOUCH_CURSORS[shape] ? shape : 'default';
    if (key === activeTouchCursorShape) return;
    activeTouchCursorShape = key;
    const spec = TOUCH_CURSORS[key];
    const svg = touchCursor.querySelector('svg');
    if (!svg) return;
    touchCursor.style.setProperty('--cx', spec.cx + 'px');
    touchCursor.style.setProperty('--cy', spec.cy + 'px');
    svg.innerHTML = spec.svg;
  };

  resetRemoteCursor = () => {
    stage.classList.remove('cursor-embedded');
    stage.style.cursor = '';
    setTouchCursorShape('default');
  };

  $('showPassword').onclick = () => {
    const visible = $('password').type === 'password';
    $('password').type = visible ? 'text' : 'password';
    $('showPassword').textContent = visible ? 'Hide' : 'Show';
    $('showPassword').setAttribute('aria-pressed', String(visible));
  };
  const pairButton = $('pairDevice');
  const pairCode = $('pairCode');
  pairButton.onclick = async () => {
    pairButton.disabled = true;
    $('authError').hidden = true;
    try {
      if (!pairCode.hidden && await deviceLogin()) {
        pairCode.hidden = true;
        pairButton.textContent = 'Pair with PC';
        $('password').value = '';
        await load();
        return;
      }
      const code = await deviceLogin(true);
      pairCode.textContent = 'Match ' + code + ' on the PC and approve only if identical.';
      pairCode.hidden = false;
      pairButton.textContent = 'Connect after approval';
    } catch (error) {
      if (error.status !== 401 && error.status !== 403) {
        pairCode.hidden = true;
        pairButton.textContent = 'Pair with PC';
      }
      $('authError').textContent = (error.status === 401 || error.status === 403) && !pairCode.hidden ? 'Approve on the PC, then tap Connect. Reload if pairing expired.' :
        (error.message || 'Pairing requires browser storage.');
      $('authError').hidden = false;
    } finally {
      pairButton.disabled = false;
    }
  };
  $('authForm').onsubmit = async (event) => {
    event.preventDefault();
    const password = $('password').value;
    if (!password) return;
    $('authSubmit').disabled = true;
    $('authError').hidden = true;
    try {
      await api('/api/auth', 'POST', { password });
      $('password').value = '';
      if ($('password').type === 'text') $('showPassword').click();
      showConnection(t('conn.connecting'));
      await load();
    } catch (error) {
      showAuth(error.message);
    }
  };

  $('copyForAI').onclick = async () => {
    const diag = lastAIDiag;
    if (!diag) return;
    const prompt = buildAIPrompt(diag, getRtcStats?.());
    const ok = await copyTextToClipboard(prompt);
    if (!ok) return;
    const btn = $('copyForAI');
    btn.textContent = t('ai.copied');
    btn.classList.add('copied');
    clearTimeout(aiCopyResetTimer);
    aiCopyResetTimer = setTimeout(() => {
      aiCopyResetTimer = null;
      btn.textContent = t('ai.copy');
      btn.classList.remove('copied');
    }, 2000);
  };

  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState !== 'visible') {
      clearInterval(hudTimer);
      hudTimer = null;
      return;
    }
    if (getPrefs()) refreshHud();
  });
}
