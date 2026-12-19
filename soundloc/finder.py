"""Handheld Finder: one compact mic array, held in the hand, that guides a person to a sound.

Hardware: a miniDSP UMA-16 v2 (16 MEMS mics on one USB board) and a Raspberry Pi 5,
optionally with a BNO085 orientation sensor.  The engine gives, for every sound, the
direction in the device frame (x right, y forward, z up) and, within about 1 m, the
distance.  With the orientation sensor the arrow keeps pointing at the last sound while
the person turns, so intermittent sounds (rattles, knocks, beeps) can be followed.
"""
from __future__ import annotations

import threading
import time

import numpy as np

# The UMA-16 v2 has a 4 x 4 grid of mics.  The pitch and the channel order below must
# match the board: check miniDSP's drawing, then a knock 50 cm straight ahead must show
# as "straight ahead" (run `soundloc finder` and watch the arrow).
UMA16_PITCH = 0.042


def grid_geometry(rows=4, cols=4, pitch=UMA16_PITCH):
    """Mic positions in the device frame, row by row from the top left as seen from behind
    the board (the side the user holds), the array lying in the x-z plane facing +y."""
    xs = (np.arange(cols) - (cols - 1) / 2) * pitch
    zs = ((rows - 1) / 2 - np.arange(rows)) * pitch
    return [[round(float(x), 4), 0.0, round(float(z), 4)] for z in zs for x in xs]


FINDER_DEFAULTS = {
    "name": "Finder",
    "mode": "finder",
    "samplerate": 48000,
    "channels": list(range(16)),
    "mics": grid_geometry(),
    "heights": None,
    "bounds": None,
    "band": [400, 8000],          # rattles, squeaks, knocks, beeps; skips most hum and road noise
    "threshold_db": 10.0,
    "refractory_ms": 250,
    "imu": "auto",                # "auto": use a BNO085 on I2C if one answers, else none
}


def finder_config(cfg: dict) -> dict:
    """Apply the Finder profile to keys the user has not set for it."""
    out = dict(cfg)
    if out.get("mode") != "finder":
        out.update(FINDER_DEFAULTS)
    else:
        for k, v in FINDER_DEFAULTS.items():
            out.setdefault(k, v)
    return out


class Imu:
    """Orientation of the device as a quaternion [w, x, y, z] (device frame -> world).

    Uses a BNO085 over I2C (game rotation vector: gyro + accelerometer, no magnetometer,
    so steel car bodies and machines do not disturb it).  Mount it with its axes along
    the device axes.  Not tested on hardware yet.
    """

    def __init__(self, sensor):
        self.sensor = sensor
        self.q = None
        self.lock = threading.Lock()
        self.running = True
        threading.Thread(target=self._loop, daemon=True).start()

    @classmethod
    def open(cls):
        try:
            import board  # type: ignore
            import busio  # type: ignore
            from adafruit_bno08x import BNO_REPORT_GAME_ROTATION_VECTOR  # type: ignore
            from adafruit_bno08x.i2c import BNO08X_I2C  # type: ignore
            bno = BNO08X_I2C(busio.I2C(board.SCL, board.SDA, frequency=400000))
            bno.enable_feature(BNO_REPORT_GAME_ROTATION_VECTOR)
            return cls(bno)
        except Exception:
            return None

    def _loop(self):
        while self.running:
            try:
                i, j, k, r = self.sensor.game_quaternion
                with self.lock:
                    self.q = [float(r), float(i), float(j), float(k)]
            except Exception:
                pass
            time.sleep(0.02)

    def read(self):
        with self.lock:
            return None if self.q is None else list(self.q)

    def close(self):
        self.running = False


def rotate(q, v):
    """Rotate vector v by quaternion q = [w, x, y, z]."""
    w, x, y, z = q
    u = np.array([x, y, z])
    v = np.asarray(v, float)
    return v + 2 * np.cross(u, np.cross(u, v) + w * v)


def to_device(q_now, world_vec):
    """World vector -> current device frame (inverse rotation)."""
    w, x, y, z = q_now
    return rotate([w, -x, -y, -z], world_vec)
