"""Sweep: find a steady sound by waving a phone, the reference the web app (docs/sweep) runs.

A phone has two mics on one clock, at the top and the bottom.  While a steady sound plays
(a hum, a whine, a fan, a beeper), the person sweeps the phone through the air.  AR
tracking (WebXR on Android Chrome, i.e. ARCore) gives the phone's position and orientation
in every camera frame.  Every audio window then gives, from a known point, the time
difference between the two mics: a cone of directions around the phone's long axis.  Cones
from points up to a metre apart, with the phone tilted different ways, cross at the source,
so the result is a 3D point, distance included.

Steady tones make cross-correlation periodic: above about 1.1 kHz, more than one time
difference fits between two mics 15 cm apart.  So each window keeps up to three candidate
peaks, and the solver lets each window vote for whichever candidate agrees with the rest.
"""
from __future__ import annotations

import numpy as np
from scipy.optimize import minimize

C = 343.0


# ------------------------------------------------------------------ per window
def window_candidates(x, fs, spacing, offset=0.0, k=3, band=(200.0, 8000.0), upsample=8,
                      beta=0.8, rel=0.5):
    """Stereo window (n, 2) -> list of (cos, weight) candidates.

    cos = c * (tau - offset) / spacing, where tau = t_ch0 - t_ch1, as in ``phone.calibrate``.
    For a far source cos is the cosine of the angle between the phone's bottom->top axis and
    the direction of the sound.  Up to k local peaks of the weighted GCC are kept, each at
    least ``rel`` times the highest one."""
    n = len(x)
    w = np.hanning(n)
    m = 1
    while m < 2 * n:
        m *= 2
    a = np.fft.rfft(x[:, 0] * w, m)
    b = np.fft.rfft(x[:, 1] * w, m)
    f = np.fft.rfftfreq(m, 1 / fs)
    r = a * np.conj(b)
    r = r / (np.abs(r) ** beta + 1e-12) * ((f >= band[0]) & (f <= band[1]))
    cc = np.fft.irfft(r, m * upsample)
    span = abs(spacing) / C * 1.1
    lo = int(np.floor((offset - span) * fs * upsample))
    hi = int(np.ceil((offset + span) * fs * upsample))
    lags = np.arange(lo, hi + 1)
    v = cc[lags % len(cc)]
    if v.max() <= 0:
        return []
    peaks = [i for i in range(1, len(v) - 1) if v[i] >= v[i - 1] and v[i] > v[i + 1]]
    peaks.sort(key=lambda i: -v[i])
    out = []
    for i in peaks[:k]:
        if v[i] < rel * v[peaks[0]]:
            break
        y0, y1, y2 = v[i - 1], v[i], v[i + 1]
        d = y0 - 2 * y1 + y2
        li = lags[i] + (0.5 * (y0 - y2) / d if d < 0 else 0.0)
        tau = li / (fs * upsample)
        out.append((float(np.clip(C * (tau - offset) / spacing, -1.05, 1.05)), float(v[i])))
    return out


# ------------------------------------------------------------------ geometry
def mic_points(pos, axis, spacing, centre_offset=-0.06):
    """Phone pose -> (bottom mic, top mic) in world coordinates.  ``pos`` is the tracked
    camera position, near the top of the phone, so the mics' midpoint sits
    ``centre_offset`` metres along the axis from it."""
    pos, axis = np.asarray(pos, float), np.asarray(axis, float)
    mid = pos + centre_offset * axis
    s = abs(spacing) / 2
    return mid - s * axis, mid + s * axis


def predicted_cos(pts, bottoms, tops, spacing):
    """(P,3) points x (N,) mic pairs -> (P,N) predicted cos values, exact path difference."""
    pts = np.atleast_2d(pts)
    db = np.linalg.norm(pts[:, None, :] - bottoms[None], axis=2)
    dt = np.linalg.norm(pts[:, None, :] - tops[None], axis=2)
    return (db - dt) / abs(spacing)


def _score(pts, bottoms, tops, spacing, cand_cos, cand_w, sigma):
    pred = predicted_cos(pts, bottoms, tops, spacing)          # (P, N)
    s = np.exp(-((pred[:, :, None] - cand_cos[None]) ** 2) / (2 * sigma ** 2)) * cand_w[None]
    return s.max(2).sum(1)                                     # best candidate per window


