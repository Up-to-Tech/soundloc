"""Clap calibration: find microphone positions from a few hand claps.

Procedure (no tape measure needed except, optionally, mic heights):
  1. Clap once right next to every microphone (any order).  The mic that hears a
     clap first is the one it was next to.
  2. Optionally clap a few more times anywhere in the space (improves accuracy).
  3. Solve: every clap gives arrival-time differences between all mics; jointly
     estimating mic positions, clap positions and clap times is a well-posed least
     squares problem once the gauge (origin, x axis, mirror) is fixed.

Gauge convention: mic 0 is the origin (x=y=0), mic 1 lies on the +x axis, mic 2 has
y > 0.  If mic heights above the floor are given they fix z; otherwise mic 0..2
define the z=0 plane and the mirror (z sign) is chosen so most mics have z >= 0.
"""
from __future__ import annotations

import numpy as np
from scipy.optimize import least_squares

from scipy.signal import butter, sosfilt

from .dsp import GCCBank


def arrival_times(x: np.ndarray, fs: float, c: float = 343.0, max_dist: float = 40.0,
                  band=(300.0, 8000.0), noise=None, rel: float = 0.3):
    """Arrival-time delays (s) of a clap made next to one mic, relative to that mic.

    The loudest mic is the one clapped next to; its signal is essentially the clean
    source.  The PHAT cross-correlation with any other mic is then a whitened
    estimate of the impulse response between them, whose *first* strong peak is the
    direct path (later, sometimes stronger peaks are reflections).
    Returns (t, ref) with t[ref] = 0.
    """
    M = x.shape[1]
    hi = min(band[1], fs / 2 * 0.95)
    sos = butter(4, [band[0], hi], btype="band", fs=fs, output="sos")
    energy = (sosfilt(sos, x, axis=0) ** 2).sum(0)
    ref = int(np.argmax(energy))
    others = [m for m in range(M) if m != ref]
    bank = GCCBank(x, fs, [(m, ref) for m in others], np.full(len(others), max_dist / c), band, noise=noise)
    t = np.zeros(M)
    for k, m in enumerate(others):
        cv, L = bank.curves[k], bank.L[k]
        lo = max(0, L - int(0.3e-3 * bank.fs_up))
        seg = cv[lo:]
        thr = rel * seg.max()
        i = int(np.argmax(seg > thr))
        while i + 1 < len(seg) and seg[i + 1] >= seg[i]:
            i += 1
        k0 = lo + i
        delta = 0.0
        if 0 < k0 < len(cv) - 1:
            a_, b_, d_ = cv[k0 - 1], cv[k0], cv[k0 + 1]
            den = a_ - 2 * b_ + d_
            if den < 0:
                delta = 0.5 * (a_ - d_) / den
        t[m] = (k0 + delta - L) / bank.fs_up
    return t, ref


def _mds(D: np.ndarray, dim: int = 3) -> np.ndarray:
    n = len(D)
    J = np.eye(n) - np.ones((n, n)) / n
    B = -0.5 * J @ (D ** 2) @ J
    vals, vecs = np.linalg.eigh(B)
    order = np.argsort(vals)[::-1][:dim]
    return vecs[:, order] * np.sqrt(np.maximum(vals[order], 1e-9))


def _gauge(P: np.ndarray, heights=None) -> np.ndarray:
    """Rotate/translate/mirror P into the documented gauge."""
    P = P - P[0]
    if heights is not None:
        h = np.asarray(heights, float)
        P[:, 2] = h - h[0]
        xy = P[:, :2]
        ang = np.arctan2(xy[1, 1], xy[1, 0])
        R = np.array([[np.cos(-ang), -np.sin(-ang)], [np.sin(-ang), np.cos(-ang)]])
        xy = xy @ R.T
        if len(P) > 2 and xy[2, 1] < 0:
            xy[:, 1] *= -1
        P[:, :2] = xy
        P[:, 2] = h
        return P
    ex = P[1] / np.linalg.norm(P[1])
    v = P[2] - (P[2] @ ex) * ex
    ey = v / np.linalg.norm(v)
    ez = np.cross(ex, ey)
    Q = P @ np.stack([ex, ey, ez], 1)
    if np.sum(Q[:, 2] < -0.05) > np.sum(Q[:, 2] > 0.05):
        Q[:, 2] *= -1
    return Q


