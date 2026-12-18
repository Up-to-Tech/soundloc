# SoundLoc

Interactive explainer with a live in-browser copy of the engine: https://up-to-tech.github.io/soundloc/

Find where a sound comes from in a room, an office or a building. You need a few cheap
microphones on one multichannel USB audio interface, a laptop, and this program.

```
pip install -e .            # Python 3.10+, numpy, scipy, sounddevice, soundfile
soundloc demo               # try it with no hardware: simulated reverberant room
soundloc serve              # use your microphones
```

The web UI opens on http://127.0.0.1:8765. It shows a floor plan with your mics and every
detected sound. Each sound gets an x/y position and a height, with an uncertainty ring and a
confidence score.

## Hardware (recommended kit, about €550)

| Item | Why | Approx. price |
|---|---|---|
| Behringer UMC1820 (8 mic inputs, one shared clock) | Every channel is sampled by the same clock, so there is no sync problem | €230 |
| 8 × Behringer ECM8000 omni measurement mics | Flat response, phantom powered, XLR | 8 × €25 |
| 8 × XLR cables (5–15 m) | Spread the mics around the space | 8 × €10 |
| Laptop (any recent Windows/macOS/Linux) | Runs SoundLoc | — |

For cluttered spaces with shelves, machines or partitions, add a Behringer ADA8200 (about €200)
over ADAT for 16 inputs. Simulations show that 12 ceiling-height mics fix most of the cases
where 8 mics fail (see `bench/results.json`).

To get a direction only (a DIY acoustic camera), use a miniDSP UMA-16 v2 (16 MEMS mics,
about €300–370) with `"mode": "direction"`. The median error is about 2° in simulation.

## Placement rules

* **Surround the area.** Precision is best inside the convex hull of the mics, so put mics on
  every wall and at different heights. Mix low (0.5 m) and high (2.5 m) positions, otherwise
  height is poorly determined.
* **At least 6 mics; 8 is the sweet spot.** With 4 mics, reflections easily fool it.
* **Line of sight.** Each zone should be seen directly by 5 or more mics. In cluttered spaces,
  mount mics near the ceiling and add one or two per aisle or bay.
* **Keep cables and mics still** once calibrated.

## Calibration (2 minutes, no tape measure)

1. Press **Start**, open **Calibrate**, then press **Begin**.
2. Clap once, close to each microphone, in any order. The mic that hears a clap first and
   loudest turns green.
3. Type each mic's height above the floor (recommended). This fixes the floor and removes a
   rare mirror ambiguity.
4. **Solve**, check the dashed preview on the plan, then **Apply**.

Mic 1 becomes the origin and mic 1 → mic 2 becomes the x axis. In simulation, positions are
recovered to within about 1–3 cm when heights are entered. Without heights, 1 run in 5 had a
mirror/fold error, so **enter the heights**: it takes a tape measure and 30 seconds.

## How it works

1. **Detect.** A streaming onset detector tracks the background noise and fires on sounds
   that rise 12 dB above it.
2. **Weight.** Per-mic precedence gating is applied (see 5). Then GCC-PHAT cross-correlation runs on every mic pair. It is weighted by the
   per-frequency SNR estimated from the half second before the event, so quiet mics far from
   the source do not inject noise.
3. **Search.** The steered response power (SRP-PHAT) is searched in 3D by **exact
   branch-and-bound**. A per-pair max-filtered correlation gives an upper bound of the score
   over a whole cell, so the global peak is found with a guarantee. A coarse grid search often
   locks onto a reverberant "ghost" instead.
4. **Refine.** A continuous search gives sub-centimetre resolution. Agreement across mic pairs
   gives a confidence score and an uncertainty estimate (Cramér–Rao style).
5. **Handle hard cases.**
   * **Reverberation and blocked mics:** precedence gating keeps only the first 10 ms after
     each mic's own first arrival, the way human hearing does. Late reflections then cannot
     form ghost peaks. Mics whose pairs disagree are reported as "blocked?" in the UI.
   * **Tonal sounds** (beepers, smoke-alarm chirps): cross-correlation repeats every period,
     so it switches to first-arrival timing.
   * **Repeating sounds:** the UI's hotspot (`localize.hotspot`) takes the densest cluster of
     fixes, which converges even when single events are fooled.

## Commands

```
soundloc devices                      # list audio inputs
soundloc record take.wav --seconds 30 # record all channels for offline analysis
soundloc locate take.wav              # JSON line per detected event
soundloc bench                        # accuracy benchmark in simulated rooms
```

The configuration is in `soundloc.json` (created on first save). It holds the device,
channels, mic positions, search bounds, temperature and threshold.

## Limits (be honest with users)

* Sounds outside the mic hull are located less precisely, especially in range.
* Low, soft sounds behind obstacles (knocks under 1 kHz) are the hardest. Repeat the event
  and use the hotspot, or add mics.
* Pure tones are located from their onset only: 5–20 cm at good SNR, worse in strong
  reverberation.
* Processing takes about 1–3 s per event on a laptop, so SoundLoc is built for events, not
  for continuous tracking.
