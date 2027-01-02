"""Replay a test run exported by the Android app (Test bench > Save raw data).

The zip holds audio.wav (stereo 16-bit), audio_times.csv (frame, boot-clock nanos of each
audio block), poses.csv (t_nanos, mics' midpoint, channel-0 -> channel-1 axis, camera
position, sensor quaternion) and meta.json (app version, mic settings, truth, result).
See android/app/src/main/java/tech/upto/soundloc/sweep/ExportWriter.kt.

    python -m soundloc.replay run.zip            # summary, both mic orders
    python -m soundloc.replay run.zip --band 2000 5000

The replay rebuilds the app's windows, pairs each with the nearest pose in time, recomputes the
candidates with sweep.window_candidates and solves with sweep.solve, so real recordings can be
used to tune the method off the phone.
"""
from __future__ import annotations

import argparse
import csv
import io
import json
import wave
import zipfile

import numpy as np

from .sweep import C, solve, window_candidates


def load(path):
    """Read an export into numpy arrays: x (n, 2) float, fs, times (k, 2) int, poses dict, meta."""
    with zipfile.ZipFile(path) as z:
        with wave.open(io.BytesIO(z.read("audio.wav"))) as w:
            fs = w.getframerate(); ch = w.getnchannels()
            x = np.frombuffer(w.readframes(w.getnframes()), "<i2").astype(float).reshape(-1, ch) / 32767.0
        times = np.array([[int(r["frame"]), int(r["nanos"])] for r in csv.DictReader(io.StringIO(z.read("audio_times.csv").decode()))], dtype=np.int64)
        rows = list(csv.DictReader(io.StringIO(z.read("poses.csv").decode())))
        poses = {k: np.array([float(r[k]) for r in rows]) for k in rows[0]} if rows else {}
        meta = json.loads(z.read("meta.json"))
    return dict(x=x, fs=fs, times=times, poses=poses, meta=meta)


def windows(rec, max_gap_ns=150_000_000):
    """The app's windows: (audio window (n, 2), mics' midpoint, axis) for each pose matched in time."""
    x, fs, times, P = rec["x"], rec["fs"], rec["times"], rec["poses"]
    n = int(rec["meta"].get("window") or 4096 * fs // 48000)
    if len(times) < 2 or not P:
        return []
    tp = P["t_nanos"]
    mid = np.stack([P["mid_x"], P["mid_y"], P["mid_z"]], 1)
    ax = np.stack([P["axis_x"], P["axis_y"], P["axis_z"]], 1)
    out = []
    for s in range(0, len(x) - n + 1, n):
        c = s + n / 2
        t = np.interp(c, times[:, 0], times[:, 1].astype(float))
        k = int(np.argmin(np.abs(tp - t)))
        if abs(tp[k] - t) <= max_gap_ns:
            out.append((x[s:s + n], mid[k], ax[k]))
    return out


def replay(path, band=(200.0, 8000.0), k=3):
    """Re-run the sweep on an export.  Returns a dict per mic order with point, error vs truth."""
    rec = load(path)
    m = rec["meta"]; fs = rec["fs"]
    spacing = float(m.get("spacing") or 0.15); offset = float(m.get("offset") or 0.0)
    W = windows(rec)
    if not W:
        raise ValueError("no audio window matched a pose")
    P = np.array([w[1] for w in W]); A = np.array([w[2] for w in W])
    hi = min(band[1], fs / 2 - 1)
    cands = [window_candidates(w[0], fs, spacing, offset, k=k, band=(band[0], hi)) for w in W]
    truths = [np.asarray(t, float) for t in (m.get("truths") or [])]
    out = {"windows": len(W), "app": m.get("app"), "phone": m.get("phone"), "source": m.get("source"),
           "spacing_cm": spacing * 100, "app_result": m.get("result")}
    for name, sign in (("as listed", 1.0), ("swapped", -1.0)):
        cs = [[(sign * c, w) for c, w in cl] for cl in cands]
        r = solve(P, A, cs, spacing, centre_offset=0.0)
        if truths:
            e = [float(np.linalg.norm(np.asarray(r["point"]) - t)) for t in truths]
            r["error_m"] = min(e)
            c0 = np.mean(P, 0); u = np.asarray(r["point"]) - c0; v = truths[int(np.argmin(e))] - c0
            r["direction_error_deg"] = float(np.degrees(np.arccos(np.clip(u @ v / np.linalg.norm(u) / np.linalg.norm(v), -1, 1))))
        out[name] = r
    # how the measured cones are spread: physical timing gives cosines spread over -1..1
    top = np.array([max(cl, key=lambda t: t[1])[0] for cl in cands if cl])
    out["cos_ends_share"] = float(np.mean(np.abs(top) > 0.9)) if len(top) else None
    out["cos_broadside_share"] = float(np.mean(np.abs(top) < 0.1)) if len(top) else None
    return out


def write_export(path, x, fs, times, poses, meta):
    """Write the app's export format (used by the tests to round-trip a simulated sweep)."""
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(2); w.setsampwidth(2); w.setframerate(fs)
        w.writeframes((np.clip(x, -1, 1) * 32767).astype("<i2").tobytes())
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("audio.wav", buf.getvalue())
        z.writestr("audio_times.csv", "frame,nanos\n" + "".join(f"{f},{t}\n" for f, t in times))
        cols = ["t_nanos", "mid_x", "mid_y", "mid_z", "axis_x", "axis_y", "axis_z", "cam_x", "cam_y", "cam_z", "qx", "qy", "qz", "qw"]
        z.writestr("poses.csv", ",".join(cols) + "\n" + "".join(",".join(str(v) for v in row) + "\n" for row in poses))
        z.writestr("meta.json", json.dumps(meta))


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("zip"); ap.add_argument("--band", nargs=2, type=float, default=(200.0, 8000.0))
    a = ap.parse_args(argv)
    r = replay(a.zip, tuple(a.band))
    print(f"{r['app']} · {r['phone']} · {r['source']} · {r['windows']} windows · spacing {r['spacing_cm']:.1f} cm")
    for name in ("as listed", "swapped"):
        s = r[name]
        err = f", error {s['error_m'] * 100:.1f} cm, direction {s['direction_error_deg']:.1f} deg" if "error_m" in s else ""
        print(f"  {name:9s}: score {s['score']:.3f}, {s['distance']:.2f} m from the sweep, spread {s['spread'] * 100:.0f} cm{err}")
    print(f"  best cone at the ends {r['cos_ends_share']:.0%}, broadside {r['cos_broadside_share']:.0%}")


if __name__ == "__main__":
    main()
