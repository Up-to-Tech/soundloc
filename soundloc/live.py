"""Real-time engine: audio source -> ring buffer -> onset detector -> localiser / calibrator.

Sources: a multichannel sound card (sounddevice) or a built-in demo that simulates a
reverberant room, so the whole workflow can be tried without hardware.
"""
from __future__ import annotations

import csv
import queue
import threading
import time
from pathlib import Path

import numpy as np

from . import config as cfgmod
from .calibrate import arrival_times, solve_geometry
from .dsp import OnsetDetector, speed_of_sound
from .localize import Localizer, guidance
from .sim import rir, source_signal

BLOCK = 1024


# ------------------------------------------------------------------ sources
class LiveSource:
    def __init__(self, cfg):
        import sounddevice as sd
        self.ch = list(cfg["channels"])
        self.q: queue.Queue = queue.Queue(maxsize=200)
        device = cfg["device"]
        if device is None:   # default input too small (laptop mic): take the first that fits
            need = max(self.ch) + 1
            if sd.query_devices(kind="input")["max_input_channels"] < need:
                device = next((i for i, d in enumerate(sd.query_devices())
                               if d["max_input_channels"] >= need), None)
        self.stream = sd.InputStream(device=device, channels=max(self.ch) + 1,
                                     samplerate=cfg["samplerate"], blocksize=BLOCK, dtype="float32",
                                     callback=self._cb)
        self.overflows = 0

    def _cb(self, indata, frames, t, status):
        if status:
            self.overflows += 1
        try:
            self.q.put_nowait(indata[:, self.ch].copy())
        except queue.Full:
            self.overflows += 1

    def start(self):
        self.stream.start()

    def stop(self):
        self.stream.stop()
        self.stream.close()

    def read(self, timeout=0.5):
        return self.q.get(timeout=timeout)


class DemoSource:
    """Simulated 8 x 6 x 3 m room (RT60 0.6 s) with the demo mic layout as ground truth."""

    def __init__(self, cfg, calibrating=lambda: False):
        self.fs = cfg["samplerate"]
        self.room = np.asarray(cfgmod.DEMO_ROOM)
        self.rng = np.random.default_rng()
        self.finder = cfg.get("mode") == "finder"
        if self.finder:   # hand-held array 0.8 m from a wall, facing into the room
            self.origin = np.array([4.0, 0.8, 1.3])
            self.mics = self.origin + np.asarray(cfg["mics"], float)
            self.target, self.left = None, 0
        else:
            self.origin = np.zeros(3)
            self.mics = np.asarray(cfgmod.DEMO_MICS)
        self.M = len(self.mics)
        self.calibrating = calibrating
        self.n = 0
        self.pending = np.zeros((0, self.M))
        self.truth: list[tuple[int, list]] = []
        self.next_event = int(1.0 * self.fs)
        self.clap_mic = 0
        self.t0 = None

    def start(self):
        self.t0 = time.time()

    def stop(self):
        pass

    def _event(self):
        if self.calibrating():
            m = self.clap_mic % self.M
            self.clap_mic += 1
            off = self.rng.normal(0, 1, 3)
            src = self.mics[m] + off / np.linalg.norm(off) * self.rng.uniform(0.04, 0.1)
            kind = "clap"
        elif self.finder:   # one rattle that repeats, then moves somewhere else
            if self.left <= 0:
                for _ in range(100):
                    u = self.rng.normal(size=3)
                    u[1] = abs(u[1]) + 0.6
                    t = self.origin + u / np.linalg.norm(u) * self.rng.uniform(0.3, 3.0)
                    if np.all(t > 0.2) and np.all(t < self.room - 0.2):
                        break
                self.target, self.left = t, 8
            self.left -= 1
            src = self.target
            kind = self.rng.choice(["knock", "clap", "squeak"])
        else:
            src = self.rng.uniform([0.5, 0.5, 0.2], self.room - [0.5, 0.5, 0.3])
            kind = self.rng.choice(["clap", "knock", "voice", "beep"], p=[0.35, 0.3, 0.2, 0.15])
        src = np.clip(src, 0.05, self.room - 0.05)
        s = source_signal(kind, self.fs, self.rng) * self.rng.uniform(0.3, 1.0)
        hs = [rir(self.room, src, m, self.fs, 0.6) for m in self.mics]
        L = len(s) + max(len(h) for h in hs)
        y = np.zeros((L, self.M))
        for i, h in enumerate(hs):
            v = np.convolve(s, h)
            y[: len(v), i] = v
        y *= 4.0
        self.truth.append((self.n + len(self.pending), (src - self.origin).tolist(), str(kind)))
        self.truth = self.truth[-20:]
        if len(self.pending) < L:
            self.pending = np.vstack([self.pending, np.zeros((L - len(self.pending), self.M))])
        self.pending[:L] += y

    def read(self, timeout=0.5):
        # pace to real time
        due = self.t0 + (self.n + BLOCK) / self.fs
        dt = due - time.time()
        if dt > 0:
            time.sleep(dt)
        if self.n >= self.next_event:
            self._event()
            gap = 1.2 if self.calibrating() else self.rng.uniform(0.8, 1.5) if self.finder \
                else self.rng.uniform(1.5, 3.0)
            self.next_event = self.n + int(gap * self.fs)
        out = self.rng.standard_normal((BLOCK, self.M)) * 5e-4
        k = min(BLOCK, len(self.pending))
        out[:k] += self.pending[:k]
        self.pending = self.pending[k:]
        self.n += BLOCK
        return out.astype(np.float32)


