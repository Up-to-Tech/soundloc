"""Signal processing: GCC-PHAT pair bank and a streaming onset detector."""
from __future__ import annotations

import numpy as np
from scipy.ndimage import maximum_filter1d, uniform_filter1d
from scipy.signal import butter, sosfilt, sosfilt_zi
from scipy.signal.windows import tukey


def speed_of_sound(temp_c: float = 20.0) -> float:
    """Speed of sound in dry air (m/s)."""
    return 331.3 * np.sqrt(1.0 + temp_c / 273.15)


def next_pow2(n: int) -> int:
    return 1 << (int(n) - 1).bit_length()


class GCCBank:
    """Generalised cross-correlation (PHAT-beta weighted) for a set of mic pairs.

    curve[p][k] holds the correlation at lag (k - L[p]) / fs_up seconds, where a
    positive lag means the sound reached mic i *later* than mic j
    (tau_ij = t_i - t_j = (d_i - d_j) / c).
    """

    def __init__(self, x: np.ndarray, fs: float, pairs, max_tau, band=(200.0, 8000.0),
                 beta: float = 1.0, upsample: int = 4, noise: np.ndarray | None = None):
        n, _ = x.shape
        nfft = next_pow2(2 * n)
        xw = x * tukey(n, 0.1)[:, None]
        X = np.fft.rfft(xw, n=nfft, axis=0)
        freqs = np.fft.rfftfreq(nfft, 1.0 / fs)
        mask = ((freqs >= band[0]) & (freqs <= min(band[1], fs / 2 * 0.95))).astype(float)
        # Noise-aware weighting: per-channel spectral-subtraction gain estimated from
        # audio recorded just before the event (approximates ML-weighted GCC).
        w = np.ones_like(X, dtype=float)
        if noise is not None and len(noise) >= n:
            npsd = np.zeros(X.shape)
            segs = 0
            for s0 in range(0, len(noise) - n + 1, max(1, n // 2)):
                npsd += np.abs(np.fft.rfft(noise[s0:s0 + n] * tukey(n, 0.1)[:, None], n=nfft, axis=0)) ** 2
                segs += 1
            npsd /= segs
            k = np.ones(15) / 15
            spsd = np.apply_along_axis(lambda v: np.convolve(v, k, "same"), 0, np.abs(X) ** 2)
            npsd = np.apply_along_axis(lambda v: np.convolve(v, k, "same"), 0, npsd)
            snr = np.maximum(spsd / (npsd + 1e-20) - 1.0, 0.0)
            w = snr / (1.0 + snr)
        nup = nfft * upsample
        self.fs_up = fs * upsample
        self.pairs = list(pairs)
        self.curves = []
        self.L = []
        for p, (i, j) in enumerate(self.pairs):
            G = X[:, i] * np.conj(X[:, j])
            wij = w[:, i] * w[:, j] * mask
            G = G / (np.abs(G) ** beta + 1e-12) * wij
            r = np.fft.irfft(G, n=nup) * (nup / (2.0 * max(wij.sum(), 1e-3)))
            L = int(np.ceil(max_tau[p] * self.fs_up)) + 2
            L = min(L, nup // 2 - 1)
            self.curves.append(np.concatenate([r[-L:], r[: L + 1]]))
            self.L.append(L)
        self.L = np.asarray(self.L)

    def smoothed(self, lag_span_s: float, how: str = "mean") -> list[np.ndarray]:
        """Lag-smoothed curves for coarse grids where one cell spans several lags.

        "mean" (default) approximates a spatially smoothed SRP map: the coherent
        direct-path peak stays dominant.  "max" is an upper bound (never misses the
        cell holding the peak) but lifts reverberant ghosts as much as the truth.
        """
        size = max(1, int(np.ceil(lag_span_s * self.fs_up)) | 1)
        if size <= 1:
            return self.stack()
        f = maximum_filter1d if how == "max" else uniform_filter1d
        return self.stack([f(c, size=size, mode="nearest") for c in self.curves])

    def stack(self, curves=None):
        """Pack curves into one padded 2-D array (P, Lmax) for vectorised lookup."""
        curves = self.curves if curves is None else curves
        Lm = int(self.L.max())
        A = np.zeros((len(curves), 2 * Lm + 1), dtype=np.float32)
        for p, c in enumerate(curves):
            off = Lm - self.L[p]
            A[p, off:off + len(c)] = c
        return A

    def lookup(self, tau: np.ndarray, curves=None) -> np.ndarray:
        """tau: (N, P) lags in seconds -> correlation values (N, P), linear interp."""
        A = curves if isinstance(curves, np.ndarray) else self.stack(curves)
        Lm = (A.shape[1] - 1) // 2
        idx = np.clip(tau * self.fs_up + Lm, 0, A.shape[1] - 1.001)
        i0 = idx.astype(np.int64)
        f = (idx - i0).astype(np.float32)
        flat = A.ravel()
        base = (np.arange(A.shape[0]) * A.shape[1])[None, :]
        a = flat[i0 + base]
        b = flat[i0 + 1 + base]
        return a + (b - a) * f

    def peak_near(self, p: int, tau_pred: float, tol_s: float):
        """Highest peak of pair p within +-tol of the predicted lag (parabolic refine)."""
        c = self.curves[p]
        L = self.L[p]
        lo = int(max(0, np.floor((tau_pred - tol_s) * self.fs_up + L)))
        hi = int(min(len(c) - 1, np.ceil((tau_pred + tol_s) * self.fs_up + L)))
        if hi - lo < 2:
            return tau_pred, 0.0
        k = lo + int(np.argmax(c[lo: hi + 1]))
        delta = 0.0
        if 0 < k < len(c) - 1:
            a, b, d = c[k - 1], c[k], c[k + 1]
            den = a - 2 * b + d
            if den < 0:
                delta = 0.5 * (a - d) / den
        return (k + delta - L) / self.fs_up, float(c[k])

    def global_peak(self, p: int):
        c = self.curves[p]
        k = int(np.argmax(c))
        return (k - self.L[p]) / self.fs_up, float(c[k])


class OnsetDetector:
    """Streaming impulsive-event detector on band-passed multichannel energy.

    Feed blocks of shape (n, M) with ``process``; it returns absolute sample
    indices of detected onsets.  The noise floor tracks slowly upward and
    quickly downward so steady background noise does not trigger events.
    """

    def __init__(self, fs: float, channels: int, band=(200.0, 8000.0), frame_ms: float = 5.0,
                 threshold_db: float = 12.0, refractory_ms: float = 250.0, floor_tc_s: float = 3.0):
        self.fs = fs
        self.frame = max(16, int(fs * frame_ms / 1000))
        self.threshold_db = threshold_db
        self.refractory = int(fs * refractory_ms / 1000)
        self.alpha_up = self.frame / (fs * floor_tc_s)
        hi = min(band[1], fs / 2 * 0.95)
        self.sos = butter(4, [band[0], hi], btype="band", fs=fs, output="sos")
        self.zi = np.repeat(sosfilt_zi(self.sos)[:, :, None], channels, axis=2) * 0.0
        self.buf = np.zeros((0, channels))
        self.pos = 0            # absolute index of buf[0]
        self.floor_db = None
        self.last_onset = -10 ** 12
        self.level_db = -120.0
        self.loud_frames = 0

    def process(self, block: np.ndarray) -> list[int]:
        y, self.zi = sosfilt(self.sos, block, axis=0, zi=self.zi)
        self.buf = np.concatenate([self.buf, y])
        onsets = []
        nfr = len(self.buf) // self.frame
        for f in range(nfr):
            seg = self.buf[f * self.frame:(f + 1) * self.frame]
            e = 10 * np.log10(np.mean(seg ** 2) + 1e-20)
            self.level_db = e
            start = self.pos + f * self.frame
            if self.floor_db is None:
                self.floor_db = e
                continue
            if e > self.floor_db + self.threshold_db:
                if start - self.last_onset > self.refractory:
                    # refine onset: first sample in this frame above half the frame peak
                    env = np.max(np.abs(seg), axis=1)
                    k = int(np.argmax(env > 0.5 * env.max()))
                    onsets.append(start + k)
                    self.last_onset = start + k
                self.loud_frames += 1
                # an event lasting > 2 s is a new background level, not an event
                if self.loud_frames * self.frame > 2 * self.fs:
                    self.floor_db += 4 * self.alpha_up * (e - self.floor_db)
                continue
            self.loud_frames = 0
            if e < self.floor_db:
                self.floor_db += 0.3 * (e - self.floor_db)
            else:
                self.floor_db += self.alpha_up * (e - self.floor_db)
        used = nfr * self.frame
        self.buf = self.buf[used:]
        self.pos += used
        return onsets


def first_arrivals(x: np.ndarray, fs: float, noise: np.ndarray | None = None, band=(200.0, 8000.0),
                   k_noise: float = 6.0, k_peak: float = 0.15):
    """Per-channel first-arrival sample index (precedence: the direct path comes first).

    Returns (idx, snr_db) arrays.  idx is -1 when nothing clears the noise floor.
    """
    hi = min(band[1], fs / 2 * 0.95)
    sos = butter(4, [band[0], hi], btype="band", fs=fs, output="sos")
    y = sosfilt(sos, x, axis=0)
    sm = max(1, int(0.0005 * fs))
    env = uniform_filter1d(np.abs(y), size=sm, axis=0)
    if noise is not None and len(noise) > sm * 10:
        nz = uniform_filter1d(np.abs(sosfilt(sos, noise, axis=0)), size=sm, axis=0)[len(noise) // 10:]
        floor = np.percentile(nz, 99, axis=0)
    else:
        floor = np.median(env, axis=0)
    peak = env.max(axis=0)
    idx = np.full(x.shape[1], -1)
    snr = 20 * np.log10(peak / (floor + 1e-20) + 1e-20)
    for m in range(x.shape[1]):
        thr = max(k_noise * floor[m] / 3.0, k_peak * peak[m])
        above = np.nonzero(env[:, m] > thr)[0]
        if len(above) and peak[m] > 2 * floor[m]:
            i = above[0]
            # walk back to where the envelope meets the noise floor
            while i > 0 and env[i - 1, m] > 1.5 * floor[m] and env[i - 1, m] < env[i, m]:
                i -= 1
            idx[m] = i
    return idx, snr


def gate(x: np.ndarray, idx, fs: float, pre_ms: float = 2.0, post_ms: float = 10.0) -> np.ndarray:
    """Keep only [arrival - pre, arrival + post] on each channel (tapered)."""
    out = np.zeros_like(x)
    pre, post = int(pre_ms * fs / 1000), int(post_ms * fs / 1000)
    for m, i in enumerate(idx):
        if i < 0:
            out[:, m] = x[:, m]
            continue
        a, b = max(0, i - pre), min(len(x), i + post)
        if b - a > 4:
            out[a:b, m] = x[a:b, m] * tukey(b - a, 0.3)
    return out


def spectral_flatness(x: np.ndarray, fs: float, band=(200.0, 8000.0)) -> float:
    """Wiener entropy of the in-band power spectrum (1 = noise-like, ~0 = pure tone)."""
    X = np.abs(np.fft.rfft(x * tukey(len(x), 0.1)[:, None], axis=0)) ** 2
    f = np.fft.rfftfreq(len(x), 1 / fs)
    P = X[(f >= band[0]) & (f <= band[1])].sum(1) + 1e-20
    return float(np.exp(np.mean(np.log(P))) / np.mean(P))
