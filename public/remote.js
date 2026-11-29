'use strict';

// Neon Bounce — mobile remote client.
// Joins a room by code, then streams paddle position to the server.
// Controls: drag on the track, or tilt the phone (deviceorientation).

(() => {
  const $ = (id) => document.getElementById(id);
  const connectScreen = $('connect-screen');
  const playScreen = $('play-screen');
  const codeInput = $('code-input');
  const joinBtn = $('join-btn');
  const connError = $('conn-error');
  const track = $('track');
  const paddleInd = $('paddle-ind');
  const startBtn = $('start-btn');
  const tiltBtn = $('tilt-btn');
  const leftBtn = $('left-btn');
  const rightBtn = $('right-btn');
  const modeRow = $('mode-row');
  const mode1Btn = $('mode1-btn');
  const mode2Btn = $('mode2-btn');
  const rRoom = $('r-room');
  const rLvl = $('r-lvl');
  const rScore = $('r-score');
  const rLives = $('r-lives');
  const comboLine = $('combo-line');
  const remoteStatus = $('remote-status');

  let ws = null;
  let room = null;
  let you = 0; // 2-player slot: 1 = left, 2 = right, 0 = spectator
  let mode = 1;
  let st = { st: 'lobby', sc: 0, cb: 0, lv: 3, mode: 1 };
  let myX = 0.5;
  let lastSent = 0;
  let tracking = false;
  let tiltOn = false;

  function clamp(v, a, b) { return v < a ? a : v > b ? b : v; }

  function send(obj) {
    if (ws && ws.readyState === 1) ws.send(JSON.stringify(obj));
  }

  function sendInput(x, force) {
    const now = performance.now();
    if (!force && now - lastSent < 30) return;
    lastSent = now;
    myX = clamp(x, 0, 1);
    const pct = (myX * 100).toFixed(2) + '%';
    if (mode === 2) {
      paddleInd.style.left = '50%';
      paddleInd.style.top = pct;
    } else {
      paddleInd.style.top = '50%';
      paddleInd.style.left = pct;
    }
    send({ t: 'i', x: myX });
  }

  function connect(code) {
    const proto = location.protocol === 'https:' ? 'wss' : 'ws';
    ws = new WebSocket(`${proto}://${location.host}/ws`);
    ws.onopen = () => send({ t: 'hello', role: 'remote', room: code });
    ws.onmessage = (ev) => {
      let m;
      try { m = JSON.parse(ev.data); } catch { return; }
      onMsg(m);
    };
    ws.onclose = () => {
      if (!room) {
        connError.textContent = 'Could not reach the server. Check the address and that the phone and the server are on the same Wi-Fi.';
      } else {
        remoteStatus.textContent = 'Disconnected — reconnecting…';
        setTimeout(() => { if (room) connect(room); }, 1200);
      }
    };
    ws.onerror = () => { try { ws.close(); } catch { /* ignore */ } };
  }

  function updateModeUI() {
    const twoP = mode === 2;
    leftBtn.textContent = twoP ? '▲ UP' : '◀ LEFT';
    rightBtn.textContent = twoP ? '▼ DOWN' : 'RIGHT ▶';
    track.classList.toggle('vertical', twoP);
    modeRow.hidden = !(st.st === 'lobby' || st.st === 'over');
    mode1Btn.style.opacity = mode === 1 ? '1' : '0.45';
    mode2Btn.style.opacity = mode === 2 ? '1' : '0.45';
    if (window.Android && typeof Android.setControlAxis === 'function') {
      try { Android.setControlAxis(twoP ? 'vertical' : 'horizontal'); } catch (e) { }
    }
    if (you === 1) remoteStatus.dataset.you = 'You are PLAYER 1 (LEFT side) — move up/down.';
    else if (you === 2) remoteStatus.dataset.you = 'You are PLAYER 2 (RIGHT side) — move up/down.';
    else if (twoP) remoteStatus.dataset.you = 'Spectating (2 players already joined).';
  }

  mode1Btn.addEventListener('click', () => send({ t: 'm', m: 1 }));
  mode2Btn.addEventListener('click', () => send({ t: 'm', m: 2 }));

  function onMsg(m) {
    if (m.t === 'welcome') {
      room = m.room;
      you = m.you || 0;
      if (typeof m.mode === 'number') mode = m.mode;
      rRoom.textContent = room;
      connError.textContent = '';
      connectScreen.hidden = true;
      playScreen.hidden = false;
      history.replaceState(null, '', '/remote?room=' + room);
      updateModeUI();
      sendInput(myX, true);
    } else if (m.t === 'err') {
      const msg = m.msg || 'Connection error';
      if (room) remoteStatus.textContent = msg;
      else connError.textContent = msg;
    } else if (m.t === 's') {
      st = m;
      if (typeof m.mode === 'number' && m.mode !== mode) { mode = m.mode; updateModeUI(); }
      rScore.textContent = String(m.sc);
      rLvl.textContent = 'L' + (m.lvl || 1);
      rLives.textContent = '♥'.repeat(Math.max(m.lv, 0)) || '—';
      comboLine.textContent = m.cb > 1 ? `COMBO x${m.cb}` : '';
      const youLine = remoteStatus.dataset.you || '';
      if (m.st === 'lobby') remoteStatus.textContent = (youLine ? youLine + ' ' : '') + 'Pick 1 or 2 players, then START.';
      else if (m.st === 'serve') remoteStatus.textContent = 'Get ready…';
      else if (m.st === 'play') remoteStatus.textContent = (youLine ? youLine + ' ' : '') + (mode === 2 ? 'Play! Move your side plate up/down.' : 'Play! Keep the plate under the ball.');
      else if (m.st === 'over') remoteStatus.textContent = `Game over — ${mode === 2 ? `P${m.win || 1} wins · P1 ${m.sc} — P2 ${m.sc2}` : `score ${m.sc}`}. Press START again.`;
      startBtn.textContent = (m.st === 'play' || m.st === 'serve') ? 'RESTART' : 'START';
    } else if (m.t === 'e') {
      if (m.k === 'paddle' && navigator.vibrate) navigator.vibrate(15);
      if (m.k === 'life' && navigator.vibrate) navigator.vibrate([90, 40, 90]);
      if (m.k === 'over' && navigator.vibrate) navigator.vibrate([120, 60, 120, 60, 200]);
    }
  }

  function join() {
    const code = codeInput.value.trim().toUpperCase();
    if (code.length !== 4) {
      connError.textContent = 'Enter the 4-letter code from the TV.';
      return;
    }
    connError.textContent = 'Connecting…';
    connect(code);
  }

  joinBtn.addEventListener('click', join);
  codeInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') join();
  });
  codeInput.addEventListener('input', () => {
    codeInput.value = codeInput.value.toUpperCase().replace(/[^A-Z0-9]/g, '');
  });

  const prefill = new URLSearchParams(location.search).get('room');
  if (prefill) {
    codeInput.value = prefill.toUpperCase().slice(0, 4);
    join();
  } else {
    codeInput.focus();
  }

  // ----- hold left/right buttons (and arrow keys) to move the plate -----
  let leftHeld = false;
  let rightHeld = false;
  const HOLD_SPEED = 1.8; // full left<->right sweep in ~0.55 s while held
  setInterval(() => {
    const dir = (rightHeld ? 1 : 0) - (leftHeld ? 1 : 0);
    if (dir !== 0) sendInput(myX + dir * HOLD_SPEED / 60, false);
  }, 16);
  function bindHold(btn, set) {
    btn.addEventListener('pointerdown', (e) => { e.preventDefault(); set(true); });
    btn.addEventListener('pointerup', () => set(false));
    btn.addEventListener('pointercancel', () => set(false));
    btn.addEventListener('pointerleave', () => set(false));
    btn.addEventListener('contextmenu', (e) => e.preventDefault());
  }
  bindHold(leftBtn, (v) => { leftHeld = v; });
  bindHold(rightBtn, (v) => { rightHeld = v; });
  window.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowLeft') leftHeld = true;
    else if (e.key === 'ArrowRight') rightHeld = true;
  });
  window.addEventListener('keyup', (e) => {
    if (e.key === 'ArrowLeft') leftHeld = false;
    else if (e.key === 'ArrowRight') rightHeld = false;
  });

  // ----- drag control -----
  function moveFromEvent(e) {
    const r = track.getBoundingClientRect();
    const v = mode === 2 ? (e.clientY - r.top) / r.height : (e.clientX - r.left) / r.width;
    sendInput(v);
  }
  track.addEventListener('pointerdown', (e) => {
    tracking = true;
    track.setPointerCapture(e.pointerId);
    moveFromEvent(e);
    e.preventDefault();
  });
  track.addEventListener('pointermove', (e) => {
    if (tracking) moveFromEvent(e);
  });
  track.addEventListener('pointerup', () => { tracking = false; });
  track.addEventListener('pointercancel', () => { tracking = false; });

  // ----- tilt control -----
  async function enableTilt() {
    try {
      if (typeof DeviceOrientationEvent !== 'undefined' &&
          typeof DeviceOrientationEvent.requestPermission === 'function') {
        const res = await DeviceOrientationEvent.requestPermission();
        if (res !== 'granted') {
          tiltBtn.textContent = 'Tilt permission denied';
          return;
        }
      }
      window.addEventListener('deviceorientation', (e) => {
        if (!tiltOn) return;
        const a = mode === 2 ? e.beta : e.gamma; // 2P: up/down tilt; 1P: left/right tilt
        if (a == null) return;
        sendInput(0.5 + clamp(a, -25, 25) / 50);
      });
      tiltOn = true;
      tiltBtn.textContent = 'Tilt control: ON';
    } catch {
      tiltBtn.textContent = 'Tilt not available';
    }
  }
  tiltBtn.addEventListener('click', () => {
    if (tiltOn) {
      tiltOn = false;
      tiltBtn.textContent = 'Enable tilt control';
    } else {
      enableTilt();
    }
  });

  // ----- native (APK) tilt injection -----
  // The Android wrapper feeds accelerometer-derived gamma (degrees) here via
  // window.__nbTilt(gamma). Needed because deviceorientation is blocked on
  // insecure http origins in Android WebView; the native sensor has no such limit.
  window.__nbTilt = function (gammaDeg) {
    if (!tiltOn || typeof gammaDeg !== 'number' || !isFinite(gammaDeg)) return;
    sendInput(0.5 + clamp(gammaDeg, -25, 25) / 50);
  };
  if (window.Android && typeof Android.tiltSupported === 'function') {
    try {
      if (Android.tiltSupported()) {
        tiltOn = true;
        tiltBtn.textContent = 'Tilt control: ON';
      }
    } catch (e) { /* not running inside the APK */ }
  }

  // ----- start / restart -----
  startBtn.addEventListener('click', () => {
    send({ t: 'a', a: st.st === 'lobby' || st.st === 'over' ? 'start' : 'restart' });
  });

  document.addEventListener('gesturestart', (e) => e.preventDefault());
})();
