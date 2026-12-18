"""Accuracy benchmark in simulated reverberant spaces (end-to-end: detector -> localiser)."""
from __future__ import annotations

import json
import time
from pathlib import Path

import numpy as np

from .calibrate import arrival_times, solve_geometry
from .dsp import OnsetDetector
from .localize import Localizer
from .sim import simulate

FS = 48000


def _corners(room, inset=0.3, z_lo=0.5, z_hi=None):
    L, W, H = room
    z_hi = z_hi or H - 0.5
    return [[inset, inset, z_lo], [L - inset, inset, z_hi], [L - inset, W - inset, z_lo], [inset, W - inset, z_hi],
            [L / 2, inset, (z_lo + z_hi) / 2 + 0.3], [L / 2, W - inset, (z_lo + z_hi) / 2 - 0.3],
            [inset, W / 2, (z_lo + z_hi) / 2], [L - inset, W / 2, (z_lo + z_hi) / 2 + 0.2]]


SCENARIOS = [
    dict(key="room", name="Living room 6x5x2.7 m, RT60 0.4 s, 8 mics", room=[6, 5, 2.7], rt60=0.4),
    dict(key="office", name="Open office 15x10x3 m, RT60 0.8 s, 8 mics", room=[15, 10, 3], rt60=0.8),
    dict(key="hall", name="Hall / warehouse 25x15x6 m, RT60 1.5 s, 8 mics", room=[25, 15, 6], rt60=1.5),
    dict(key="occluded", name="Office 10x8x3 m with 2 shelving units blocking line of sight, RT60 0.6 s",
         room=[10, 8, 3], rt60=0.6,
         obstacles=[([3.0, 2.5, 0.0], [3.4, 5.5, 2.2]), ([6.5, 1.0, 0.0], [6.9, 4.0, 2.2])]),
    dict(key="occluded12", name="Same cluttered office, 12 ceiling-height mics (2 per aisle)",
         room=[10, 8, 3], rt60=0.6,
         obstacles=[([3.0, 2.5, 0.0], [3.4, 5.5, 2.2]), ([6.5, 1.0, 0.0], [6.9, 4.0, 2.2])],
         mics=_corners([10, 8, 3], z_lo=2.5, z_hi=2.85) + [[1.6, 4.0, 2.9], [5.0, 2.0, 2.9], [5.0, 6.0, 2.9],
                                                         [8.5, 5.5, 2.9]]),
    dict(key="budget6", name="Living room, budget kit: 6 mics", room=[6, 5, 2.7], rt60=0.4, n_mics=6),
]
KINDS = ["clap", "knock", "voice", "beep"]


def _detect_window(x, loc):
    det = OnsetDetector(FS, x.shape[1])
    on = []
    for s in range(0, len(x), 1024):
        on += det.process(x[s:s + 1024])
    if not on:
        return None, None
    o = on[0]
    a = o - int(0.01 * FS)
    return x[a:o + int((0.01 + loc.window_seconds()) * FS)], x[max(0, a - int(0.5 * FS)):a - int(0.02 * FS)]


def run_scenario(sc, n_per_kind, snr_db, rng):
    room = np.asarray(sc["room"], float)
    mics = np.asarray(sc.get("mics") or _corners(room))[: sc.get("n_mics", 12)]
    loc = Localizer(mics, FS, 343.0, bounds=[[0, 0, 0], room.tolist()])
    res = {}
    for kind in KINDS:
        errs, times, missed, conf = [], [], 0, []
        for _ in range(n_per_kind):
            src = rng.uniform([0.4, 0.4, 0.2], room - [0.4, 0.4, 0.4])
            for lo, hi in sc.get("obstacles", []):   # keep sources out of the shelves
                if np.all(src >= lo) and np.all(src <= hi):
                    src[0] = hi[0] + 0.3
            x, _ = simulate(room, mics, src, FS, sc["rt60"], kind, snr_db, sc.get("obstacles", ()),
                            pre=0.7, rng=rng)
            w, nz = _detect_window(x, loc)
            if w is None:
                missed += 1
                continue
            t = time.time()
            f = loc.locate(w, nz)
            times.append(time.time() - t)
            conf.append(f.confidence)
            errs.append(float(np.linalg.norm(np.asarray(f.position) - src)))
        e = np.asarray(errs)
        res[kind] = dict(n=len(e), missed=missed, median_m=float(np.median(e)), p90_m=float(np.percentile(e, 90)),
                         max_m=float(e.max()), within_10cm=float(np.mean(e < 0.10)),
                         within_30cm=float(np.mean(e < 0.30)), mean_time_s=float(np.mean(times)))
    return res


