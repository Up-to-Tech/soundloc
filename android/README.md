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

Audio samples are timed on the boot clock (`AudioTimestamp.TIMEBASE_BOOTTIME`); camera
frames use ARCore's timestamp when it is on the same clock, else the time of the update.

## Build

```
export ANDROID_HOME=/path/to/android-sdk     # platforms;android-35, build-tools;35.0.0
cd android
./gradlew testDebugUnitTest assembleDebug     # APK in app/build/outputs/apk/debug/
```

`SweepMathTest` simulates a sweep and checks the source is found within 5 cm. The app is
signed with `sweep-test.keystore` (a test key, password `soundloc`, not secret) so each build
installs over the last one. It has not yet been run on a real phone.
