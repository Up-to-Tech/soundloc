"""Command line: soundloc serve | demo | locate | devices | record | bench."""
from __future__ import annotations

import argparse
import json
import sys

import numpy as np

from . import config as cfgmod


def _locate_file(args):
    import soundfile as sf
    from .dsp import OnsetDetector, speed_of_sound
    from .localize import Localizer
    cfg = cfgmod.load(args.config)
    x, fs = sf.read(args.wav, always_2d=True)
    x = x[:, cfg["channels"]] if x.shape[1] > len(cfg["mics"]) else x
    loc = Localizer(cfg["mics"], fs, speed_of_sound(cfg["temperature_c"]), bounds=cfg["bounds"],
                    band=tuple(cfg["band"]), mode=cfg.get("mode", "3d"))
    det = OnsetDetector(fs, x.shape[1], tuple(cfg["band"]), threshold_db=cfg["threshold_db"],
                        refractory_ms=cfg["refractory_ms"])
    onsets = []
    for s in range(0, len(x), 1024):
        onsets += det.process(x[s:s + 1024])
    post = int((0.01 + loc.window_seconds()) * fs)
    for o in onsets:
        a = o - int(0.01 * fs)
        if a < 0 or o + post > len(x):
            continue
        noise = x[max(0, a - int(0.5 * fs)):max(0, a - int(0.02 * fs))]
        f = loc.locate(x[a:o + post], noise if len(noise) > 1000 else None)
        d = f.to_dict()
        d["time_s"] = round(o / fs, 3)
        print(json.dumps(d))


def _record(args):
    import sounddevice as sd
    import soundfile as sf
    cfg = cfgmod.load(args.config)
    ch = cfg["channels"]
    print(f"recording {args.seconds}s from device {cfg['device']} channels {ch} ...")
    x = sd.rec(int(args.seconds * cfg["samplerate"]), samplerate=cfg["samplerate"],
               channels=max(ch) + 1, device=cfg["device"], dtype="float32")
    sd.wait()
    sf.write(args.out, x[:, ch], cfg["samplerate"])
    print("saved", args.out, "peak dBFS per channel:",
          np.round(20 * np.log10(np.abs(x[:, ch]).max(0) + 1e-9), 1).tolist())


def main(argv=None):
    p = argparse.ArgumentParser(prog="soundloc", description=__doc__)
    p.add_argument("--config", default="soundloc.json")
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("serve", help="web UI (live microphones or demo)")
    s.add_argument("--port", type=int, default=8765)
    s.add_argument("--no-browser", action="store_true")
    d = sub.add_parser("demo", help="web UI with the simulated room already running")
    d.add_argument("--port", type=int, default=8765)
    d.add_argument("--no-browser", action="store_true")
    f = sub.add_parser("finder", help="hand-held Finder: 16-mic array guides you to the sound")
    f.add_argument("--demo", action="store_true", help="simulated rattle, no hardware")
    f.add_argument("--host", default="127.0.0.1",
                   help="0.0.0.0 to reach it from a phone on the device's Wi-Fi")
    f.add_argument("--port", type=int, default=8765)
    f.add_argument("--no-browser", action="store_true")
    l_ = sub.add_parser("locate", help="locate every event in a multichannel WAV file")
    l_.add_argument("wav")
    sub.add_parser("devices", help="list audio input devices")
    r = sub.add_parser("record", help="record a multichannel WAV for offline analysis")
    r.add_argument("out")
    r.add_argument("--seconds", type=float, default=20)
    b = sub.add_parser("bench", help="accuracy benchmark in simulated rooms")
    b.add_argument("--quick", action="store_true")
    b.add_argument("--out", default="bench/results.json")
    a = p.parse_args(argv)

    if a.cmd in ("serve", "demo"):
        from .server import serve
        serve(a.config, a.port, not a.no_browser, autostart="demo" if a.cmd == "demo" else None)
    elif a.cmd == "finder":
        from .server import serve
        cfg = a.config if a.config != "soundloc.json" else "finder.json"
        serve(cfg, a.port, not a.no_browser, autostart="demo" if a.demo else "live", host=a.host,
              finder=True)
    elif a.cmd == "locate":
        _locate_file(a)
    elif a.cmd == "devices":
        from .server import list_devices
        for dv in list_devices():
            print(f"{dv['index']:>3}  {dv['inputs']:>2} in  {dv['api']:<22} {dv['name']}")
    elif a.cmd == "record":
        _record(a)
    elif a.cmd == "bench":
        from .bench import run
        run(quick=a.quick, out=a.out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
