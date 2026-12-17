import { api } from './api.js';
import { displayModeControls, windowsDisplayModes } from './display-mode.js';
import { t } from './i18n.js';

const $ = (id) => document.getElementById(id);

export function formatNetworkPath(path) {
  if (!path) return '';
  if (path === 'direct') return 'Direct';
  if (path === 'mesh') return 'Cloudflare Mesh';
  return '';
}

function el(tag, text, css) {
  const n = document.createElement(tag);
  if (text) n.textContent = text;
  if (css) n.className = css;
  return n;
}

function segmentedField(parent, label, choices, selected, onChange) {
  const row = el('div', null, 'field');
  const group = el('div', null, 'segmented');
  group.setAttribute('role', 'group');
  group.setAttribute('aria-label', label);
  const buttons = [];
  for (const [value, title] of choices) {
    const button = el('button', title);
    button.type = 'button';
    button.setAttribute('aria-pressed', String(value === selected));
    button.onclick = () => {
      for (const item of buttons) item.setAttribute('aria-pressed', String(item === button));
      onChange(value);
    };
    buttons.push(button);
    group.append(button);
  }
  row.append(el('span', label), group);
  parent.append(row);
  return row;
}

function selectField(parent, label, choices, selected, onChange) {
  const row = el('label', null, 'field');
  const select = el('select');
  for (const [value, title] of choices) select.add(new Option(title, value));
  select.value = selected;
  select.onchange = () => onChange(select.value);
  row.append(el('span', label), select);
  parent.append(row);
  return row;
}

