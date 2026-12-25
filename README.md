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

## Four ways to use it

| | Fixed kit (above) | Finder: one hand-held device | Phone only | Sweep: phone + AR |
|---|---|---|---|---|
| What you get | x, y, z of every sound, logged around the clock | Arrow to the sound in 3D, plus distance within about 1 m | Arrow to the sound in 3D, then a level guide | A marker on the camera image, distance included, for steady sounds |
| Hardware | Interface, 8 mics, cables, laptop | UMA-16 array, Raspberry Pi 5, battery, orientation sensor | A phone whose browser gives stereo | An Android phone with ARCore and stereo mics |
| Cost | about €550 | about €475 | €0 | €0 |
| Simulated accuracy | 0.4–2.3 cm in open rooms | 0.1–1.6° direction; distance ±1 cm to 0.6 m | 2–3° median after 3–6 sounds | 2–4 cm at 1 m; direction 1–2° at 2 m |

## Finder: one hand-held device (about €475)

A 16-mic array in your hand. Point it at the area, make the sound happen, and the screen
says "turn right 20°, up 10°", then "straight ahead, 45 cm". You walk to the sound.

| Part | Approx. price |
|---|---|
| miniDSP UMA-16 v2, 16 MEMS mics on one USB board | €300–370 |
| Raspberry Pi 5, 4 GB | €65 |
| Battery that supplies 5 V at 5 A (for example a Pi 5 UPS board with 18650 cells) | €35 |
| BNO085 orientation sensor breakout (optional, keeps the arrow on target as you turn) | €25 |
| 3D-printed handle and short USB cable | €10 |

Your phone is the screen: it joins the Pi's Wi-Fi and opens the Finder page.

```
# on the Pi (Raspberry Pi OS 64-bit)
sudo apt install -y libportaudio2 python3-venv
python3 -m venv ~/sl && . ~/sl/bin/activate
pip install -e ".[finder]"                       # the orientation sensor needs I2C enabled in raspi-config
sudo nmcli device wifi hotspot ifname wlan0 ssid SoundLoc password "choose-a-password"
soundloc finder --host 0.0.0.0 --no-browser      # then open http://10.42.0.1:8765/ on the phone
soundloc finder --demo                           # on a laptop: simulated rattle, no hardware
```

How it works: the far-field direction search runs in 0.07 s per sound. Within about 1 m the
wavefront across the 13 cm array is curved enough to give the distance too. The engine searches
along the direction for the range where all 120 mic pairs agree. It reports a distance only
when that peak is sharp, and otherwise shows "more than 1 m". With the orientation sensor,
each sound is stored in world coordinates, so the arrow stays on target between sounds as you
turn.

| Distance to the sound | Direction error (median) | Distance reported | Distance error |
|---|---|---|---|
| 0.3 m | 0.1° | always | 0.4 cm |
| 0.6 m | 0.1° | always | 0.9 cm |
| 1 m | 0.3° | half the time | 2.5 cm |
| 2–3 m | 1.3–1.6° | no | – |

Check before use: the channel order and the 42 mm pitch in `soundloc/finder.py` must match
the board. A knock 50 cm straight ahead must show as straight ahead. A flat array cannot tell
front from back, and the Finder assumes the sound is in front. If the dot jumps as you turn,
the sound is behind you.

## Phone only (free): https://up-to-tech.github.io/soundloc/finder/

A phone has a mic at the top and one at the bottom, about 15 cm apart, on one clock. Each
sound gives a time difference between them, so a cone of directions around the phone's long
axis. The motion sensors say where that axis pointed. Hold the phone upright, sideways and
flat for successive sounds, and the cones cross at the source (`soundloc/phone.py` is the
reference the web app follows). Snapping your fingers above, then below, the phone measures
the mic spacing and channel order once.

* Simulated: 2–3° median error after 3 or 6 sounds, at 1–4 m, in a living room and an office.
  The simulation treats the phone as two ideal mics. A real phone body and the browser's audio
  processing will add error, and it has not been tried on phones yet.
* It needs the browser to deliver both mics as stereo. Many Android phones in Chrome do;
  iPhones in Safari give one channel, so they get the level guide only.
* Close to the source, loudness takes over. Within about 1 m the level rises fast, and the
  phone vibrates at each new loudest spot. Further away, echoes make loudness useless:
  holding the phone against your chest gave a 30–90° median error at 1–8 m in simulation,
  which is why the app uses the two mics instead.

## Sweep: steady sounds, phone only (free): https://up-to-tech.github.io/soundloc/sweep/

For sounds that keep going: a hum, a whining bearing, a fan, a hissing leak. Wave the phone
in a figure of eight, about a metre wide, for about ten seconds, tilting it as you go. WebXR
(ARCore) tracks where the phone is in every camera frame. Every 85 ms the two mics give a
cone of directions from a known point; cones from points a metre apart cross at the source,
so you get a 3D point with its distance, shown as a marker on the camera image
(`soundloc/sweep.py` is the reference the web app follows; `docs/sweep/sweep-core.js` is its
port).

Simulated, one phone waved for about 10 s, AR tracking off by 1 cm and 1°, living room with
RT60 0.5 s, 20 dB SNR, 6 runs each (`bench/results.log`):

| Steady sound | 1 m away | 2 m away | 3 m away |
|---|---|---|---|
| Fan or hiss (broadband) | 2.4 cm (direction 0.7°) | 16 cm (0.9°) | 48 cm (2.1°) |
| Motor hum with harmonics | 3.8 cm (0.6°) | 42 cm (1.4°) | 82 cm (6.8°) |
| Whine, 1.8 kHz and harmonics | 4.2 cm (0.9°) | 42 cm (3.0°) | unreliable |
| Single 2.8 kHz beep | 17 cm, half flagged ambiguous | unreliable | unreliable |

Median position error, median direction error in brackets. Echoes of a steady sound never stop,
so the distance blurs beyond about 1.5 m while the direction holds. The app says so: from
afar it shows the direction, and a second sweep from about 1 m gives the spot.

* Needs Chrome on an Android phone with ARCore (Google Play Services for AR) that delivers
  both mics as stereo. iPhones have no WebXR in Safari and give one mic: they get the demo only.
* Calibration is the phone finder's: snap twice above and twice below the phone, once.
* If Chrome gives the page one channel, **Check the mics** tries every input and setting the
  phone offers (one second each), keeps the first that gives two separate channels, and can
  copy a report. Tested in headless Chromium with `node tests/sweep_miccheck_e2e.js`.
* It has not been tried on real phones yet. The phone's body, the browser's audio processing and
  the time between audio and camera frames will add error.
* Test without a phone: `node tests/sweep_core_test.js` (the maths) and
  `node tests/sweep_e2e.js` (the whole page in headless Chromium, with a fake AR session
  and a fake stereo microphone; serve `docs/` on port 8811 first).

## Test bench and replay (Android app)

The app's **Test bench** decides whether a phone is good enough: a mic physics test (is the
timing between the two channels physical?), six standard cases with a known answer, and a report
card. Test sounds: https://up-to-tech.github.io/soundloc/sweep/testsounds/. Any test run can be
exported and replayed here:

```
python -m soundloc.replay run.zip                 # both mic orders, error against the marked truth
python -m soundloc.replay run.zip --band 2000 5000
```

See `android/README.md` for the protocol and pass marks.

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
soundloc finder [--demo] [--host H]  # hand-held Finder UI (16-mic array)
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
