"""Sweep with ONE microphone: find a steady tone from the Doppler shift of a waved phone.

Some phones give web pages a single mic channel (Chrome on a Galaxy S26 Ultra, for
example), so the two-mic cones of ``soundloc.sweep`` are not available.  What is left is
the motion itself.  While the phone moves at velocity v, a tone of frequency f0 coming
from direction u (unit vector from the phone to the source) is heard at

    f = f0 * (1 + v . u / c) = f0 * (1 - (d r / d t) / c),     r = |source - mic|.

AR tracking gives v (and the mic position) in every camera frame, so every short audio
window gives the rate at which the distance to the source changes, and the solver looks
for the point whose distance changes in step with what was heard.  Distance comes from
parallax: the same point seen from both ends of a 1 m sweep.

Per window the frequency is measured by the phase advance of each tonal peak between two
overlapping windows (phase vocoder), and averaged across peaks with weights equal to the
peak's power (|X_i| |X_i+1|).  That weighting matters: in a room the moving mic passes
through standing-wave nodes where the phase jumps and the apparent frequency is wild but
the power is low.  The power-weighted frequency follows the net flow of sound energy (the
active intensity), which points away from the source even where the reverberation is
louder than the direct sound.

The room dilutes the shift.  Net energy flow is the direct sound's, but the energy
density includes the reverberation, so only a share gamma ~ direct / (direct + reverberant)
of the geometric shift is heard (about 0.4 at 1 m in a living room, 0.2 at 2 m, 0.1 at 3 m)
and the rest of what is measured is the moving mic's walk through the room's standing
waves.  The solver therefore fits gamma too, and the reliable output is the bearing; the
distance from a 1 m sweep is only meaningful within a metre or so of the source.

What it cannot do: broadband sounds (a fan's hiss) have no line to follow, and the level
alone (1/distance) is swamped by reverberation a metre or so from the source; both are
refused or flagged rather than guessed.  Simulated accuracy: ``bench.run_sweep_mono``.
"""
from __future__ import annotations

import numpy as np
from scipy.interpolate import CubicSpline
from scipy.optimize import minimize
from scipy.signal import fftconvolve, medfilt, savgol_filter

from .sweep import _shell_grid, mic_points, steady_source, sweep_path

C = 343.0
MIC_OFFSET = -0.06 - 0.075      # camera -> bottom mic along the bottom->top axis, metres


# ------------------------------------------------------------------ per window
def track_tones(x, fs, window=4096, hop=1024, band=(300.0, 8000.0), tonality_db=15.0,
                max_peaks=40, min_rel_db=-40.0, floor_bins=31):
    """Mono recording -> per-hop frequencies of its steady tonal peaks.

    The mean power spectrum of all Hann windows is compared with its running median
    (``floor_bins`` wide): a local maximum at least ``tonality_db`` above it, inside
    ``band`` and no more than ``-min_rel_db`` dB below the strongest, is a tonal peak.
    For each peak bin k and each pair of consecutive windows i, i+1 (``hop`` apart):

        dphi = wrap(angle(X[i+1,k] conj X[i,k]) - 2 pi k hop / window)
        f    = (k / window + dphi / (2 pi hop)) * fs          (unambiguous within +-fs/2hop)
        w    = |X[i,k]| |X[i+1,k]|

    The band starts at 300 Hz: below about twice the Schroeder frequency of a living room
    (~160 Hz) the field is a few room modes and the low harmonics' Doppler is meaningless
    (and tiny: 0.1 Hz at 120 Hz and 0.4 m/s).

    Returns None when there is no tonal peak (broadband sound), else a dict with
    t (pair times: centre of window i, s), dt (hop, s), peaks (Hz), f (pairs, peaks) Hz,
    w (pairs, peaks) weights, level (pairs,) log power summed over peaks, each peak
    normalised to its mean, and tonality (dB) of each peak."""
    x = np.asarray(x, float)
    n = (len(x) - window) // hop + 1
    if n < 3:
        return None
    idx = np.arange(window)[None] + hop * np.arange(n)[:, None]
    X = np.fft.rfft(x[idx] * np.hanning(window)[None], axis=1)
    P = np.abs(X) ** 2
    m = P.mean(0)
    f = np.fft.rfftfreq(window, 1 / fs)
    floor = medfilt(m, floor_bins) + 1e-30
    ton = 10 * np.log10(m / floor)
    loc = np.r_[False, (m[1:-1] >= m[:-2]) & (m[1:-1] > m[2:]), False]
    cand = np.flatnonzero(loc & (ton > tonality_db) & (f >= band[0]) & (f <= band[1]))
    if len(cand):
        cand = cand[m[cand] > m[cand].max() * 10 ** (min_rel_db / 10)]
    if not len(cand):
        return None
    cand = cand[np.argsort(-m[cand])][:max_peaks]
    cand = np.sort(cand)
    Z = X[:, cand]
    adv = 2 * np.pi * cand * hop / window
    dphi = np.angle(Z[1:] * np.conj(Z[:-1])) - adv[None]
    dphi = (dphi + np.pi) % (2 * np.pi) - np.pi
    freq = (cand[None] / window + dphi / (2 * np.pi * hop)) * fs
    w = np.abs(Z[1:]) * np.abs(Z[:-1])
    pw = np.abs(Z) ** 2
    lev = np.log((pw / pw.mean(0)).mean(1) + 1e-12)
    lev = 0.5 * (lev[1:] + lev[:-1])
    t = (np.arange(n - 1) * hop + window / 2) / fs
    return dict(t=t, dt=hop / fs, peaks=f[cand], f=freq, w=w, level=lev, tonality=ton[cand])