# ------------------------------------------------------------------ engine
class Engine:
    def __init__(self, cfg: dict, emit, cfg_path=None):
        self.cfg = cfg
        self.emit = emit
        self.cfg_path = cfg_path
        self.running = False
        self.calibrating = False
        self.claps: list[tuple[np.ndarray, int]] = []
        self.source = None
        self.source_kind = None
        self.work: queue.Queue = queue.Queue(maxsize=8)
        self.fixes: list[dict] = []
        self._threads: list[threading.Thread] = []
        self.loc = None
        self.imu = None

    # ---------------- setup
    def _build_localizer(self):
        c = speed_of_sound(self.cfg["temperature_c"])
        self.loc = Localizer(self.cfg["mics"], self.cfg["samplerate"], c, bounds=self.cfg["bounds"],
                             band=tuple(self.cfg["band"]), mode=self.cfg.get("mode", "3d"),
                             facing=self.cfg.get("facing"))

    def start(self, kind="demo"):
        if self.running:
            self.stop()
        fs = self.cfg["samplerate"]
        if kind == "demo":
            self.source = DemoSource(self.cfg, calibrating=lambda: self.calibrating)
            M = self.source.M
        else:
            self.source = LiveSource(self.cfg)
            M = len(self.cfg["channels"])
        if len(self.cfg["mics"]) != M:
            raise ValueError(f"{M} channels but {len(self.cfg['mics'])} mic positions in the config")
        self.source_kind = kind
        self._build_localizer()
        self.M = M
        self.ring = np.zeros((int(fs * 4), M), dtype=np.float32)
        self.total = 0
        self.det = OnsetDetector(fs, M, tuple(self.cfg["band"]), threshold_db=self.cfg["threshold_db"],
                                 refractory_ms=self.cfg["refractory_ms"])
        self.pending: list[int] = []
        self.running = True
        self.source.start()
        self._threads = [threading.Thread(target=self._capture, daemon=True),
                         threading.Thread(target=self._worker, daemon=True)]
        if self.cfg.get("mode") == "finder" and kind != "demo" and self.cfg.get("imu", "auto") != "off":
            from .finder import Imu
            self.imu = self.imu or Imu.open()
            if self.imu:
                self._threads.append(threading.Thread(target=self._pose, daemon=True))
        for t in self._threads:
            t.start()
        self.emit({"type": "status", "running": True, "source": kind})

    def stop(self):
        self.running = False
        for t in self._threads:
            t.join(timeout=3)
        if self.source:
            try:
                self.source.stop()
            except Exception:
                pass
        self.emit({"type": "status", "running": False, "source": None})

    # ---------------- capture thread
    def _ring_get(self, a, b):
        R = len(self.ring)
        idx = np.arange(a, b) % R
        return self.ring[idx]

    def _capture(self):
        fs = self.cfg["samplerate"]
        last_level = 0.0
        while self.running:
            try:
                blk = self.source.read()
            except queue.Empty:
                continue
            n = len(blk)
            R = len(self.ring)
            idx = (self.total + np.arange(n)) % R
            self.ring[idx] = blk
            self.total += n
            for o in self.det.process(blk.astype(np.float64)):
                self.pending.append(o)
            post = 0.12 if self.calibrating else 0.01 + self.loc.window_seconds()
            ready = [o for o in self.pending if self.total >= o + int(post * fs)]
            for o in ready:
                self.pending.remove(o)
                a = o - int(0.01 * fs)
                if a - int(0.5 * fs) < self.total - R:
                    continue
                x = self._ring_get(a, o + int(post * fs)).astype(np.float64)
                noise = self._ring_get(a - int(0.5 * fs), a - int(0.02 * fs)).astype(np.float64)
                if self.calibrating:      # fast (~50 ms): handle inline, never queue behind fixes
                    self._clap(x, noise)
                    continue
                try:
                    self.work.put_nowait((o, x, noise, self.calibrating))
                except queue.Full:
                    self.emit({"type": "warn", "msg": "processing backlog: event dropped"})
            now = time.time()
            if now - last_level > 0.1:
                last_level = now
                pk = np.abs(blk).max(0)
                self.emit({"type": "level", "db": [round(float(20 * np.log10(v + 1e-9)), 1) for v in pk],
                           "floor_db": round(float(self.det.floor_db or -120), 1)})

    def _pose(self):
        while self.running:
            q = self.imu.read()
            if q:
                self.emit({"type": "pose", "q": [round(v, 5) for v in q]})
            time.sleep(1 / 15)

    # ---------------- worker thread
    def _worker(self):
        fs = self.cfg["samplerate"]
        while self.running:
            try:
                o, x, noise, calib = self.work.get(timeout=0.3)
            except queue.Empty:
                continue
            ts = time.time()
            if calib or self.calibrating:
                continue
            try:
                fix = self.loc.locate(x, noise)
                if self.cfg.get("mode") == "finder" and fix.confidence < 0.5:
                    continue   # echo tail or a sound the pairs disagree on: do not move the arrow
                d = fix.to_dict()
                d.update(type="fix", t=round(ts, 3), sample=int(o), proc_s=round(time.time() - ts, 2),
                         level_db=round(float(20 * np.log10(np.abs(x).max() + 1e-9)), 1))
                finder = self.cfg.get("mode") == "finder"
                if finder:
                    d.update({k: round(v, 1) for k, v in guidance(d["position"]).items()})
                    if self.imu:
                        d["q"] = self.imu.read()
                if isinstance(self.source, DemoSource):
                    tr = [tt for tt in self.source.truth if abs(tt[0] - o) < 0.08 * fs]
                    if tr:
                        t = np.array(tr[-1][1])
                        d["truth"] = [round(v, 3) for v in t]
                        d["kind"] = tr[-1][2]
                        if finder:
                            p = np.array(d["position"])
                            cosang = np.dot(p, t) / (np.linalg.norm(p) * np.linalg.norm(t))
                            d["truth_err_deg"] = round(float(np.degrees(np.arccos(np.clip(cosang, -1, 1)))), 2)
                            d["truth_range_m"] = round(float(np.linalg.norm(t)), 3)
                        else:
                            d["truth_err_m"] = round(float(np.linalg.norm(np.array(d["position"]) - t)), 3)
                self.fixes.append(d)
                self.fixes = self.fixes[-500:]
                self._log(d)
                self.emit(d)
            except Exception as e:  # keep the engine alive on a bad window
                self.emit({"type": "warn", "msg": f"processing error: {e}"})

    def _clap(self, x, noise):
        try:
            t, ref = arrival_times(x, self.cfg["samplerate"], c=speed_of_sound(self.cfg["temperature_c"]),
                                   noise=noise)
        except Exception as e:
            self.emit({"type": "warn", "msg": f"clap not usable: {e}"})
            return
        self.claps.append((t, ref))
        counts = np.bincount([r for _, r in self.claps], minlength=self.M).tolist()
        self.emit({"type": "clap", "mic": ref, "counts": counts})

    def _log(self, d):
        path = self.cfg.get("log_csv")
        if not path:
            return
        p = Path(path)
        new = not p.exists()
        with p.open("a", newline="", encoding="utf-8") as f:
            w = csv.writer(f)
            if new:
                w.writerow(["time", "x", "y", "z", "error_m", "confidence", "method", "level_db"])
            w.writerow([time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(d["t"])), *d["position"],
                        d["error_m"], d["confidence"], d["method"], d["level_db"]])

    # ---------------- calibration
    def calibration_start(self):
        self.claps = []
        self.calibrating = True
        while not self.work.empty():          # drop queued localisations
            try:
                self.work.get_nowait()
            except queue.Empty:
                break
        self.emit({"type": "calib", "state": "collecting", "counts": [0] * len(self.cfg["mics"])})

    def calibration_cancel(self):
        self.calibrating = False
        self.emit({"type": "calib", "state": "idle"})

    def calibration_solve(self, heights=None):
        covered = {r for _, r in self.claps}
        missing = [m for m in range(len(self.cfg["mics"])) if m not in covered]
        if missing:
            return {"ok": False, "error": f"no clap detected next to mic(s) {[m + 1 for m in missing]}"}
        res = solve_geometry([t for t, _ in self.claps], [r for _, r in self.claps],
                             c=speed_of_sound(self.cfg["temperature_c"]), heights=heights)
        P = res["mics"]
        lo = P.min(0) - [0.5, 0.5, 0]
        hi = P.max(0) + [0.5, 0.5, 0.5]
        lo[2] = 0.0
        out = {"ok": res["ok"], "mics": np.round(P, 3).tolist(), "rms_ms": round(res["rms_ms"], 4),
               "dropped": res["dropped"], "bounds": [np.round(lo, 2).tolist(), np.round(hi, 2).tolist()]}
        self.last_calibration = out
        return out

    def calibration_apply(self, mics, bounds):
        self.cfg["mics"] = mics
        self.cfg["bounds"] = bounds
        self.calibrating = False
        if self.cfg_path:
            cfgmod.save(self.cfg, self.cfg_path)
        self._build_localizer()
        self.emit({"type": "config", "cfg": self.cfg})
        self.emit({"type": "calib", "state": "idle"})

    def update_config(self, patch: dict):
        self.cfg.update(patch)
        if self.cfg_path:
            cfgmod.save(self.cfg, self.cfg_path)
        if self.running:
            self._build_localizer()
            self.det.threshold_db = self.cfg["threshold_db"]
        self.emit({"type": "config", "cfg": self.cfg})
