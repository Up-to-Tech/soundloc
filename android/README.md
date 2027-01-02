# SoundLoc Sweep for Android

The Sweep web page (`docs/sweep/`) needs the phone's top and bottom mics as two channels.
Some phones' Chrome gives web pages one channel only (a Galaxy S26 Ultra did). This app
reads both mics directly and uses ARCore for the phone's position, with the same maths
(`SweepMath.kt` is a port of `docs/sweep/sweep-core.js`).

Download: https://up-to-tech.github.io/soundloc/sweep/app/soundloc-sweep.apk

## Install on the phone

1. Open the link above on the phone and download the file.
2. Open it. Android asks to allow installs from this source (Chrome or Files): allow it.
3. Open **SoundLoc Sweep**, allow the camera and the microphone. It installs or updates
   Google Play Services for AR if needed.

## What it does

1. **Checks the mics**: tries the unprocessed, camcorder, mic and voice-recognition sources,
   on the default device and on each built-in mic, one second each, and keeps the first that
   records two separate channels. The report (phone model, each mic's position as Android
   reports it, each test) can be shared.
2. **Calibrates**: two finger snaps above the top of the phone, two below the bottom.
3. **Sweeps**: you wave the phone in a figure of eight while a steady sound plays. Every
   4096 samples (85 ms) the two mics give a cone of directions from where ARCore says the
   phone is; **Locate** crosses the cones and pins a marker on the camera image.

### Version 0.18: live what and where, arrow fix, quicker map

- **Live estimate, no button**: every live-map peak gets "sounds like" and where (from the last ~10 s of windows,
  attributed band by band as after a full analysis), listed on screen and drawn as red rings with labels on the
  camera. Locate is renamed Full analysis: the whole sweep, sounds that come and go, and precision.
- **Arrow fix**: for a source behind the camera the off-screen arrow pointed the wrong way (the side was flipped by
  the negative w); now it points the way to turn.
- **Map**: refreshed every 0.4 s (was 0.7 s) with the same memory; your position and heading move 12 times a second;
  the map no longer re-centres at each refresh (only once you are 0.8 m away); mini-map 125 dp (was 165).
- **Voice needs a pitch**: "voice, TV or music" only when the window peaks are harmonics of a pitch between 80 and
  400 Hz that moves (a dishwasher, a washing machine or a bin varies as much but has no pitch); new "water or a
  machine cycle" for varying noise without pitch. Tests: a pitched voice and a dishwasher-like sound.
- **Save raw data keeps the sweep's camera positions** (they were taken from the last minute of the pose ring, so a
  recording saved a few minutes later had none from the sweep).
- ReplayTest: a shared recording replayed through the app's code (SOUNDLOC_REPLAY=path/to/zip).

### Version 0.17: faster and smoother

- **Per window 7x faster** (10.4 → 1.4 ms on the test machine): one FFT per window shared by the four bands
  (both channels in one complex FFT), and the correlation computed only at the lags the mics allow (half-sample
  grid, peaks refined to 1/16 sample) instead of four 65,536-point inverse FFTs. Same answers: 1,188 band-windows
  compared with the old code, best candidate identical, coherence within 0.002 (SpeedTest).
- **Audio never waits**: windows are worked out on their own thread, in order; the audio thread only records. On a
  phone too slow to keep up, a window is dropped rather than everything falling behind.
- **Locate 2-5x faster**: no `pow(2)` in the inner loop, the grid scored for all bands and each band in one pass,
  grid points, climbs and bootstrap shared between the cores, 24 distances instead of 36 for the seeds (same errors
  and same ambiguity on every test). Whole sweep 1.1 → 0.2 s, over time 0.3 → 0.1-0.2 s, mic order 0.9 → 0.4 s,
  live map 71 → 30 ms.
- **Camera layer follows the phone**: redrawn about 12 times a second for where the camera points, from a cached
  volume (live map, or the result of Locate computed once on a 40 x 40 x 8 grid), instead of every 0.7-0.9 s.
- **Smooth heat**: on the camera and both maps, drawn as soft gradients (one pixel per cell, filtered) and faded from
  one update to the next instead of blocks that jump.

### Version 0.16: what and where for every source

