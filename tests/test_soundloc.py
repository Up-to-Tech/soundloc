import numpy as np
import pytest

from soundloc.calibrate import arrival_times, solve_geometry
from soundloc.dsp import GCCBank, OnsetDetector, speed_of_sound
from soundloc.localize import Localizer, hotspot
from soundloc.sim import simulate

FS = 48000
ROOM = np.array([8.0, 6.0, 3.0])
MICS = np.array([[0.3, 0.3, 0.5], [7.7, 0.3, 2.5], [7.7, 5.7, 0.5], [0.3, 5.7, 2.5],
                 [4.0, 0.2, 1.5], [4.0, 5.8, 2.0], [0.2, 3.0, 1.0], [7.8, 3.0, 1.2]])


@pytest.fixture(scope="module")
def loc():
    return Localizer(MICS, FS, 343.0, bounds=[[0, 0, 0], ROOM.tolist()])


def _window(x, loc):
    det = OnsetDetector(FS, x.shape[1])
    on = []
    for s in range(0, len(x), 1024):
        on += det.process(x[s:s + 1024])
    assert on, "onset not detected"
    a = on[0] - int(0.01 * FS)
    return x[a:on[0] + int((0.01 + loc.window_seconds()) * FS)], x[: a - int(0.02 * FS)]


def test_speed_of_sound():
    assert abs(speed_of_sound(20) - 343.2) < 0.3


def test_gcc_sign_convention():
    rng = np.random.default_rng(0)
    s = rng.standard_normal(4800)
    x = np.zeros((4800, 2))
    x[:, 0] = np.roll(s, 10)      # mic 0 hears it 10 samples later
    x[:, 1] = s
    bank = GCCBank(x, FS, [(0, 1)], [0.001], band=(100, 20000))
    tau, _ = bank.global_peak(0)
    assert abs(tau * FS - 10) < 0.1


def test_detector_ignores_steady_noise_and_finds_clap():
    rng = np.random.default_rng(1)
    x = rng.standard_normal((FS * 2, 2)) * 1e-3
    x[FS: FS + 200] += rng.standard_normal((200, 2)) * 0.3
    det = OnsetDetector(FS, 2)
    on = []
    for s in range(0, len(x), 1024):
        on += det.process(x[s:s + 1024])
    assert len(on) == 1 and abs(on[0] - FS) < 250


@pytest.mark.parametrize("kind", ["clap", "knock", "voice"])
def test_localises_broadband_sounds_in_reverberant_room(loc, kind):
    rng = np.random.default_rng(42)
    errs = []
    for _ in range(4):
        src = rng.uniform([0.5, 0.5, 0.2], ROOM - [0.5, 0.5, 0.4])
        x, _ = simulate(ROOM, MICS, src, FS, rt60=0.6, kind=kind, snr_db=20, pre=0.7, rng=rng)
        w, nz = _window(x, loc)
        errs.append(np.linalg.norm(np.asarray(loc.locate(w, nz).position) - src))
    assert np.median(errs) < 0.05, errs


def test_tonal_beep_uses_onset_method(loc):
    rng = np.random.default_rng(3)
    src = np.array([2.5, 4.0, 1.8])
    x, _ = simulate(ROOM, MICS, src, FS, rt60=0.5, kind="beep", snr_db=30, pre=0.7, rng=rng)
    w, nz = _window(x, loc)
    f = loc.locate(w, nz)
    assert f.method == "onset"
    assert np.linalg.norm(np.asarray(f.position) - src) < 0.5


def test_clap_calibration_recovers_geometry():
    from scipy.linalg import orthogonal_procrustes
    rng = np.random.default_rng(5)
    mics = rng.uniform([0.2, 0.2, 0.3], ROOM - [0.2, 0.2, 0.3], (8, 3))
    T, near = [], []
    for i in range(8):
        off = rng.normal(0, 1, 3)
        src = np.clip(mics[i] + off / np.linalg.norm(off) * 0.08, 0.05, ROOM - 0.05)
        x, st = simulate(ROOM, mics, src, FS, 0.6, "clap", 30, rng=rng)
        t, ref = arrival_times(x[st - 480: st + int(0.12 * FS)], FS, noise=x[: st - 960])
        assert ref == i
        T.append(t)
        near.append(ref)
    res = solve_geometry(T, near, heights=mics[:, 2])
    a, b = res["mics"] - res["mics"].mean(0), mics - mics.mean(0)
    R, _ = orthogonal_procrustes(a, b)
    assert np.linalg.norm(a @ R - b, axis=1).max() < 0.05
    assert res["ok"]


