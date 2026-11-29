'use strict';

// Neon Bounce — Fire TV display client.
// Connects to the server as the "display" of a room, renders the game state
// on a fullscreen canvas with neon effects, and also accepts Fire TV remote
// (arrow keys / space) input as a fallback controller.

(() => {
  const W = 1920;
  const H = 1080;
  const PADDLE_W = 280;
  const PADDLE_H = 28;
  const PADDLE_Y = H - 100;
  const BALL_R = 22;

  const canvas = document.getElementById('game');
  const ctx = canvas.getContext('2d');
  const statusEl = document.getElementById('status');
  const newRoomBtn = document.getElementById('newroom');

  function randomCode() {
    const A = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
    return Array.from({ length: 4 }, () => A[Math.floor(Math.random() * A.length)]).join('');
  }
  newRoomBtn.addEventListener('click', () => {
    location.search = '?room=' + randomCode();
  });

  let vw = 0;
  let vh = 0;
  let view = { s: 1, ox: 0, oy: 0 };

  function resize() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    vw = canvas.width = Math.round(window.innerWidth * dpr);
    vh = canvas.height = Math.round(window.innerHeight * dpr);
    canvas.style.width = window.innerWidth + 'px';
    canvas.style.height = window.innerHeight + 'px';
    const s = Math.min(vw / W, vh / H);
    view = { s, ox: (vw - W * s) / 2, oy: (vh - H * s) / 2 };
  }
  window.addEventListener('resize', resize);
  resize();

  function clamp(v, a, b) { return v < a ? a : v > b ? b : v; }
  function pw() { return st.pw || PADDLE_W; }
  function px(roomP) { const w = pw(); return w / 2 + roomP * (W - w); }

  // ----- state -----
  let st = { st: 'lobby', sc: 0, cb: 0, lv: 3, lvl: 1, pw: PADDLE_W, mode: 1, b: null, bv: null, p: 0.5, p1: 0.5, p2: 0.5, sc2: 0, lv2: 3, win: 0, cd: 0, best: 0 };
  let cur = { bx: W / 2, by: H * 0.4, p: 0.5, p1: 0.5, p2: 0.5 };
  let trail = [];
  const particles = [];
  const popups = [];
  const stars = Array.from({ length: 150 }, () => ({
    x: Math.random() * W,
    y: Math.random() * H,
    r: 0.6 + Math.random() * 2,
    ph: Math.random() * Math.PI * 2,
    sp: 0.6 + Math.random() * 1.8,
  }));
  let shake = 0;
  let flash = 0;
  let squash = 0;
  let demo = { x: W / 2, y: H / 2, vx: 420, vy: -340 };
  let roomCode = new URLSearchParams(location.search).get('room') || '';

  // ----- audio -----
  let AC = null;
  function audio() {
    if (!AC) {
      try { AC = new (window.AudioContext || window.webkitAudioContext)(); } catch { AC = null; }
    }
    if (AC && AC.state === 'suspended') AC.resume();
    return AC;
  }
  function beep(freq, dur, type, vol, slide) {
    const ac = audio();
    if (!ac) return;
    const t = ac.currentTime;
    const o = ac.createOscillator();
    const g = ac.createGain();
    o.type = type || 'square';
    o.frequency.setValueAtTime(freq, t);
    if (slide) o.frequency.exponentialRampToValueAtTime(Math.max(40, freq + slide), t + dur);
    g.gain.setValueAtTime(vol || 0.12, t);
    g.gain.exponentialRampToValueAtTime(0.001, t + dur);
    o.connect(g).connect(ac.destination);
    o.start(t);
    o.stop(t + dur + 0.05);
  }
  window.addEventListener('pointerdown', audio);
  window.addEventListener('keydown', audio);

  // ----- websocket -----
  let ws = null;
  function setStatus(text) {
    if (!text) { statusEl.hidden = true; statusEl.style.display = 'none'; return; }
    statusEl.textContent = text;
    statusEl.hidden = false;
    statusEl.style.display = 'flex';
  }
  function connect() {
    const proto = location.protocol === 'https:' ? 'wss' : 'ws';
    ws = new WebSocket(`${proto}://${location.host}/ws`);
    ws.onopen = () => {
      ws.send(JSON.stringify({ t: 'hello', role: 'display', room: roomCode }));
    };
    ws.onmessage = (ev) => {
      let m;
      try { m = JSON.parse(ev.data); } catch { return; }
      onMsg(m);
    };
    ws.onclose = () => {
      setStatus('Reconnecting…');
      setTimeout(connect, 1000);
    };
    ws.onerror = () => { try { ws.close(); } catch { /* ignore */ } };
  }

  function send(obj) {
    if (ws && ws.readyState === 1) ws.send(JSON.stringify(obj));
  }

  function onMsg(m) {
    if (m.t === 'welcome') {
      roomCode = m.room;
      history.replaceState(null, '', '?room=' + roomCode);
      setStatus('');
      audio();
    } else if (m.t === 's') {
      st = m;
      localTarget = m.p;
    } else if (m.t === 'e') {
      onEvent(m);
    }
  }

  function burst(x, y, n, color) {
    for (let i = 0; i < n; i++) {
      const a = Math.random() * Math.PI * 2;
      const sp = 120 + Math.random() * 460;
      particles.push({
        x, y,
        vx: Math.cos(a) * sp,
        vy: Math.sin(a) * sp,
        life: 0.45 + Math.random() * 0.5,
        age: 0,
        r: 2 + Math.random() * 4,
        color,
      });
    }
  }

  function popup(x, y, text, color) {
    popups.push({ x, y, text, color, age: 0, life: 1.1 });
  }

  function onEvent(m) {
    const x = typeof m.x === 'number' ? m.x : cur.bx;
    const y = typeof m.y === 'number' ? m.y : cur.by;
    if (m.k === 'paddle') {
      const hue = 190 + Math.min(m.cb || 1, 20) * 9;
      burst(x, y, 30, `hsl(${hue} 100% 65%)`);
      shake = Math.min(shake + 2, 6);
      squash = 1;
      popup(x, PADDLE_Y - 70, `+${m.pts}`, `hsl(${hue} 100% 70%)`);
      beep(280 + Math.min(m.cb || 1, 24) * 28, 0.12, 'square', 0.22, 140);
      if (navigator.vibrate) { /* TV: no-op */ }
    } else if (m.k === 'wall' || m.k === 'top') {
      burst(x, y, 12, '#67e8f9');
      shake = Math.min(shake + 1, 4);
      beep(170 + Math.random() * 60, 0.07, 'triangle', 0.18, -50);
    } else if (m.k === 'life') {
      flash = 0.55;
      shake = 8;
      popup(W / 2, H / 2 - 100, 'MISS!', '#fb7185');
      beep(130, 0.4, 'sawtooth', 0.24, -80);
    } else if (m.k === 'over') {
      if (typeof m.win === 'number') st.win = m.win;
      beep(240, 0.6, 'sawtooth', 0.2, -190);
    } else if (m.k === 'start') {
      audio();
      beep(440, 0.12, 'square', 0.18, 240);
    } else if (m.k === 'level') {
      popup(W / 2, H / 2 - 180, 'LEVEL ' + m.lvl, '#22d3ee');
      beep(520, 0.16, 'square', 0.2, 260);
    }
  }

  // ----- landing predictor (early levels): where the ball will pitch -----
  function predictedLandingX() {
    if (!st.b || !st.bv) return null;
    let x = st.b[0], y = st.b[1];
    let vx = st.bv[0], vy = st.bv[1];
    if (vy <= 0) return null;
    const dt = 1 / 60;
    for (let i = 0; i < 4000; i++) {
      x += vx * dt;
      y += vy * dt;
      if (x - BALL_R < 0) { x = BALL_R; vx = Math.abs(vx); }
      if (x + BALL_R > W) { x = W - BALL_R; vx = -Math.abs(vx); }
      if (y - BALL_R < 0) { y = BALL_R; vy = Math.abs(vy); }
      if (y + BALL_R >= PADDLE_Y) return x;
    }
    return null;
  }

  function drawLandingMarker(t) {
    if (st.st !== 'play' || (st.lvl || 1) > 2) return;
    const x = predictedLandingX();
    if (x == null) return;
    const { s, ox, oy } = view;
    const pulse = 0.55 + 0.45 * Math.sin(t * 10);
    const mx = ox + x * s;
    const my = oy + PADDLE_Y * s;
    ctx.save();
    ctx.globalAlpha = pulse;
    ctx.strokeStyle = '#fbbf24';
    ctx.fillStyle = '#fbbf24';
    ctx.shadowBlur = 18 * s;
    ctx.shadowColor = '#fbbf24';
    ctx.lineWidth = 4 * s;
    ctx.setLineDash([10 * s, 10 * s]);
    ctx.beginPath();
    ctx.moveTo(mx, my - 170 * s);
    ctx.lineTo(mx, my - 4 * s);
    ctx.stroke();
    ctx.setLineDash([]);
    ctx.beginPath();
    ctx.moveTo(mx, my + 16 * s);
    ctx.lineTo(mx - 17 * s, my - 12 * s);
    ctx.lineTo(mx + 17 * s, my - 12 * s);
    ctx.closePath();
    ctx.fill();
    ctx.restore();
  }

  // ----- keyboard (Fire TV remote D-pad / testing) -----
  let localTarget = 0.5;
  window.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
      localTarget = clamp(localTarget + (e.key === 'ArrowRight' ? 0.035 : -0.035), 0, 1);
      send({ t: 'i', x: localTarget });
    } else if (e.key === ' ' || e.key === 'Enter') {
      send({ t: 'a', a: 'start' });
      e.preventDefault();
    }
  });

  // ----- drawing helpers -----
  function rr(x, y, w, h, r) {
    ctx.beginPath();
    ctx.moveTo(x + r, y);
    ctx.arcTo(x + w, y, x + w, y + h, r);
    ctx.arcTo(x + w, y + h, x, y + h, r);
    ctx.arcTo(x, y + h, x, y, r);
    ctx.arcTo(x, y, x + w, y, r);
    ctx.closePath();
  }

  function drawBackground(t) {
    const g = ctx.createRadialGradient(vw / 2, vh * 0.35, 60, vw / 2, vh / 2, Math.max(vw, vh) * 0.75);
    g.addColorStop(0, '#0d1030');
    g.addColorStop(0.55, '#070418');
    g.addColorStop(1, '#030109');
    ctx.fillStyle = g;
    ctx.fillRect(0, 0, vw, vh);
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (const s of stars) {
      const a = 0.25 + 0.55 * (0.5 + 0.5 * Math.sin(t * s.sp + s.ph));
      ctx.fillStyle = `rgba(180, 220, 255, ${a.toFixed(3)})`;
      ctx.beginPath();
      ctx.arc(view.ox + s.x * view.s, view.oy + s.y * view.s, s.r * view.s, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  }

  function paddleYv(p) {
    const ph = pw();
    return ph / 2 + p * (H - ph);
  }

  function drawWalls() {
    const { s, ox, oy } = view;
    const x0 = ox, y0 = oy, x1 = ox + W * s, y1 = oy + H * s;
    const twoP = st.mode === 2;
    ctx.save();
    ctx.lineCap = 'round';
    ctx.shadowBlur = 26 * s;
    ctx.lineWidth = 6 * s;
    const grad = ctx.createLinearGradient(x0, y0, x1, y1);
    grad.addColorStop(0, '#22d3ee');
    grad.addColorStop(0.5, '#818cf8');
    grad.addColorStop(1, '#e879f9');
    ctx.strokeStyle = grad;
    ctx.shadowColor = '#22d3ee';
    ctx.beginPath();
    if (twoP) {
      // 2-player: top and bottom are walls, left/right are the players' goals
      ctx.moveTo(x0, y0);
      ctx.lineTo(x1, y0);
      ctx.lineTo(x1, y1);
      ctx.lineTo(x0, y1);
      ctx.closePath();
    } else {
      ctx.moveTo(x0, y1);
      ctx.lineTo(x0, y0);
      ctx.lineTo(x1, y0);
      ctx.lineTo(x1, y1);
    }
    ctx.stroke();
    ctx.restore();
  }

  function drawSidePaddles() {
    const { s, ox, oy } = view;
    const ph = pw() * s;
    const t = 28 * s;
    const drawOne = (p, cx, color) => {
      const cy = oy + paddleYv(p) * s;
      ctx.save();
      ctx.shadowBlur = 30 * s;
      ctx.shadowColor = color;
      const g = ctx.createLinearGradient(0, cy - ph / 2, 0, cy + ph / 2);
      g.addColorStop(0, '#f0abfc');
      g.addColorStop(0.5, color);
      g.addColorStop(1, '#67e8f9');
      ctx.fillStyle = g;
      rr(cx - t / 2, cy - ph / 2, t, ph, t / 2);
      ctx.fill();
      ctx.restore();
    };
    drawOne(cur.p1, ox + 14 * s, '#22d3ee');
    drawOne(cur.p2, ox + (W - 14) * s, '#e879f9');
  }

  function drawPaddle() {
    const { s, ox, oy } = view;
    const cx = ox + px(cur.p) * s;
    const cy = oy + PADDLE_Y * s;
    const w = pw() * s;
    const h = PADDLE_H * s * (1 - 0.4 * squash);
    ctx.save();
    ctx.shadowBlur = 34 * s;
    ctx.shadowColor = '#e879f9';
    const g = ctx.createLinearGradient(cx - w / 2, 0, cx + w / 2, 0);
    g.addColorStop(0, '#e879f9');
    g.addColorStop(0.5, '#f0abfc');
    g.addColorStop(1, '#22d3ee');
    ctx.fillStyle = g;
    rr(cx - w / 2, cy - h / 2, w, h, h / 2);
    ctx.fill();
    ctx.restore();
  }

  function ballColor() {
    const hue = 190 + Math.min(st.cb, 20) * 9;
    return `hsl(${hue} 100% 62%)`;
  }

  function drawBall() {
    const { s, ox, oy } = view;
    const bx = ox + cur.bx * s;
    const by = oy + cur.by * s;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (let i = 0; i < trail.length; i++) {
      const p = trail[i];
      const a = (i / trail.length) * 0.35;
      ctx.fillStyle = ballColor().replace('62%)', `62% / ${a.toFixed(3)})`).replace('hsl(', 'hsla(');
      ctx.beginPath();
      ctx.arc(ox + p.x * s, oy + p.y * s, BALL_R * s * (0.35 + 0.65 * (i / trail.length)), 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
    ctx.save();
    ctx.shadowBlur = 40 * s;
    ctx.shadowColor = ballColor();
    ctx.fillStyle = ballColor();
    ctx.beginPath();
    ctx.arc(bx, by, BALL_R * s, 0, Math.PI * 2);
    ctx.fill();
    ctx.shadowBlur = 0;
    ctx.fillStyle = 'rgba(255,255,255,0.9)';
    ctx.beginPath();
    ctx.arc(bx - BALL_R * s * 0.3, by - BALL_R * s * 0.3, BALL_R * s * 0.35, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();
  }

  function drawParticles(dt) {
    const { s, ox, oy } = view;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (let i = particles.length - 1; i >= 0; i--) {
      const p = particles[i];
      p.age += dt;
      if (p.age >= p.life) { particles.splice(i, 1); continue; }
      p.x += p.vx * dt;
      p.y += p.vy * dt;
      p.vy += 500 * dt;
      const a = 1 - p.age / p.life;
      ctx.fillStyle = p.color.replace('65%)', `65% / ${a.toFixed(3)})`).replace('hsl(', 'hsla(');
      ctx.beginPath();
      ctx.arc(ox + p.x * s, oy + p.y * s, p.r * s * a, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  }

  function drawPopups(dt) {
    const { s, ox, oy } = view;
    ctx.save();
    ctx.textAlign = 'center';
    ctx.font = `900 ${54 * s}px system-ui, sans-serif`;
    for (let i = popups.length - 1; i >= 0; i--) {
      const p = popups[i];
      p.age += dt;
      if (p.age >= p.life) { popups.splice(i, 1); continue; }
      const a = 1 - p.age / p.life;
      ctx.globalAlpha = a;
      ctx.shadowBlur = 20 * s;
      ctx.shadowColor = p.color;
      ctx.fillStyle = p.color;
      ctx.fillText(p.text, ox + p.x * s, oy + (p.y - p.age * 90) * s);
    }
    ctx.restore();
  }

  function drawHud() {
    const { s, ox, oy } = view;
    const twoP = st.mode === 2;
    ctx.save();
    ctx.textAlign = 'center';
    ctx.fillStyle = '#67e8f9';
    ctx.font = `700 ${30 * s}px system-ui, sans-serif`;
    ctx.globalAlpha = 0.9;
    ctx.fillText('ROOM  ' + roomCode + '    LEVEL ' + (st.lvl || 1) + (twoP ? '    2 PLAYERS' : ''), ox + W * s / 2, oy + 52 * s);
    if (twoP) {
      ctx.textAlign = 'left';
      ctx.font = `800 ${56 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 16 * s;
      ctx.shadowColor = '#22d3ee';
      ctx.fillStyle = '#e2e8f0';
      ctx.fillText(String(st.sc), ox + 40 * s, oy + 110 * s);
      ctx.font = `600 ${24 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 0;
      ctx.fillStyle = '#22d3ee';
      ctx.fillText('P1 · LEFT', ox + 42 * s, oy + 140 * s);
      ctx.font = `${40 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 12 * s;
      ctx.shadowColor = '#fb7185';
      ctx.fillStyle = '#fb7185';
      ctx.fillText('♥'.repeat(Math.max(st.lv, 0)), ox + 42 * s, oy + 190 * s);
      ctx.textAlign = 'right';
      ctx.font = `800 ${56 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 16 * s;
      ctx.shadowColor = '#e879f9';
      ctx.fillStyle = '#e2e8f0';
      ctx.fillText(String(st.sc2), ox + W * s - 40 * s, oy + 110 * s);
      ctx.font = `600 ${24 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 0;
      ctx.fillStyle = '#e879f9';
      ctx.fillText('P2 · RIGHT', ox + W * s - 42 * s, oy + 140 * s);
      ctx.font = `${40 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 12 * s;
      ctx.shadowColor = '#fb7185';
      ctx.fillStyle = '#fb7185';
      ctx.fillText('♥'.repeat(Math.max(st.lv2, 0)), ox + W * s - 42 * s, oy + 190 * s);
    } else {
      ctx.textAlign = 'left';
      ctx.font = `800 ${64 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 18 * s;
      ctx.shadowColor = '#22d3ee';
      ctx.fillStyle = '#e2e8f0';
      ctx.fillText(String(st.sc), ox + 40 * s, oy + 110 * s);
      ctx.font = `600 ${26 * s}px system-ui, sans-serif`;
      ctx.fillStyle = '#94a3b8';
      ctx.shadowBlur = 0;
      ctx.fillText('SCORE' + (st.best ? `   ·   BEST ${st.best}` : ''), ox + 42 * s, oy + 142 * s);
      if (st.cb > 1) {
        ctx.textAlign = 'center';
        ctx.font = `900 ${44 * s}px system-ui, sans-serif`;
        ctx.fillStyle = '#e879f9';
        ctx.shadowBlur = 16 * s;
        ctx.shadowColor = '#e879f9';
        ctx.fillText(`COMBO x${st.cb}`, ox + W * s / 2, oy + 190 * s);
      }
      ctx.textAlign = 'right';
      ctx.font = `${46 * s}px system-ui, sans-serif`;
      ctx.shadowBlur = 14 * s;
      ctx.shadowColor = '#fb7185';
      ctx.fillStyle = '#fb7185';
      ctx.fillText('♥'.repeat(Math.max(st.lv, 0)), ox + W * s - 40 * s, oy + 104 * s);
    }
    ctx.restore();
  }

  function drawCenterText(lines) {
    const { s, ox, oy } = view;
    ctx.save();
    ctx.textAlign = 'center';
    let y = oy + H * s * 0.42;
    for (const line of lines) {
      ctx.font = `${line.w * s}px ${line.weight || 800}, system-ui, sans-serif`;
      ctx.shadowBlur = (line.glow || 30) * s;
      ctx.shadowColor = line.color;
      ctx.fillStyle = line.color;
      ctx.globalAlpha = line.alpha == null ? 1 : line.alpha;
      ctx.fillText(line.text, ox + W * s / 2, y);
      y += line.gap * s;
    }
    ctx.restore();
  }

  function drawLobby(t) {
    const { s, ox, oy } = view;
    const cx = ox + W * s / 2;
    const pulse = 0.75 + 0.25 * Math.sin(t * 3);

    ctx.save();
    ctx.textAlign = 'center';
    ctx.font = `900 ${130 * s}px system-ui, sans-serif`;
    ctx.shadowBlur = 50 * s;
    ctx.shadowColor = '#e879f9';
    ctx.fillStyle = '#e879f9';
    ctx.fillText('NEON BOUNCE', cx, oy + H * s * 0.20);
    ctx.shadowBlur = 0;
    ctx.font = `700 ${38 * s}px system-ui, sans-serif`;
    ctx.fillStyle = '#94a3b8';
    ctx.fillText('R O O M   C O D E', cx, oy + H * s * 0.30);
    ctx.restore();

    const code = roomCode || '····';
    const bw = 180, bh = 230, gap = 34;
    const totalW = code.length * bw + (code.length - 1) * gap;
    const x0 = (W - totalW) / 2;
    const y0 = H * 0.36;
    for (let i = 0; i < code.length; i++) {
      const bx = x0 + i * (bw + gap);
      ctx.save();
      ctx.globalAlpha = pulse;
      ctx.shadowBlur = 36 * s;
      ctx.shadowColor = '#22d3ee';
      ctx.strokeStyle = '#22d3ee';
      ctx.lineWidth = 6 * s;
      rr(ox + bx * s, oy + y0 * s, bw * s, bh * s, 26 * s);
      ctx.stroke();
      ctx.shadowBlur = 0;
      ctx.fillStyle = 'rgba(34, 211, 238, 0.10)';
      rr(ox + bx * s, oy + y0 * s, bw * s, bh * s, 26 * s);
      ctx.fill();
      ctx.font = `900 ${160 * s}px ui-monospace, SFMono-Regular, Menlo, monospace`;
      ctx.fillStyle = '#a5f3fc';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      ctx.fillText(code[i], ox + (bx + bw / 2) * s, oy + (y0 + bh / 2) * s + 8 * s);
      ctx.restore();
    }

    ctx.save();
    ctx.textAlign = 'center';
    ctx.textBaseline = 'alphabetic';
    ctx.font = `600 ${34 * s}px system-ui, sans-serif`;
    ctx.fillStyle = '#cbd5e1';
    ctx.globalAlpha = 0.95;
    ctx.fillText(`On your phone open  ${location.host}/remote  and enter the code`, cx, oy + (y0 + bh + 80) * s);
    ctx.font = `600 ${30 * s}px system-ui, sans-serif`;
    ctx.fillStyle = '#64748b';
    ctx.globalAlpha = 0.6 + 0.4 * Math.sin(t * 4);
    ctx.fillText(`Mode: ${st.mode === 2 ? '2 PLAYERS — P1 left, P2 right (change on the phone)' : '1 PLAYER (change on the phone)'}`, cx, oy + (y0 + bh + 124) * s);
    ctx.fillText('Press START on your phone to play  ·  NEW CODE (bottom right) for a fresh code', cx, oy + (y0 + bh + 168) * s);
    ctx.restore();
  }

  function drawGameOver() {
    ctx.save();
    ctx.fillStyle = 'rgba(3, 1, 9, 0.72)';
    ctx.fillRect(0, 0, vw, vh);
    ctx.restore();
    if (st.mode === 2) {
      drawCenterText([
        { text: `PLAYER ${st.win || 1} WINS!`, w: 110, color: '#22d3ee', glow: 44, gap: 120 },
        { text: `P1 ${st.sc}  —  P2 ${st.sc2}`, w: 60, color: '#e879f9', glow: 30, gap: 90 },
        { text: 'Press START on a phone to play again', w: 32, color: '#cbd5e1', weight: 600 },
      ]);
    } else {
      drawCenterText([
        { text: 'GAME OVER', w: 120, color: '#fb7185', glow: 44, gap: 130 },
        { text: `SCORE ${st.sc}`, w: 64, color: '#22d3ee', glow: 30, gap: 80 },
        { text: `BEST ${st.best}`, w: 36, color: '#94a3b8', weight: 700, gap: 90 },
        { text: 'Press START on your phone (or Space) to play again', w: 32, color: '#cbd5e1', weight: 600 },
      ]);
    }
  }

  // ----- main loop -----
  let last = performance.now();
  function frame(now) {
    const dt = Math.min(0.05, (now - last) / 1000);
    last = now;
    const t = now / 1000;

    const k = Math.min(1, dt * 20);
    cur.p += (st.p - cur.p) * k;
    cur.p1 += ((st.p1 == null ? 0.5 : st.p1) - cur.p1) * k;
    cur.p2 += ((st.p2 == null ? 0.5 : st.p2) - cur.p2) * k;
    if (st.b) {
      cur.bx += (st.b[0] - cur.bx) * k;
      cur.by += (st.b[1] - cur.by) * k;
      trail.push({ x: cur.bx, y: cur.by });
      if (trail.length > 18) trail.shift();
    } else {
      // attract mode in lobby: bounce a demo ball off the three walls
      demo.x += demo.vx * dt;
      demo.y += demo.vy * dt;
      if (demo.x < BALL_R) { demo.x = BALL_R; demo.vx = Math.abs(demo.vx); }
      if (demo.x > W - BALL_R) { demo.x = W - BALL_R; demo.vx = -Math.abs(demo.vx); }
      if (demo.y < BALL_R) { demo.y = BALL_R; demo.vy = Math.abs(demo.vy); }
      if (demo.y > H - 40) { demo.y = H - 40; demo.vy = -Math.abs(demo.vy); }
      cur.bx = demo.x;
      cur.by = demo.y;
      trail.push({ x: cur.bx, y: cur.by });
      if (trail.length > 18) trail.shift();
    }

    shake *= Math.pow(0.0005, dt);
    if (shake < 0.1) shake = 0;
    flash = Math.max(0, flash - dt * 1.6);
    squash *= Math.pow(0.001, dt);

    ctx.setTransform(1, 0, 0, 1, 0, 0);
    drawBackground(t);

    ctx.save();
    if (shake > 0) {
      const m = shake * view.s * 0.3;
      ctx.translate((Math.random() - 0.5) * m, (Math.random() - 0.5) * m);
    }
    drawWalls();
    drawParticles(dt);
    drawBall();
    if (st.mode !== 2) drawLandingMarker(t);
    if (st.st !== 'lobby') {
      if (st.mode === 2) drawSidePaddles();
      else drawPaddle();
    }
    drawPopups(dt);
    ctx.restore();

    if (st.st === 'lobby') {
      drawLobby(t);
      newRoomBtn.hidden = false;
    } else {
      newRoomBtn.hidden = true;
      drawHud();
      if (st.st === 'serve' && st.cd > 0) {
        drawCenterText([{ text: st.cd > 0.7 ? 'READY' : 'GO!', w: 130, color: '#22d3ee', glow: 50, gap: 0 }]);
      }
      if (st.st === 'over') drawGameOver();
    }

    if (flash > 0) {
      ctx.fillStyle = `rgba(251, 113, 133, ${(flash * 0.5).toFixed(3)})`;
      ctx.fillRect(0, 0, vw, vh);
    }

    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
  connect();
})();
