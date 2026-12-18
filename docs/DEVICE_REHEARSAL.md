# Rehearsing an Android update and recovery

Use two designated Android test devices or emulators. This exercise writes
synthetic clips under `dev.forgesworn.skative.rehearsal`. The runner uses a
plain Application and calls production Room, recording and ZIP code without
starting the signer or relay services. It never needs an actual rider login,
media library, microphone or release key.

## Build the isolated pair

From a checkout with the contacts SDK initialised, use the same debug
signing identity throughout. Save the two resulting APKs before another
build uses the same output directories.

```bash
./gradlew -I scripts/rehearsal.gradle :app:assembleDebug :app:assembleDebugAndroidTest
```

For each prior version, build in a separate checkout with the same init
script and just `RiderFixtureTest.kt` copied into the corresponding
`app/src/androidTest/kotlin/dev/forgesworn/skative/rehearsal/` directory.
This makes each version write its own database using its own entity classes.
Use all four test files in the candidate. A fresh candidate install on
both devices also works for testing transfer alone.

Use `aapt dump badging` to check that the application IDs are
`dev.forgesworn.skative.rehearsal` and `dev.forgesworn.skative.rehearsal.test`
before installing. Install only the isolated package pair. From the relevant
build directory, with `SERIAL` set to the chosen test device, run

```bash
adb -s "$SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

## Run the phases

On Linux, put Android SDK platform-tools, ffmpeg with libx264, unzip, cmp
and sha256sum on PATH. Use the same new scratch directory for both devices.
Set `SOURCE` and `DEST` to distinct device serials. Start with fresh rehearsal
packages and keep the app closed. The script checks the runner and package.
Run each phase individually so each restart gets a separate process.

```bash
scratch=$(mktemp -d)
# With the earlier app and its matching test APK on each device
for device in "$SOURCE" "$DEST"; do
    scripts/rehearse.sh "$device" seed "$scratch"
done

# Install the candidate pair over both test installs with -r, retaining their data.
for device in "$SOURCE" "$DEST"; do
    scripts/rehearse.sh "$device" verify "$scratch"
    scripts/rehearse.sh "$device" keep "$scratch"
done
scripts/rehearse.sh "$SOURCE" export "$scratch"
scripts/rehearse.sh "$DEST" restore "$scratch"
```

- **Seed and verify** use two riders with the same record IDs and different video bytes. Check preferences, owner-specific paths, visibility, captions, session links, stickers, parts, archived takes, video hashes and Android frame decoding.
- **Keep** ends a process after muxing a take, rejects the first registration with a temporary test database trigger, then retries twice. Exactly one playable take must reach To sort.
- **Export and restore** use a third rider, include archived takes and compare the transferred ZIP byte for byte. Test foreign ownership, a transfer cut mid-video, a successful import, a new process and a second merge. The original two riders must still pass verification.

Run the optional camera drill only on a disposable Android emulator started
with `-camera-back emulated`. This opens its virtual camera twice with
different rotations, keeps silent video at 720p and checks readable duration.

```bash
adb -s "$AVD" shell pm grant dev.forgesworn.skative.rehearsal android.permission.CAMERA
adb -s "$AVD" shell am instrument -w -e virtualCamera emulated \
  -e class dev.forgesworn.skative.rehearsal.VirtualCameraTest \
  dev.forgesworn.skative.rehearsal.test/dev.forgesworn.skative.rehearsal.OfflineRunner
```

Afterwards remove only the two rehearsal packages from each test device and
discard the synthetic scratch directory. Keep private rider data off this
test path. Separately check the signed production update, live My Signet
handoff, physical camera interruptions, thermal load and actual limited
storage on dedicated hardware before making release claims.

## Sustained camera run

On a designated phone with the owner's approval, point the rear camera
at a blank surface, grant the rehearsal app camera access and pass
`-e silentCamera confirmed -e seconds 1800` to the same instrumentation
command with class `dev.forgesworn.skative.rehearsal.SustainedCameraTest`.
The test opens the camera twice at 720p, changing orientation at halfway.
It keeps a silent sample approximately every 30 seconds, checks its duration
and deletes it. The test stops on severe Android thermal status. The
`SkativeRollTest` log tag reports sample count, peak thermal status and
elapsed time. Remove the test app afterwards.