def _shell_grid(centre, n_dir=1500, r_min=0.15, r_max=8.0, n_r=36):
    i = np.arange(n_dir) + 0.5
    ph = np.arccos(1 - 2 * i / n_dir)
    th = np.pi * (1 + 5 ** 0.5) * i
    U = np.stack([np.cos(th) * np.sin(ph), np.sin(th) * np.sin(ph), np.cos(ph)], 1)
    r = np.geomspace(r_min, r_max, n_r)
    return (centre[None, None] + r[:, None, None] * U[None]).reshape(-1, 3)


def solve(positions, axes, candidates, spacing, sigma=0.05, centre_offset=-0.06, r_max=8.0):
    """Triangulate a steady source from a sweep.

    positions, axes: (N,3) camera positions and bottom->top unit axes, world frame.
    candidates: list of N lists of (cos, weight) from ``window_candidates``.
    Returns dict(point, distance from the sweep centre, spread m, ambiguity 0..1, used).
    spread: twice the RMS shift of the answer when the windows are resampled (bootstrap),
    roughly a 95% radius; ambiguity near 1 means a
    second, distant point explains the sweep almost as well (sweep wider, tilt more)."""
    P = np.asarray(positions, float)
    A = np.asarray(axes, float)
    A = A / np.linalg.norm(A, axis=1, keepdims=True)
    keep = [i for i, c in enumerate(candidates) if c]
    P, A = P[keep], A[keep]
    K = max(len(candidates[i]) for i in keep)
    cc = np.full((len(keep), K), 9.0)
    cw = np.zeros((len(keep), K))
    for j, i in enumerate(keep):
        top = max(w for _, w in candidates[i])
        for q, (c, w) in enumerate(candidates[i]):
            cc[j, q], cw[j, q] = c, w / top
    bottoms, tops = mic_points(P, A, spacing, centre_offset)
    bottoms, tops = bottoms if bottoms.ndim == 2 else bottoms[None], tops if tops.ndim == 2 else tops[None]
    centre = P.mean(0)

    grid = _shell_grid(centre, r_max=r_max)
    sc = np.concatenate([_score(grid[i:i + 4000], bottoms, tops, spacing, cc, cw, sigma * 2)
                         for i in range(0, len(grid), 4000)])
    order = np.argsort(-sc)
    seeds = []
    for i in order:
        if all(np.linalg.norm(grid[i] - s) > 0.4 for s in seeds):
            seeds.append(grid[i])
        if len(seeds) == 6:
            break
    def neg(p, bt=bottoms, tp=tops, c=cc, w=cw):   # stay within r_max of the sweep
        return 0.0 if np.linalg.norm(p - centre) > r_max else -_score(p[None], bt, tp, spacing, c, w, sigma)[0]

    best = []
    for s0 in seeds:
        res = minimize(neg, s0,
                       method="Nelder-Mead", options=dict(xatol=1e-3, fatol=1e-4, maxiter=600))
        best.append((-res.fun, res.x))
    best.sort(key=lambda t: -t[0])
    top, x = best[0]
    others = [v for v, p in best[1:] if np.linalg.norm(p - x) > 0.4]
    amb = float(max(others) / top) if others else 0.0
    # spread: re-solve from the best point with windows drawn at random (bootstrap)
    rng = np.random.default_rng(0)
    dev = []
    for _ in range(10):
        j = rng.integers(0, len(keep), len(keep))
        r = minimize(lambda p: neg(p, bottoms[j], tops[j], cc[j], cw[j]), x,
                     method="Nelder-Mead", options=dict(xatol=1e-3, fatol=1e-4, maxiter=300))
        dev.append(np.sum((r.x - x) ** 2))
    spread = float(2 * np.sqrt(np.mean(dev)))
    return dict(point=x.tolist(), distance=float(np.linalg.norm(x - centre)), spread=spread,
                ambiguity=amb, score=float(top / len(keep)), used=len(keep))


