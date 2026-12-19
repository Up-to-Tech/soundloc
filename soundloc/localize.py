"""Source localisation: coarse-to-fine SRP-PHAT followed by robust TDOA least squares.

Two geometries are supported:

* ``mode="3d"``  – distributed microphones around/inside the space; returns x, y, z.
* ``mode="direction"`` – a compact array (e.g. miniDSP UMA-16); returns azimuth /
  elevation (far field).  Useful as a DIY acoustic camera.
* ``mode="finder"`` – the same compact array held in the hand: direction first, then
  the distance along that direction from the curvature of the wavefront, which a
  13 cm array can measure out to about 1.5 m.  Coordinates are in the device frame.
"""
from __future__ import annotations

import itertools
from dataclasses import dataclass, field, asdict

import numpy as np
from scipy.optimize import least_squares, minimize

from .dsp import GCCBank, first_arrivals, gate, spectral_flatness


@dataclass
class Fix:
    position: list            # [x, y, z] metres (3d) or unit vector (direction)
    error_m: float            # 1-sigma radius estimate (metres; degrees in direction mode)
    confidence: float         # 0..1 share of mic pairs agreeing with the solution
    srp: float                # normalised steered response power at the peak
    pairs_used: int
    pairs_total: int
    mics_suspect: list = field(default_factory=list)   # mics that look non-line-of-sight
    method: str = "srp-phat"
    flatness: float | None = None
    azimuth_deg: float | None = None
    elevation_deg: float | None = None
    range_m: float | None = None       # finder mode: distance, when it can be measured
    range_err_m: float | None = None

    def to_dict(self):
        d = asdict(self)
        d["position"] = [round(float(v), 4) for v in self.position]
        for k in ("error_m", "confidence", "srp"):
            d[k] = round(float(d[k]), 4)
        return d