def relative_shift(track):
    """Per-hop relative frequency deviation d_i = sum_h w_ih (f_ih / fbar_h - 1) / W_i and
    weight W_i, all peaks pooled.  fbar_h is the power-weighted mean frequency of peak h;
    each peak's weights are normalised to sum to 1, so every tonal peak counts the same."""
    f, w = track["f"], track["w"]
    wn = w / (w.sum(0, keepdims=True) + 1e-30)
    fbar = (wn * f).sum(0)
    d = f / fbar[None] - 1
    W = wn.sum(1)
    return (wn * d).sum(1) / (W + 1e-30), W


# ------------------------------------------------------------------ solver
def _mic_track(pose_t, positions, axes, mic_offset=MIC_OFFSET, smooth=9):
    """Tracked camera poses -> smoothed mic positions (Savitzky-Golay, ``smooth`` frames,
    order 2: velocity from raw 60 Hz poses would be mostly jitter)."""
    P = np.asarray(positions, float)
    A = np.asarray(axes, float)
    A = A / np.linalg.norm(A, axis=1, keepdims=True)
    m = P + mic_offset * A
    if smooth and len(m) > smooth:
        m = savgol_filter(m, smooth, 2, axis=0)
    return np.asarray(pose_t, float), m


def _interp(t, pose_t, m):
    return np.stack([np.interp(t, pose_t, m[:, k]) for k in range(3)], 1)


def predicted_shift(pts, ma, mb, dt):
    """(P,3) points -> (P,N) relative Doppler -(r(t_b) - r(t_a)) / (c dt) for mic
    positions ma (N,3) at t_a and mb at t_b = t_a + dt."""
    pts = np.atleast_2d(pts)
    ra = np.linalg.norm(pts[:, None] - ma[None], axis=2)
    rb = np.linalg.norm(pts[:, None] - mb[None], axis=2)
    return -(rb - ra) / (C * dt), 0.5 * (ra + rb)


def _cost(pts, ma, mb, dt, d, W, lev=None, lam=0.0, gain=(0.05, 1.5), wd=1.0):
    """Weighted least-squares misfit of the Doppler model d_i = delta + gamma * g_i(x).

    delta (the unknown f0 ratio) and gamma (how much of the geometric shift survives the
    reverberation: 1 near the source, well under 1 beyond the critical distance, where the
    room's echoes dilute it) are solved in closed form for each point; gamma is clipped to
    ``gain`` so it can never flip sign.  With ``lam`` > 0 the level model
    lev_i = a - b * 2 log r_i (b in 0..1.5, same idea) is added; ``wd`` = 0 leaves the
    level alone.  Returns (cost, gamma)."""
    g, r = predicted_shift(pts, ma, mb, dt)
    Wn = W / W.sum()
    dc = d - Wn @ d
    gc = g - (g @ Wn)[:, None]
    gam = np.clip((gc @ (Wn * dc)) / ((gc ** 2) @ Wn + 1e-30), *gain)
    e = dc[None] - gam[:, None] * gc
    out = wd * 0.5 * (e ** 2) @ W
    if lam and lev is not None:
        lc = lev - lev.mean()
        q = -2 * np.log(r)
        q = q - q.mean(1, keepdims=True)
        b = np.clip((q @ lc) / ((q ** 2).sum(1) + 1e-30), 0.0, 1.5)
        out = out + lam * 0.5 * ((lc[None] - b[:, None] * q) ** 2).sum(1)
    return out, gam