# ------------------------------------------------------------------ simulation
def steady_source(kind, fs, n, rng):
    """Steady test sounds: 'fan' broadband noise, 'motor' 120 Hz hum with harmonics to 4 kHz,
    'whine' 1.8 kHz tone with two harmonics, 'beeper' a 2.8 kHz tone."""
    t = np.arange(n) / fs
    if kind == "fan":
        s = np.cumsum(rng.standard_normal(n)) * 0.02 + rng.standard_normal(n)
        s -= np.convolve(s, np.ones(64) / 64, mode="same")
    elif kind == "motor":
        s = sum(np.sin(2 * np.pi * 120 * h * t + rng.uniform(0, 6.3)) / h ** 0.5 for h in range(1, 34))
        s += 0.1 * rng.standard_normal(n)
    elif kind == "whine":
        s = sum(a * np.sin(2 * np.pi * 1800 * h * t + rng.uniform(0, 6.3)) for h, a in ((1, 1), (2, .4), (3, .2)))
        s += 0.05 * rng.standard_normal(n)
    elif kind == "beeper":
        s = np.sin(2 * np.pi * 2800 * t) + 0.02 * rng.standard_normal(n)
    else:
        raise ValueError(kind)
    return s / np.max(np.abs(s))


def sweep_path(centre, toward, n, rng, width=1.0, height=0.5):
    """A hand sweep: a figure-of-eight across ``width`` x ``height`` m, the camera facing
    ``toward``, the phone rolled up to 60° and pitched +-25° along the way."""
    centre, toward = np.asarray(centre, float), np.asarray(toward, float)
    fwd = toward - centre
    fwd[2] = 0
    fwd /= np.linalg.norm(fwd)
    right = np.cross(fwd, [0, 0, 1.0])
    u = np.linspace(0, 2 * np.pi, n)
    pos = (centre[None] + right[None] * (width / 2 * np.sin(u))[:, None]
           + np.array([0, 0, 1.0])[None] * (height / 2 * np.sin(2 * u))[:, None]
           + fwd[None] * (0.1 * np.cos(u))[:, None])
    roll = np.radians(60) * np.sin(u / 2) ** 2
    pitch = np.radians(25) * np.sin(3 * u)
    up = np.array([0, 0, 1.0])
    axes = []
    for r, p in zip(roll, pitch):
        a = np.cos(r) * up + np.sin(r) * right          # roll about the viewing direction
        a = np.cos(p) * a - np.sin(p) * fwd             # pitch: top tips toward the scene
        axes.append(a / np.linalg.norm(a))
    pos += rng.normal(size=pos.shape) * 0.0             # tracking noise added by the caller
    return pos, np.array(axes)


def _steady(s, h, n):
    """n samples of the steady state of source s through impulse response h."""
    y = np.convolve(s, h)
    return y[len(h):len(h) + n]


def simulate_sweep(kind="fan", distance=2.0, room=(6.0, 5.0, 2.7), rt60=0.5, snr_db=20.0,
                   n_windows=120, window=4096, fs=48000, spacing=0.15, track_cm=1.0,
                   track_deg=1.0, rng=None):
    """Simulate a sweep in a reverberant room; returns (error m, result dict)."""
    from .sim import rir
    rng = rng or np.random.default_rng()
    room = np.asarray(room, float)
    src = np.array([room[0] / 2 + rng.uniform(-1, 1), room[1] - 0.8, rng.uniform(0.4, 1.6)])
    centre = src + np.array([rng.uniform(-0.5, 0.5), -distance, 0])
    centre[2] = 1.3
    pos, axes = sweep_path(centre, src, n_windows, rng)
    s = steady_source(kind, fs, window + int(0.3 * fs) + 64, rng)
    cands, P, A = [], [], []
    for p, a in zip(pos, axes):
        bot, top = mic_points(p, a, spacing)
        x = np.stack([_steady(s, rir(room, src, m, fs, rt60), window) for m in (bot, top)], 1)
        # channel 0 = bottom, channel 1 = top; the app's calibration fixes the sign
        e = np.sqrt(np.mean(x ** 2))
        x += rng.standard_normal(x.shape) * e * 10 ** (-snr_db / 20)
        cands.append(window_candidates(x, fs, spacing))
        # tracking errors
        P.append(p + rng.normal(size=3) * track_cm / 100)
        ax = a + rng.normal(size=3) * np.radians(track_deg)
        A.append(ax / np.linalg.norm(ax))
    res = solve(P, A, cands, spacing)
    err = float(np.linalg.norm(np.asarray(res["point"]) - src))
    res["truth"] = src.tolist()
    c = np.mean(pos, 0)
    u, v = np.asarray(res["point"]) - c, src - c
    res["direction_error_deg"] = float(np.degrees(np.arccos(np.clip(u @ v / np.linalg.norm(u) / np.linalg.norm(v), -1, 1))))
    return err, res