class Localizer:
    def __init__(self, mics, fs: float, c: float = 343.0, bounds=None, band=(200.0, 8000.0),
                 mode: str = "3d", coarse_step: float = 0.25, fine_step: float = 0.04,
                 beta: float = 1.0, upsample: int = 4, candidates: int = 24, gate_ms: float = 10.0,
                 robust_drop: int | None = None, facing=None):
        self.candidates = candidates
        self.tonal_flatness = 0.05
        self.gate_ms = gate_ms
        self.mics = np.asarray(mics, dtype=float)
        self.M = len(self.mics)
        self.fs, self.c, self.band, self.mode = fs, c, band, mode
        self.beta, self.upsample = beta, upsample
        self.coarse_step, self.fine_step = coarse_step, fine_step
        self.pairs = list(itertools.combinations(range(self.M), 2))
        # Trimmed SRP: ignore the K mics that agree least with a candidate point.  A mic
        # whose direct path is blocked (shelf, wall, machine) hears a reflection first
        # and would otherwise drag the solution towards a compromise.
        # Off by default: in simulation precedence gating handled blocked mics better,
        # and trimming lets reverberant ghosts drop their worst mics too.
        if robust_drop is None:
            robust_drop = 0
        self.robust_drop = robust_drop
        self.consensus_retry = 0.75
        self.pi = np.array([p[0] for p in self.pairs])
        self.pj = np.array([p[1] for p in self.pairs])
        self.incidence = np.zeros((len(self.pairs), self.M), dtype=np.float32)
        self.incidence[np.arange(len(self.pairs)), self.pi] = 1
        self.incidence[np.arange(len(self.pairs)), self.pj] = 1
        dist = np.linalg.norm(self.mics[self.pi] - self.mics[self.pj], axis=1)
        self.max_tau = dist / c * 1.02 + 2e-4
        if bounds is None:
            lo = self.mics.min(0) - 1.0
            hi = self.mics.max(0) + 1.0
            lo[2] = max(lo[2], 0.0)
            bounds = [lo.tolist(), hi.tolist()]
        self.bounds = np.asarray(bounds, dtype=float)
        self.max_range = 3.0
        if mode == "finder" and facing is None:
            facing = [0.0, 1.0, 0.0]          # device frame: x right, y forward, z up
        if mode == "3d":
            self.coarse_grid = self._box_grid(self.bounds[0], self.bounds[1], coarse_step)
        else:
            g = _fibonacci_sphere(6000)
            self.facing = None if facing is None else np.asarray(facing, float) / np.linalg.norm(facing)
            if self.facing is not None:   # planar arrays cannot tell front from back
                g = g[g @ self.facing >= -0.05]
            self.coarse_grid = g

    # ------------------------------------------------------------------ helpers
    @staticmethod
    def _box_grid(lo, hi, step):
        axes = [np.arange(lo[k], hi[k] + 1e-9, step) if hi[k] - lo[k] > 1e-9 else np.array([lo[k]])
                for k in range(3)]
        g = np.stack(np.meshgrid(*axes, indexing="ij"), -1).reshape(-1, 3)
        return g

    def window_seconds(self) -> float:
        """Recommended analysis window after the onset (direct path to every mic + margin)."""
        return float(self.max_tau.max()) + 0.025

    def tdoa(self, pts: np.ndarray, near: bool | None = None) -> np.ndarray:
        """Predicted tau_ij for points (N,3) -> (N,P)."""
        if near is None:
            near = self.mode == "3d"
        if near:
            d = np.linalg.norm(pts[:, None, :] - self.mics[None, :, :], axis=2)
            return (d[:, self.pi] - d[:, self.pj]) / self.c
        # far field: pts are unit direction vectors toward the source
        proj = pts @ self.mics.T
        return -(proj[:, self.pi] - proj[:, self.pj]) / self.c

    def srp(self, pts, bank, curves=None, chunk=20000, near=None):
        if curves is None:
            curves = bank.raw_stack if hasattr(bank, "raw_stack") else bank.stack()
        out = np.empty(len(pts))
        for s in range(0, len(pts), chunk):
            v = bank.lookup(self.tdoa(pts[s:s + chunk], near), curves)
            out[s:s + chunk] = self._combine(v)
        return out

    def _combine(self, v):
        """(N, P) pair values -> (N,) score: mean over pairs, minus the worst mics."""
        if self.mode != "3d" or self.robust_drop == 0:
            return v.mean(1)
        keep = np.ones((len(v), self.M), dtype=bool)
        rows = np.arange(len(v))
        inc = self.incidence
        for _ in range(self.robust_drop):
            w = (keep[:, self.pi] & keep[:, self.pj]).astype(v.dtype)
            per_mic = (v * w) @ inc
            cnt = w @ inc
            score = np.where(keep, per_mic / np.maximum(cnt, 1), np.inf)
            keep[rows, np.argmin(score, axis=1)] = False
        w = keep[:, self.pi] & keep[:, self.pj]
        return (v * w).sum(1) / np.maximum(w.sum(1), 1)

    # ------------------------------------------------------------------ main
    def locate(self, x: np.ndarray, noise: np.ndarray | None = None) -> Fix:
        """x: (n, M) window starting a few ms before the event onset.
        noise: optional (k, M) background audio recorded just before the event."""
        # Precedence gating: keep only the first gate_ms after each mic's own first
        # arrival, so late reflections cannot form "ghost" correlation peaks.  Needs a
        # background-noise sample to find arrivals reliably.
        x_raw = x
        if self.gate_ms > 0 and noise is not None and len(noise) > len(x) // 4:
            idx, _ = first_arrivals(x, self.fs, noise, self.band)
            x = gate(x, idx, self.fs, post_ms=self.gate_ms)
        bank = GCCBank(x, self.fs, self.pairs, self.max_tau, self.band, self.beta, self.upsample, noise)
        bank.raw_stack = bank.stack()
        if self.mode == "direction":
            return self._locate_direction(bank)
        if self.mode == "finder":
            return self._locate_finder(bank)
        flat = spectral_flatness(x_raw, self.fs, self.band)
        if flat < self.tonal_flatness:
            # Tonal sound (beeper, smoke alarm): cross-correlation repeats every period,
            # so use first-arrival times (the onset is unambiguous) instead.
            fix = self._locate_onsets(x_raw, noise)
            fix.method = "onset"
            fix.flatness = flat
            return fix

        # 1-2. exact global search: branch and bound on the steered response power.
        # A max-filtered GCC (filter half-width = largest lag change inside a cell) gives
        # an upper bound of SRP over the whole cell; the raw SRP at the cell centre is a
        # lower bound.  Cells whose upper bound is below the best lower bound are pruned.
        # Plain SRP first.  If few mic pairs agree with it (typical when some mics have
        # no line of sight), also solve with the worst mics trimmed and keep the
        # solution that more pairs agree with (consensus, as in RANSAC).
        drop = self.robust_drop
        self.robust_drop = 0
        try:
            fix = self._solve(bank)
            if drop and fix.confidence < self.consensus_retry:
                self.robust_drop = drop
                alt = self._solve(bank)
                alt.method = "srp-phat-trimmed"
                if alt.pairs_used > fix.pairs_used + 1:
                    fix = alt
        finally:
            self.robust_drop = drop
        return fix

    def _solve(self, bank) -> Fix:
        best_p, best_v = self._branch_and_bound(bank)
        res = minimize(lambda p: -self.srp(p[None], bank)[0], best_p, method="Nelder-Mead",
                       options=dict(xatol=3e-4, fatol=1e-7, maxiter=200,
                                    initial_simplex=best_p + np.vstack([np.zeros(3), np.eye(3) * 0.004])))
        if -res.fun > best_v:
            best_p, best_v = res.x, -res.fun
        p_srp = np.clip(best_p, self.bounds[0], self.bounds[1])
        return self._refine_tdoa(bank, p_srp, best_v)

    def _branch_and_bound(self, bank, min_step=0.004, max_cells=12000):
        cells, step = self.coarse_grid.astype(np.float32), self.coarse_step
        lb, best = -np.inf, None
        self.last_search = []
        octs = np.array([[i, j, k] for i in (-1, 1) for j in (-1, 1) for k in (-1, 1)], np.float32)
        raw_stack = bank.raw_stack
        while True:
            h = step * np.sqrt(3) / 2                      # half-diagonal of a cell
            hw = (2 * h / self.c) * np.array([1 / 16, 1 / 8, 1 / 4, 1 / 2, 1.0])
            stacks = np.stack([bank.smoothed(2 * w, "max") for w in hw])
            ub, raw = self._bound_and_raw(cells, h, hw, stacks, raw_stack, bank.fs_up)
            i = int(np.argmax(raw))
            if raw[i] > lb:
                lb, best = float(raw[i]), cells[i].astype(float)
            keep = ub >= lb
            if keep.sum() > max_cells:   # safety valve for huge/pathological cases
                keep = ub >= np.sort(ub)[-max_cells]
            cells = cells[keep]
            self.last_search.append((round(step, 4), int(keep.sum())))
            if step <= min_step or len(cells) == 0:
                break
            step /= 2
            cells = (cells[:, None, :] + octs[None] * np.float32(step / 2)).reshape(-1, 3)
            cells = cells[np.all((cells >= self.bounds[0] - step) & (cells <= self.bounds[1] + step), 1)]
        return best, lb

    def _bound_and_raw(self, cells, h, hw, stacks, raw_stack, fs_up, chunk=16384):
        """Upper bound of SRP over each cell (per-pair adaptive max filter) and SRP at its centre.

        For pair (i, j) the lag can change inside a cell by at most
        (|u_i - u_j| + 2h/r_i + 2h/r_j) * h / c  (u = unit vectors to the mics), which is
        often far below the worst case 2h/c: tighter bounds prune far more cells.
        """
        K, P, Lw = stacks.shape
        Lm = (Lw - 1) // 2
        mics = self.mics.astype(np.float32)
        flat_s, flat_r = stacks.ravel(), raw_stack.ravel()
        ub = np.empty(len(cells), np.float32)
        raw = np.empty(len(cells), np.float32)
        for s0 in range(0, len(cells), chunk):
            X = cells[s0:s0 + chunk]
            D = X[:, None, :] - mics[None]
            r = np.sqrt((D * D).sum(2))
            u = D / np.maximum(r, 1e-6)[..., None]
            tau = (r[:, self.pi] - r[:, self.pj]) / self.c
            du = u[:, self.pi] - u[:, self.pj]
            g = np.sqrt((du * du).sum(2))
            need = (g + 2 * h / np.maximum(r[:, self.pi] - h, 1e-6) + 2 * h / np.maximum(r[:, self.pj] - h, 1e-6)) * h / self.c
            k = np.minimum(np.searchsorted(hw, need), K - 1)
            idx = np.clip(tau * fs_up + Lm, 0, Lw - 1.001)
            i0 = idx.astype(np.int64)
            f = (idx - i0).astype(np.float32)
            pbase = np.arange(P)[None, :] * Lw
            # bound: max-filtered value at the nearest sample and its neighbour
            sb = (k * P) * Lw + pbase + i0
            ubv = np.maximum(flat_s[sb], flat_s[sb + 1])
            rb = pbase + i0
            a, b2 = flat_r[rb], flat_r[rb + 1]
            ub[s0:s0 + chunk] = self._combine(ubv)
            raw[s0:s0 + chunk] = self._combine(a + (b2 - a) * f)
        return ub, raw

    def _refine_tdoa(self, bank, p0, srp_val) -> Fix:
        P = len(self.pairs)
        tau_pred = self.tdoa(p0[None])[0]
        tol = 0.4e-3
        meas = np.array([bank.peak_near(p, tau_pred[p], tol)[0] for p in range(P)])
        f_scale = 40e-6

        def resid(p):
            return self.tdoa(p[None])[0] - meas

        # The SRP peak is already the precise estimate (direct-path GCC peaks are sharp);
        # least squares on the per-pair peaks is only used to score agreement / uncertainty.
        p = p0
        r = resid(p)
        inl = np.abs(r) < 3 * f_scale
        # per-mic consistency: a mic whose pairs mostly disagree likely lacks line of sight
        bad_mics = []
        for m in range(self.M):
            sel = (self.pi == m) | (self.pj == m)
            if np.mean(~inl[sel]) > 0.6:
                bad_mics.append(m)
        if inl.sum() >= 4:
            sigma = max(np.sqrt(np.mean(r[inl] ** 2)), 1.0 / bank.fs_up)
            u = (p[None] - self.mics) / np.linalg.norm(p[None] - self.mics, axis=1)[:, None]
            J = (u[self.pi] - u[self.pj])[inl] / self.c
            try:
                cov = sigma ** 2 * np.linalg.inv(J.T @ J)
                err = float(np.sqrt(max(np.trace(cov), 0)))
            except np.linalg.LinAlgError:
                err = float("nan")
        else:
            err = float("nan")
        return Fix(position=p.tolist(), error_m=err, confidence=float(inl.mean()), srp=float(srp_val),
                   pairs_used=int(inl.sum()), pairs_total=P, mics_suspect=bad_mics)

    def _locate_onsets(self, x, noise) -> Fix:
        idx, snr = first_arrivals(x, self.fs, noise, self.band, k_noise=9.0, k_peak=0.1)
        ok = idx >= 0
        t = idx / self.fs
        if ok.sum() < 4:
            return Fix(position=[float("nan")] * 3, error_m=float("nan"), confidence=0.0, srp=0.0,
                       pairs_used=0, pairs_total=len(self.pairs))
        mics, t = self.mics[ok], t[ok]

        def cost(pts):  # t0 eliminated with the median -> robust to one bad pick
            d = np.linalg.norm(pts[:, None, :] - mics[None], axis=2) / self.c
            r = t[None] - d
            r -= np.median(r, axis=1, keepdims=True)
            return np.abs(r).sum(1)

        g = self.coarse_grid
        p0 = g[int(np.argmin(cost(g)))]
        t00 = np.median(t - np.linalg.norm(mics - p0, axis=1) / self.c)

        def resid(v):
            return (t - v[3] - np.linalg.norm(mics - v[:3], axis=1) / self.c) * 1e3  # ms

        sol = least_squares(resid, np.r_[p0, t00], loss="soft_l1", f_scale=0.2)
        p = np.clip(sol.x[:3], self.bounds[0], self.bounds[1])
        r = resid(sol.x)
        inl = np.abs(r) < 0.6
        sigma_s = max(np.sqrt(np.mean(r[inl] ** 2)) / 1e3 if inl.any() else 1e-3, 2e-5)
        u = (p - mics) / np.linalg.norm(p - mics, axis=1)[:, None]
        J = np.c_[u / self.c, np.ones(len(mics))][inl]
        try:
            cov = sigma_s ** 2 * np.linalg.inv(J.T @ J)
            err = float(np.sqrt(max(np.trace(cov[:3, :3]), 0)))
        except np.linalg.LinAlgError:
            err = float("nan")
        bad = [int(m) for m in np.nonzero(ok)[0][~inl]] + [int(m) for m in np.nonzero(~ok)[0]]
        return Fix(position=p.tolist(), error_m=err, confidence=float(inl.sum() / self.M), srp=0.0,
                   pairs_used=int(inl.sum()), pairs_total=self.M, mics_suspect=sorted(bad))

    def _locate_direction(self, bank) -> Fix:
        span = 2 * np.deg2rad(2.6) * np.abs(self.mics).max() * 2 / self.c
        vals = self.srp(self.coarse_grid, bank, bank.smoothed(span))
        u0 = self.coarse_grid[int(np.argmax(vals))]
        az0, el0 = np.arctan2(u0[1], u0[0]), np.arcsin(np.clip(u0[2], -1, 1))

        def unit(a):
            return np.array([np.cos(a[1]) * np.cos(a[0]), np.cos(a[1]) * np.sin(a[0]), np.sin(a[1])])

        res = minimize(lambda a: -self.srp(unit(a)[None], bank)[0], [az0, el0], method="Nelder-Mead",
                       options=dict(xatol=1e-4, fatol=1e-6))
        u = unit(res.x)
        tau_pred = self.tdoa(u[None])[0]
        meas = np.array([bank.peak_near(p, tau_pred[p], 0.1e-3)[0] for p in range(len(self.pairs))])
        r = tau_pred - meas
        inl = np.abs(r) < 20e-6
        sigma = max(np.sqrt(np.mean(r[inl] ** 2)) if inl.any() else 1e-5, 1.0 / bank.fs_up)
        J = -(self.mics[self.pi] - self.mics[self.pj])[inl] / self.c
        try:  # angular error from the position covariance of a unit vector
            cov = sigma ** 2 * np.linalg.pinv(J.T @ J)
            err = float(np.rad2deg(np.sqrt(max(np.trace(cov), 0))))
        except np.linalg.LinAlgError:
            err = float("nan")
        return Fix(position=u.tolist(), error_m=err, confidence=float(inl.mean()), srp=float(-res.fun),
                   pairs_used=int(inl.sum()), pairs_total=len(self.pairs),
                   azimuth_deg=float(np.rad2deg(res.x[0])), elevation_deg=float(np.rad2deg(res.x[1])))


    def _locate_finder(self, bank) -> Fix:
        """Direction, then distance along it.  Near the array the wavefront is curved, so
        SRP over points on the ray peaks at the true range; far away it flattens out."""
        fix = self._locate_direction(bank)
        fix.method = "finder"
        u = np.asarray(fix.position)
        r = np.geomspace(0.08, self.max_range, 240)
        vals = self.srp(u[None] * r[:, None], bank, near=True)
        k = int(np.argmax(vals))
        res = minimize(lambda p: -self.srp(p[None], bank, near=True)[0], u * r[k], method="Nelder-Mead",
                       options=dict(xatol=1e-4, fatol=1e-7, maxfev=600))
        p = res.x
        rng = float(np.linalg.norm(p))
        # How sharply the score falls off along the ray tells how well range is known.
        # Beyond ~2 m the far end of the ray scores almost as high as the peak.
        far = float(vals[-1])
        contrast = (float(-res.fun) - far) / max(abs(float(-res.fun)), 1e-9)
        # Thresholds from simulation (bench.run_finder): contrast > 0.003 happens within
        # about 1 m, where the range error is a few cm; below it the range is unreliable.
        # Pair agreement judged with the near-field model: close to the array the
        # far-field check used for the direction under-counts agreeing pairs.
        tau_pred = self.tdoa(p[None], near=True)[0]
        meas = np.array([bank.peak_near(k, tau_pred[k], 0.1e-3)[0] for k in range(len(self.pairs))])
        conf_near = float(np.mean(np.abs(tau_pred - meas) < 20e-6))
        if rng < self.max_range * 0.9 and contrast > 0.003 and max(fix.confidence, conf_near) >= 0.85:
            fix.confidence = max(fix.confidence, conf_near)
            fix.range_m = rng
            fix.range_err_m = float(0.0002 / contrast + 0.003)
            fix.position = p.tolist()
        return fix


