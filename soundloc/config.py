"""Configuration file (JSON) with sensible defaults."""
from __future__ import annotations

import json
from pathlib import Path

DEMO_ROOM = [8.0, 6.0, 3.0]
DEMO_MICS = [[0.3, 0.3, 0.5], [7.7, 0.3, 2.5], [7.7, 5.7, 0.5], [0.3, 5.7, 2.5],
             [4.0, 0.2, 1.5], [4.0, 5.8, 2.0], [0.2, 3.0, 1.0], [7.8, 3.0, 1.2]]

DEFAULTS = {
    "name": "My space",
    "device": None,              # sounddevice index or name; None = system default
    "samplerate": 48000,
    "channels": list(range(8)),  # interface inputs used, in mic order
    "mics": DEMO_MICS,           # metres, x/y on the floor plan, z = height
    "heights": None,             # optional measured heights used by calibration
    "bounds": [[0, 0, 0], DEMO_ROOM],
    "temperature_c": 20.0,
    "band": [200, 8000],
    "threshold_db": 12.0,
    "refractory_ms": 300,
    "mode": "3d",                # "3d" (distributed mics) or "direction" (compact array)
    "log_csv": "events.csv",
}


def load(path: str | Path) -> dict:
    cfg = json.loads(json.dumps(DEFAULTS))
    p = Path(path)
    if p.exists():
        cfg.update(json.loads(p.read_text(encoding="utf-8")))
    return cfg


def save(cfg: dict, path: str | Path) -> None:
    Path(path).write_text(json.dumps(cfg, indent=2), encoding="utf-8")
