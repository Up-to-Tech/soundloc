"""Phone-only Finder: the reference of the algorithm the web app (docs/finder) runs.

A phone has a mic at the bottom and one at the top, about 15 cm apart, on one clock.
For each sound the time difference between them gives the cosine of the angle between
the phone's long axis and the direction of the sound: a cone.  The motion sensors say
where that axis pointed at that moment, so cones from sounds heard with the phone held
in different poses (upright, sideways, flat) intersect in one 3D direction.

Calibration: tap the top edge, then the bottom edge.  The two time differences give the
mic spacing, which way round the channels are, and any fixed offset between them.
"""
from __future__ import annotations

import numpy as np

from .dsp import first_arrivals, gate


def pair_tdoa(x, fs, max_tau, noise=None, band=(400.0, 8000.0), upsample=16, gate_ms=10.0):
    """Gated GCC-PHAT time difference t_bottom - t_top (channel 0 - channel 1), seconds."""
    if noise is not None and len(noise) > len(x) // 4:
        idx, _ = first_arrivals(x, fs, noise, band)
        x = gate(x, idx, fs, post_ms=gate_ms)
    n = 1
    while n < 2 * len(x):
        n *= 2
    a, b = np.fft.rfft(x[:, 0], n), np.fft.rfft(x[:, 1], n)
    f = np.fft.rfftfreq(n, 1 / fs)
    r = a * np.conj(b)
    r = r / (np.abs(r) + 1e-12) * ((f >= band[0]) & (f <= band[1]))
    cc = np.fft.irfft(r, n * upsample)
    L = int(np.ceil(max_tau * fs * upsample))
    lags = np.r_[cc[-L:], cc[: L + 1]]
    k = int(np.argmax(lags))
    if 0 < k < len(lags) - 1:   # parabolic refinement
        y0, y1, y2 = lags[k - 1], lags[k], lags[k + 1]
        k = k + 0.5 * (y0 - y2) / (y0 - 2 * y1 + y2 + 1e-12)
    return (k - L) / (fs * upsample)


def calibrate(tau_top, tau_bottom, c=343.0):
    """Taps at the top and bottom edge -> (spacing m, offset s).  A negative spacing means
    the channels are the other way round; keep the sign, it is used as is."""
    return c * (tau_top - tau_bottom) / 2, (tau_top + tau_bottom) / 2


_SPHERE = None


def _sphere(n=4000):
    global _SPHERE
    if _SPHERE is None or len(_SPHERE) != n:
        i = np.arange(n) + 0.5
        phi = np.arccos(1 - 2 * i / n)
        th = np.pi * (1 + 5 ** 0.5) * i
        _SPHERE = np.stack([np.cos(th) * np.sin(phi), np.sin(th) * np.sin(phi), np.cos(phi)], 1)
    return _SPHERE


def solve_direction(axes, cosines, sigma=0.08):
    """axes: (N,3) world direction of the phone's bottom->top axis for each sound;
    cosines: (N,) measured cos(angle) = c * tau / spacing.  Robust score over the sphere,
    so a bad sound does not drag the answer.  Returns (unit vector, spread, ambiguity):
    ambiguity near 1 means two directions explain the sounds equally (vary the pose)."""
    U = _sphere()
    A = np.asarray(axes, float)
    k = np.clip(np.asarray(cosines, float), -1, 1)
    s = np.exp(-((U @ A.T - k) ** 2) / (2 * sigma ** 2)).sum(1)
    i = int(np.argmax(s))
    u = U[i]
    far = U @ u < np.cos(np.radians(25))
    amb = float(s[far].max() / s[i]) if far.any() else 0.0
    near = s > 0.8 * s[i]
    spread = float(np.degrees(np.arccos(np.clip(U[near] @ u, -1, 1))).max())
    return u, spread, amb


def axis_world(alpha, beta, gamma):
    """W3C DeviceOrientation angles (degrees) -> world vector of the device y axis (top)."""
    a, b, g = np.radians([alpha, beta, gamma])
    ca, sa, cb, sb, cg, sg = np.cos(a), np.sin(a), np.cos(b), np.sin(b), np.cos(g), np.sin(g)
    R = np.array([[ca * cg - sa * sb * sg, -cb * sa, ca * sg + cg * sa * sb],
                  [cg * sa + ca * sb * sg, ca * cb, sa * sg - ca * cg * sb],
                  [-cb * sg, sb, cb * cg]])
    return R @ np.array([0.0, 1.0, 0.0])