def run_repeated(sc, n_sources, reps, rng, kind="knock"):
    """A repeating sound (e.g. knocking pipe): error of the hotspot after `reps` events."""
    from .localize import hotspot
    room = np.asarray(sc["room"], float)
    mics = np.asarray(sc.get("mics") or _corners(room))
    loc = Localizer(mics, FS, 343.0, bounds=[[0, 0, 0], room.tolist()])
    single, hot = [], []
    for _ in range(n_sources):
        src = rng.uniform([0.4, 0.4, 0.2], room - [0.4, 0.4, 0.4])
        for lo, hi in sc.get("obstacles", []):
            if np.all(src >= lo) and np.all(src <= hi):
                src[0] = hi[0] + 0.3
        fixes = []
        for _ in range(reps):
            x, _ = simulate(room, mics, src, FS, sc["rt60"], kind, 20, sc.get("obstacles", ()), pre=0.7, rng=rng)
            w, nz = _detect_window(x, loc)
            if w is not None:
                f = loc.locate(w, nz)
                fixes.append((f.position, f.confidence))
                single.append(float(np.linalg.norm(np.asarray(f.position) - src)))
        c, _ = hotspot([p for p, _ in fixes], [cf for _, cf in fixes])
        hot.append(float(np.linalg.norm(c - src)))
    return dict(single_median_m=float(np.median(single)), single_within_30cm=float(np.mean(np.asarray(single) < 0.3)),
                hotspot_median_m=float(np.median(hot)), hotspot_within_30cm=float(np.mean(np.asarray(hot) < 0.3)),
                hotspot_max_m=float(np.max(hot)), reps=reps, sources=n_sources)


def run_calibration(trials, rng):
    from scipy.linalg import orthogonal_procrustes
    room = np.array([8.0, 6.0, 3.0])
    out = {"no_heights": [], "with_heights": []}
    for _ in range(trials):
        mics = rng.uniform([0.2, 0.2, 0.3], room - [0.2, 0.2, 0.3], (8, 3))
        T, near = [], []
        for i in range(8):
            off = rng.normal(0, 1, 3)
            src = np.clip(mics[i] + off / np.linalg.norm(off) * rng.uniform(0.04, 0.12), 0.05, room - 0.05)
            x, st = simulate(room, mics, src, FS, 0.6, "clap", 30, rng=rng)
            t, ref = arrival_times(x[st - 480: st + int(0.12 * FS)], FS, noise=x[: st - 960])
            T.append(t)
            near.append(ref)
        for key, h in (("no_heights", None), ("with_heights", mics[:, 2])):
            P = solve_geometry(T, near, heights=h)["mics"]
            a, b = P - P.mean(0), mics - mics.mean(0)
            R, _ = orthogonal_procrustes(a, b)
            out[key].append(float(np.linalg.norm(a @ R - b, axis=1).max()))
    return {k: dict(median_max_err_m=float(np.median(v)), worst_m=float(np.max(v))) for k, v in out.items()}


def run_direction(n, rng):
    """miniDSP UMA-16-like 4x4 array (42 mm pitch) as a DIY acoustic camera."""
    room = np.array([10.0, 8.0, 3.0])
    g = (np.arange(4) - 1.5) * 0.042
    arr = np.array([[5.0, 0.3 + 0.0, 1.5 + 0.0]]) + np.array([[a, 0.0, b] for a in g for b in g])
    loc = Localizer(arr - arr.mean(0), FS, 343.0, mode="direction", facing=[0, 1, 0])
    errs = []
    for _ in range(n):
        src = rng.uniform([1, 2, 0.3], [9, 7.5, 2.7])
        x, st = simulate(room, arr, src, FS, 0.6, rng.choice(["clap", "knock", "voice"]), 20, rng=rng)
        f = loc.locate(x[st - 240: st + int(0.03 * FS)])
        u = (src - arr.mean(0)) / np.linalg.norm(src - arr.mean(0))
        errs.append(float(np.rad2deg(np.arccos(np.clip(np.dot(u, f.position), -1, 1)))))
    e = np.asarray(errs)
    return dict(median_deg=float(np.median(e)), p90_deg=float(np.percentile(e, 90)))


def run(quick=False, out="bench/results.json", seed=7):
    rng = np.random.default_rng(seed)
    n = 3 if quick else 8
    results = {"snr_db": 20, "per_kind": n, "scenarios": {}}
    for sc in SCENARIOS:
        t = time.time()
        r = run_scenario(sc, n, 20, rng)
        results["scenarios"][sc["key"]] = {"name": sc["name"], "results": r}
        print(f"\n{sc['name']}  ({time.time() - t:.0f}s)")
        for k, v in r.items():
            print(f"  {k:6s} median {v['median_m'] * 100:6.1f} cm  p90 {v['p90_m'] * 100:6.1f} cm  "
                  f"<30cm {v['within_30cm'] * 100:4.0f}%  missed {v['missed']}  {v['mean_time_s']:.2f}s/event")
    occ = [s for s in SCENARIOS if s["key"] == "occluded12"][0]
    results["repeated_knock_occluded12"] = run_repeated(occ, 3 if quick else 6, 6 if quick else 8, rng)
    print("\nrepeated knock, cluttered office, 12 mics:", results["repeated_knock_occluded12"])
    results["calibration"] = run_calibration(2 if quick else 5, rng)
    print("\nclap calibration (8 mics, worst mic error):", results["calibration"])
    results["direction_uma16"] = run_direction(8 if quick else 24, rng)
    print("compact 16-mic array direction error:", results["direction_uma16"])
    Path(out).parent.mkdir(parents=True, exist_ok=True)
    Path(out).write_text(json.dumps(results, indent=2))
    return results
