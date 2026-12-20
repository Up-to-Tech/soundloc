// SoundLoc Sweep: the maths, shared by the page and the tests.
// Same algorithm as soundloc/sweep.py: per-window GCC candidates, then a robust
// triangulation of cones from known phone poses.
(function (root) {
  'use strict';
  const C = 343;

  function fft(re, im, inv) {
    const n = re.length;
    for (let i = 1, j = 0; i < n; i++) {
      let b = n >> 1;
      for (; j & b; b >>= 1) j ^= b;
      j ^= b;
      if (i < j) { let t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
    }
    for (let len = 2; len <= n; len <<= 1) {
      const a = (inv ? 2 : -2) * Math.PI / len, wr = Math.cos(a), wi = Math.sin(a), h = len >> 1;
      for (let i = 0; i < n; i += len) {
        let cr = 1, ci = 0;
        for (let k = 0; k < h; k++) {
          const p = i + k, q = p + h, tr = re[q] * cr - im[q] * ci, ti = re[q] * ci + im[q] * cr;
          re[q] = re[p] - tr; im[q] = im[p] - ti; re[p] += tr; im[p] += ti;
          const t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t;
        }
      }
    }
    if (inv) for (let i = 0; i < n; i++) { re[i] /= n; im[i] /= n; }
  }

  // Stereo window -> [{cos, w}], up to k candidates.  tau = t_ch0 - t_ch1,
  // cos = C * (tau - offset) / spacing (sign of spacing from calibration).
  function windowCandidates(x0, x1, fs, spacing, offset, opt) {
    opt = opt || {};
    const k = opt.k || 3, lo = opt.lo || 200, hi = opt.hi || 8000, U = opt.upsample || 8,
      beta = opt.beta || 0.8, rel = opt.rel || 0.5;
    const n = x0.length;
    let m = 1; while (m < 2 * n) m *= 2;
    const ar = new Float64Array(m), ai = new Float64Array(m), br = new Float64Array(m), bi = new Float64Array(m);
    for (let i = 0; i < n; i++) { const w = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (n - 1)); ar[i] = x0[i] * w; br[i] = x1[i] * w; }
    fft(ar, ai); fft(br, bi);
    const M = m * U, re = new Float64Array(M), im = new Float64Array(M);
    const f0 = Math.ceil(lo / fs * m), f1 = Math.floor(Math.min(hi, fs / 2 - 1) / fs * m);
    for (let f = f0; f <= f1; f++) {
      const cr = ar[f] * br[f] + ai[f] * bi[f], ci = ai[f] * br[f] - ar[f] * bi[f];
      const g = 1 / (Math.pow(Math.hypot(cr, ci), beta) + 1e-12);
      re[f] = cr * g; im[f] = ci * g; re[M - f] = cr * g; im[M - f] = -ci * g;
    }
    fft(re, im, true);
    const span = Math.abs(spacing) / C * 1.1;
    const l0 = Math.floor((offset - span) * fs * U), l1 = Math.ceil((offset + span) * fs * U);
    const v = []; for (let l = l0; l <= l1; l++) v.push(re[((l % M) + M) % M]);
    let mx = -Infinity; for (const y of v) mx = Math.max(mx, y);
    if (!(mx > 0)) return [];
    const peaks = [];
    for (let i = 1; i < v.length - 1; i++) if (v[i] >= v[i - 1] && v[i] > v[i + 1]) peaks.push(i);
    peaks.sort((a, b) => v[b] - v[a]);
    const out = [];
    for (const i of peaks.slice(0, k)) {
      if (v[i] < rel * v[peaks[0]]) break;
      const y0 = v[i - 1], y1 = v[i], y2 = v[i + 1], d = y0 - 2 * y1 + y2;
      const li = l0 + i + (d < 0 ? 0.5 * (y0 - y2) / d : 0), tau = li / (fs * U);
      out.push({ cos: Math.max(-1.05, Math.min(1.05, C * (tau - offset) / spacing)), w: v[i] });
    }
    return out;
  }

  // Gated GCC-PHAT for one impulsive sound (finger snaps for calibration).
  function snapTdoa(a, b, na, nb, fs) {
    const hp = x => { const y = new Float64Array(x.length); for (let i = 1; i < x.length; i++) y[i] = x[i] - x[i - 1]; return y; };
    const first = (x, noise) => {
      let e = 0; for (const v of noise) e += v * v; const sd = Math.sqrt(e / Math.max(1, noise.length));
      let pk = 0; for (const v of x) pk = Math.max(pk, Math.abs(v));
      const th = Math.max(6 * sd, 0.15 * pk); for (let i = 0; i < x.length; i++) if (Math.abs(x[i]) >= th) return i; return 0;
    };
    const A = hp(a), B = hp(b), ia = first(A, hp(na)), ib = first(B, hp(nb)), pre = Math.round(0.002 * fs), post = Math.round(0.010 * fs), tp = 24;
    const g = (x, i0) => { const y = new Float64Array(x.length), s = Math.max(0, i0 - pre), e = Math.min(x.length, i0 + post); for (let i = s; i < e; i++) y[i] = x[i] * Math.min(1, (i - s + 1) / tp, (e - i) / tp); return y; };
    const ga = g(A, ia), gb = g(B, ib);
    let n = 1; while (n < 2 * a.length) n *= 2;
    const ar = new Float64Array(n), ai = new Float64Array(n), br = new Float64Array(n), bi = new Float64Array(n);
    ar.set(ga); br.set(gb); fft(ar, ai); fft(br, bi);
    const U = 16, M = n * U, re = new Float64Array(M), im = new Float64Array(M), lo = Math.ceil(400 / fs * n), hi = Math.floor(Math.min(8000, fs / 2 - 1) / fs * n);
    for (let f = lo; f <= hi; f++) { const cr = ar[f] * br[f] + ai[f] * bi[f], ci = ai[f] * br[f] - ar[f] * bi[f], mm = Math.hypot(cr, ci) + 1e-12; re[f] = cr / mm; im[f] = ci / mm; re[M - f] = cr / mm; im[M - f] = -ci / mm; }
    fft(re, im, true);
    const L = Math.ceil(0.35 / C * fs * U); let k = -L, bv = -1e9;
    for (let q = -L; q <= L; q++) { const v = re[(q + M) % M]; if (v > bv) { bv = v; k = q; } }
    const y0 = re[(k - 1 + M) % M], y2 = re[(k + 1 + M) % M], d = y0 - 2 * bv + y2;
    return { tau: (k + (d < 0 ? 0.5 * (y0 - y2) / d : 0)) / (fs * U), peak: bv };
  }

  // ---------------------------------------------------------------- geometry
  const add = (a, b) => [a[0] + b[0], a[1] + b[1], a[2] + b[2]];
  const scl = (a, s) => [a[0] * s, a[1] * s, a[2] * s];
  const sub = (a, b) => [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
  const norm = a => Math.hypot(a[0], a[1], a[2]);
  const unit = a => scl(a, 1 / norm(a));

  // Quaternion [x,y,z,w] rotates v.
  function qrot(q, v) {
    const [x, y, z, w] = q, ix = w * v[0] + y * v[2] - z * v[1], iy = w * v[1] + z * v[0] - x * v[2],
      iz = w * v[2] + x * v[1] - y * v[0], iw = -x * v[0] - y * v[1] - z * v[2];
    return [ix * w + iw * -x + iy * -z - iz * -y, iy * w + iw * -y + iz * -x - ix * -z, iz * w + iw * -z + ix * -y - iy * -x];
  }

  // Build the solver's data from measurements [{pos, axis, cands:[{cos,w}]}].
  function prepare(meas, spacing, centreOffset) {
    const co = centreOffset == null ? -0.06 : centreOffset, s = Math.abs(spacing) / 2;
    const rows = [];
    for (const m of meas) {
      if (!m.cands || !m.cands.length) continue;
      const a = unit(m.axis), mid = add(m.pos, scl(a, co));
      let top = 0; for (const c of m.cands) top = Math.max(top, c.w);
      rows.push({ b: sub(mid, scl(a, s)), t: add(mid, scl(a, s)), c: m.cands.map(c => c.cos), w: m.cands.map(c => c.w / top), pos: m.pos });
    }
    return { rows, s2: Math.abs(spacing) };
  }

  function score(P, x, sigma) {
    const k = 1 / (2 * sigma * sigma); let s = 0;
    for (const r of P.rows) {
      const db = Math.hypot(x[0] - r.b[0], x[1] - r.b[1], x[2] - r.b[2]),
        dt = Math.hypot(x[0] - r.t[0], x[1] - r.t[1], x[2] - r.t[2]), pred = (db - dt) / P.s2;
      let best = 0;
      for (let q = 0; q < r.c.length; q++) { const e = pred - r.c[q], v = r.w[q] * Math.exp(-e * e * k); if (v > best) best = v; }
      s += best;
    }
    return s;
  }

  function nelderMead(f, x0, step, iters) {
    let S = [x0.slice()];
    for (let i = 0; i < 3; i++) { const p = x0.slice(); p[i] += step; S.push(p); }
    let F = S.map(f);
    for (let it = 0; it < iters; it++) {
      const o = [0, 1, 2, 3].sort((a, b) => F[a] - F[b]); S = o.map(i => S[i]); F = o.map(i => F[i]);
      if (Math.abs(F[3] - F[0]) < 1e-7 && norm(sub(S[3], S[0])) < 1e-4) break;
      const c = [0, 1, 2].reduce((a, i) => add(a, scl(S[i], 1 / 3)), [0, 0, 0]);
      const xr = add(c, sub(c, S[3])), fr = f(xr);
      if (fr < F[0]) { const xe = add(c, scl(sub(c, S[3]), 2)), fe = f(xe); if (fe < fr) { S[3] = xe; F[3] = fe; } else { S[3] = xr; F[3] = fr; } }
      else if (fr < F[2]) { S[3] = xr; F[3] = fr; }
      else {
        const xc = add(c, scl(sub(S[3], c), 0.5)), fc = f(xc);
        if (fc < F[3]) { S[3] = xc; F[3] = fc; }
        else for (let i = 1; i < 4; i++) { S[i] = add(S[0], scl(sub(S[i], S[0]), 0.5)); F[i] = f(S[i]); }
      }
    }
    const i = F.indexOf(Math.min(...F)); return { x: S[i], f: F[i] };
  }

  function sphere(n) {
    const o = [];
    for (let i = 0; i < n; i++) { const ph = Math.acos(1 - 2 * (i + 0.5) / n), th = Math.PI * (1 + Math.sqrt(5)) * (i + 0.5); o.push([Math.cos(th) * Math.sin(ph), Math.sin(th) * Math.sin(ph), Math.cos(ph)]); }
    return o;
  }

  // Triangulate.  Returns {point, distance, spread, ambiguity, used}.
  function solve(meas, spacing, opt) {
    opt = opt || {};
    const sigma = opt.sigma || 0.05, rMax = opt.rMax || 8, P = prepare(meas, spacing, opt.centreOffset);
    if (P.rows.length < 6) return null;
    const centre = P.rows.reduce((a, r) => add(a, scl(r.pos, 1 / P.rows.length)), [0, 0, 0]);
    const U = sphere(opt.nDir || 1500), R = []; const nR = 36;
    for (let i = 0; i < nR; i++) R.push(0.15 * Math.pow(rMax / 0.15, i / (nR - 1)));
    const cand = [];
    for (const r of R) for (const u of U) { const x = add(centre, scl(u, r)); cand.push([score(P, x, sigma * 2), x]); }
    cand.sort((a, b) => b[0] - a[0]);
    const seeds = [];
    for (const [, x] of cand) { if (seeds.every(s => norm(sub(s, x)) > 0.4)) seeds.push(x); if (seeds.length === 6) break; }
    const neg = (Q, x) => norm(sub(x, centre)) > rMax ? 0 : -score(Q, x, sigma);   // stay within rMax
    const best = seeds.map(s => { const r = nelderMead(x => neg(P, x), s, 0.05, 600); return [-r.f, r.x]; }).sort((a, b) => b[0] - a[0]);
    const [top, x] = best[0];
    let amb = 0; for (const [v, p] of best.slice(1)) if (norm(sub(p, x)) > 0.4) amb = Math.max(amb, v / top);
    // spread: re-solve from the best point with windows drawn at random (bootstrap);
    // twice the RMS shift is roughly a 95% radius.
    let seed = 12345; const rnd = () => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return seed / 0x7fffffff; };
    let ss = 0;
    for (let b = 0; b < 10; b++) {
      const Q = { rows: P.rows.map(() => P.rows[Math.floor(rnd() * P.rows.length)]), s2: P.s2 };
      const r = nelderMead(p => neg(Q, p), x, 0.03, 300); const d = sub(r.x, x); ss += d[0] * d[0] + d[1] * d[1] + d[2] * d[2];
    }
    const spread = 2 * Math.sqrt(ss / 10);
    return { point: x, distance: norm(sub(x, centre)), spread, ambiguity: amb, score: top / P.rows.length, used: P.rows.length, centre };
  }

  // ---------------------------------------------------------------- demo
  // A synthetic sweep: a steady fan-like noise 1.6 m away, direct sound plus a floor
  // echo, two mics 15 cm apart, tracking noise of 1 cm and 1 degree.
  function demoSweep(opt) {
    opt = opt || {};
    const fs = 48000, n = 4096, spacing = 0.15, N = opt.windows || 120;
    let seed = opt.seed || 7; const rnd = () => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return seed / 0x7fffffff; };
    const g = () => Math.sqrt(-2 * Math.log(rnd() + 1e-12)) * Math.cos(2 * Math.PI * rnd());
    const src = opt.src || [0.35, 1.0, -1.6];            // WebXR frame: y up, -z ahead
    const meas = [], path = [];
    for (let i = 0; i < N; i++) {
      const u = 2 * Math.PI * i / (N - 1);
      const pos = [0.5 * Math.sin(u), 1.3 + 0.25 * Math.sin(2 * u), 0.1 * Math.cos(u)];
      const roll = 60 * Math.PI / 180 * Math.sin(u / 2) ** 2, pitch = 25 * Math.PI / 180 * Math.sin(3 * u);
      let a = [Math.sin(roll), Math.cos(roll), 0];
      a = unit([a[0], a[1] * Math.cos(pitch), -a[1] * Math.sin(pitch)]);
      const mid = add(pos, scl(a, -0.06)), mb = sub(mid, scl(a, spacing / 2)), mt = add(mid, scl(a, spacing / 2));
      const img = [src[0], -src[1], src[2]];            // floor at y = 0
      const m = 2 * n, re0 = new Float64Array(m), im0 = new Float64Array(m), re1 = new Float64Array(m), im1 = new Float64Array(m);
      for (let f = 1; f < m / 2; f++) {
        const sr = g(), si = g(), w = 2 * Math.PI * f / m * fs;
        for (const [mic, re, im] of [[mb, re0, im0], [mt, re1, im1]]) {
          let r = 0, q = 0;
          for (const [p, gain] of [[src, 1], [img, 0.5]]) { const d = norm(sub(p, mic)), ph = -w * d / C, amp = gain / d; r += amp * Math.cos(ph); q += amp * Math.sin(ph); }
          re[f] = sr * r - si * q; im[f] = sr * q + si * r; re[m - f] = re[f]; im[m - f] = -im[f];
        }
      }
      fft(re0, im0, true); fft(re1, im1, true);
      const x0 = new Float64Array(n), x1 = new Float64Array(n); let e = 0;
      for (let k = 0; k < n; k++) { x0[k] = re0[k + n / 2]; x1[k] = re1[k + n / 2]; e += x0[k] * x0[k]; }
      const sd = Math.sqrt(e / n) * 0.1;
      for (let k = 0; k < n; k++) { x0[k] += g() * sd; x1[k] += g() * sd; }
      const cands = windowCandidates(x0, x1, fs, spacing, 0);   // ch0 bottom, ch1 top
      const pn = add(pos, [g() * 0.01, g() * 0.01, g() * 0.01]), an = unit(add(a, scl([g(), g(), g()], Math.PI / 180)));
      meas.push({ pos: pn, axis: an, cands }); path.push(pos);
    }
    return { meas, spacing, src, path };
  }

  const api = { C, fft, windowCandidates, snapTdoa, qrot, prepare, score, solve, demoSweep, sphere, unit, norm, sub, add, scl };
  if (typeof module !== 'undefined' && module.exports) module.exports = api; else root.SweepCore = api;
})(typeof globalThis !== 'undefined' ? globalThis : this);