def solve_mono(track, pose_t, positions, axes, mic_offset=MIC_OFFSET, r_min=0.3, r_max=6.0,
               level_weight=0.0, doppler=True, n_boot=10, block_s=0.5, seed=0):
    """Locate a steady tone from one mic and tracked poses.

    track: output of ``track_tones``.  pose_t, positions, axes: tracked camera poses (time
    in s on the audio clock, positions m, bottom->top unit axes).  level_weight > 0 adds
    the 1/distance level model (scaled so 1 means equal weight to the Doppler term);
    doppler=False with level_weight > 0 uses the level alone (for comparison).

    Returns dict(point, distance from the sweep centre, spread m (twice the RMS shift
    under a block bootstrap of 0.5 s blocks, roughly a 95% radius), distance_spread m and
    direction_spread_deg (the same, split into range and bearing), ambiguity 0..1 (near 1:
    another point more than 0.4 m away fits almost as well), score = fraction of the
    weighted Doppler variance the answer explains (R^2), gain = fitted gamma (share of the
    geometric shift that is heard), reliable (score >= 0.3 and direction_spread_deg <= 25,
    thresholds set on the simulations of ``bench.run_sweep_mono``), used, peaks_hz,
    refused=False)."""
    if track is None:
        return dict(refused=True, reason="no steady tone: broadband sounds carry no Doppler line")
    d, W = relative_shift(track)
    pt, m = _mic_track(pose_t, positions, axes, mic_offset)
    ta = track["t"]
    ok = (ta >= pt[0]) & (ta + track["dt"] <= pt[-1]) & (W > 0)
    d, W, ta = d[ok], W[ok], ta[ok]
    lev = track["level"][ok]
    # drop gross outliers (phase slips at deep fades) before fitting
    med = np.average(d, weights=W)
    mad = 1.4826 * np.median(np.abs(d - med)) + 1e-12
    keep = np.abs(d - med) < 6 * mad
    d, W, ta, lev = d[keep], W[keep], ta[keep], lev[keep]
    W = W / W.mean()
    ma, mb = _interp(ta, pt, m), _interp(ta + track["dt"], pt, m)
    centre = m.mean(0)
    var_d = np.sum(W * (d - np.average(d, weights=W)) ** 2) / 2
    lam = 0.0
    if level_weight:
        lam = level_weight * var_d / max(1e-12, 0.5 * np.sum((lev - lev.mean()) ** 2))
    wd = 1.0 if doppler else 0.0

    grid = _shell_grid(centre, n_dir=1200, r_min=r_min, r_max=r_max, n_r=30)
    cost = np.concatenate([_cost(grid[i:i + 1500], ma, mb, track["dt"], d, W, lev, lam, wd=wd)[0]
                           for i in range(0, len(grid), 1500)])
    order = np.argsort(cost)
    seeds = []
    for i in order:
        if all(np.linalg.norm(grid[i] - s) > 0.4 for s in seeds):
            seeds.append(grid[i])
        if len(seeds) == 6:
            break
    def f(p, j=slice(None)):
        if np.linalg.norm(p - centre) > r_max or np.linalg.norm(p - centre) < 0.1:
            return 1e30
        return _cost(p[None], ma[j], mb[j], track["dt"], d[j], W[j], lev[j], lam, wd=wd)[0][0]

    best = []
    for s0 in seeds:
        r = minimize(f, s0, method="Nelder-Mead", options=dict(xatol=1e-3, fatol=1e-9, maxiter=800))
        best.append((r.fun, r.x))
    best.sort(key=lambda t: t[0])
    c0, x = best[0]
    gam = float(_cost(x[None], ma, mb, track["dt"], d, W)[1][0])
    score = float(1 - _cost(x[None], ma, mb, track["dt"], d, W)[0][0] / var_d)
    others = [c for c, p in best[1:] if np.linalg.norm(p - x) > 0.4]
    amb = float(c0 / min(others)) if others else 0.0
    # spread: block bootstrap (consecutive hops overlap and the room field is correlated)
    rng = np.random.default_rng(seed)
    nb = max(1, int(round(block_s / track["dt"])))
    starts = np.arange(0, len(d), nb)
    dev, ddist, dang = [], [], []
    ux = (x - centre) / np.linalg.norm(x - centre)
    for _ in range(n_boot):
        pick = rng.choice(starts, len(starts))
        j = np.concatenate([np.arange(s, min(s + nb, len(d))) for s in pick])
        r = minimize(lambda p: f(p, j), x, method="Nelder-Mead",
                     options=dict(xatol=1e-3, fatol=1e-9, maxiter=400))
        dev.append(np.sum((r.x - x) ** 2))
        ddist.append(np.linalg.norm(r.x - centre) - np.linalg.norm(x - centre))
        ur = (r.x - centre) / np.linalg.norm(r.x - centre)
        dang.append(np.degrees(np.arccos(np.clip(ur @ ux, -1, 1))) ** 2)
    spread = float(2 * np.sqrt(np.mean(dev))) if dev else 0.0
    return dict(point=x.tolist(), distance=float(np.linalg.norm(x - centre)), spread=spread,
                distance_spread=float(2 * np.sqrt(np.mean(np.square(ddist)))) if dev else 0.0,
                direction_spread_deg=float(2 * np.sqrt(np.mean(dang))) if dev else 0.0,
                ambiguity=amb, score=score, gain=gam,
                reliable=bool(score >= 0.3 and (not dev or 2 * np.sqrt(np.mean(dang)) <= 25)), used=int(len(d)), peaks_hz=track["peaks"].tolist(),
                refused=False)