def solve_geometry(times: list[np.ndarray], near: list[int | None], c: float = 343.0,
                   heights=None, r0: float = 0.08, prior_w: float = 3.0):
    """Estimate mic positions from clap arrival times.

    times: one (M,) array of relative arrival times per clap.
    near:  index of the mic each clap was next to (None for free claps).
    heights: optional (M,) mic heights above the floor in metres.
    Returns dict(mics=(M,3), claps=(K,3), rms_ms, ok).
    """
    T = np.asarray(times, float)
    K, M = T.shape
    # 1. initial distances from claps made next to a mic: c*(t_j - t_i) + r0
    D = np.full((M, M), np.nan)
    np.fill_diagonal(D, 0.0)
    for k in range(K):
        i = near[k]
        if i is None:
            continue
        for j in range(M):
            if j != i:
                d = c * (T[k, j] - T[k, i]) + r0
                D[i, j] = d if np.isnan(D[i, j]) else 0.5 * (D[i, j] + d)
    Ds = np.where(np.isnan(D), D.T, D)
    Ds = np.where(np.isnan(Ds), np.nanmedian(Ds[Ds > 0]) if np.any(Ds > 0) else 3.0, Ds)
    Ds = 0.5 * (Ds + Ds.T)
    hs = None if heights is None else np.asarray(heights, float)
    P0 = _gauge(_mds(Ds), hs)
    S0 = np.array([P0[n] + [0, 0, r0] if n is not None else P0.mean(0) for n in near])
    T0 = np.array([np.median(T[k] - np.linalg.norm(P0 - S0[k], axis=1) / c) for k in range(K)])

    # 2. joint least squares (milliseconds / metres scaled to comparable units)
    def unpack(v):
        P = v[: 3 * M].reshape(M, 3)
        S = v[3 * M: 3 * M + 3 * K].reshape(K, 3)
        return P, S, v[3 * M + 3 * K:]

    def resid(v):
        P, S, T0v = unpack(v)
        d = np.linalg.norm(S[:, None, :] - P[None], axis=2) / c
        r = [(((T - T0v[:, None]) - d) * W).ravel() * 1e3]              # ms, outliers masked
        g = [P[0, 0], P[0, 1], P[1, 1]]                                   # gauge
        if hs is not None:
            g += list((P[:, 2] - hs) * 10)
        else:
            g += [P[0, 2], P[1, 2], P[2, 2]]
        r.append(np.asarray(g) * 100)
        pri = [np.linalg.norm(S[k] - P[n]) - r0 for k, n in enumerate(near) if n is not None]
        r.append(np.asarray(pri) * prior_w)                                # clap was next to that mic
        return np.concatenate(r)

    v0 = np.r_[P0.ravel(), S0.ravel(), T0]
    W = np.ones_like(T)
    v = v0
    for _ in range(4):
        sol = least_squares(resid, v, loss="cauchy", f_scale=0.05, max_nfev=3000)
        v = sol.x
        P_, S_, T0_ = unpack(v)
        e = np.abs((T - T0_[:, None]) - np.linalg.norm(S_[:, None, :] - P_[None], axis=2) / c) * 1e3
        newW = (e < max(0.15, 4 * np.median(e))).astype(float)
        newW[newW.sum(1) < 4] = 1.0          # never drop a whole clap
        if np.array_equal(newW, W):
            break
        W = newW
    P = unpack(sol.x)[0]
    P = _gauge(P, hs)
    tres = resid(sol.x)[: K * M][W.ravel() > 0]
    rms = float(np.sqrt(np.mean(tres ** 2)))
    dropped = int((W == 0).sum())
    if hs is None:
        P[:, 2] -= P[:, 2].min()
    return {"mics": P, "rms_ms": rms, "dropped": dropped, "ok": bool(rms < 0.1)}
