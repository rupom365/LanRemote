import { setViewerOffer, supportsEfficientHEVC } from './codec.js';
import { api } from './api.js';
import { t } from './i18n.js';
import { inputSender } from './input.js';
import {
  $,
  clearSlowConnect,
  resetRemoteCursor,
  setTouchCursorShape,
  showAuth,
  showConnection,
  startSlowConnectDiag,
} from './overlay.js';

const AUTO_RECONNECT_DELAYS = [250, 500, 1000, 2000, 3500, 5000];
const AUTO_RECONNECT_STEADY_DELAY_MS = 5000;
const AUTO_RECONNECT_MAX_MS = 120000;

export function codecName(name) {
  return String(name)
    .replace(/^video\//i, '')
    .replaceAll('.', '')
    .toUpperCase();
}

export function summarizeRtcStats(stats) {
  if (!stats) return null;
  let rxBytes = 0;
  let decFrames = 0;
  let selectedPairId = null;
  let bestPair = null;
  let bestRank = -1;
  const local = new Set();
  const remote = new Set();
  const pairRank = (p) => {
    if (p.selected) return 6;
    if (p.nominated && p.state === 'succeeded') return 5;
    if (p.state === 'succeeded') return 4;
    if (p.nominated) return 3;
    if (p.state === 'in-progress') return 2;
    if (p.state === 'failed') return 1;
    return 0;
  };
  for (const r of stats.values()) {
    if (r.type === 'inbound-rtp' && (r.kind === 'video' || r.mediaType === 'video')) {
      rxBytes = Number(r.bytesReceived || 0);
      decFrames = Number(r.framesDecoded || 0);
    } else if (r.type === 'transport' && r.selectedCandidatePairId) {
      selectedPairId = r.selectedCandidatePairId;
    } else if (r.type === 'candidate-pair') {
      const rank = pairRank(r);
      if (rank > bestRank) {
        bestRank = rank;
        bestPair = r;
      }
    } else if (r.type === 'local-candidate') {
      local.add(`${r.candidateType || '?'}/${r.protocol || '?'}`);
    } else if (r.type === 'remote-candidate') {
      remote.add(`${r.candidateType || '?'}/${r.protocol || '?'}`);
    }
  }
  const pair = (selectedPairId && stats.get?.(selectedPairId)) || bestPair;
  let pairStr = 'none';
  if (pair) {
    const lc = pair.localCandidateId ? stats.get?.(pair.localCandidateId) : null;
    const rc = pair.remoteCandidateId ? stats.get?.(pair.remoteCandidateId) : null;
    const proto = lc?.protocol || rc?.protocol || '?';
    pairStr = `${pair.state || 'unknown'}(${lc?.candidateType || '?'}->${rc?.candidateType || '?'},${proto})`;
  }
  return [
    `rxBytes=${rxBytes}`,
    `decFrames=${decFrames}`,
    `pair=${pairStr}`,
    `local=${local.size ? [...local].join('+') : 'none'}`,
    `remote=${remote.size ? [...remote].join('+') : 'none'}`,
  ].join(', ');
}

export function recordRtcStats(stats, pc = current?.pc) {
  const summary = summarizeRtcStats(stats);
  if (summary && (!current || current.pc === pc)) lastRtcStats = summary;
  return summary;
}

export async function snapshotRtcStats(pc = current?.pc, timeoutMs = 250) {
  if (!pc || pc.connectionState === 'closed') return lastRtcStats;
  let timer;
  try {
    const stats = await Promise.race([
      pc.getStats(),
      new Promise((resolve) => { timer = setTimeout(() => resolve(null), timeoutMs); }),
    ]);
    return (stats ? recordRtcStats(stats, pc) : null) || lastRtcStats;
  } catch {
    return lastRtcStats;
  } finally {
    clearTimeout(timer);
  }
}

async function readDecodedFrames(pc) {
  try {
    const stats = await pc.getStats();
    recordRtcStats(stats, pc);
    for (const report of stats.values()) {
      if (report.type === 'inbound-rtp' && report.kind === 'video') {
        return Number(report.framesDecoded || 0);
      }
    }
  } catch {}
  return null;
}

export let current;
export let lastIceState = 'none';
export let lastConnState = 'none';
export let lastRtcStats = null;
export let clearConnectOverlay;
export let setSuppressAutoReconnect;
export let resetStartupRecovery;
export let claimTab;
export let stopSession;
export let connect;
export let retireOnPageHide;

export function initSession({
  touchViewer,
  getHost,
  getDisplay,
  getPrefs,
  refreshSound,
  scheduleHide,
  onFirstFrame,
  onDisplayChange,
  applyPermissions,
  getInput,
  getTransfer,
}) {
  const video = $('screen');
  const audio = $('remoteAudio');
  const stage = $('stage');
  const panel = $('panel');
  let version = 0;
  let connectOverlayTimer;
  let autoReconnectTimer = null;
  let disconnectTimer = null;
  let autoReconnectAttempts = 0;
  let autoReconnectStartedAt = 0;
  let pendingReconnect = false;
  let suppressAutoReconnect = false;
  let startupRecoveryAttempts = 0;
  let foregroundWatchdog = null;

  clearConnectOverlay = () => clearTimeout(connectOverlayTimer);
  setSuppressAutoReconnect = (value) => { suppressAutoReconnect = value; };
  resetStartupRecovery = () => { startupRecoveryAttempts = 0; };

  function clearAutoReconnect(resetAttempts = false) {
    clearTimeout(autoReconnectTimer);
    autoReconnectTimer = null;
    clearTimeout(disconnectTimer);
    disconnectTimer = null;
    pendingReconnect = false;
    if (resetAttempts) {
      autoReconnectAttempts = 0;
      autoReconnectStartedAt = 0;
    }
  }

  function scheduleAutoReconnect(fallbackMessage) {
    if (suppressAutoReconnect || !getDisplay()) return false;
    clearTimeout(autoReconnectTimer);
    autoReconnectTimer = null;
    clearTimeout(disconnectTimer);
    disconnectTimer = null;
    if (document.visibilityState !== 'visible') {
      pendingReconnect = true;
      return true;
    }
    const now = Date.now();
    if (!autoReconnectStartedAt) autoReconnectStartedAt = now;
    const delay = autoReconnectAttempts < AUTO_RECONNECT_DELAYS.length
      ? AUTO_RECONNECT_DELAYS[autoReconnectAttempts]
      : AUTO_RECONNECT_STEADY_DELAY_MS;
    if (autoReconnectAttempts > 0 && (now - autoReconnectStartedAt) + delay > AUTO_RECONNECT_MAX_MS) {
      clearAutoReconnect(true);
      showConnection(t('conn.lost'), true, {
        context: 'Web Viewer reconnect',
        error: fallbackMessage || 'Auto-reconnect exhausted',
      });
      return false;
    }
    autoReconnectAttempts++;
    const host = getHost();
    showConnection(host?.name ? t('conn.connectingTo', { name: host.name }) : t('conn.connecting'), false);
    autoReconnectTimer = setTimeout(() => {
      autoReconnectTimer = null;
      if (!suppressAutoReconnect && getDisplay()) connect();
    }, delay);
    return true;
  }

  function clearFirstFrameWatchdog(session, resetAttempts = false) {
    if (session?.firstFrameTimer) {
      clearTimeout(session.firstFrameTimer);
      session.firstFrameTimer = null;
    }
    if (resetAttempts) startupRecoveryAttempts = 0;
  }

  function retire(session, pageExit = false) {
    if (!session) return;
    clearFirstFrameWatchdog(session, false);
    session.sendInput?.cancelPending?.();
    if (session === current) {
      getInput().closeSoftKeyboard();
      getInput().releaseAll({ cancelPaste: true });
      audio.pause();
      audio.srcObject = null;
      audio.muted = true;
    }
    session.pc.close();
    if (session.id) {
      const path = '/api/sessions/' + encodeURIComponent(session.id);
      fetch(path, { method: 'DELETE', keepalive: pageExit }).catch(() => {});
    }
  }

  stopSession = () => {
    clearSlowConnect();
    clearAutoReconnect(true);
    clearFirstFrameWatchdog(current, true);
    ++version;
    clearTimeout(connectOverlayTimer);
    retire(current);
    current = null;
    resetRemoteCursor();
    video.srcObject = null;
    $('sound').disabled = true;
  };

  retireOnPageHide = () => {
    ++version;
    retire(current, true);
    current = null;
    resetRemoteCursor();
  };

  const tabId = Math.random().toString(36).slice(2);
  const tabChannel = typeof BroadcastChannel === 'function' ? new BroadcastChannel('lanremote.sessions') : null;
  claimTab = (displayId) => tabChannel?.postMessage({ type: 'claim', tabId, displayId });
  if (tabChannel) {
    tabChannel.onmessage = ({ data }) => {
      if (!data || data.type !== 'claim' || data.tabId === tabId) return;
      const display = getDisplay();
      if (!display || data.displayId !== display.id || !current) return;
      suppressAutoReconnect = true;
      clearAutoReconnect(true);
      ++version;
      retire(current);
      current = null;
      resetRemoteCursor();
      video.srcObject = null;
      $('sound').disabled = true;
      showConnection(t('conn.activeOtherTab'), true);
    };
  }

  connect = async () => {
    suppressAutoReconnect = false;
    clearAutoReconnect(false);
    const generation = ++version;
    const hadPicture = Boolean(video.srcObject && video.videoWidth > 0 && $('connection').hidden);
    clearTimeout(connectOverlayTimer);
    retire(current);
    current = null;
    lastRtcStats = null;
    resetRemoteCursor();
    if (!hadPicture) video.srcObject = null;
    $('sound').disabled = true;
    const host = getHost();
    const display = getDisplay();
    const prefs = getPrefs();
    if (!display || !prefs) return;
    claimTab(display.id);
    if (hadPicture) {
      connectOverlayTimer = setTimeout(() => {
        if (generation === version) showConnection(t('conn.connectingTo', { name: host.name }));
      }, 1500);
    } else {
      showConnection(t('conn.connectingTo', { name: host.name }));
    }
    try {
      if (!window.RTCPeerConnection) throw new Error(t('conn.noWebRTC'));
      const pc = new RTCPeerConnection({ iceServers: [] });
      const channel = pc.createDataChannel('input');
      const mouseChannel = pc.createDataChannel('mouse', { ordered: false, maxRetransmits: 0 });
      const session = {
        pc,
        sendInput: inputSender(channel, mouseChannel),
        sendRaw: (text) => {
          if (channel.readyState === 'open') channel.send(text);
        },
        audio: prefs.audio,
        id: null,
      };
      current = session;
      startSlowConnectDiag(session);
      const onDisplayConfigChanged = onDisplayChange(session);
      channel.onmessage = async ({ data }) => {
        if (session !== current) return;
        if (typeof data === 'string' && data.startsWith('{')) {
          try {
            const msg = JSON.parse(data);
            if (msg?.type === 'permissions-changed') {
              const status = await api('/api/status');
              if (current === session) applyPermissions(status.permissions);
              return;
            }
            if (msg?.type === 'host-disconnected') {
              suppressAutoReconnect = true;
              stopSession();
              showConnection('Disconnected by the host PC', true);
              return;
            }
            if (msg?.type === 'cursor-embedded' && current === session) {
              stage.classList.toggle('cursor-embedded', !!msg.embedded);
              return;
            }
            if (msg?.type === 'cursor-shape' && current === session && typeof msg.cursor === 'string') {
              const allowed = new Set([
                'default', 'text', 'pointer', 'ew-resize', 'ns-resize', 'nwse-resize',
                'nesw-resize', 'move', 'wait', 'progress', 'crosshair', 'not-allowed', 'grab', 'grabbing',
              ]);
              const nextCursor = allowed.has(msg.cursor) ? msg.cursor : 'default';
              stage.style.cursor = allowed.has(msg.cursor) ? msg.cursor : '';
              setTouchCursorShape(nextCursor);
              return;
            }
            await getTransfer().handleRemoteMessage(msg);
          } catch {
            // Ignore malformed control payload.
          }
          return;
        }
        if (data === 'display-configuration-changed') {
          await onDisplayConfigChanged();
          return;
        }
      };
      const stream = new MediaStream();
      let firstFrameReady = false;
      const isStreamReady = () => video.srcObject === stream && video.videoWidth > 0 && video.readyState >= 2;
      const markFirstFrameReady = () => {
        if (firstFrameReady) return;
        firstFrameReady = true;
        clearFirstFrameWatchdog(session, true);
        const acknowledge = () => session.sendRaw('video-ready');
        if (channel.readyState === 'open') acknowledge();
        else channel.addEventListener('open', acknowledge, { once: true });
      };
      session.onFirstFrame = () => {
        if (video.srcObject === stream && video.videoWidth > 0) markFirstFrameReady();
      };
      const scheduleFirstFrameWatchdog = () => {
        if (firstFrameReady || session.firstFrameTimer || current !== session ||
            document.visibilityState !== 'visible' || suppressAutoReconnect) return;
        session.firstFrameTimer = setTimeout(async () => {
          session.firstFrameTimer = null;
          if (current !== session || firstFrameReady || document.visibilityState !== 'visible' || suppressAutoReconnect) return;
          if (isStreamReady()) {
            markFirstFrameReady();
            ensureVideoPlaying();
            return;
          }
          const decoded = await readDecodedFrames(pc);
          if (current !== session || firstFrameReady || document.visibilityState !== 'visible' || suppressAutoReconnect) return;
          if (decoded === null || decoded === 0) session.sendRaw('request-keyframe');
          ensureVideoPlaying();
          const retryWaitMs = 2500 + startupRecoveryAttempts * 2000;
          session.firstFrameTimer = setTimeout(async () => {
            session.firstFrameTimer = null;
            if (current !== session || firstFrameReady || document.visibilityState !== 'visible' || suppressAutoReconnect) return;
            if (isStreamReady()) {
              markFirstFrameReady();
              ensureVideoPlaying();
              return;
            }
            const after = await readDecodedFrames(pc);
            if (current !== session || firstFrameReady || document.visibilityState !== 'visible' || suppressAutoReconnect) return;
            if (after === null || after === 0 || !isStreamReady()) {
              if (startupRecoveryAttempts < 2) {
                startupRecoveryAttempts++;
                clearAutoReconnect(false);
                connect();
              } else {
                stopSession();
                showConnection(t('conn.lost'), true, {
                  context: 'WebRTC video stream',
                  error: 'No video frames decoded after recovery retries',
                });
              }
            } else {
              ensureVideoPlaying();
            }
          }, retryWaitMs);
        }, 1500);
      };
      session.armFirstFrameWatchdog = scheduleFirstFrameWatchdog;
      video.onloadeddata = () => {
        if (current !== session || video.srcObject !== stream || !video.videoWidth) return;
        clearTimeout(connectOverlayTimer);
        video.onloadeddata = null;
        markFirstFrameReady();
      };
      // Keep sound on its own media element. Reattaching video on Android
      // resume or receiving the audio track later must not mute the session.
      const ensureVideoPlaying = () => {
        if (current !== session || video.srcObject !== stream) return;
        video.muted = true;
        video.play().catch(() => {});
      };
      let audioAttempt = 0;
      session.applyAudio = () => {
        if (current !== session) return;
        const attempt = ++audioAttempt;
        audio.muted = !getPrefs()?.audio;
        refreshSound();
        if (audio.muted || !audio.srcObject) return;
        audio.play().catch((error) => {
          if (current !== session || attempt !== audioAttempt || error.name === 'AbortError') return;
          audio.muted = true;
          refreshSound();
          getTransfer().showToast('Tap the speaker to play PC audio.', 3500);
        });
      };
      session.tryAutoUnmute = () => {
        if (current === session && getPrefs()?.audio && audio.srcObject && (audio.muted || audio.paused))
          session.applyAudio();
      };
      pc.ontrack = ({ track, receiver }) => {
        if (current !== session) return;
        if (track.kind === 'audio') {
          audio.srcObject = new MediaStream([track]);
          track.onunmute = session.tryAutoUnmute;
          session.applyAudio();
          return;
        }
        stream.addTrack(track);
        if (track.kind === 'video') {
          if (receiver) {
            if ('playoutDelayHint' in receiver) receiver.playoutDelayHint = 0;
            if ('jitterBufferTarget' in receiver) receiver.jitterBufferTarget = 0;
          }
          video.srcObject = stream;
          ensureVideoPlaying();
          track.onunmute = () => {
            if (current === session && video.paused) ensureVideoPlaying();
          };
        }
      };
      pc.oniceconnectionstatechange = () => {
        if (current !== session) return;
        lastIceState = pc.iceConnectionState || 'none';
        if (lastIceState === 'failed' || lastIceState === 'disconnected') snapshotRtcStats(pc);
      };
      pc.onconnectionstatechange = () => {
        if (current !== session) return;
        lastConnState = pc.connectionState || 'none';
        lastIceState = pc.iceConnectionState || lastIceState;
        if (pc.connectionState === 'connected') {
          clearAutoReconnect(true);
          if (!video.srcObject && stream.getVideoTracks().length > 0) video.srcObject = stream;
          ensureVideoPlaying();
          scheduleFirstFrameWatchdog();
          scheduleHide();
        } else if (pc.connectionState === 'disconnected') {
          snapshotRtcStats(pc);
          clearTimeout(disconnectTimer);
          disconnectTimer = setTimeout(() => {
            if (current !== session || pc.connectionState !== 'disconnected') return;
            scheduleAutoReconnect(t('conn.lost'));
          }, 1500);
        } else if (pc.connectionState === 'failed') {
          snapshotRtcStats(pc);
          if (!scheduleAutoReconnect(t('conn.lost'))) {
            video.pause();
            video.srcObject = null;
            showConnection(t('conn.lost'), true, {
              context: 'WebRTC session',
              error: `PeerConnection failed (ice=${pc.iceConnectionState || 'unknown'})`,
            });
          }
        }
      };
      const transceiver = pc.addTransceiver('video', { direction: 'recvonly' });
      const localCodecs = RTCRtpReceiver.getCapabilities?.('video')?.codecs || [];
      const streamGeometry = {
        pixelWidth: Math.max(2, Math.floor(Math.round(display.pixelWidth) / 2) * 2),
        pixelHeight: Math.max(2, Math.floor(Math.round(display.pixelHeight) / 2) * 2),
      };
      // Some Android decoders advertise HEVC but never deliver the first frame.
      // Retry with H.264 for this connection without changing the saved preference.
      const retryH264 = prefs.codec === 'auto' && startupRecoveryAttempts > 0 &&
        host.codecs?.some(c => codecName(c) === 'H264');
      const autoHEVC = prefs.codec === 'auto' && !retryH264 &&
        await supportsEfficientHEVC(host.codecs, localCodecs, streamGeometry, prefs.fps);
      const preferred = codecName(prefs.codec === 'auto' ? (autoHEVC ? 'H265' : 'H264') : prefs.codec);
      if (localCodecs.length && transceiver.setCodecPreferences) {
        const priority = (c) => {
          const name = codecName(c.mimeType);
          if (name !== preferred) return autoHEVC && name === 'H264' ? 2 : 3;
          // Advertise H.264 High profile packetization-mode 1.
          const fmtp = c.sdpFmtpLine || '';
          return preferred === 'H264' && fmtp.includes('profile-level-id=6400') &&
            fmtp.includes('packetization-mode=1') ? 0 : 1;
        };
        transceiver.setCodecPreferences([...localCodecs].sort((a, b) => priority(a) - priority(b)));
      }
      if (prefs.audio) pc.addTransceiver('audio', { direction: 'recvonly' });
      const offerMeta = await setViewerOffer(pc, streamGeometry, prefs.fps, retryH264 ? 'H264' : prefs.codec);
      // The browser connects to the private UDP candidate in the host answer.
      if (generation !== version) return;
      const request = {
        sdp: pc.localDescription.sdp,
        displayID: display.id,
        fps: prefs.fps,
        audio: prefs.audio,
        showCursor: false,
      };
      if (prefs.dataSaver) request.maxBitrateMbps = 3;
      if (prefs.codec !== 'auto') request.codec = prefs.codec;
      if (retryH264) request.codec = 'H264';
      if (autoHEVC) request.preferredCodec = 'H265';
      if (offerMeta?.hevcLevel) request.hevcLevel = offerMeta.hevcLevel;
      if (touchViewer) {
        request.maxWidth = 3840;
        request.maxHeight = 2160;
      } else {
        const dpr = window.devicePixelRatio || 1;
        const maxW = Math.floor(Math.round((screen?.width || 0) * dpr) / 2) * 2;
        const maxH = Math.floor(Math.round((screen?.height || 0) * dpr) / 2) * 2;
        if (Number.isFinite(maxW) && Number.isFinite(maxH) && maxW >= 320 && maxH >= 320) {
          request.maxWidth = maxW;
          request.maxHeight = maxH;
        }
      }
      const answer = await api('/api/offer', 'POST', request);
      session.id = answer.sessionID;
      if (generation !== version) {
        retire(session);
        return;
      }
      await pc.setRemoteDescription({ type: 'answer', sdp: answer.sdp });
      if (generation !== version) return;
      $('sound').disabled = false;
      ensureVideoPlaying();
    } catch (error) {
      if (generation !== version) return;
      retire(current);
      current = null;
      resetRemoteCursor();
      if (error.status === 401 || error.authRequired) {
        suppressAutoReconnect = true;
        clearAutoReconnect(true);
        showAuth();
      } else if (error.status && error.status >= 400 && error.status < 500) {
        suppressAutoReconnect = true;
        clearAutoReconnect(true);
        showConnection(t('conn.failed'), true, {
          context: 'WebRTC signaling',
          error: error.message || `HTTP ${error.status}`,
        });
      } else if (!scheduleAutoReconnect(error.message)) {
        showConnection(t('conn.failed'), true, {
          context: 'WebRTC signaling',
          error: error.message || String(error),
        });
      }
    }
  };

  const unlockAutoplayAudio = () => current?.tryAutoUnmute?.();
  for (const type of ['pointerdown', 'pointerup', 'touchend']) {
    stage.addEventListener(type, unlockAutoplayAudio, { capture: true, passive: true });
  }
  window.addEventListener('keydown', unlockAutoplayAudio, { capture: true, passive: true });

  video.onplaying = () => {
    current?.onFirstFrame?.();
    clearAutoReconnect(true);
    clearTimeout(connectOverlayTimer);
    clearSlowConnect();
    $('connection').hidden = true;
    refreshSound();
    if (!panel.open && !getInput().isSoftKeyboardOpen()) stage.focus({ preventScroll: true });
    onFirstFrame();
  };

  const recoverConnection = (event) => {
    if (document.visibilityState !== 'visible' || suppressAutoReconnect || !getDisplay()) return;
    const state = current?.pc?.connectionState;
    if (pendingReconnect || !current || state === 'disconnected' || state === 'failed' || state === 'closed') {
      clearAutoReconnect(true);
      connect();
      return;
    }
    if (state === 'connected') {
      current.armFirstFrameWatchdog?.();
    }
    if (state === 'connected' && video.srcObject) {
      const session = current;
      const playVideo = () => {
        if (current !== session) return;
        video.play().catch(() => {});
      };
      session.tryAutoUnmute?.();
      if (event?.type === 'visibilitychange') {
        session.sendRaw('request-keyframe');
        if (touchViewer) {
          const activeStream = video.srcObject;
          video.srcObject = null;
          requestAnimationFrame(() => {
            if (current !== session || document.visibilityState !== 'visible') return;
            if (!video.srcObject) video.srcObject = activeStream;
            playVideo();
          });
        } else if (video.paused) {
          playVideo();
        }
        clearTimeout(foregroundWatchdog);
        readDecodedFrames(session.pc).then((before) => {
          if (before === null || current !== session) return;
          foregroundWatchdog = setTimeout(async () => {
            if (current !== session || document.visibilityState !== 'visible' || suppressAutoReconnect) return;
            const after = await readDecodedFrames(session.pc);
            if (current !== session || document.visibilityState !== 'visible') return;
            if (after !== null && after <= before) {
              clearAutoReconnect(true);
              connect();
            }
          }, 1200);
        });
      } else if (video.paused) {
        playVideo();
      }
    }
  };
  document.addEventListener('visibilitychange', recoverConnection);
  window.addEventListener('online', recoverConnection);
}