# ------------------------------------------------------------------ simulation
def tonal_components(kind, rng):
    """The tones of ``sweep.steady_source`` as (freqs Hz, amplitudes, phases) plus the std
    of its broadband part, same relative scale; 'fan' has no tones (None)."""
    if kind == "motor":
        h = np.arange(1, 34)
        return 120.0 * h, 1 / np.sqrt(h), rng.uniform(0, 6.3, len(h)), 0.1
    if kind == "whine":
        return np.array([1800.0, 3600, 5400]), np.array([1, .4, .2]), rng.uniform(0, 6.3, 3), 0.05
    if kind == "beeper":
        return np.array([2800.0]), np.array([1.0]), np.zeros(1), 0.02
    if kind == "fan":
        return None
    raise ValueError(kind)


def image_sources(room, src, rt60, max_time=0.3, exact_time=0.06, n_late=2500, rng=None, ref=None):
    """Shoebox image sources (same lattice and Sabine wall coefficient as ``sim.rir``) ->
    (positions (J,3), gains beta^order).  Every image arriving within ``exact_time`` is
    kept; later ones (the diffuse tail, many weak arrivals from all directions) are thinned
    at random to about ``n_late`` with gains scaled by 1/sqrt(p), which keeps the expected
    energy and the direction mix, hence the spatial statistics of the late field.  Times
    are path lengths to ``ref`` (the listening point; default the source)."""
    rng = rng or np.random.default_rng(0)
    room, src = np.asarray(room, float), np.asarray(src, float)
    V = np.prod(room)
    S = 2 * (room[0] * room[1] + room[0] * room[2] + room[1] * room[2])
    beta = np.sqrt(1 - min(0.99, 0.161 * V / (S * rt60)))
    max_d = max_time * C
    N = int(np.ceil(max_d / (2 * room.min()))) + 1
    n = np.arange(-N, N + 1)
    ax, rf = [], []
    for k in range(3):
        ax.append(np.concatenate([src[k] + 2 * n * room[k], -src[k] + 2 * n * room[k]]))
        rf.append(np.concatenate([2 * np.abs(n), np.abs(n - 1) + np.abs(n)]))
    X, Y, Z = np.meshgrid(*ax, indexing="ij")
    RX, RY, RZ = np.meshgrid(*rf, indexing="ij")
    P = np.stack([X.ravel(), Y.ravel(), Z.ravel()], 1)
    R = (RX + RY + RZ).ravel()
    d = np.linalg.norm(P - (src if ref is None else np.asarray(ref, float)), axis=1)
    keep = d < max_d
    P, R, d = P[keep], R[keep], d[keep]
    g = beta ** R.astype(float)
    late = d >= exact_time * C
    p = min(1.0, n_late / max(1, late.sum()))
    sel = ~late | (rng.random(len(d)) < p)
    g = np.where(late, g / np.sqrt(p), g)
    return P[sel], g[sel]


