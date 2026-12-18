# Skative

Skative is a native Android scrapbook for skate, scooter and BMX riders: import a clip, trim it, tag the
trick and context, and watch it land in your bag. Progression, friends and identity run on the open Nostr
protocol, with everything working fully offline first.

## Modules

- `protocol` — pure-JVM Nostr primitives: events, NIPs, signing, relay wire format. No Android dependency, so
  its crypto/vector test suite stays fast.
- `core` — pure-JVM domain model: sports, tricks, the catalogue parser, progression and search rules.
- `app` — the Android application: Compose UI, Room persistence, media import/trim, the relay pool, Blossom
  uploads, and the identity/signing stack.

## Build and install

The unpublished contacts SDK is pinned as a submodule and consumed as a Gradle composite build:

```
git submodule update --init --recursive
./gradlew assembleDebug
~/Android/Sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For a release build (signed if `~/.skative-release/keystore.properties` exists, debug-signed with a warning
otherwise) and the publishing runbook, see [docs/RELEASING.md](docs/RELEASING.md).

## Install

Releases are published on [Zapstore](https://zapstore.dev), with the APK hosted at `files.decented.org`. The
same APK is on this repository's GitHub Releases and [skative.com](https://skative.com). Android 10 or later, arm64.

**Publisher:** releases are signed on Nostr by "decented releases",
`npub19358tntucskud9l5545pv725d83us48py65nd243mzd7jsllvjuqp5vw3g` (`releases@decented.org`).

**Release signing certificate SHA-256:** `ffe7b27f28c46ad870af0caa9d7e983e61780859aac4b250483125468b63073a`

## Launcher icon

The launcher uses an Android vector drawable for both the foreground and monochrome layers. After editing `branding/svg/skative-app-icon.svg`, regenerate the drawable resources with Python 3 and commit them with the SVG.

```
python3 scripts/render_icons.py
```

## Tests

```
./gradlew test
```

Runs the JVM unit test suites in all three modules (`protocol`, `core`, `app`'s local unit tests). The trick
catalogue (`catalogue/*.json`) has its own standalone validator, run separately since it isn't Kotlin:

```
node catalogue/validate.mjs
```

## Screenshots

See [skative.com](https://skative.com).

## Design notes

Comments and docs sometimes cite `docs/decisions-v0.2.md`, `docs/plans/…` or `docs/research/…`. Those are the
project's internal planning notes, which are not published; the code and tests here are the reference.

## Licence

MIT. See [LICENSE](LICENSE).

## Developer reference

[Starting points for developers and coding assistants](llms.txt) · Build an Android action sports journal for skate, scooter and BMX clips using Kotlin and Jetpack Compose.