export function installPanels({
  panel,
  toolbar,
  stage,
  zoom,
  touchViewer,
  phoneViewer = false,
  input,
  getHost,
  setHost,
  getDisplay,
  setDisplay,
  getPrefs,
  getCurrent,
  save,
  streamMode,
  codecName,
  selectDisplay,
  beginSelection,
  getSelectionGeneration,
  isSelectionCurrent,
  connect,
  load,
  refreshBadges,
  refreshHud,
  scheduleHide,
  clearHideTimer,
  showToast,
}) {
  const content = $('panelContent');
  let activeTrigger = null;
  let statTimer = null;
  let streamUpdates = Promise.resolve();
  let disposeModes = () => {};
  let creatingVirtualDisplay = false;

  function closePanel() {
    if (!panel.open) return;
    disposeModes();
    panel.close();
  }

  function openPanel(title, trigger) {
    if (!getPrefs() || !getDisplay()) return false;
    if (panel.open && activeTrigger === trigger) {
      closePanel();
      return false;
    }
    if (activeTrigger) activeTrigger.setAttribute('aria-expanded', 'false');
    clearInterval(statTimer);
    input.releaseAll();
    disposeModes();
    content.replaceChildren();
    panel.setAttribute('aria-label', title);
    activeTrigger = trigger || null;
    if (activeTrigger) activeTrigger.setAttribute('aria-expanded', 'true');
    if (!panel.open) panel.show();
    clearHideTimer();
    return true;
  }

  panel.addEventListener('close', () => {
    disposeModes();
    clearInterval(statTimer);
    if (activeTrigger) {
      activeTrigger.setAttribute('aria-expanded', 'false');
      activeTrigger = null;
    }
    stage.focus({ preventScroll: true });
    scheduleHide();
  });
  document.addEventListener('pointerdown', (e) => {
    if (!panel.open) return;
    if (panel.contains(e.target) || toolbar.contains(e.target)) return;
    closePanel();
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && panel.open) {
      e.preventDefault();
      closePanel();
    }
  });

  $('displayButton').onclick = async () => {
    if (!openPanel(t('toolbar.display'), $('displayButton'))) return;
    const listBox = el('div', null, 'displaySection');
    content.append(listBox);

    const hostSnapshot = getHost();
    const clearDisplayError = () => listBox.querySelectorAll('.displayError').forEach((n) => n.remove());
    const showDisplayError = (msg) => {
      clearDisplayError();
      listBox.append(el('p', msg, 'sub displayError'));
    };

    const renderDisplayList = (hostData) => {
      const nodes = [el('div', t('panel.displays'), 'sectionLabel first')];
      const activeDisplay = getDisplay();
      for (const d of hostData.displays || []) {
        const isCurrent = d.id === activeDisplay?.id;
        const row = el('div', null, 'displayRow' + (isCurrent ? ' active' : ''));
        const main = el('button', null, 'displayRowMain');
        main.type = 'button';
        main.disabled = isCurrent;
        main.setAttribute('aria-pressed', isCurrent ? 'true' : 'false');
        const check = el('span', isCurrent ? '✓' : '', 'rowCheck');
        check.setAttribute('aria-hidden', 'true');
        const info = el('span', null, 'rowInfo');
        const scaleText = Number((d.pixelWidth / d.width).toFixed(2)) + '×';
        info.append(
          el('span', d.name, 'rowTitle'),
          el('span', `${d.width} × ${d.height} · ${scaleText}`, 'rowMeta'),
        );
        main.append(check, info);
        main.onclick = () => {
          if (d.id === getDisplay()?.id) return;
          closePanel();
          selectDisplay(d, true);
        };

        const actions = el('div', null, 'displayRowActions');
        const link = el('a', '↗', 'rowIconBtn');
        link.href = '/display/' + encodeURIComponent(d.id);
        link.target = '_blank';
        link.rel = 'noopener';
        link.title = t('panel.openNewTab');
        link.setAttribute('aria-label', t('panel.openNamedNewTab', { name: d.name }));
        actions.append(link);

        if (d.isVirtual) {
          const remove = el('button', '×', 'rowIconBtn danger');
          remove.type = 'button';
          remove.title = t('panel.removeVirtual');
          remove.setAttribute('aria-label', t('panel.removeVirtual'));
          remove.onclick = async () => {
            clearDisplayError();
            remove.disabled = true;
            const removalGeneration = getSelectionGeneration();
            try {
              await api('/api/displays/' + encodeURIComponent(d.id), 'DELETE');
              if (!isSelectionCurrent(removalGeneration)) return;
              closePanel();
              if (getDisplay()?.id === d.id) {
                const refreshed = await api('/api/status');
                if (!isSelectionCurrent(removalGeneration)) return;
                setHost(refreshed);
                const fallback = refreshed.displays.find((item) => item.primary) || refreshed.displays[0];
                if (fallback) await selectDisplay(fallback, true);
                else {
                  history.replaceState(null, '', '/');
                  await load();
                }
              }
            } catch (error) {
              remove.disabled = false;
              showDisplayError(error.message);
            }
          };
          actions.append(remove);
        }
        row.append(main, actions);
        nodes.push(row);
      }

      if (hostData.virtualDisplays !== false && !(hostData.displays || []).some((d) => d.isVirtual)) {
        const add = el('button', t('panel.addVirtualRow'), 'addVirtualRow');
        add.type = 'button';
        add.title = t('panel.addVirtualTitle');
        add.disabled = creatingVirtualDisplay;
        add.onclick = async () => {
          if (creatingVirtualDisplay) return;
          clearDisplayError();
          creatingVirtualDisplay = true;
          add.disabled = true;
          const creationGeneration = beginSelection();
          closePanel();
          const driverHintTimer =
            hostData.platform === 'windows' && showToast
              ? setTimeout(() => {
                  if (isSelectionCurrent(creationGeneration)) showToast(t('panel.addingVirtualDriver'), 8000);
                }, 1000)
              : null;
          try {
            const created = await api('/api/displays', 'POST', {
              width: screen.width,
              height: screen.height,
              hiDPI: window.devicePixelRatio >= 1.5,
            });
            if (!isSelectionCurrent(creationGeneration)) return;
            await selectDisplay(created, true, creationGeneration);
          } catch (error) {
            if (!isSelectionCurrent(creationGeneration)) return;
            if (showToast) showToast(error.message, 5000);
            else showDisplayError(error.message);
          } finally {
            creatingVirtualDisplay = false;
            if (driverHintTimer) clearTimeout(driverHintTimer);
            const activeAdd = content.querySelector('.addVirtualRow');
            if (activeAdd) activeAdd.disabled = false;
          }
        };
        nodes.push(add);
      }
      listBox.replaceChildren(...nodes);
    };

    // Render cached displays immediately on open.
    renderDisplayList(hostSnapshot);

    const showModes = !phoneViewer && hostSnapshot.displayModes !== false;
    let modeHost = null;
    const renderModeControls = (hostData) => {
      if (!modeHost || !showModes) return;
      disposeModes();
      modeHost.replaceChildren();
      const generation = getSelectionGeneration();
      const modeChanged = (updated, applied) => {
        if (!isSelectionCurrent(generation) || getDisplay()?.id !== updated.id) return;
        setDisplay(updated);
        refreshBadges();
        if (!touchViewer && getPrefs()) zoom.setViewMode(getPrefs().view);
        const activeMeta = listBox.querySelector('.displayRow.active .rowMeta');
        if (activeMeta) {
          const scaleText = Number((updated.pixelWidth / updated.width).toFixed(2)) + '×';
          activeMeta.textContent = `${updated.width} × ${updated.height} · ${scaleText}`;
        }
        if (applied && (getHost().platform === 'windows' || !getCurrent()?.id)) return connect();
      };
      if (hostData.platform === 'windows') {
        disposeModes = windowsDisplayModes(modeHost, getDisplay(), modeChanged, () => getCurrent()?.id);
      } else {
        disposeModes = displayModeControls(modeHost, getDisplay().id, modeChanged, hostData);
      }
    };
    if (!touchViewer || showModes) {
      content.append(el('div', null, 'panelDivider'));

      const controlsBox = el('div', null, 'controlsSection');
      content.append(controlsBox);
      if (!touchViewer) {
        segmentedField(
          controlsBox,
          t('panel.scale'),
          [
            ['fit', t('panel.fit')],
            ['actual', t('panel.actual')],
          ],
          zoom.viewMode,
          (mode) => {
            const prefs = getPrefs();
            if (!prefs) return;
            prefs.view = mode;
            save();
            zoom.setViewMode(mode);
          },
        );
      }
      if (showModes) {
        modeHost = el('div', null, 'modeHost');
        controlsBox.append(modeHost);
        renderModeControls(hostSnapshot);
      }
    }
    const generation = getSelectionGeneration();
    const listSignature = (h) =>
      JSON.stringify([
        h.virtualDisplays !== false,
        (h.displays || []).map((d) => [d.id, d.name, d.width, d.height, d.pixelWidth, d.pixelHeight, Boolean(d.isVirtual), Boolean(d.canRestore)]),
      ]);
    const initialSignature = listSignature(hostSnapshot);

    let latestHost;
    try {
      latestHost = await api('/api/status');
      if (!isSelectionCurrent(generation)) return;
      setHost(latestHost);
    } catch (error) {
      if (listBox.isConnected) listBox.append(el('p', error.message, 'sub'));
      return;
    }
    if (!listBox.isConnected) return;
    const prevDisplay = getDisplay();
    if (!prevDisplay) return;
    const latestDisplay = (latestHost.displays || []).find((d) => d.id === prevDisplay.id);
    const displayChanged =
      latestDisplay &&
      (latestDisplay.width !== prevDisplay.width ||
        latestDisplay.height !== prevDisplay.height ||
        latestDisplay.pixelWidth !== prevDisplay.pixelWidth ||
        latestDisplay.pixelHeight !== prevDisplay.pixelHeight ||
        Boolean(latestDisplay.canRestore) !== Boolean(prevDisplay.canRestore) ||
        Boolean(latestDisplay.isVirtual) !== Boolean(prevDisplay.isVirtual));
    if (displayChanged) {
      setDisplay(latestDisplay);
      refreshBadges();
      if (!touchViewer) zoom.setViewMode(getPrefs().view);
    }
    if (listSignature(latestHost) !== initialSignature) {
      renderDisplayList(latestHost);
    }
    if (displayChanged && !modeHost?.querySelector('fieldset:disabled')) {
      renderModeControls(latestHost);
    }
  };

  function preference(key, value) {
    const prefs = getPrefs();
    if (prefs[key] === value) return;
    prefs[key] = value;
    save();
    refreshBadges();
    connect();
  }

  $('qualityButton').onclick = () => {
    if (!openPanel(t('toolbar.stream'), $('qualityButton'))) return;
    const prefs = getPrefs();
    function updateLiveStream(payload) {
      const session = getCurrent();
      streamUpdates = streamUpdates.then(async () => {
        if (getCurrent() !== session) return;
        await applyLiveStream(payload);
      });
    }
    async function applyLiveStream(payload) {
      const current = getCurrent();
      if (current?.id) {
        try {
          await api('/api/sessions/' + encodeURIComponent(current.id) + '/stream', 'POST', payload);
          return;
        } catch {
          // Fall back to reconnect if the session closed mid-update.
        }
      }
      if (current !== getCurrent()) return;
      connect();
    }
    segmentedField(
      content,
      t('panel.streamMode'),
      [
        ['auto', t('panel.auto')],
        ['saver', t('panel.dataSaver')],
      ],
      prefs.dataSaver ? 'saver' : 'auto',
      (value) => {
        const currentPrefs = getPrefs();
        if (!currentPrefs) return;
        currentPrefs.dataSaver = value === 'saver';
        const mode = streamMode(currentPrefs);
        currentPrefs.fps = mode.fps;
        save();
        refreshBadges();
        updateLiveStream({
          fps: mode.fps,
          updateBitrate: true,
          maxBitrateMbps: mode.maxBitrateMbps,
        });
      },
    );
    content.append(el('p', t('panel.streamModeDesc'), 'sub'));
    if (touchViewer) {
      segmentedField(content, 'Vertical swipe', [['scroll', 'Scroll'], ['pointer', 'Pointer']],
        prefs.swipeScroll ? 'scroll' : 'pointer', value => {
          prefs.swipeScroll = value === 'scroll';
          save();
        });
      segmentedField(content, 'Scroll speed', [[1, 'Slow'], [3, 'Normal'], [5, 'Fast']],
        prefs.scrollSpeed, value => {
          prefs.scrollSpeed = value;
          save();
        });
      content.append(el('p', 'Swipe up or down to scroll. Hold before dragging. Two fingers always scroll or pinch to zoom.', 'sub'));
    }
    segmentedField(
      content,
      t('panel.statsHud'),
      [
        ['off', t('panel.off')],
        ['on', t('panel.on')],
      ],
      prefs.hud ? 'on' : 'off',
      (v) => {
        const currentPrefs = getPrefs();
        if (!currentPrefs) return;
        currentPrefs.hud = v === 'on';
        save();
        refreshHud();
      },
    );
    const details = el('details');
    const summary = el('summary', t('panel.advanced'));
    details.append(summary);
    const browserCodecs = window.RTCRtpReceiver?.getCapabilities?.('video')?.codecs;
    const supported = (getHost().codecs || []).filter(
      (c) => !browserCodecs || browserCodecs.some((b) => codecName(b.mimeType) === codecName(c)),
    );
    const codecRow = selectField(
      details,
      t('panel.codec'),
      [['auto', t('panel.automatic')], ...supported.map((c) => [c, c])],
      prefs.codec,
      (v) => preference('codec', v),
    );
    const codecSelect = codecRow.querySelector('select');
    const readings = el('dl', null, 'readings');
    function reading(label) {
      const value = el('dd', 'Waiting for media…');
      readings.append(el('dt', label), value);
      return value;
    }
    const sender = reading('Host Encoder');
    const receiver = reading('Browser Decoder');
    const network = reading('Connection');
    details.append(readings);
    content.append(details);
    let previousSession, previousSender, previousReceiver, sampling;
    let lastNetworkPath = '';
    let lastRttText = '';
    let lastMbpsText = '';
    const renderNetwork = () => {
      network.textContent = join(formatNetworkPath(lastNetworkPath), lastRttText, lastMbpsText) || 'Waiting for network…';
    };
    const join = (...values) => values.filter(Boolean).join(' · ');
    const isVisible = (session) =>
      document.visibilityState === 'visible' &&
      session === getCurrent() &&
      panel.open &&
      details.open &&
      details.isConnected;

    function mediaReadout(record, implementation, efficient, timeKey, frameKey, previous) {
      const count = record[frameKey] - (previous?.[frameKey] ?? 0);
      const seconds = record[timeKey] - (previous?.[timeKey] ?? 0);
      return join(
        record[implementation],
        record[efficient] === true && 'HW',
        record.frameWidth && record.frameHeight && record.frameWidth + ' × ' + record.frameHeight,
        Number.isFinite(record.framesPerSecond) && Math.round(record.framesPerSecond) + ' fps',
        count > 0 && seconds >= 0 && `${((seconds * 1000) / count).toFixed(1)} ms/f`,
      );
    }
    async function readSender(session) {
      const record = await api('/api/sessions/' + encodeURIComponent(session.id) + '/stats');
      if (!isVisible(session)) return;
      sender.textContent =
        mediaReadout(
          record,
          'encoderImplementation',
          'powerEfficientEncoder',
          'totalEncodeTime',
          'framesEncoded',
          previousSender,
        ) || 'Waiting for encoder…';
      lastNetworkPath = record.networkPath || '';
      renderNetwork();
      previousSender = record;
    }
    async function readReceiver(session) {
      const report = await session.pc.getStats();
      if (session !== getCurrent() || !panel.open || !details.isConnected) return;
      const inbound = [...report.values()].find(
        (r) => r.type === 'inbound-rtp' && r.kind === 'video',
      );
      if (!inbound) return;
      const codec = report.get(inbound.codecId)?.mimeType?.split('/')[1];
      if (codec && getPrefs()?.codec === 'auto')
        codecSelect.options[0].text = t('panel.automaticCodec', { codec });
      if (!details.open) return;
      const pair = report.get(report.get(inbound.transportId)?.selectedCandidatePairId);
      const dt = previousReceiver ? (inbound.timestamp - previousReceiver.timestamp) / 1000 : 0;
      const bits = (inbound.bytesReceived - previousReceiver?.bytesReceived) * 8;
      receiver.textContent = join(
        codec,
        mediaReadout(
          inbound,
          'decoderImplementation',
          'powerEfficientDecoder',
          'totalDecodeTime',
          'framesDecoded',
          previousReceiver,
        ),
        Number.isFinite(inbound.framesDropped) && `dropped ${inbound.framesDropped}`,
      );
      lastRttText = Number.isFinite(pair?.currentRoundTripTime)
        ? `${Math.round(pair.currentRoundTripTime * 1000)} ms RTT`
        : '';
      lastMbpsText = dt > 0 && bits >= 0 ? (bits / 1e6 / dt).toFixed(1) + ' Mbps' : '';
      renderNetwork();
      previousReceiver = inbound;
    }
    async function sample() {
      const session = getCurrent();
      if (sampling || !session?.id || !isVisible(session)) return;
      if (session !== previousSession) {
        previousSession = session;
        previousReceiver = previousSender = null;
        lastNetworkPath = lastRttText = lastMbpsText = '';
      }
      sampling = true;
      const results = await Promise.allSettled([readSender(session), readReceiver(session)]);
      if (isVisible(session)) {
        for (const [i, result] of results.entries()) {
          if (result.status === 'rejected')
            [sender, receiver][i].textContent = result.reason?.message || String(result.reason);
        }
      }
      sampling = false;
    }
    details.ontoggle = () => {
      clearInterval(statTimer);
      if (!details.open) return;
      sample();
      statTimer = setInterval(sample, 1000);
    };
    const current = getCurrent();
    if (current) readReceiver(current).catch((error) => (receiver.textContent = error.message));
  };

  return { closePanel };
}
