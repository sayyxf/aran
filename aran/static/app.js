/* Aran HUD — dependency-free vanilla JS: neural orb, streaming chat, voice, approvals. */
(() => {
  'use strict';

  const $ = (sel) => document.querySelector(sel);
  const TAU = Math.PI * 2;
  const ORB_STATES = {
    idle:    { morph: 0.00, ring: 0.00, spin: 0.35, flow: 0.10, fire: 0.10, pulse: 0.45, heat: 0.00, ripple: 0.00, glitch: 0.00, bright: 0.85, core: 0.15, effort: 0, energy: 0.05, scatter: 0.00 },
    wake:    { morph: 0.04, ring: 0.00, spin: 0.70, flow: 0.20, fire: 0.35, pulse: 0.90, heat: 0.15, ripple: 0.30, glitch: 0.00, bright: 1.15, core: 0.45, effort: 0, energy: 0.60, scatter: 0.00 },
    listen:  { morph: 0.08, ring: 0.00, spin: 0.45, flow: 0.20, fire: 0.20, pulse: 0.70, heat: 0.05, ripple: 1.00, glitch: 0.00, bright: 1.00, core: 0.30, effort: 0, energy: 0.20, scatter: 0.10 },
    easy:    { morph: 0.40, ring: 0.00, spin: 0.60, flow: 0.35, fire: 0.25, pulse: 0.90, heat: 0.12, ripple: 0.00, glitch: 0.00, bright: 1.00, core: 0.35, effort: 1, energy: 0.30, scatter: 0.00 },
    normal:  { morph: 0.70, ring: 0.00, spin: 1.00, flow: 0.60, fire: 0.50, pulse: 1.40, heat: 0.35, ripple: 0.00, glitch: 0.00, bright: 1.10, core: 0.50, effort: 2, energy: 0.55, scatter: 0.00 },
    hard:    { morph: 1.00, ring: 0.00, spin: 1.80, flow: 1.05, fire: 0.95, pulse: 2.40, heat: 0.95, ripple: 0.00, glitch: 0.00, bright: 1.30, core: 1.00, effort: 3, energy: 0.80, scatter: 0.00 },
    tool:    { morph: 0.35, ring: 1.00, spin: 1.20, flow: 0.80, fire: 0.45, pulse: 1.80, heat: 0.35, ripple: 0.00, glitch: 0.00, bright: 1.10, core: 0.55, effort: 0, energy: 0.45, scatter: 0.00 },
    speak:   { morph: 0.62, ring: 0.00, spin: 0.80, flow: 0.50, fire: 0.60, pulse: 1.45, heat: 0.30, ripple: 0.00, glitch: 0.00, bright: 1.15, core: 0.60, effort: 0, energy: 0.60, scatter: 0.00 },
    success: { morph: 0.04, ring: 0.00, spin: 0.60, flow: 0.30, fire: 0.30, pulse: 0.90, heat: 0.20, ripple: 0.00, glitch: 0.00, bright: 1.30, core: 0.70, effort: 0, energy: 0.80, scatter: 0.00 },
    error:   { morph: 0.20, ring: 0.00, spin: 0.20, flow: 0.10, fire: 0.05, pulse: 0.30, heat: 0.00, ripple: 0.00, glitch: 1.00, bright: 0.70, core: 0.10, effort: 0, energy: 0.00, scatter: 0.15 },
  };
  const PARAM_KEYS = Object.keys(ORB_STATES.idle);
  const DEMO_STATES = ['idle', 'wake', 'listen', 'easy', 'normal', 'hard', 'tool', 'speak', 'success', 'error'];
  const STATE_LABELS = {
    idle: 'IDLE', wake: 'WAKE', listen: 'LISTENING', easy: 'THINKING · EASY',
    normal: 'THINKING · NORMAL', hard: 'THINKING · HARD', tool: 'TOOL RUNNING',
    speak: 'SPEAKING', success: 'DONE', error: 'ERROR',
  };
  const COLORS = {
    teal: 'rgb(62, 230, 196)', mint: 'rgb(224, 255, 247)', amber: 'rgb(255, 176, 92)',
    warm: 'rgb(255, 190, 112)', red: 'rgb(255, 96, 86)', rose: 'rgb(255, 212, 196)',
  };
  const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));

  // ------------------------------------------------------------------ native Android bridge (optional)
  const NATIVE = !!(window.AranNative && typeof window.AranNative.speak === 'function');
  const nativeRecs = new Map();
  let nativeRecSeq = 0;

  window.__aranNativeDispatch = function (payload) {
    if (!payload || !payload.id) return;
    const rec = nativeRecs.get(payload.id);
    if (!rec) return;
    if (payload.type === 'partial' || payload.type === 'result') {
      if (rec._aborted) return;
      const result = { 0: { transcript: payload.transcript || '' }, isFinal: payload.type === 'result', length: 1 };
      if (rec.onresult) { try { rec.onresult({ resultIndex: 0, results: [result] }); } catch (_) { /* ignore */ } }
    } else if (payload.type === 'error') {
      if (rec.onerror) { try { rec.onerror({ error: payload.error || 'unknown' }); } catch (_) { /* ignore */ } }
    } else if (payload.type === 'end') {
      nativeRecs.delete(payload.id);
      if (!rec._aborted && rec.onend) { try { rec.onend(); } catch (_) { /* ignore */ } }
    }
  };

  class NativeSpeechRecognition {
    constructor() {
      this.lang = 'en-IN';
      this.continuous = false;
      this.interimResults = true;
      this.maxAlternatives = 1;
      this._id = null;
      this._aborted = false;
      this.onstart = null;
      this.onresult = null;
      this.onerror = null;
      this.onend = null;
    }
    start() {
      if (this._id) this.abort();
      this._id = 'rec' + (++nativeRecSeq);
      this._aborted = false;
      nativeRecs.set(this._id, this);
      if (this.onstart) { try { this.onstart(); } catch (_) { /* ignore */ } }
      try {
        window.AranNative.startListening(this._id, !!this.continuous);
      } catch (_) {
        if (this.onerror) { try { this.onerror({ error: 'not-allowed' }); } catch (__) { /* ignore */ } }
        this._id = null;
        if (this.onend) { try { this.onend(); } catch (__) { /* ignore */ } }
      }
    }
    stop() {
      if (!this._id) return;
      try { window.AranNative.stopListening(this._id); } catch (_) { /* ignore */ }
    }
    abort() {
      this._aborted = true;
      if (this._id) {
        try { window.AranNative.abortListening(this._id); } catch (_) { /* ignore */ }
        nativeRecs.delete(this._id);
        this._id = null;
      }
    }
  }

  function stopSpeech() {
    if (NATIVE) { try { window.AranNative.stopSpeaking(); } catch (_) { /* ignore */ } return; }
    if ('speechSynthesis' in window) { try { window.speechSynthesis.cancel(); } catch (_) { /* ignore */ } }
  }

  // ------------------------------------------------------------------ orb
  class Orb {
    constructor(canvas) {
      this.canvas = canvas;
      this.ctx = canvas.getContext('2d');
      this.params = { ...ORB_STATES.idle };
      this.target = ORB_STATES.idle;
      this.state = 'idle';
      this.time = 0;
      this.audio = 0;
      this.audioTarget = 0;
      this.w = 300;
      this.h = 300;
      this.points = [];
      this._makePoints();
      this._resize = this._resize.bind(this);
      window.addEventListener('resize', this._resize);
      this._resize();
    }

    _makePoints() {
      const count = window.innerWidth < 700 ? 440 : 660;
      this.points = [];
      const golden = Math.PI * (3 - Math.sqrt(5));
      for (let i = 0; i < count; i++) {
        const y = 1 - (i / (count - 1)) * 2;
        const r = Math.sqrt(Math.max(0, 1 - y * y));
        const theta = i * golden + (Math.random() - 0.5) * 0.2;
        const jitter = 0.82 + Math.random() * 0.32;
        let x = Math.cos(theta) * r * jitter;
        let yy = y * jitter;
        let z = Math.sin(theta) * r * jitter;
        const len = Math.hypot(x, yy, z) || 1;
        x /= len; yy /= len; z /= len;
        this.points.push({
          x, y: yy, z,
          r0: 0.88 + Math.random() * 0.18,
          s: 0.7 + Math.random() * 1.5,
          seed: Math.random() * TAU,
          hue: Math.random(),
        });
      }
    }

    _resize() {
      const rect = this.canvas.getBoundingClientRect();
      if (rect.width < 10 || rect.height < 10) return;
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      this.canvas.width = Math.round(rect.width * dpr);
      this.canvas.height = Math.round(rect.height * dpr);
      this.ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      this.w = rect.width;
      this.h = rect.height;
    }

    setState(name) {
      if (!ORB_STATES[name]) return;
      this.state = name;
      this.target = ORB_STATES[name];
    }

    feedAudio(level) {
      this.audioTarget = clamp(level, 0, 1);
    }

    start() {
      this._last = performance.now();
      const loop = (now) => {
        const dt = Math.min(Math.max((now - this._last) / 1000, 0), 0.1);
        this._last = now;
        this.time += dt;
        const k = 1 - Math.exp(-dt / 0.26);
        for (const key of PARAM_KEYS) {
          this.params[key] += (this.target[key] - this.params[key]) * k;
        }
        this.audio += (this.audioTarget - this.audio) * 0.22;
        if (this.w < 10) this._resize();
        this._draw();
        requestAnimationFrame(loop);
      };
      requestAnimationFrame(loop);
    }

    _draw() {
      const ctx = this.ctx;
      const w = this.w;
      const h = this.h;
      if (!w || !h) return;
      const p = this.params;
      const t = this.time;
      const cx = w / 2;
      const cy = h / 2;
      const R = Math.min(w, h) * 0.29;
      const yaw = t * (0.35 + p.spin * 0.75);
      const pitch = 0.15 + Math.sin(t * 0.21) * (0.12 + p.flow * 0.18);
      const cyw = Math.cos(yaw);
      const syw = Math.sin(yaw);
      const cp = Math.cos(pitch);
      const sp = Math.sin(pitch);
      const audio = this.audio;
      const pulse = 1 + Math.sin(t * (0.9 + p.pulse * 1.8)) * 0.022 * (0.4 + p.pulse * 0.6);

      ctx.clearRect(0, 0, w, h);

      // ambient halo
      const haloR = R * 2.05;
      const halo = ctx.createRadialGradient(cx, cy, 0, cx, cy, haloR);
      const glowRgb = p.glitch > 0.35 ? '255, 96, 86' : p.heat > 0.45 ? '255, 165, 95' : '62, 230, 196';
      halo.addColorStop(0, `rgba(62, 230, 196, ${0.10 * (0.5 + p.bright)})`);
      halo.addColorStop(0.35, `rgba(${glowRgb}, ${0.07 + p.heat * 0.12 + p.glitch * 0.12})`);
      halo.addColorStop(1, 'rgba(0, 0, 0, 0)');
      ctx.fillStyle = halo;
      ctx.beginPath();
      ctx.arc(cx, cy, haloR, 0, TAU);
      ctx.fill();

      // particles
      for (const pt of this.points) {
        const pulseLocal = 1 + Math.sin(t * (1.1 + p.pulse * 2.0) + pt.seed) * 0.02 * (0.5 + p.pulse * 0.5);
        const ripple = p.ripple * (0.035 + audio * 0.22) * Math.sin(pt.seed * 1.7 + t * 5.2);
        const scatter = p.scatter * Math.sin(t * 2.6 + pt.seed * 9.1);
        const rad = pt.r0 * R * pulse * pulseLocal * (1 + ripple + scatter) * (1 + p.morph * 0.22);

        let x = pt.x * rad * (1 + p.morph * 0.45 * Math.sin(pt.seed * 2.2 + t * 0.9));
        let y = pt.y * rad * (1 + p.morph * 0.12 * Math.cos(pt.seed * 1.3 + t * 0.7));
        let z = pt.z * rad * (1 - p.morph * 0.80) + Math.sin(pt.seed * 3.1 + t * p.flow * 2.0) * R * 0.16 * p.morph;

        const x1 = x * cyw - z * syw;
        const z1 = x * syw + z * cyw;
        let y1 = y * cp - z1 * sp;
        let z2 = y * sp + z1 * cp;
        let xf = x1;
        if (p.glitch > 0.02) {
          const band = Math.sin(y1 / (R * 0.16) + t * 11);
          if (band > 0.62) xf += Math.sin(t * 70 + pt.seed * 5) * R * 0.14 * p.glitch;
          else if (band < -0.82) y1 += R * 0.04 * p.glitch;
        }

        const zn = clamp(z2 / R, -1.25, 1.25);
        const persp = 2.6 / (2.6 - zn * 0.75);
        const sx = cx + xf * persp;
        const sy = cy + y1 * persp;
        const depth = clamp((zn + 1.25) / 2.5, 0, 1);
        const alpha = clamp((0.14 + depth * 0.86) * (0.72 + p.bright * 0.35), 0, 1);
        const size = Math.max(0.45, pt.s * (0.5 + persp * 0.55) * (0.85 + p.fire * 0.35));

        let color;
        if (p.glitch > 0.35) {
          color = pt.hue < 0.30 + p.glitch * 0.4 ? COLORS.red : COLORS.rose;
        } else if (pt.hue < 0.04 + p.energy * 0.42) {
          color = COLORS.amber;
        } else if (p.heat > 0.25 && pt.hue < p.heat * 0.55) {
          color = COLORS.warm;
        } else if (depth > 0.72) {
          color = COLORS.mint;
        } else {
          color = COLORS.teal;
        }
        ctx.globalAlpha = alpha;
        ctx.fillStyle = color;
        ctx.beginPath();
        ctx.arc(sx, sy, size, 0, TAU);
        ctx.fill();
      }
      ctx.globalAlpha = 1;

      // molten core
      const coreR = R * (0.14 + p.core * 0.20 + p.heat * 0.06 + Math.sin(t * 3) * 0.008);
      const cg = ctx.createRadialGradient(cx, cy, 0, cx, cy, coreR * 2.3);
      const coreRgb = p.glitch > 0.4 ? '255, 96, 86' : p.heat > 0.5 ? '255, 205, 140' : '62, 230, 196';
      cg.addColorStop(0, `rgba(255, 255, 255, ${clamp(0.72 * p.bright, 0, 1)})`);
      cg.addColorStop(0.32, `rgba(${coreRgb}, ${clamp(0.55 * p.bright, 0, 1)})`);
      cg.addColorStop(1, 'rgba(62, 230, 196, 0)');
      ctx.fillStyle = cg;
      ctx.beginPath();
      ctx.arc(cx, cy, coreR * 2.3, 0, TAU);
      ctx.fill();

      // tool gyroscope rings
      if (p.ring > 0.03) {
        ctx.save();
        ctx.translate(cx, cy);
        ctx.strokeStyle = COLORS.amber;
        for (let r = 0; r < 2; r++) {
          ctx.save();
          ctx.rotate((r === 0 ? 1 : -1) * t * 1.7 + r * 0.8);
          ctx.scale(1, 0.34 + r * 0.12);
          ctx.globalAlpha = clamp(0.78 * p.ring, 0, 1);
          ctx.lineWidth = 2.2;
          ctx.beginPath();
          ctx.arc(0, 0, R * (1.25 + r * 0.28), 0, TAU);
          ctx.stroke();
          ctx.beginPath();
          ctx.arc(0, 0, R * (1.25 + r * 0.28), 0.15, 1.45);
          ctx.lineWidth = 4;
          ctx.stroke();
          ctx.restore();
        }
        ctx.restore();
        ctx.globalAlpha = 1;
      }

      // glitch bands
      if (p.glitch > 0.45) {
        ctx.save();
        ctx.globalAlpha = clamp(0.35 * p.glitch, 0, 1);
        ctx.fillStyle = COLORS.red;
        const bandY = cy + Math.sin(t * 9.0) * R * 0.55;
        ctx.fillRect(cx - R * 1.25, bandY, R * 2.5, 2.2);
        ctx.fillRect(cx - R * 1.05, cy + Math.cos(t * 6.4) * R * 0.65, R * 2.1, 1.2);
        ctx.restore();
        ctx.globalAlpha = 1;
      }
    }
  }

  // ------------------------------------------------------------------ state
  const state = {
    phase: 'idle',
    effort: 'easy',
    toolsRunning: 0,
    toolCounts: new Map(),
    wakeAt: -Infinity,
    doneAt: -Infinity,
    errorAt: -Infinity,
    demoActive: false,
    demoState: 'idle',
    demoIndex: 0,
    sending: false,
    turnId: 0,
    voiceEnabled: true,
    history: [],
    conversationId: '',
  };

  let orb = null;
  let lastOrbState = '';
  let demoInterval = null;

  // DOM references (populated in init)
  let el = {};

  function freshConversationId() {
    if (window.crypto && typeof window.crypto.randomUUID === 'function') return window.crypto.randomUUID();
    return 'conv-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
  }

  function currentOrbState(now) {
    if (state.demoActive) return state.demoState;
    if (now - state.errorAt < 2600) return 'error';
    if (now - state.wakeAt < 700) return 'wake';
    if (state.phase === 'thinking') {
      if (state.toolsRunning > 0) return 'tool';
      return state.effort;
    }
    if (state.phase === 'speaking') return 'speak';
    if (now - state.doneAt < 1800) return 'success';
    return state.phase === 'listening' ? 'listen' : 'idle';
  }

  function updateHudForState(orbState, now) {
    if (orbState !== lastOrbState) {
      lastOrbState = orbState;
      el.stateLabel.textContent = STATE_LABELS[orbState] || orbState.toUpperCase();
      document.body.dataset.orb = orbState;
    }
    // effort meter
    const effortIdx = { easy: 1, normal: 2, hard: 3 }[state.effort] || 1;
    let lit = 0;
    if (orbState === 'easy') lit = 1;
    else if (orbState === 'normal') lit = 2;
    else if (orbState === 'hard') lit = 3;
    else if (['tool', 'speak', 'success'].includes(orbState)) lit = effortIdx;
    const bars = el.effortMeter.children;
    for (let i = 0; i < bars.length; i++) {
      bars[i].classList.toggle('on', i < lit);
      bars[i].classList.toggle('amber', orbState === 'hard' || orbState === 'tool');
    }
    // phase text
    let phaseText = 'Ready';
    if (state.demoActive) phaseText = `Demo: ${orbState}`;
    else if (state.phase === 'listening') phaseText = 'Listening…';
    else if (state.phase === 'thinking') phaseText = state.toolsRunning > 0 ? 'Running a tool…' : 'Thinking…';
    else if (state.phase === 'speaking') phaseText = 'Speaking…';
    if (el.phaseText.textContent !== phaseText) el.phaseText.textContent = phaseText;
    el.micBtn.classList.toggle('listening', state.phase === 'listening');
    // audio level for orb ripple
    let level = 0;
    if (orbState === 'speak') level = 0.45 + 0.4 * Math.abs(Math.sin(now / 95));
    else if (orbState === 'listen' || orbState === 'wake') level = 0.35 + 0.3 * Math.abs(Math.sin(now / 130));
    orb.feedAudio(level);
  }

  function orbFrameHook() {
    const now = performance.now();
    const next = currentOrbState(now);
    updateHudForState(next, now);
    orb.setState(next);
  }

  // ------------------------------------------------------------------ DOM helpers
  function scrollMessages() {
    el.messages.scrollTop = el.messages.scrollHeight;
  }

  function addMessage(role, text, opts = {}) {
    const wrap = document.createElement('div');
    wrap.className = 'msg ' + role + (opts.error ? ' error' : '') + (opts.streaming ? ' streaming' : '');
    const roleEl = document.createElement('span');
    roleEl.className = 'role';
    roleEl.textContent = role === 'user' ? 'You' : role === 'assistant' ? 'Aran' : 'System';
    const textEl = document.createElement('span');
    textEl.className = 'msg-text';
    textEl.textContent = text || '';
    wrap.append(roleEl, textEl);
    el.messages.appendChild(wrap);
    scrollMessages();
    return { wrap, textEl };
  }

  function welcomeMessage() {
    addMessage(
      'assistant',
      'Aran is ready. Ask anything — try “what time is it?”, “remember I live in Chennai”, or “set a reminder in 10 minutes to stretch”.'
    );
  }

  function updateToolChip() {
    const active = [];
    for (const [name, count] of state.toolCounts.entries()) {
      if (count > 0) active.push(name);
    }
    if (state.toolsRunning > 0 && active.length) {
      el.toolChip.textContent = active.join(', ') + ' · running';
      el.toolChip.classList.remove('hidden');
    } else {
      el.toolChip.classList.add('hidden');
      el.toolChip.textContent = '';
    }
  }

  function clearApprovalCards() {
    el.approvalSlot.replaceChildren();
  }

  // ------------------------------------------------------------------ chat streaming
  function handleStatusEvent(ev) {
    if (!ev || typeof ev !== 'object') return;
    if (ev.type === 'effort') {
      if (['easy', 'normal', 'hard'].includes(ev.level)) state.effort = ev.level;
    } else if (ev.type === 'tool') {
      const name = ev.name || 'tool';
      if (ev.phase === 'start') {
        state.toolsRunning += 1;
        state.toolCounts.set(name, (state.toolCounts.get(name) || 0) + 1);
      } else if (ev.phase === 'end') {
        state.toolsRunning = Math.max(0, state.toolsRunning - 1);
        state.toolCounts.set(name, Math.max(0, (state.toolCounts.get(name) || 1) - 1));
      }
      updateToolChip();
    } else if (ev.type === 'approval') {
      showApprovalCard(ev.id, ev.description, ev.action);
    } else if (ev.type === 'error') {
      state.errorAt = performance.now();
    }
  }

  function showApprovalCard(id, description, action) {
    const card = document.createElement('div');
    card.className = 'approval-card';
    const head = document.createElement('div');
    head.className = 'approval-head';
    head.textContent = 'Approval needed' + (action ? ` · ${action}` : '');
    const text = document.createElement('p');
    text.textContent = description || 'Confirm this action.';
    const actions = document.createElement('div');
    actions.className = 'approval-actions';
    const approve = document.createElement('button');
    approve.type = 'button';
    approve.className = 'approve';
    approve.textContent = 'Approve';
    const deny = document.createElement('button');
    deny.type = 'button';
    deny.textContent = 'Cancel';
    actions.append(approve, deny);
    card.append(head, text, actions);
    el.approvalSlot.appendChild(card);
    scrollMessages();
    approve.addEventListener('click', () => decideApproval(id, true, card));
    deny.addEventListener('click', () => decideApproval(id, false, card));
  }

  async function decideApproval(id, approve, card) {
    const buttons = card.querySelectorAll('button');
    buttons.forEach((b) => { b.disabled = true; });
    try {
      const res = await fetch(`/v1/approvals/${encodeURIComponent(id)}/${approve ? 'approve' : 'deny'}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: '{}',
      });
      let data = {};
      try { data = await res.json(); } catch (_) { /* ignore */ }
      if (!res.ok) throw new Error((data.error && data.error.message) || 'Approval failed');
      card.remove();
      addMessage('system', data.result || (approve ? 'Approved.' : 'Cancelled.'));
      if (approve) state.doneAt = performance.now();
      loadActivity();
    } catch (err) {
      buttons.forEach((b) => { b.disabled = false; });
      addMessage('system', 'Approval failed: ' + (err.message || err), { error: true });
    }
  }

  function parseFramesInto(chunk, onText, onEvent) {
    let carry = '';
    return {
      push(text) {
        carry += text;
        let out = '';
        for (;;) {
          const mark = carry.indexOf('\x1e');
          if (mark < 0) { out += carry; carry = ''; break; }
          out += carry.slice(0, mark);
          const nl = carry.indexOf('\n', mark);
          if (nl < 0) { carry = carry.slice(mark); break; }
          const rawFrame = carry.slice(mark + 1, nl);
          carry = carry.slice(nl + 1);
          try { onEvent(JSON.parse(rawFrame)); } catch (_) { /* malformed frame ignored */ }
        }
        if (out) onText(out);
      },
      flush() {
        if (carry) {
          const mark = carry.indexOf('\x1e');
          if (mark >= 0) { if (mark > 0) onText(carry.slice(0, mark)); }
          else onText(carry);
          carry = '';
        }
      },
    };
  }

  function finishSending(myTurn) {
    if (myTurn !== undefined && myTurn !== state.turnId) return;
    state.sending = false;
    el.sendBtn.disabled = false;
  }

  function finishTurn(myTurn) {
    if (myTurn !== state.turnId) return;
    state.doneAt = performance.now();
    state.phase = 'idle';
    resumeWakeAfterSpeech();
  }

  async function sendMessage(rawText) {
    const text = (rawText || '').trim();
    if (!text || state.sending) return;
    state.sending = true;
    el.sendBtn.disabled = true;
    const myTurn = ++state.turnId;
    clearApprovalCards();
    stopSpeech();

    addMessage('user', text);
    state.history.push({ role: 'user', content: text });
    el.input.value = '';
    autoResize();

    state.phase = 'thinking';
    state.effort = 'easy';
    state.toolsRunning = 0;
    state.toolCounts = new Map();
    updateToolChip();
    state.errorAt = -Infinity;
    state.wakeAt = -Infinity;
    clearFollowUp();

    const bubble = addMessage('assistant', '', { streaming: true });
    let replyText = '';

    try {
      const res = await fetch('/v1/reply/stream', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          conversation_id: state.conversationId,
          messages: state.history,
          events: true,
        }),
      });
      if (!res.ok || !res.body) {
        let message = `HTTP ${res.status}`;
        try {
          const data = await res.json();
          message = (data.error && data.error.message) || message;
        } catch (_) { /* ignore */ }
        throw new Error(message);
      }
      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      const parser = parseFramesInto(
        null,
        (out) => {
          if (myTurn !== state.turnId) return;
          replyText += out;
          bubble.textEl.textContent = replyText.replace(/^\s+/, '');
          scrollMessages();
        },
        (ev) => { if (myTurn === state.turnId) handleStatusEvent(ev); }
      );
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        parser.push(decoder.decode(value, { stream: true }));
      }
      parser.push(decoder.decode());
      parser.flush();
      bubble.wrap.classList.remove('streaming');

      const finalText = replyText.trim();
      if (!finalText) {
        bubble.textEl.textContent = '(no reply)';
        bubble.wrap.classList.add('error');
        finishTurn(myTurn);
      } else {
        bubble.textEl.textContent = finalText;
        state.history.push({ role: 'assistant', content: finalText });
        if (state.voiceEnabled) {
          state.phase = 'speaking';
          speak(finalText, () => finishTurn(myTurn));
        } else {
          finishTurn(myTurn);
        }
      }
    } catch (err) {
      if (myTurn === state.turnId) {
        bubble.wrap.classList.remove('streaming');
        bubble.wrap.classList.add('error');
        bubble.textEl.textContent = 'Connection error: ' + (err && err.message ? err.message : String(err));
        state.errorAt = performance.now();
        state.phase = 'idle';
        stopSpeech();
        resumeWakeAfterSpeech();
      }
    } finally {
      finishSending(myTurn);
      if (myTurn === state.turnId) el.input.focus();
    }
  }

  // ------------------------------------------------------------------ speech synthesis
  function speak(text, onDone) {
    if (!text) { if (onDone) onDone(); return; }
    pauseWakeForSpeech();
    let finished = false;
    let timer = null;
    const done = () => {
      if (finished) return;
      finished = true;
      if (timer) clearTimeout(timer);
      if (NATIVE && window.__aranNativeSpeechDone === done) window.__aranNativeSpeechDone = null;
      if (onDone) onDone();
    };
    if (NATIVE) {
      window.__aranNativeSpeechDone = done;
      timer = setTimeout(done, Math.min(90000, 3500 + text.length * 95));
      try { window.AranNative.speak(text.slice(0, 1500)); } catch (_) { done(); }
      return;
    }
    if (!('speechSynthesis' in window)) { done(); return; }
    try { window.speechSynthesis.cancel(); } catch (_) { /* ignore */ }
    const utterance = new SpeechSynthesisUtterance(text.slice(0, 1500));
    let voices = [];
    try { voices = window.speechSynthesis.getVoices() || []; } catch (_) { voices = []; }
    const preferred = voices.find((v) => /en-IN/i.test(v.lang)) || voices.find((v) => /en-GB/i.test(v.lang)) || voices.find((v) => /^en/i.test(v.lang));
    if (preferred) utterance.voice = preferred;
    utterance.lang = preferred ? preferred.lang : 'en-IN';
    utterance.rate = 1.05;
    utterance.pitch = 0.92;
    timer = setTimeout(done, Math.min(90000, 3500 + text.length * 95));
    utterance.onend = done;
    utterance.onerror = done;
    try { window.speechSynthesis.speak(utterance); } catch (_) { done(); }
  }

  // ------------------------------------------------------------------ voice recognition
  const SpeechRecognitionCtor = NATIVE ? NativeSpeechRecognition : (window.SpeechRecognition || window.webkitSpeechRecognition || null);
  let wakeEnabled = false;
  let wakeRec = null;
  let wakePaused = false;
  let wakeRestartTimer = null;
  let wakeSeen = 0;
  let followUp = false;
  let followUpTimer = null;
  let pttRec = null;
  let pttActive = false;

  function syncWakeButton() {
    el.wakeToggle.classList.toggle('active', wakeEnabled);
    el.wakeToggle.setAttribute('aria-pressed', String(wakeEnabled));
    el.wakeToggle.title = wakeEnabled ? 'Hands-free wake word is on' : 'Toggle hands-free wake word';
  }

  function voiceUnsupportedNotice() {
    addMessage('system', 'Voice input is not supported in this browser. Try Chrome or Edge — typing works everywhere.', { error: true });
  }

  function setFollowUp(ms) {
    followUp = true;
    if (followUpTimer) clearTimeout(followUpTimer);
    followUpTimer = setTimeout(() => { followUp = false; followUpTimer = null; }, ms);
  }

  function clearFollowUp() {
    followUp = false;
    if (followUpTimer) { clearTimeout(followUpTimer); followUpTimer = null; }
  }

  function scheduleWakeRestart(delay) {
    if (wakeRestartTimer) clearTimeout(wakeRestartTimer);
    wakeRestartTimer = setTimeout(() => {
      if (wakeEnabled && !wakePaused && !pttActive && wakeRec) {
        try { wakeRec.start(); } catch (_) { /* already running */ }
      }
    }, delay);
  }

  function pauseWakeForSpeech() {
    if (!wakeEnabled) return;
    wakePaused = true;
    if (wakeRestartTimer) { clearTimeout(wakeRestartTimer); wakeRestartTimer = null; }
    if (wakeRec) { try { wakeRec.abort(); } catch (_) { /* ignore */ } }
  }

  function resumeWakeAfterSpeech() {
    if (!wakeEnabled) return;
    const wasPaused = wakePaused;
    wakePaused = false;
    if (wasPaused) scheduleWakeRestart(550);
  }

  function startWake() {
    if (!SpeechRecognitionCtor) {
      voiceUnsupportedNotice();
      wakeEnabled = false;
      syncWakeButton();
      return;
    }
    if (pttActive && pttRec) { try { pttRec.abort(); } catch (_) { /* ignore */ } pttActive = false; }
    wakeEnabled = true;
    wakePaused = false;
    wakeSeen = 0;
    syncWakeButton();
    if (!wakeRec) {
      wakeRec = new SpeechRecognitionCtor();
      wakeRec.continuous = true;
      wakeRec.interimResults = true;
      wakeRec.lang = 'en-IN';
      wakeRec.onstart = () => { wakeSeen = 0; };
      wakeRec.onresult = handleWakeResult;
      wakeRec.onerror = (event) => {
        if (event.error === 'not-allowed' || event.error === 'service-not-allowed') {
          wakeEnabled = false;
          syncWakeButton();
          addMessage('system', 'Microphone permission is needed for the hands-free wake word.', { error: true });
        }
      };
      wakeRec.onend = () => {
        wakeSeen = 0;
        if (wakeEnabled && !wakePaused && !pttActive) scheduleWakeRestart(350);
      };
    }
    try { wakeRec.start(); } catch (_) { /* ignore */ }
  }

  function stopWake() {
    wakeEnabled = false;
    wakePaused = false;
    if (wakeRestartTimer) { clearTimeout(wakeRestartTimer); wakeRestartTimer = null; }
    clearFollowUp();
    wakeSeen = 0;
    syncWakeButton();
    if (wakeRec) { try { wakeRec.stop(); } catch (_) { /* ignore */ } }
  }

  function handleWakeResult(event) {
    if (state.phase === 'thinking' || state.phase === 'speaking' || state.sending) return;
    let finalText = '';
    let interimText = '';
    for (let i = event.resultIndex; i < event.results.length; i++) {
      const result = event.results[i];
      const transcript = ((result[0] && result[0].transcript) || '').trim();
      if (!transcript) continue;
      if (result.isFinal) {
        if (i >= wakeSeen) {
          finalText += (finalText ? ' ' : '') + transcript;
          wakeSeen = i + 1;
        }
      } else if (i >= wakeSeen) {
        interimText += (interimText ? ' ' : '') + transcript;
      }
    }
    const fresh = (finalText + ' ' + interimText).trim();
    if (!fresh) return;

    if (followUp) {
      if (finalText.trim()) {
        clearFollowUp();
        wakeSeen = 0;
        el.input.value = '';
        sendMessage(finalText.trim());
        setFollowUp(30000);
      } else if (interimText.trim()) {
        el.input.value = interimText.trim();
      }
      return;
    }

    const match = fresh.match(/(?:^|\s)(?:hey\s+|ok\s+|okay\s+)?(?:aran|arun|aron|aaran|அரண்|அரன்)(?:[\s,.:;!?-]+(.*))?$/i);
    if (!match) return;
    state.wakeAt = performance.now();
    setFollowUp(15000);
    state.phase = 'listening';
    const rest = (match[1] || '').trim();
    if (finalText.trim() && rest) {
      clearFollowUp();
      wakeSeen = 0;
      el.input.value = '';
      sendMessage(rest);
      setFollowUp(30000);
    } else if (rest) {
      el.input.value = rest;
    }
  }

  function togglePushToTalk() {
    if (!SpeechRecognitionCtor) { voiceUnsupportedNotice(); return; }
    if (pttActive && pttRec) {
      try { pttRec.stop(); } catch (_) { /* ignore */ }
      pttActive = false;
      if (state.phase === 'listening') state.phase = 'idle';
      return;
    }
    if (wakeEnabled) stopWake();
    clearFollowUp();
    pttActive = true;
    state.wakeAt = performance.now();
    state.phase = 'listening';
    el.input.value = '';
    clearApprovalCards();

    const rec = new SpeechRecognitionCtor();
    pttRec = rec;
    let finalText = '';
    let interimText = '';
    rec.lang = 'en-IN';
    rec.continuous = false;
    rec.interimResults = true;
    rec.maxAlternatives = 1;
    rec.onresult = (event) => {
      finalText = '';
      interimText = '';
      for (let i = event.resultIndex; i < event.results.length; i++) {
        const transcript = (event.results[i][0] && event.results[i][0].transcript) || '';
        if (event.results[i].isFinal) finalText += transcript;
        else interimText += transcript;
      }
      if (interimText.trim()) el.input.value = interimText.trim();
    };
    rec.onerror = (event) => {
      if (event.error === 'not-allowed' || event.error === 'service-not-allowed') {
        addMessage('system', 'Microphone permission is needed for voice input.', { error: true });
      } else if (event.error === 'no-speech') {
        addMessage('system', "I didn't hear anything. Try again.", { error: true });
      }
    };
    rec.onend = () => {
      pttActive = false;
      if (state.phase === 'listening') state.phase = 'idle';
      const said = finalText.trim() || interimText.trim();
      if (said) {
        el.input.value = '';
        sendMessage(said);
      }
    };
    try { rec.start(); } catch (_) {
      pttActive = false;
      if (state.phase === 'listening') state.phase = 'idle';
    }
  }

  // ------------------------------------------------------------------ panels
  async function loadInfo() {
    try {
      const res = await fetch('/v1/info');
      if (!res.ok) throw new Error('HTTP ' + res.status);
      const info = await res.json();
      const providers = info.providers || [];
      el.enginePill.textContent = info.model ? `${info.model} · ${providers.length} engine${providers.length === 1 ? '' : 's'}` : 'offline-ready';
      el.enginePill.classList.remove('offline');
      el.enginePill.classList.add('online');
      el.enginePill.title = providers.length
        ? providers.map((p) => `${p.name}: ${p.model} @ ${p.base_url}`).join('\n')
        : 'No model providers configured — instant commands still work.';
    } catch (_) {
      el.enginePill.textContent = 'server offline';
      el.enginePill.classList.remove('online');
      el.enginePill.classList.add('offline');
    }
  }

  function renderList(container, items, render, emptyText) {
    container.replaceChildren();
    if (!items.length) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = emptyText;
      container.appendChild(empty);
      return;
    }
    for (const item of items) container.appendChild(render(item));
  }

  async function loadActivity() {
    try {
      const res = await fetch('/v1/actions?limit=50');
      if (!res.ok) throw new Error('HTTP ' + res.status);
      const data = await res.json();
      renderList(el.actionsList, data.actions || [], (a) => {
        const card = document.createElement('div');
        card.className = 'list-item';
        const meta = document.createElement('div');
        meta.className = 'meta';
        const left = document.createElement('span');
        left.className = 'tool-name';
        left.textContent = a.tool;
        const right = document.createElement('span');
        const when = a.ts ? new Date(a.ts * 1000).toLocaleTimeString() : '';
        right.textContent = `${a.channel || ''} · ${when}`;
        meta.append(left, right);
        const args = document.createElement('div');
        args.className = 'args';
        args.textContent = 'args: ' + (a.args || '{}');
        const result = document.createElement('div');
        result.className = 'result';
        result.textContent = '→ ' + (a.result || '');
        card.append(meta, args, result);
        return card;
      }, 'No actions yet. Tool calls will appear here.');
    } catch (err) {
      el.actionsList.replaceChildren();
      const item = document.createElement('div');
      item.className = 'empty';
      item.textContent = 'Could not load activity: ' + (err.message || err);
      el.actionsList.appendChild(item);
    }
  }

  async function loadMemory() {
    try {
      const [memRes, remRes] = await Promise.all([fetch('/v1/memory'), fetch('/v1/reminders')]);
      const memData = memRes.ok ? await memRes.json() : { facts: [] };
      const remData = remRes.ok ? await remRes.json() : { reminders: [] };
      renderList(el.memoryList, memData.facts || [], (fact) => {
        const card = document.createElement('div');
        card.className = 'list-item';
        const text = document.createElement('div');
        text.textContent = fact.fact;
        const del = document.createElement('button');
        del.type = 'button';
        del.className = 'del';
        del.textContent = 'Forget';
        del.addEventListener('click', async () => {
          del.disabled = true;
          try {
            const res = await fetch('/v1/memory/' + encodeURIComponent(fact.id), { method: 'DELETE' });
            if (!res.ok) throw new Error('HTTP ' + res.status);
            loadMemory();
          } catch (err) {
            del.disabled = false;
            addMessage('system', 'Could not delete memory: ' + (err.message || err), { error: true });
          }
        });
        card.append(text, del);
        return card;
      }, 'Nothing saved yet. Say “remember I live in …”.');
      renderList(el.reminderList, remData.reminders || [], (r) => {
        const card = document.createElement('div');
        card.className = 'list-item';
        const meta = document.createElement('div');
        meta.className = 'meta';
        const left = document.createElement('span');
        left.className = 'tool-name';
        left.textContent = r.when || '';
        meta.appendChild(left);
        const body = document.createElement('div');
        body.textContent = r.text;
        card.append(meta, body);
        return card;
      }, 'No upcoming reminders.');
    } catch (err) {
      el.memoryList.replaceChildren();
      const item = document.createElement('div');
      item.className = 'empty';
      item.textContent = 'Could not load memory: ' + (err.message || err);
      el.memoryList.appendChild(item);
    }
  }

  async function checkNotifications() {
    try {
      const res = await fetch('/v1/notifications');
      if (!res.ok) return;
      const data = await res.json();
      const reminders = data.reminders || [];
      for (const reminder of reminders.slice(0, 3)) {
        const text = 'Reminder: ' + reminder.text;
        addMessage('system', text);
        if (state.voiceEnabled && !state.sending && state.phase !== 'speaking') {
          state.wakeAt = performance.now();
          state.phase = 'speaking';
          speak(text, () => {
            if (state.phase === 'speaking') finishTurn(state.turnId);
          });
        }
      }
    } catch (_) { /* server may be restarting */ }
  }

  function switchTab(name) {
    document.querySelectorAll('.tab').forEach((tab) => {
      const active = tab.dataset.tab === name;
      tab.classList.toggle('active', active);
      tab.setAttribute('aria-selected', String(active));
    });
    el.chatTab.classList.toggle('hidden', name !== 'chat');
    el.activityTab.classList.toggle('hidden', name !== 'activity');
    el.memoryTab.classList.toggle('hidden', name !== 'memory');
    if (name === 'activity') loadActivity();
    if (name === 'memory') loadMemory();
  }

  function resetConversation() {
    state.history = [];
    state.conversationId = freshConversationId();
    state.phase = 'idle';
    state.toolsRunning = 0;
    state.toolCounts = new Map();
    updateToolChip();
    clearApprovalCards();
    el.messages.replaceChildren();
    welcomeMessage();
    el.input.value = '';
    autoResize();
    el.input.focus();
  }

  function toggleDemo() {
    state.demoActive = !state.demoActive;
    if (state.demoActive) {
      state.demoIndex = 0;
      state.demoState = DEMO_STATES[0];
      el.demoBtn.textContent = 'Stop demo';
      if (demoInterval) clearInterval(demoInterval);
      demoInterval = setInterval(() => {
        state.demoIndex = (state.demoIndex + 1) % DEMO_STATES.length;
        state.demoState = DEMO_STATES[state.demoIndex];
      }, 2400);
    } else {
      if (demoInterval) { clearInterval(demoInterval); demoInterval = null; }
      el.demoBtn.textContent = 'Orb demo';
    }
  }

  function updateVoiceButton() {
    el.voiceToggle.classList.toggle('active', state.voiceEnabled);
    el.voiceToggle.setAttribute('aria-pressed', String(state.voiceEnabled));
    el.voiceToggle.textContent = state.voiceEnabled ? '🔊' : '🔇';
    el.voiceToggle.title = state.voiceEnabled ? 'Spoken replies on' : 'Spoken replies off';
    try { localStorage.setItem('aran.voice', state.voiceEnabled ? '1' : '0'); } catch (_) { /* ignore */ }
  }

  function autoResize() {
    el.input.style.height = 'auto';
    el.input.style.height = Math.min(el.input.scrollHeight, 132) + 'px';
  }

  // ------------------------------------------------------------------ init
  function init() {
    el = {
      orbCanvas: $('#orb'),
      stateLabel: $('#stateLabel'),
      effortMeter: $('#effortMeter'),
      phaseText: $('#phaseText'),
      toolChip: $('#toolChip'),
      enginePill: $('#enginePill'),
      voiceToggle: $('#voiceToggle'),
      wakeToggle: $('#wakeToggle'),
      demoBtn: $('#demoBtn'),
      messages: $('#messages'),
      approvalSlot: $('#approvalSlot'),
      composer: $('#composer'),
      micBtn: $('#micBtn'),
      input: $('#input'),
      sendBtn: $('#sendBtn'),
      chatTab: $('#chatTab'),
      activityTab: $('#activityTab'),
      memoryTab: $('#memoryTab'),
      actionsList: $('#actionsList'),
      memoryList: $('#memoryList'),
      reminderList: $('#reminderList'),
      refreshActivity: $('#refreshActivity'),
      refreshMemory: $('#refreshMemory'),
      newChatBtn: $('#newChatBtn'),
    };

    try { state.voiceEnabled = localStorage.getItem('aran.voice') !== '0'; } catch (_) { state.voiceEnabled = true; }
    state.conversationId = freshConversationId();

    orb = new Orb(el.orbCanvas);
    orb.start();

    // Wrap the orb's own rAF? Use a separate lightweight rAF loop to resolve state each frame.
    const stateLoop = () => {
      orbFrameHook();
      requestAnimationFrame(stateLoop);
    };
    requestAnimationFrame(stateLoop);

    updateVoiceButton();
    syncWakeButton();

    if (NATIVE) {
      const gear = document.createElement('button');
      gear.type = 'button';
      gear.id = 'settingsBtn';
      gear.className = 'icon-btn';
      gear.title = 'Settings';
      gear.setAttribute('aria-label', 'Settings');
      gear.textContent = '⚙';
      gear.addEventListener('click', () => { try { window.AranNative.openSettings(); } catch (_) { /* ignore */ } });
      el.voiceToggle.parentNode.insertBefore(gear, el.voiceToggle);
    }

    el.composer.addEventListener('submit', (event) => {
      event.preventDefault();
      sendMessage(el.input.value);
    });
    el.input.addEventListener('input', autoResize);
    el.input.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' && !event.shiftKey) {
        event.preventDefault();
        sendMessage(el.input.value);
      }
    });
    el.micBtn.addEventListener('click', togglePushToTalk);
    el.voiceToggle.addEventListener('click', () => {
      state.voiceEnabled = !state.voiceEnabled;
      updateVoiceButton();
      if (!state.voiceEnabled) {
        stopSpeech();
        if (state.phase === 'speaking') finishTurn(state.turnId);
      }
    });
    el.wakeToggle.addEventListener('click', () => {
      if (wakeEnabled) stopWake();
      else startWake();
    });
    el.demoBtn.addEventListener('click', toggleDemo);
    el.newChatBtn.addEventListener('click', resetConversation);
    el.refreshActivity.addEventListener('click', loadActivity);
    el.refreshMemory.addEventListener('click', loadMemory);
    document.querySelectorAll('.tab').forEach((tab) => {
      tab.addEventListener('click', () => switchTab(tab.dataset.tab));
    });
    document.addEventListener('keydown', (event) => {
      if (event.key === 'Escape') {
        stopSpeech();
        if (state.phase === 'speaking') finishTurn(state.turnId);
      }
    });
    window.addEventListener('beforeunload', () => {
      if (wakeEnabled) stopWake();
    });

    welcomeMessage();
    loadInfo();
    setInterval(loadInfo, 60000);
    setTimeout(checkNotifications, 2500);
    setInterval(checkNotifications, 20000);
    el.input.focus();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
