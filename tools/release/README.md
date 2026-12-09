# Skative release tooling

**Parked.** Releases currently ship through GitHub Releases and Zapstore
(docs/RELEASING.md), and the in-app update check is hidden. These tools are
kept for when releases are announced over Nostr again.

Publishes Skative Android APK releases as kind-**30063** Nostr events
(`d = skative-android-apk`), signed by a dedicated release key, pointing at
APK copies mirrored on Blossom servers. The app checks these events on
launch to offer in-app updates. Ported from Vitark Train's
`tools/release/` (`../../../forgesworn/vitark/tools/release/`), itself
ported from Fathom's `client/scripts/release/`. It implements decision §8 of
the project's internal design decisions (v0.2).

## The channel

- Kind `30063`, `d = skative-android-apk`.
- Tags, in order: `d`, `version` (semver name, e.g. `0.1.0`), `version_code`
  (the Android integer build number you pass on the command line), `x`
  (sha256 of the APK bytes), `size` (bytes), `cert` (sha256 of the APK's
  signing certificate, read from the APK itself via `apksigner`, **never**
  passed on the command line — see "Signing" below), then one repeatable
  `url` tag per verified Blossom mirror.
- `content` is free-text release notes.
- Relays: `wss://relay.trotters.cc`, `wss://relay.damus.io`,
  `wss://nos.lol`.
- Blossom mirrors: `https://nostr.download` by default; pass
  `--mirror https://another.host` (repeatable) to add more. `blossom.primal.net`
  is not a default: probed on 2026-09-08 it accepts 3 MB from the release key and
  fails at 4 MB with "blob import error" — a per-account quota for a key that is
  not a Primal user. A second mirror needs a server that takes 70 MB blobs from an
  unknown key.

## Setup

Requires Node 22+ (`publish-release.mjs` and `check-release.mjs` use the
global `WebSocket`, not available on older Node).

```bash
cd tools/release
npm install
```

## The key ceremony (done 2026-09-08; an explicit step)

The release key is pinned: `RELEASE_PUBKEY_HEX` in `release-helpers.mjs`
matches `ReleaseTrust.kt`, and `publish-release.mjs` refuses to sign with
any other key. A missing `~/.skative-release/release-key.hex` stops the run
(restore it from backup); it is never generated on a publishing run. Creating
a key is its own step, and publishes nothing:

```bash
node publish-release.mjs --create-key
```

It writes a fresh key (`0700` directory, `0600` file, refusing to overwrite
one) and prints:

```
release pubkey (hex) = <64-hex>
release pubkey (npub) = npub1...
```

**Put the hex pubkey into `ReleaseTrust.kt` and into `RELEASE_PUBKEY_HEX` in
`release-helpers.mjs`** and commit both like any other code change; until
then every publishing run refuses the new key.

The secret key **never** leaves `~/.skative-release/release-key.hex` and is
never printed by any of these scripts — don't copy it into the repo or
paste it into a chat. Every subsequent run reuses the same file; nothing
regenerates it automatically once it exists.

## Cutting a release

1. **Build a release APK.** From the Android project root:
   ```bash
   ./gradlew assembleRelease
   ```
   With `keystore.properties` present outside the repo, this produces a
   release-signed APK; absent, Gradle falls back to the debug key so the
   build never fails (decisions-v0.2.md §10). `publish-release.mjs` refuses
   to announce such a debug-signed APK: its certificate is not the pinned
   release certificate (see "Signing" below).
2. **Check what's already live** (optional but recommended — there is no
   website manifest, so the relays are the record):
   ```bash
   node check-release.mjs <release-pubkey-hex-or-npub>
   ```
   Prints the latest verified release for that pubkey (version,
   version_code, sha256, cert, urls) or "no verified release found". Your
   new `--version-code` must exceed whatever this prints — Android itself
   refuses to "upgrade" to a version_code it has already seen.
3. **Rehearse with `--dry-run` first** — no network, safe to run against
   any file. It signs with the release key, or with a throwaway key (said
   so) on a machine with no key file; a key file that is not the pinned key
   stops it. Version and certificate mismatches are printed as warnings:
   ```bash
   node publish-release.mjs <path-to-apk> \
     --version 0.1.0 --version-code 1 --notes "…" --dry-run
   ```
   Prints the fully signed kind-30063 event that a real run would publish.
   Nothing is uploaded or announced.
4. **Publish for real:**
   ```bash
   node publish-release.mjs <path-to-apk> \
     --version 0.1.0 --version-code 1 --notes "First dogfood build"
   ```
   In order: loads the release key and refuses it unless it is the pinned
   one, hashes the APK, reads its signing certificate via `apksigner` and
   its `versionCode`/`versionName` via `aapt2 dump badging`, refuses unless
   those match `--version-code`/`--version` and the certificate is the
   pinned release certificate, uploads to every Blossom mirror
   with BUD-02 auth, re-fetches each mirror with `redirect: 'manual'` and
   re-hashes the bytes actually served, keeps only mirrors that verify
   byte-for-byte, then signs and publishes the kind-30063 event to every
   release relay. Refuses to announce (exits non-zero) if no mirror
   verifies, or if every relay refuses the event.