def render_moving(images, gains, freqs, amps, phases, mic_t, mic_xyz, fs, n, chunk=400):
    """Exact one-mic recording of tones through image sources while the mic moves:

        y(t) = sum_h a_h sum_j g_j sin(2 pi f_h (t - r_j(t)/c) + phi_h) / (4 pi r_j(t)),
        r_j(t) = |img_j - m(t)|.

    Written as y = sum_h a_h Im(exp(i(2 pi f_h t + phi_h)) H_h(t)) with the complex field
    H_h(t) = sum_j g_j exp(-i k_h r_j(t)) / (4 pi r_j(t)), which varies at most at
    max k v / 2 pi (~20 Hz), computed exactly at the path samples ``mic_t`` and then
    interpolated to audio rate with a cubic spline."""
    k = 2 * np.pi * np.asarray(freqs) / C
    H = np.zeros((len(mic_t), len(k)), complex)
    for i in range(0, len(images), chunk):
        r = np.linalg.norm(images[i:i + chunk, None] - mic_xyz[None], axis=2)    # (J, T)
        a = gains[i:i + chunk, None] / (4 * np.pi * r)
        for q, kq in enumerate(k):
            H[:, q] += (a * np.exp(-1j * kq * r)).sum(0)
    sp = CubicSpline(mic_t, H, axis=0)
    y = np.zeros(n)
    w = 2 * np.pi * np.asarray(freqs)
    for s in range(0, n, 48000):
        t = np.arange(s, min(n, s + 48000)) / fs
        e = np.exp(1j * (t[:, None] * w[None] + np.asarray(phases)[None]))
        y[s:s + len(t)] = (np.imag(e * sp(t)) * np.asarray(amps)[None]).sum(1)
    return y


def _slow_noise(n, rate, tau, rng, dims=3, smooth=True):
    """Gaussian noise of unit std correlated over ~tau seconds.  smooth=True: white noise
    through a Gaussian filter (a smooth drift: visual-inertial tracking integrates the IMU,
    so frame-to-frame motion is accurate and the error wanders slowly).  smooth=False: a
    first-order (Ornstein-Uhlenbeck) process, whose increments are white: a rough,
    pessimistic drift that also corrupts the velocity."""
    if smooth:
        from scipy.ndimage import gaussian_filter1d
        e = rng.standard_normal((n + int(8 * rate * tau), dims))
        out = gaussian_filter1d(e, rate * tau / 2, axis=0)[-n:]
    else:
        a = np.exp(-1 / (rate * tau))
        e = rng.standard_normal((n + int(5 * rate * tau), dims))
        out = np.zeros_like(e)
        for i in range(1, len(e)):
            out[i] = a * out[i - 1] + e[i]
        out = out[-n:]
    return out / out.std(0, keepdims=True)


