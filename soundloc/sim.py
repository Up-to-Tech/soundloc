"""Reverberant-room simulator (image-source method) used for validation and demo mode.

Shoebox room, frequency-independent wall absorption derived from RT60 (Sabine),
fractional-delay image sources, optional box obstacles that block the direct path
(non-line-of-sight mics) and uncorrelated sensor noise.
"""
from __future__ import annotations

import numpy as np
from scipy.signal import fftconvolve


def _segment_hits_box(a, b, lo, hi):
    """Does the segment a->b cross the axis-aligned box [lo, hi]?  (slab test)"""
    d = b - a
    t0, t1 = 0.0, 1.0
    for k in range(3):
        if abs(d[k]) < 1e-12:
            if a[k] < lo[k] or a[k] > hi[k]:
                return False
            continue
        ta, tb = (lo[k] - a[k]) / d[k], (hi[k] - a[k]) / d[k]
        ta, tb = min(ta, tb), max(ta, tb)
        t0, t1 = max(t0, ta), min(t1, tb)
        if t0 > t1:
            return False
    return True


def rir(room, src, mic, fs, rt60, max_time=0.25, obstacles=(), occlusion_gain=0.05, taps=32):
    """Room impulse response from src to mic in a shoebox room (dims room=[Lx,Ly,Lz])."""
    room = np.asarray(room, float)
    src = np.asarray(src, float)
    mic = np.asarray(mic, float)
    c = 343.0
    V = np.prod(room)
    S = 2 * (room[0] * room[1] + room[0] * room[2] + room[1] * room[2])
    alpha = min(0.99, 0.161 * V / (S * rt60)) if rt60 > 0 else 0.99
    beta = np.sqrt(1 - alpha)
    max_d = max_time * c
    N = int(np.ceil(max_d / (2 * room.min()))) + 1
    n = np.arange(-N, N + 1)
    imgs, refl = [], []
    for q in (0, 1):
        coord = [(1 - 2 * q) * src[k] + 2 * n * room[k] for k in range(3)]
        cnt = np.abs(n - q) + np.abs(n)
        imgs.append(coord)
        refl.append(cnt)
    # combine parity choices per axis
    pos_axes = [np.concatenate([imgs[0][k], imgs[1][k]]) for k in range(3)]
    ref_axes = [np.concatenate([refl[0], refl[1]]) for k in range(3)]
    X, Y, Z = np.meshgrid(*pos_axes, indexing="ij")
    RX, RY, RZ = np.meshgrid(*ref_axes, indexing="ij")
    P = np.stack([X.ravel(), Y.ravel(), Z.ravel()], 1)
    R = (RX + RY + RZ).ravel()
    d = np.linalg.norm(P - mic, axis=1)
    keep = d < max_d
    P, R, d = P[keep], R[keep], d[keep]
    amp = beta ** R / (4 * np.pi * np.maximum(d, 0.05))
    # line-of-sight attenuation for the direct path only
    for lo, hi in obstacles:
        if _segment_hits_box(src, mic, np.asarray(lo), np.asarray(hi)):
            amp[R == 0] *= occlusion_gain
            break
    t = d / c * fs
    length = int(np.ceil(max_d / c * fs)) + taps + 1
    h = np.zeros(length)
    k = np.arange(-taps // 2, taps // 2)
    i0 = np.floor(t).astype(int)
    frac = t - i0
    win = np.hanning(taps + 2)[1:-1]
    # windowed-sinc fractional delay
    w = np.sinc(k[None, :] - frac[:, None]) * win[None, :] * amp[:, None]
    idx = i0[:, None] + k[None, :]
    ok = (idx >= 0) & (idx < length)
    np.add.at(h, idx[ok], w[ok])
    return h


# --------------------------------------------------------------------- sources
def source_signal(kind: str, fs: float, rng: np.random.Generator) -> np.ndarray:
    if kind == "clap":
        n = int(0.04 * fs)
        s = rng.standard_normal(n) * np.exp(-np.arange(n) / (0.005 * fs))
    elif kind == "knock":  # low, woody: damped modes + short contact click
        n = int(0.15 * fs)
        tt = np.arange(n) / fs
        s = (np.sin(2 * np.pi * 180 * tt) + 0.6 * np.sin(2 * np.pi * 540 * tt + 1) +
             0.4 * np.sin(2 * np.pi * 1250 * tt)) * np.exp(-tt / 0.02)
        s[: int(0.002 * fs)] += rng.standard_normal(int(0.002 * fs)) * 2
    elif kind == "beep":  # smoke-alarm-like chirp: 3.1 kHz with harmonics, fast attack
        n = int(0.1 * fs)
        tt = np.arange(n) / fs
        s = sum(a * np.sin(2 * np.pi * f * tt) for f, a in ((3100, 1), (6200, 0.4), (9300, 0.2)))
        s *= np.minimum(1, tt / 0.0005)
    elif kind == "squeak":  # glide 1.5 -> 4 kHz
        n = int(0.2 * fs)
        tt = np.arange(n) / fs
        f = 1500 + 2500 * tt / tt[-1]
        s = np.sin(2 * np.pi * np.cumsum(f) / fs) * np.minimum(1, tt / 0.003)
    elif kind == "voice":  # band-limited modulated noise
        n = int(0.3 * fs)
        s = rng.standard_normal(n)
        s = np.convolve(s, np.ones(6) / 6, mode="same")
        s *= 0.5 + 0.5 * np.sin(2 * np.pi * 5 * np.arange(n) / fs) ** 2
    else:
        raise ValueError(kind)
    return s / np.max(np.abs(s))


def simulate(room, mics, src, fs=48000, rt60=0.5, kind="clap", snr_db=25.0, obstacles=(),
             pre=0.2, length=None, rng=None, gain=0.3):
    """Multichannel recording (n, M) of one event; returns (x, onset_sample_at_source)."""
    rng = rng or np.random.default_rng()
    s = source_signal(kind, fs, rng)
    hs = [rir(room, src, m, fs, rt60, obstacles=obstacles) for m in mics]
    n_out = int(pre * fs) + len(s) + max(len(h) for h in hs)
    if length:
        n_out = max(n_out, int(length * fs))
    x = np.zeros((n_out, len(mics)))
    start = int(pre * fs)
    for i, h in enumerate(hs):
        y = fftconvolve(s, h)
        x[start:start + len(y), i] += y[: n_out - start]
    ref = np.sqrt(np.mean(x[start:start + int(0.05 * fs)] ** 2))
    noise = rng.standard_normal(x.shape)
    noise *= ref / (10 ** (snr_db / 20)) / noise.std()
    x = x + noise
    x *= gain / np.max(np.abs(x))
    return x, start
