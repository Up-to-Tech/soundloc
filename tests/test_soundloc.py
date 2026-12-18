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