5. **Verify the publish landed:**
   ```bash
   node check-release.mjs <release-pubkey-hex-or-npub>
   ```
   Should now print your new version/version_code/urls.

### All flags

```
node publish-release.mjs <path-to-apk> --version <semver> --version-code <int>
  [--notes "release notes"]
  [--mirror <https-url>]   (repeatable; adds to the default nostr.download)
  [--dry-run]              (no upload, no publish; prints the signed event)
  [--self-test]            (also verifies the signature with nostr-tools' verifyEvent)
node publish-release.mjs --create-key   (key rotation only: makes a key, publishes nothing)
```

Env overrides:

- `SKATIVE_RELEASE_KEY_FILE` — default `~/.skative-release/release-key.hex`.
- `SKATIVE_APKSIGNER` — default
  `~/Android/Sdk/build-tools/36.0.0/apksigner`. Point this at a different
  build-tools version if 36.0.0 isn't installed.
- `SKATIVE_AAPT2` — default: `aapt2` in the same directory as `apksigner`.

`node publish-release.mjs --self-test` on its own (no APK path) runs a
hermetic smoke test: builds and signs a sample event with a throwaway key
and checks `verifyEvent` accepts it. No files, no network, no real release
key involved.

## Signing

The `cert` tag is always the sha256 of the APK's actual signing
certificate, read by shelling out to:

```bash
apksigner verify --print-certs <path-to-apk>
```

and parsing the `Signer #1 certificate SHA-256 digest:` line — never typed
in by hand, so the announced cert can never drift from what's actually on
the artifact being announced. `apksigner` reads a debug-signed APK as
readily as a release-signed one, so the digest is then compared with the
pinned release certificate (`RELEASE_CERT_SHA256` in `release-helpers.mjs`,
`ffe7b27f…3073a`, docs/RELEASING.md step 0): a real publish of a
debug-signed or otherwise foreign APK refuses. If `apksigner` can't parse
the file at all (not an APK, or a corrupt build), a real
(non-`--dry-run`) publish refuses outright rather than guessing;
`--dry-run` falls back to a clearly-labeled placeholder cert so the dry run
stays exercisable against any file, including a non-APK one used just to
test this tooling.

**Android's signing-certificate continuity check runs on top of all this,
independent of `version_code`.** The OS installer refuses to install an
APK over an existing install of the same package if the signing
certificates differ. If dogfood devices are running a debug-signed build
and you later switch to a real release keystore, every device needs a
manual uninstall once before the first release-signed build will install.
Plan that switch deliberately and say so in the release notes.

## Rotating the key

There is no in-band rotation. Rotating the release key means:

1. Generate a new key: move `~/.skative-release/release-key.hex` aside
   (keep it), then run `node publish-release.mjs --create-key`. It prints
   the new pubkey/npub and publishes nothing.
2. Update the pinned constant in `ReleaseTrust.kt`, and
   `RELEASE_PUBKEY_HEX` in `release-helpers.mjs`, to the new hex pubkey.
3. **Ship a new APK built against that change** and get it onto every
   device by hand (this is exactly how Vitark Train and Fathom rotate
   theirs) — there is no way to announce a trust-anchor change over Nostr
   itself, since a phone that hasn't already updated has no reason to trust
   the announcement doing the rotating. Any device still running a build
   with the old pubkey compiled in silently stops recognizing new release
   announcements as authentic; that's by design, not a bug to work around.

Rotation is therefore a deliberate, disruptive, coordinated release — never
an accidental side effect of deleting the key file.

## Testing without network

```bash
node --test                # unit tests for the pure event/tag builders (release-helpers.mjs)
node publish-release.mjs --self-test           # hermetic sign+verify smoke test
node publish-release.mjs <any-file> --version 0.1.0 --version-code 1 --dry-run --self-test
```

The last form works against a throwaway file (it doesn't need to be a real
APK) and prints a fully signed, well-formed kind-30063 event while exiting
`0` — nothing is uploaded or published either way.

## Files

- `release-helpers.mjs` — pure builders and constants (channel, relays,
  pinned release pubkey and certificate, tag order, canonical-URL check,
  BUD-02 auth template, APK checks). No network, no filesystem — what
  `node --test` covers.
- `release-helpers.test.mjs` — unit tests for the above.
- `release-key.mjs` (+ `.test.mjs`) — loads the key and checks it against
  the pin; creates one only for `--create-key`.
- `publish-release.mjs` — the announcer: key check, APK checks, Blossom
  upload + verify, relay publish.
- `reoffer-release.mjs` — copies the newest announcement to relays that
  lack it; signs nothing.
- `check-release.mjs` — read-only relay query: prints the latest verified
  release event for a given pubkey, for confirming a publish landed.