def test_direction_mode_compact_array():
    g = (np.arange(4) - 1.5) * 0.042
    arr = np.array([[a, 0.0, b] for a in g for b in g])
    loc = Localizer(arr, FS, 343.0, mode="direction", facing=[0, 1, 0])
    rng = np.random.default_rng(9)
    centre = np.array([5.0, 0.5, 1.5])
    src = np.array([2.0, 6.0, 2.2])
    x, st = simulate(np.array([10.0, 8.0, 3.0]), arr + centre, src, FS, 0.5, "clap", 25, rng=rng)
    f = loc.locate(x[st - 240: st + int(0.03 * FS)])
    u = (src - centre) / np.linalg.norm(src - centre)
    assert np.rad2deg(np.arccos(np.clip(u @ np.asarray(f.position), -1, 1))) < 6


def test_hotspot_rejects_outliers():
    pts = [[1, 1, 1]] * 5 + [[4, 4, 1], [6, 1, 2]]
    c, n = hotspot(pts)
    assert n == 5 and np.allclose(c, [1, 1, 1])


# ---------------------------------------------------------------- hand-held Finder
def test_finder_direction_and_range():
    from soundloc.finder import grid_geometry
    rng = np.random.default_rng(4)
    room, dev = np.array([6.0, 5.0, 2.7]), np.array([3.0, 0.6, 1.3])
    rel = np.array(grid_geometry())
    assert rel.shape == (16, 3) and np.allclose(rel.mean(0), 0)
    loc = Localizer(rel, FS, 343.0, mode="finder", band=(400.0, 8000.0))
    for r, want_range in [(0.5, True), (2.5, False)]:
        u = np.array([0.3, 1.0, 0.2])
        u /= np.linalg.norm(u)
        x, st = simulate(room, dev + rel, dev + u * r, FS, 0.5, "knock", 25, rng=rng)
        f = loc.locate(x[st - 240: st + int(0.03 * FS)], x[: st - 300])
        p = np.asarray(f.position)
        assert np.degrees(np.arccos(p @ u / np.linalg.norm(p))) < 4
        if want_range:
            assert f.range_m is not None and abs(f.range_m - r) < 0.05
        else:
            assert f.range_m is None   # too far to measure: say so rather than guess


def test_guidance_and_quaternions():
    from soundloc.finder import rotate, to_device
    from soundloc.localize import guidance
    g = guidance([1.0, 1.0, 0.0])
    assert abs(g["right_deg"] - 45) < 1e-6 and abs(g["up_deg"]) < 1e-6
    q = [np.cos(np.pi / 8), 0, 0, np.sin(np.pi / 8)]          # 45 deg about z
    v = np.array([0.2, 0.9, 0.3])
    assert np.allclose(to_device(q, rotate(q, v)), v)


# ---------------------------------------------------------------- phone only
def test_phone_pair_tdoa_sign_and_direction():
    from soundloc.phone import pair_tdoa, solve_direction, calibrate
    rng = np.random.default_rng(2)
    room, d, c = np.array([6.0, 5.0, 2.7]), 0.15, 343.0
    ph = np.array([3.0, 2.5, 1.3])
    src = np.array([4.5, 3.8, 2.0])
    u = (src - ph) / np.linalg.norm(src - ph)
    A, K = [], []
    for ax in ([0, 0, 1.0], [1.0, 0, 0], [0, 1.0, 0]):
        ax = np.array(ax)
        mics = np.array([ph - ax * d / 2, ph + ax * d / 2])      # bottom, top
        x, st = simulate(room, mics, src, FS, 0.4, "clap", 25, rng=rng)
        tau = pair_tdoa(x[st - 480: st + int(0.03 * FS)], FS, d / c * 1.3, noise=x[: st - 600])
        assert abs(c * tau / d - ax @ u) < 0.08
        A.append(ax)
        K.append(c * tau / d)
    est, spread, amb = solve_direction(A, K)
    assert np.degrees(np.arccos(est @ u)) < 6 and amb < 0.8
    sp, off = calibrate(d / c + 1e-5, -d / c + 1e-5)
    assert abs(sp - d) < 1e-9 and abs(off - 1e-5) < 1e-12


