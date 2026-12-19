"""Local web UI (stdlib only).  Binds to 127.0.0.1."""
from __future__ import annotations

import json
import math
import queue
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from . import config as cfgmod
from .live import Engine

WEB = Path(__file__).parent / "web"


def _clean(o):
    """JSON has no NaN/Infinity: map non-finite floats to null."""
    if isinstance(o, float):
        return o if math.isfinite(o) else None
    if isinstance(o, dict):
        return {k: _clean(v) for k, v in o.items()}
    if isinstance(o, (list, tuple)):
        return [_clean(v) for v in o]
    return o


def dumps(o) -> str:
    return json.dumps(_clean(o))


class Hub:
    def __init__(self):
        self.clients: list[queue.Queue] = []
        self.lock = threading.Lock()

    def emit(self, msg: dict):
        data = dumps(msg)
        with self.lock:
            for q in list(self.clients):
                try:
                    q.put_nowait(data)
                except queue.Full:
                    pass

    def add(self):
        q = queue.Queue(maxsize=500)
        with self.lock:
            self.clients.append(q)
        return q

    def remove(self, q):
        with self.lock:
            if q in self.clients:
                self.clients.remove(q)


def list_devices():
    try:
        import sounddevice as sd
        out = []
        for i, d in enumerate(sd.query_devices()):
            if d["max_input_channels"] > 0:
                api = sd.query_hostapis(d["hostapi"])["name"]
                out.append({"index": i, "name": d["name"], "inputs": d["max_input_channels"], "api": api})
        return out
    except Exception as e:  # no PortAudio
        return [{"index": None, "name": f"unavailable: {e}", "inputs": 0, "api": ""}]


def make_handler(engine: Engine, hub: Hub):
    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def _json(self, obj, code=200):
            b = dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)

        def _body(self):
            n = int(self.headers.get("Content-Length") or 0)
            return json.loads(self.rfile.read(n) or b"{}")

        def do_GET(self):
            if self.path in ("/", "/index.html", "/finder"):
                page = "finder.html" if self.path == "/finder" or engine.cfg.get("mode") == "finder" \
                    else "index.html"
                b = (WEB / page).read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(b)))
                self.end_headers()
                self.wfile.write(b)
            elif self.path == "/api/state":
                self._json({"cfg": engine.cfg, "running": engine.running, "source": engine.source_kind,
                            "calibrating": engine.calibrating, "fixes": engine.fixes[-100:],
                            "devices": list_devices()})
            elif self.path == "/api/events.csv":
                p = Path(engine.cfg.get("log_csv") or "events.csv")
                b = p.read_bytes() if p.exists() else b""
                self.send_response(200)
                self.send_header("Content-Type", "text/csv")
                self.send_header("Content-Disposition", "attachment; filename=events.csv")
                self.end_headers()
                self.wfile.write(b)
            elif self.path == "/api/stream":
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                q = hub.add()
                try:
                    while True:
                        try:
                            data = q.get(timeout=10)
                        except queue.Empty:
                            data = '{"type":"ping"}'
                        self.wfile.write(f"data: {data}\n\n".encode())
                        self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                    pass
                finally:
                    hub.remove(q)
            else:
                self.send_error(404)

        def do_POST(self):
            try:
                body = self._body()
                if self.path == "/api/start":
                    if "device" in body:
                        engine.cfg["device"] = body["device"]
                    if "channels" in body:
                        engine.cfg["channels"] = body["channels"]
                    engine.start(body.get("source", "demo"))
                    self._json({"ok": True})
                elif self.path == "/api/stop":
                    engine.stop()
                    self._json({"ok": True})
                elif self.path == "/api/config":
                    engine.update_config(body)
                    self._json({"ok": True, "cfg": engine.cfg})
                elif self.path == "/api/calibrate/start":
                    engine.calibration_start()
                    self._json({"ok": True})
                elif self.path == "/api/calibrate/cancel":
                    engine.calibration_cancel()
                    self._json({"ok": True})
                elif self.path == "/api/calibrate/solve":
                    self._json(engine.calibration_solve(body.get("heights")))
                elif self.path == "/api/calibrate/apply":
                    engine.calibration_apply(body["mics"], body["bounds"])
                    self._json({"ok": True})
                elif self.path == "/api/clear":
                    engine.fixes = []
                    self._json({"ok": True})
                else:
                    self.send_error(404)
            except Exception as e:
                self._json({"ok": False, "error": str(e)}, 400)

    return H


def serve(cfg_path="soundloc.json", port=8765, open_browser=True, autostart=None, host="127.0.0.1",
          finder=False):
    cfg = cfgmod.load(cfg_path)
    if finder:
        from .finder import finder_config
        cfg = finder_config(cfg)
    hub = Hub()
    engine = Engine(cfg, hub.emit, cfg_path=cfg_path)
    if autostart:
        try:
            engine.start(autostart)
        except Exception as e:   # no interface plugged in yet: the UI can start it later
            print(f"could not start {autostart}: {e}")
    srv = ThreadingHTTPServer((host, port), make_handler(engine, hub))
    srv.daemon_threads = True
    url = f"http://{'127.0.0.1' if host in ('0.0.0.0', '') else host}:{port}/"
    print(f"SoundLoc UI on {url}  (Ctrl+C to quit)")
    if open_browser:
        import webbrowser
        webbrowser.open(url)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        engine.stop()
        srv.server_close()
