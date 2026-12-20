// End-to-end check of docs/sweep without a phone: a fake WebXR session moves the phone
// along a figure of eight, and a fake stereo microphone plays a steady hiss whose two
// channels are delayed as the phone's bottom and top mics would hear it.
// Run:  (cd docs && python3 -m http.server 8811) &  node tests/sweep_e2e.js
const { chromium } = require('playwright');
const URL = process.env.SWEEP_URL || 'http://localhost:8811/sweep/';

const mock = () => {
  const SRC = [0.35, 1.0, -1.6], C = 343, SP = 0.15, T = 14000;
  const qmul = (a, b) => [a[3]*b[0]+a[0]*b[3]+a[1]*b[2]-a[2]*b[1], a[3]*b[1]-a[0]*b[2]+a[1]*b[3]+a[2]*b[0], a[3]*b[2]+a[0]*b[1]-a[1]*b[0]+a[2]*b[3], a[3]*b[3]-a[0]*b[0]-a[1]*b[1]-a[2]*b[2]];
  const qx = t => [Math.sin(t/2), 0, 0, Math.cos(t/2)], qz = t => [0, 0, Math.sin(t/2), Math.cos(t/2)];
  let t0 = null;
  const pose = now => {
    const u = t0 === null ? 0 : 2 * Math.PI * Math.min(1, (now - t0) / T);
    const pos = [0.5*Math.sin(u), 1.3 + 0.25*Math.sin(2*u), 0.1*Math.cos(u)];
    const r = 60*Math.PI/180*Math.sin(u/2)**2, p = 25*Math.PI/180*Math.sin(3*u);
    const axis = (() => { const a = [Math.sin(r), Math.cos(r), 0]; return [a[0], a[1]*Math.cos(p), -a[1]*Math.sin(p)]; })();
    return { pos, q: qmul(qx(-p), qz(-r)), axis };
  };
  window.__mockPose = pose;
  // fake stereo mic
  const ac = new AudioContext();
  const buf = ac.createBuffer(1, ac.sampleRate * 4, ac.sampleRate), d = buf.getChannelData(0);
  for (let i = 0; i < d.length; i++) d[i] = Math.random() * 2 - 1;
  const src = ac.createBufferSource(); src.buffer = buf; src.loop = true;
  const dl = [ac.createDelay(1), ac.createDelay(1)], g = [ac.createGain(), ac.createGain()], mg = ac.createChannelMerger(2), dest = ac.createMediaStreamDestination();
  dest.channelCount = 2;
  for (let k = 0; k < 2; k++) { src.connect(dl[k]); dl[k].connect(g[k]); g[k].connect(mg, 0, k); }
  mg.connect(dest); src.start();
  const setMics = now => {
    const { pos, axis } = pose(now), mid = pos.map((v, i) => v - 0.06*axis[i]);
    [-1, 1].forEach((s, k) => { const m = mid.map((v, i) => v + s*SP/2*axis[i]), dd = Math.hypot(...m.map((v, i) => v - SRC[i]));
      dl[k].delayTime.setValueAtTime(0.01 + dd / C, ac.currentTime); g[k].gain.setValueAtTime(0.3 / dd, ac.currentTime); });
  };
  navigator.mediaDevices.getUserMedia = async () => { await ac.resume(); setMics(performance.now()); return dest.stream; };
  // fake WebXR
  window.XRWebGLLayer = class { constructor() { this.framebuffer = null; } };
  const listeners = {};
  const session = {
    renderState: { baseLayer: null },
    updateRenderState: async o => { session.renderState.baseLayer = o.baseLayer; },
    requestReferenceSpace: async () => ({}),
    addEventListener: (e, f) => { listeners[e] = f; },
    end: async () => { listeners.end && listeners.end(); },
    requestAnimationFrame: cb => setTimeout(() => {
      const now = performance.now(); if (t0 === null) t0 = now; setMics(now);
      const { pos, q } = pose(now);
      cb(now, { getViewerPose: () => ({ transform: { position: { x: pos[0], y: pos[1], z: pos[2] }, orientation: { x: q[0], y: q[1], z: q[2], w: q[3] } },
        views: [{ projectionMatrix: [1,0,0,0, 0,1,0,0, 0,0,-1,-1, 0,0,-0.2,0], transform: { inverse: { matrix: [1,0,0,0, 0,1,0,0, 0,0,1,0, -pos[0],-pos[1],-pos[2],1] } } }] }) });
    }, 16),
  };
  Object.defineProperty(navigator, 'xr', { configurable: true, value: { isSessionSupported: async () => true, requestSession: async () => session } });
  localStorage.setItem('soundloc-phone-cal', JSON.stringify({ spacing: 0.15, offset: 0 }));
  window.__SRC = SRC;
};

(async () => {
  const b = await chromium.launch({ args: ['--autoplay-policy=no-user-gesture-required'] });
  const p = await (await b.newContext({ viewport: { width: 412, height: 915 } })).newPage();
  const errs = []; p.on('pageerror', e => errs.push(e.message));
  await p.addInitScript(mock);
  await p.goto(URL);
  await p.click('#start');
  await p.waitForSelector('#ready:not([hidden])');
  await p.waitForTimeout(2200);                       // stereo check
  await p.click('#arstart');
  await p.waitForFunction(() => !document.getElementById('locate').disabled, null, { timeout: 30000 });
  await p.waitForTimeout(6000);                       // finish the figure of eight
  await p.click('#locate');
  await p.waitForFunction(() => window.__sweep.result, null, { timeout: 30000 });
  const out = await p.evaluate(() => { const S = window.__sweep, r = S.result, e = Math.hypot(...r.point.map((v, i) => v - window.__SRC[i]));
    // how far the cones measured live are from the true ones
    let se = 0, n = 0;
    for (const m of S.meas) { if (!m.cands.length) continue; const mid = m.pos.map((v, i) => v - 0.06*m.axis[i]);
      const b = mid.map((v, i) => v - 0.075*m.axis[i]), t = mid.map((v, i) => v + 0.075*m.axis[i]);
      const pred = (Math.hypot(...b.map((v, i) => v - window.__SRC[i])) - Math.hypot(...t.map((v, i) => v - window.__SRC[i]))) / 0.15;
      se += Math.min(...m.cands.map(c => Math.abs(c.cos - pred))) ** 2; n++; }
    return { error_m: e, spread_m: r.spread, windows: S.meas.length, rms_cos_err: Math.sqrt(se / n), stereo: S.stereo, fs: S.fs,
      marker: !document.getElementById('marker').hidden || !document.getElementById('edge').hidden, say: document.getElementById('say').textContent }; });
  await p.screenshot({ path: process.env.SHOT || 'sweep_e2e.png' });
  console.log(JSON.stringify(out), 'errors:', errs);
  await b.close();
  if (errs.length || !(out.error_m < 0.15)) process.exit(1);
})();