# ---------------------------------------------------------------- sweep
def test_sweep_window_candidates_sign():
    from soundloc.sweep import window_candidates
    rng = np.random.default_rng(0)
    s = rng.standard_normal(4096 + 64)
    d = 12                                   # top mic hears it 12 samples before the bottom one
    x = np.stack([s[:4096], s[d:4096 + d]], 1)
    c = window_candidates(x, FS, 0.15)
    assert c and abs(c[0][0] - 343 * d / FS / 0.15) < 0.02


def test_sweep_solve_exact_cones():
    from soundloc.sweep import mic_points, predicted_cos, solve, sweep_path
    rng = np.random.default_rng(1)
    src = np.array([0.4, 2.0, 1.1])
    pos, axes = sweep_path([0, 0, 1.3], src, 80, rng)
    b, t = mic_points(pos, axes, 0.15)
    cos = predicted_cos(src, b, t, 0.15)[0]
    r = solve(pos, axes, [[(float(c), 1.0)] for c in cos], 0.15)
    assert np.linalg.norm(np.asarray(r["point"]) - src) < 0.01


def test_sweep_reverberant_fan():
    from soundloc.sweep import simulate_sweep
    err, r = simulate_sweep("fan", 1.0, n_windows=60, rng=np.random.default_rng(2))
    assert err < 0.15, r


def test_sweep_page_maths_in_node():
    import shutil
    import subprocess
    from pathlib import Path
    node = shutil.which("node")
    if not node:
        pytest.skip("node not installed")
    root = Path(__file__).resolve().parent.parent
    subprocess.run([node, str(root / "tests" / "sweep_core_test.js")], check=True, cwd=root)


# ---------------------------------------------------------------- one-mic sweep (Doppler)
def test_sweep_mono_tracks_tones_and_refuses_noise():
    from soundloc.sweep_mono import track_tones
    rng = np.random.default_rng(0)
    t = np.arange(3 * FS) / FS
    x = np.sin(2 * np.pi * 1000.37 * t) + 0.5 * np.sin(2 * np.pi * 3000.1 * t + 1) + 0.01 * rng.standard_normal(len(t))
    tr = track_tones(x, FS)
    assert tr is not None and len(tr["peaks"]) == 2
    assert abs(np.median(tr["f"][:, 0]) - 1000.37) < 0.02 and abs(np.median(tr["f"][:, 1]) - 3000.1) < 0.02
    assert track_tones(rng.standard_normal(3 * FS), FS) is None          # broadband: nothing to follow


def test_sweep_mono_free_field_doppler_recovers_point():
    from soundloc.sweep import mic_points, sweep_path
    from soundloc.sweep_mono import render_moving, solve_mono, track_tones
    rng = np.random.default_rng(1)
    src = np.array([0.8, 2.0, 1.0])
    T = 6.0
    te = np.arange(int(T * 400) + 1) / 400
    pos, axes = sweep_path([0, 0, 1.3], [0.3, 2.0, 1.3], len(te), rng)
    mic = mic_points(pos, axes, 0.15)[0]
    y = render_moving(src[None], np.ones(1), [1800.0, 3600.0], [1.0, 0.4], [0.0, 1.0], te, mic, FS, int(T * FS))
    y += 1e-3 * np.std(y) * rng.standard_normal(len(y))
    r = solve_mono(track_tones(y, FS), te, pos, axes, n_boot=2)
    assert np.linalg.norm(np.asarray(r["point"]) - src) < 0.05, r
    assert r["score"] > 0.95 and abs(r["gain"] - 1) < 0.05


def test_sweep_mono_reverberant_room():
    from soundloc.sweep_mono import simulate_mono_sweep
    e, r = simulate_mono_sweep("fan", 1.0, 3.0, rng=np.random.default_rng(3))
    assert r["refused"] and np.isnan(e)
    e, r = simulate_mono_sweep("whine", 1.0, 6.0, rng=np.random.default_rng(4))
    assert r["direction_error_deg"] < 30, r