def guidance(p) -> dict:
    """Device-frame vector (x right, y forward, z up) -> how to turn the device."""
    x, y, z = (float(v) for v in p)
    return dict(right_deg=float(np.degrees(np.arctan2(x, y))),
                up_deg=float(np.degrees(np.arctan2(z, np.hypot(x, y)))))


def _top_k_separated(pts, vals, k, min_dist):
    order = np.argsort(vals)[::-1]
    chosen = []
    for idx in order[: 5000]:
        p = pts[idx]
        if all(np.linalg.norm(p - q) >= min_dist for q in chosen):
            chosen.append(p)
            if len(chosen) == k:
                break
    return chosen


def _fibonacci_sphere(n):
    i = np.arange(n) + 0.5
    phi = np.arccos(1 - 2 * i / n)
    th = np.pi * (1 + 5 ** 0.5) * i
    return np.stack([np.cos(th) * np.sin(phi), np.sin(th) * np.sin(phi), np.cos(phi)], 1)


def hotspot(points, weights=None, radius: float = 0.4):
    """Densest cluster of repeated fixes: returns (centre, n_supporting) or (None, 0).

    Single events can be fooled by an unlucky reflection; a sound that repeats
    (knocking pipe, rattle, beeping alarm) converges here.
    """
    P = np.asarray([p for p in points if np.all(np.isfinite(p))], float)
    if len(P) == 0:
        return None, 0
    w = np.ones(len(P)) if weights is None else np.asarray(weights, float)[: len(P)]
    D = np.linalg.norm(P[:, None] - P[None], axis=2)
    support = ((D < radius) * w[None]).sum(1)
    i = int(np.argmax(support))
    members = D[i] < radius
    centre = np.median(P[members], axis=0)
    return centre, int(members.sum())