- **Signature of every window** (`Signature.window`): 32 band levels from 150 Hz to 12 kHz, its tones
  (peaks 14 dB over the log-average on both sides, not at a steep edge of the spectrum, frequency
  refined by parabolic interpolation), crest (peak over mean of 1/16 blocks) and level.
- **Band-level attribution** (`attributeBands`, `buildFor`): in each window, the candidates of each of
  the four bands point to one source or another; a source's signature uses only the bands that point
  to it alone, against the rest of the room band by band. Sources playing at once share every window
  but rarely a band.
- **A source's signature**: its own spectrum above the room, centre frequency, breadth (span of the
  middle 80 % of its power over its centre), its steady tone and the fundamental of a harmonic family
  (150, 200, 250 Hz → 50 Hz), crest, level fluctuation, share of the time heard, clicks and their
  period.
- **What it probably is** (plain rules, shown as "sounds like" with the facts used and a confidence):
  regular ticking or dripping, crackling/tapping/scratching, electrical hum (50 Hz family, or 60 Hz
  where the phone's country uses it), motor/fan/engine (with turns a minute), whine or whistle, hiss
  (leak), voice/TV/music, running water or rustling, rumble (traffic or wind through an open window,
  boiler, pump).
- **Where**: distance and side from where you stand (ahead, ahead-right, …) and height above the floor
  the camera found.
- **Sources** button on the result: a card per source with what, where, possible causes, the facts,
  its spectrum and when it was heard; also in Share. Full map moved to More….
- findSources keeps a quieter source that owns a band no stronger source explains (a rumble under a
  loud hiss); a ghost in an explained band stays out.
- Tests (9 new in SignatureTest, 1 in SweepMathTest): hiss → hiss, 120 Hz + harmonics → motor,
  150/200/250 Hz → electrical hum, 3.2 kHz → whine, irregular clicks → crackling, clicks every 0.8 s
  → dripping, 300-3000 Hz with 4 Hz syllables → voice; windows to their source 97/100, none wrong;
  a hiss and a rumble playing at once: both found (4 and 11 cm off) and named hiss and rumble.

### Version 0.15: faster live map, probability on the camera, echo handling

- **Faster live map**: updated every 0.7 s (was 1.5 s) from the last ~10 s (was ~14 s), one grid row
  per core, and each update weighs 35 % (was 25 %), so a new sound shows sooner and a stopped one
  fades sooner. The grid keeps its four heights, so the probability is known in space, not only on
  the floor plan.
- **Small map, full page on tap**: the corner map stays small; tapping it opens the full map, which
  now stays live too (tap again to close, hold to forget earlier sweeps).
- **Probability layer on the camera**: each cell of the camera image follows its line of sight from
  30 cm to 4.3 m and shows the best live probability along it, so the red lands on the source in the
  image. Settings → Probability layer on the camera.
- **Echoes: first sound only** (Settings): only the first 10.7 ms of each sound count (onset found
  where the energy of 1/16-window blocks rises 4×), before echoes off walls and furniture. Simulated
  4 × 5 × 2.6 m room, six first echoes at 0.75 and a late tail as loud as the direct sound: with the
  source in view 100/100 right either way; with the source hidden (direct 0.35) the whole window is
  right 43/100, the first sound only 96/100. Steady sounds have no starts: keep Whole sound for them.
- **Echo marks**: after Locate, a source that is the mirror image of a stronger one across the floor
  or a wall the camera found (within 50 cm) is marked "probably an echo of 1 off the floor / a wall".
- Finger snaps and the automatic measurement moved to Settings → Measure the mics again.

### Version 0.14: live sound map; copied channels rejected; a room that looks like a room

From the first raw-data zip (0.13.1, S26 Ultra): the source in use, "mic" with the back mic at
96 kHz, gave a delay of exactly 0 samples in 226 of 226 windows with the two channels 99.5 %
correlated: one mic copied to both channels. It had been chosen because 0.12 added the channels'
coherence to the ranking, and a copy agrees perfectly. Every result from it was meaningless.

- **Copied channels are not a mic pair**: `SweepMath.isCopy` (coherence over 0.6 with the delay
  under half a sample; the zip's extract measures 0.84, a simulated diffuse room 0.11, a source to
  one side 0.84 but 15 samples). The mic check no longer offers such sources, the coherence bonus is
  gone, and a sweep with more than 80 % zero-delay windows is refused with **Switch mic source**.
  Test on a 1 s extract of the real recording (`src/test/resources/s26_mic_back_copy_1s.wav`).
- **Live sound map from the start**: listening runs whenever the camera tracks (ready, sweeping,
  result). About every 1.5 s the last ~14 s of windows are scored on a 48 × 48 world grid of 20 cm
  cells around you at four heights, contrast-scaled, and folded into a **moving average** (25 % per
  update, so a sound shows within seconds and fades when it stops). Red rings mark its peaks, with
  the distance. Big on the ready and result screens, small while sweeping. 0.17 s per update on a
  desktop JVM.
- **Map**: the floor is the lowest surfaces only, tables and seats are outlines, walls are drawn end
  to end, the room's rectangle is estimated from floor and walls, and the map is turned so the walls
  run along the screen edges. A wedge shows what the camera sees.
- **Save raw data** writes to Downloads/SoundLoc (Android 10 and later), then offers to share.
- The "heard" strip uses ● and ○ (the earlier box character did not exist in the phone's font).

### Version 0.13.1: faster Locate, Cancel, reset

- Locate used one core and could take most of a minute on the phone, with no way out. Now the 6 s
  segments run one per core on a coarser grid (the place is refined afterwards), both searches run
  side by side, and so do the two mic orders: on a desktop JVM 1.7 → 0.3 s for the over-time search
  and 1.5 → 1.1 s for the order, with the same results. A step and a seconds counter show while it
  works, **Cancel** and **New sweep** stop it, and an error now shows (and can be shared) instead of
  leaving "Locating…" on screen.
- **New sweep** on every result; **More…** holds Share, Save raw data, Sweep more and **Reset
  everything** (also forgets earlier sweeps).
- No source but a ridge (the sweep only fixes a line, one side of you or the other): "Direction
  only, no exact spot", pointing at the red band on the mini-map; no blocks on the camera image.

### Version 0.13: memory over time and place; automatic calibration

From a test where the live map spotted noises but Locate found nothing: the fire, voices and
snoring each come and go, so over a whole sweep none explains 25% of the windows.

- **Sources found over time.** The sweep is cut into 6 s segments (half overlapping); sources are
  found in each, matched across segments by place (50 cm or 12°), and kept when heard in two
  segments or very clearly (fit 0.6) in one, then refined on the windows where they are heard.
  Simulated 30 s sweep, A heard 0-8 and 20-26 s, B only 12-17 s, room noise otherwise: the whole
  sweep finds only A; over time both are found, 4 cm off each, B "heard 9-18 s". Random cones over
  30 s give no source (3 draws).
- **When each was heard**: a strip per source, one mark per 3 s (▮ heard, ▯ not), on the result
  screen and in Share.
- **Memory of the scene**: every sweep's sources and floor heat are kept in world coordinates for
  the camera session (heat fades by half every 10 min); the map and the mini-map show earlier
  sources as rings ("×3 · 2 min ago") and the remembered heat under the current one. On the full map
  tap closes, hold forgets earlier sweeps.
- **Automatic calibration** (first choice): flat on a table, the phone plays clicks through its own
  speakers and measures the effective spacing (the self-test that gave -20/+17 cm on the S26 Ultra);
  finger snaps stay as an option. A snap result of 0.0 cm now says why (same sound on both channels).
  Skipping no longer brings the calibration back at every launch.
- Fix: swapping the mic order dropped each window's band, which broke per-band sources after a flip.

### Version 0.12: mini-map, intermittent sounds, mic source by measurement

From a living-room test (fire crackling, a child in the next room, someone snoring; the app
refused with a median coherence of 0.20 although it heard 7-21 crackles):

- **Judged on the clear moments.** Intermittent sounds leave most windows empty, so the median was
  the wrong test. A result is refused only with fewer than 12 clear windows (coherence ≥ 0.3) and
  fewer than 6 clicks; Share gives the median, the 75th percentile and the clear-window count.
- **Mini-map**, on by default (held: hidden; the Mini-map chip shows it again; tapped: the full
  map). It fills in as the camera finds floors and walls, shows you and your path, and during and
  after a sweep a layer of where the sound probably comes from, recomputed every 1.5 s from the last
  200 windows. Before the mic order is settled it keeps the order that fits better so far
  (simulated with swapped mics: 0.94 at the true source against 0.11 for the mirror image).
- **Mic source by measurement.** The mic check measures each two-channel source's coherence on the
  room's own sound (processing such as noise reduction lowers it) and ranks with it; **Next mic
  source** in the mic report cycles through the others.
- **Why tracking fails**: too dark, moving too fast, not enough detail in view (ARCore's reason),
  on the panel and in the meters; the ghost phone now takes 12 s per loop.
- **Save raw data** on every result, not only in the test bench.

### Version 0.11: map of the scene; honest refusals

- **Map** button on the result screen: the scene seen from above, the way you faced at the start
  pointing up. Floors (grey areas) and walls (grey lines) found by the camera, your sweep path
  (blue) and where you are (white arrow), the heat of where sound comes from on the floor plane
  (contrast-scaled, at three heights), the sources found as numbered discs coloured by band, the
  marked test source (green), and rings every metre.
- **Refusals instead of scattered sources** (from two tests in a car, one at 91 km/h):
  - moving more than 4 m during or after a sweep: "You moved too far" (the method needs you, the
    phone's surroundings and the sound to stay in one place);
  - median coherence under 0.3 (the two mics hardly heard the same sound; that test had 0.19):
    "Signal too weak or too diffuse", with what to change;
- **Fewer false sources**: a further source must explain windows of its own, not the stronger
  source's cones crossing again (simulated: one source at 3 m had given a ghost 1.24 m away
  explaining 40% of the windows; now one source, 12 cm off), and peaks within 10° of each other
  seen from the sweep are one source.
- **Heat map** scaled by contrast (0 at the median, 1 at the best), so a flat fit no longer paints
  the whole screen red; the median sound level is in Share.

### Version 0.10: 2D sweep panel, tracking warning

- **The sweep guide is a small 2D panel**, like the calibration drawings, instead of lines drawn
  on the camera: lines anchored where the phone starts surround the camera itself, came out thin
  and at odd scales, and did not show where the phone was. The panel shows the figure of eight
  (1 m x 0.5 m, in the plane facing you), the white ghost phone to copy, and the real phone in blue
  with its trail and its actual roll and tip.
- **Tracking warning**: a jump of the camera's tracked position faster than 3 m/s, or a sweep
  wider than 1.8 m, shows "Tracking unstable" on the panel and in the meters. A test in a parked
  car through the windscreen gave a 2.5 m wide trail for a ~1 m hand movement: ARCore needs a
  still, textured scene nearby.
- The snap drawing no longer overlaps its caption; the wording says "second time" instead of
  "below the bottom again of the phone"; the green 3D markers are thicker.

### Version 0.9: a drawing for every step; fewer false sources

- **Illustrations** for each calibration and capture step, animated (still when animations are
  off), with a progress bar while measuring: phone flat with clicks from each end (self-test);
  top, bottom or screen towards the speaker, 30-50 cm (mic physics test); where to snap (above,
  below); the camera touching the speaker, spot or source (marking); a view from above with the
  ring to stand on (step back); the knuckle and the moving phone (knock test, also in a corner
  during that capture); the figure of eight before a sweep (the 3D guide takes over during it).
- **From the first household-sound test** (S26 Ultra: a low hum, answer at the 8 m search limit,
  ±491 cm, sources fitting 0.20-0.36):
  - the low band (0.2-0.7 kHz) now counts 0.35, the 0.7-2 kHz band 0.7: their wavelengths are
    0.5-1.7 m against a ~15-20 cm spacing, so their cones are broad and room modes mislead them;
  - a point at the edge of the search is never a source, and a source must explain at least 25%
    of the windows (random cones reach about 14% in simulation, real sources 43-94%); otherwise
    the app says "No clear source found" and suggests a higher band, coming closer or a wider sweep;
  - snaps that measure more than the straight mic spacing are expected (19.6 against 14.0 cm on
    the S26: sound goes around the body): the snap value becomes the effective spacing and the
    direction comes from the mic positions; the self-test sets the same effective spacing.

### Version 0.8: 3D guide

First self-test on a Galaxy S26 Ultra: the camcorder and unprocessed sources gave -20.0 cm and
+17.3 cm (path difference) for the two speakers, 9-10 clicks each with a spread of 0.0-0.1 cm:
the lag flips between the ends, so the channels are two real mics with very precise timing. 0.7
rejected it because it accepted only up to 18 cm; sound from a speaker reaches the mic on the
other face around the body, a longer path than the 14.3 cm spacing. The range is now 5-25 cm.

- **3D guide in the camera view during a sweep**: the figure of eight to follow (1 m x 0.5 m,
  anchored where the sweep starts, across the view), a white ghost phone moving and tilting along
  it on an 8 s loop, and the phone's real path in blue.
- **Test bench**: the marked source as a green 3D cross and a green ring at the distance to stand.
- **Before a sweep**: a small animation of the movement (still when animations are turned off).

### Version 0.7: one-device tests

The Test bench has a **one device / two devices** switch (one device by default).

- **Mic self-test with the phone's own speakers.** On the table, untouched, the phone plays 4
  clicks per second through one output channel, then the other (on phones with stereo speakers,
  the bottom speaker and the top earpiece), while recording with each source. Each click is timed
  on its first arrival. Physical timing gives a clear lag of 5-18 cm (in path difference) that
  flips sign between the two ends; processed stereo gives almost none. The same clear lag twice
  counts as physical with one speaker only (weaker evidence).
- **Knock at arm's length**: mark a hard spot with the camera, hold the phone 40-70 cm away and
  knock on the spot twice a second while moving the phone; pass ≤ 10 cm.
- **Household sound at 1 m**: a fridge, extractor fan, running tap or computer fan, marked with
  the camera; pass ≤ 15 cm.
- The report card covers both modes; Back returns from the bench to the main screen.

### Version 0.6: test bench (is this phone good enough?)

Main screen → **Test bench**. Play the test sounds from a laptop or a second phone:
https://up-to-tech.github.io/soundloc/sweep/testsounds/ (noise, whine, hum, clicks).

1. **Mic physics test (go / no-go, and the calibration).** Speaker playing Noise, 30-50 cm away:
   top of the phone towards it, then the bottom, then the screen facing it. At each pose every
   source that gives two channels is recorded for 1.5 s and the median time difference measured.
   A source is *physical* when top and bottom give opposite lags matching the mics' real spacing
   (within 2.5 cm), broadside gives no lag (within 2.5 cm) and the coherence is at least 0.3. The
   best physical source becomes the app's source, with its spacing, mic order and channel delay.
   No physical source: the built-in mics cannot locate sounds on this phone.
2. **Standard cases with a known answer.** Mark the speaker by touching it with the phone's
   camera, step back, sweep. Each run is scored against the mark:

   | Case | Pass mark (median) | Simulated |
   |---|---|---|
   | Noise at 1 m | ≤ 10 cm | 2.4 cm |
   | Noise at 2 m | direction ≤ 5° | 0.9° |
   | Whine at 1 m | ≤ 15 cm | 4.2 cm |
   | Hum at 1 m | ≤ 20 cm | 3.8 cm |
   | Clicks at 1 m | ≤ 15 cm | – |
   | Two sources (Noise + Whine) | both ≤ 20 cm | – |

3. **Report card**: the mic physics result, each case's median against its pass mark and the
   simulation, and a verdict per use case ("good enough for … / not for … / not tested").
4. **Save raw data** after any test run shares a zip (audio, poses, timing, settings, truth) that
   `python -m soundloc.replay run.zip` replays off the phone with both mic orders.

### Version 0.5: sound map

- **Every sound source, not one marker.** Each window gives candidate cones in four bands (low hum
  0.2-0.7 kHz, mid 0.7-2, whine 2-5, hiss 5-12), each weighted by that band's coherence. After
  Locate, the app searches the whole space for distinct sources (seeded in every band, so a broad
  hum cannot hide a sharp whine) and shows up to five, each labelled with its distance and band.
  Simulated: a whine and a hum at different places come out as two sources, the whine within
  about 4 cm, the hum within about 17 cm, each with the right band.
- **Acoustic-camera heat map.** About once a second, for 18 x 36 directions through the screen,
  the fit of a source along that direction is drawn over the camera image (yellow to red). Real
  sources show as compact hot spots; a smear means the channel timing is not physical.
- **Diagnostics in Share**: median coherence, how often the best cone falls at the ends or
  broadside, clicks heard, band used, and each source's fit.

### Version 0.4.1

- Everything **Share** copies (results and the mic report) starts with the app version, for
  example `SoundLoc Sweep 0.4.1 (build 5)`; the first screen shows it too.
- The mic check counts only mics that feed a channel, and lists active mics with no channel.

### Version 0.4

- **No calibration needed.** Locate solves with both mic orders and keeps the one that fits the
  sweep (simulated: a swapped pair is detected with a 0.55 margin and found within 3.1 cm). The
  mic positions give the spacing and direction when the phone reports them.
- **Calibration, when used, is paced by you**: tap, then snap; only the loudest sound in the
  next 3 s counts, and the two snaps on each side must agree. On the S26 Ultra the old version
  moved on before you could snap below the phone.
- **The mic check prefers sources where both physical mics are active**: Samsung marks every
  channel "processed", and some two-channel sources list only the bottom mic as active.
- Calibrations stored by 0.1-0.3 are cleared once.

### Version 0.3

From the first mic report (Galaxy S26 Ultra, SM-S948B): the camcorder source gave two channels,
but Android listed both mics (bottom `built_in_mic` and the top `back_mic` by the cameras, 14.3 cm
apart) as *processed* on channel 0, so it is not certain each channel is one raw mic. 96 kHz works,
but the phone filters out sound above about 20 kHz (-53 dB at 25-40 kHz), so ultrasonic leak
finding needs an external ultrasonic mic.

- The mic check now tries every source and keeps the best: channels mapped directly to single
  mics first, then unprocessed, camcorder, voice recognition, mic.
- When positions are known but not which channel is which, the finger snaps give the order, and
  the spacing they measure is compared with the mics' real spacing along the phone: a match means
  the channels behave like the two physical mics; a mismatch shows a warning.
- Unknown mic positions are shown as such in the report.

### Version 0.2

- **Which mic is which.** The first test put the sound on the opposite side: the app had the
  two mics the wrong way round. It now reads which physical mic feeds each channel and where it
  sits (`AudioRecord.getActiveMicrophones`), uses the real direction between them (also for a
  pair that is not along the long axis), and checks it against the finger snaps; if they
  disagree it trusts the snaps. Without mic positions the snaps can no longer be skipped.
- **Pick the sound.** A live spectrum strip: tap the band of the sound you hunt, and only that
  band is used (long-press for all). In a test with a louder noise elsewhere, the error went
  from 7 m to 1 cm.
- **Clean moments count more.** Each window is weighted by its coherence between the two mics,
  so moments dominated by echoes count less.
- **Clicks, knocks, scratches.** Short sounds heard during a sweep are timed on their first
  arrival, before any echo, and added as extra cones.
- **Ultrasound.** The mic check tries 96 kHz and reports whether sound above 22 kHz gets
  through; if it does, a band above 20 kHz can be picked (air and gas leaks).
- **Follow.** After Locate, Follow keeps listening and refines the marker every second from the
  last ~6 s while you walk in.
- **Share** now includes the mic geometry used, the calibration and the active mics, so a wrong
  result can be traced.

Audio samples are timed on the boot clock (`AudioTimestamp.TIMEBASE_BOOTTIME`); camera
frames use ARCore's timestamp when it is on the same clock, else the time of the update.

## Build

```
export ANDROID_HOME=/path/to/android-sdk     # platforms;android-35, build-tools;35.0.0
cd android
./gradlew testDebugUnitTest assembleDebug     # APK in app/build/outputs/apk/debug/
```

`SweepMathTest` simulates sweeps: plain and tilted mic pairs (median under 5 cm over 5 draws), swapped channels (must land on the wrong side), a louder second sound (picked band within 8 cm), a click's timing and follow mode. The app is
signed with `sweep-test.keystore` (a test key, password `soundloc`, not secret) so each build
installs over the last one. It has not yet been run on a real phone.