def simulate_mono_sweep(kind="motor", distance=2.0, sweep_seconds=12.0, rng=None,
                        room=(6.0, 5.0, 2.7), rt60=0.5, snr_db=20.0, fs=48000, pose_hz=60.0,
                        track_cm=1.0, track_deg=1.0, jitter_mm=1.0, smooth_drift=True, sync_ms=0.0,
                        aim_deg=30.0, level_weight=0.0, doppler=True, return_track=False):
    """Simulate a one-mic sweep (one figure of eight in ``sweep_seconds``) in a reverberant
    room and solve it; returns (error m, result dict).  Error is NaN when refused.

    Tracking error: a slow drift of ``track_cm`` cm and ``track_deg`` degrees RMS per axis
    (correlation ~1 s, smooth or, with smooth_drift=False, rough: see ``_slow_noise``)
    plus white per-frame jitter of ``jitter_mm`` mm and a tenth of ``track_deg``; ``sync_ms`` shifts the poses against the audio.  The
    person faces up to ``aim_deg`` (uniform, in azimuth) away from the source, since they
    do not know where it is, camera level; result['aim_error_deg'] is the angle between
    the camera's mean forward direction and the source, i.e. the direction error you would
    get by just trusting where the phone pointed.  The microphone is the
    bottom one of ``sweep.mic_points``."""
    rng = rng or np.random.default_rng()
    room = np.asarray(room, float)
    src = np.array([room[0] / 2 + rng.uniform(-1, 1), room[1] - 0.8, rng.uniform(0.4, 1.6)])
    centre = src + np.array([rng.uniform(-0.5, 0.5), -distance, 0])
    centre[2] = 1.3
    T = float(sweep_seconds)
    n = int(T * fs)
    # true path at 400 Hz (one figure of eight), the mic is the bottom one
    env_hz = 400.0
    te = np.arange(int(T * env_hz) + 1) / env_hz
    v = src - centre
    a0 = np.arctan2(v[1], v[0]) + np.radians(rng.uniform(-aim_deg, aim_deg))
    look = centre + np.array([np.cos(a0), np.sin(a0), 0.0])     # camera held level
    pos, axes = sweep_path(centre, look, len(te), rng)
    mic = mic_points(pos, axes, 0.15)[0]
    comps = tonal_components(kind, rng)
    if comps is None:
        # broadband: Doppler is irrelevant to the outcome (the tracker finds no line), so the
        # mic is held at the sweep centre and the sound goes through the static room response
        from .sim import rir
        s = steady_source(kind, fs, n + 16000, rng)
        y = fftconvolve(s, rir(room, src, mic[len(mic) // 2], fs, rt60))[12000:12000 + n]
    else:
        freqs, amps, phases, nrel = comps
        imgs, g = image_sources(room, src, rt60, rng=rng, ref=mic.mean(0))
        y = render_moving(imgs, g, freqs, amps, phases, te, mic, fs, n)
        if nrel:
            from .sim import rir
            s = rng.standard_normal(n + 16000) * nrel
            y += fftconvolve(s, rir(room, src, mic[len(mic) // 2], fs, rt60))[12000:12000 + n]
    y += rng.standard_normal(n) * np.sqrt(np.mean(y ** 2)) * 10 ** (-snr_db / 20)
    # tracked poses at pose_hz with drift + jitter
    tp = np.arange(int(T * pose_hz) + 1) / pose_hz
    P = np.stack([np.interp(tp, te, pos[:, k]) for k in range(3)], 1)
    A = np.stack([np.interp(tp, te, axes[:, k]) for k in range(3)], 1)
    P = P + _slow_noise(len(tp), pose_hz, 1.0, rng, smooth=smooth_drift) * track_cm / 100 \
        + rng.standard_normal(P.shape) * jitter_mm / 1000
    A = A + _slow_noise(len(tp), pose_hz, 1.0, rng, smooth=smooth_drift) * np.radians(track_deg) \
        + rng.standard_normal(A.shape) * np.radians(track_deg) / 10
    A /= np.linalg.norm(A, axis=1, keepdims=True)
    track = track_tones(y, fs)
    res = solve_mono(track, tp + sync_ms / 1000, P, A, level_weight=level_weight, doppler=doppler)
    res["truth"] = src.tolist()
    res["aim_error_deg"] = float(np.degrees(np.arccos(np.clip((look - centre) @ v / np.linalg.norm(v), -1, 1))))
    if return_track:
        res["_track"], res["_y"], res["_poses"] = track, y, (tp + sync_ms / 1000, P, A)
    if res.get("refused"):
        res["direction_error_deg"] = float("nan")
        return float("nan"), res
    err = float(np.linalg.norm(np.asarray(res["point"]) - src))
    c = mic.mean(0)
    u, v = np.asarray(res["point"]) - c, src - c
    res["direction_error_deg"] = float(np.degrees(np.arccos(np.clip(u @ v / np.linalg.norm(u) / np.linalg.norm(v), -1, 1))))
    return err, res
