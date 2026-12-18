# Releasing Skative

The full path from a version bump to a published release: build a signed
APK, verify its signature, publish it on Zapstore (which uploads it to
`files.decented.org`), attach the same APK to a GitHub release, and point
skative.com at it.

Releases used to be announced over Nostr for the app's own update check
(kind 30063, `tools/release/`). That path is parked: Settings now sends
riders to Zapstore, and the check stays in the code behind `IN_APP_UPDATES`
in `SettingsScreen.kt` for when it returns. Sections 1 and 9 keep its record.

## 0. One-time: the release keystore

`assembleRelease` signs with a keystore read from
`~/.skative-release/keystore.properties` (`app/build.gradle.kts`,
`signingConfigs.release`) — never committed, never inside the repo. If that
file is absent, the build **falls back to the debug signing config with a
Gradle warning** rather than failing, so every machine that isn't the
release rig can still `assembleRelease` (it just won't produce an
installable-as-an-update APK — see "Signing continuity" below).

Generate one once, on the machine that will do releases:

```bash
mkdir -p ~/.skative-release && chmod 700 ~/.skative-release
PASS=$(openssl rand -base64 24)
keytool -genkeypair -v \
  -keystore ~/.skative-release/skative-release.jks \
  -alias skative -keyalg RSA -keysize 4096 -validity 10000 \
  -storepass "$PASS" -keypass "$PASS" \
  -dname "CN=Skative, O=ForgeSworn"
cat > ~/.skative-release/keystore.properties <<EOF
storeFile=$HOME/.skative-release/skative-release.jks
storePassword=$PASS
keyAlias=skative
keyPassword=$PASS
EOF
chmod 600 ~/.skative-release/keystore.properties ~/.skative-release/skative-release.jks
```

**This key is permanent once anything is published with it.** Every future
release must be signed by the same key, or Android refuses to install it as
an update over an existing install — back up `~/.skative-release/` (the
`.jks` and `keystore.properties`) somewhere durable and never lose it. The
canonical certificate digest, once minted, is recorded below and in the
repo README so anyone can confirm a build they're about to install matches
it.

**Release signing certificate SHA-256:**
`ffe7b27f28c46ad870af0caa9d7e983e61780859aac4b250483125468b63073a`

### Rehearse recovery without publishing

On an offline machine with a JDK (17+), restore the encrypted backup into a
private directory separate from the live signing setup. Put the restored
`keystore.properties` and keystore file together in that directory. Run
this from the Skative checkout, supplying the directory only.

```bash
java scripts/VerifyReleaseKey.java /path/to/restored-directory
```

The check uses the filename from `storeFile` inside the supplied directory
even if the original absolute path still exists. It verifies the pinned
certificate and signs and verifies a fresh random challenge in memory.
It writes no APK and publishes nothing. Record the rehearsal date, outcome
and certificate digest only. A successful check of the **live** directory
confirms current access. Recovery requires the independently restored copy.

**Release announcement pubkey** (minted 2026-09-08, pinned in `ReleaseTrust.kt`):
`e7b1b24c4b5039800d2fefef0e59a6d0a3760fe2f87dbf060f936c564d5d7a75`
(`npub1u7cmynzt2qucqrf0alhsukdx6z3hvrlzlp7m7ps0jdk9vn2a0f6sgcc3ck`)

## 1. Parked: the release key and `ReleaseTrust.kt`

Separately from the *signing* key above, releases are announced over Nostr
as signed events, using their own key
(`~/.skative-release/release-key.hex`, generated automatically the first
time `tools/release/publish-release.mjs` runs). The app only trusts release
events signed by the pubkey compiled into
`protocol/src/main/kotlin/dev/forgesworn/skative/protocol/release/ReleaseTrust.kt`
(`RELEASE_PUBKEY_HEX`) — **this step is done**: the ceremony ran on
2026-09-08 and the real pubkey (above) is pinned, so `ReleaseTrust.isConfigured`
is `true` and update checks run. This section is kept as the record of how it
was done, and as the runbook for rotating the key if that is ever needed.
Requires Node 22+ (the tooling uses the global `WebSocket`; see
`tools/release/README.md` Setup):

```bash
cd tools/release
npm install
node publish-release.mjs --self-test    # no key/network needed; sanity-checks the signing path
```

`publish-release.mjs` refuses any key but the pinned one, and stops if the
key file is missing rather than making a new one. If you ever need to
**rotate** the key, move the old file aside and run
`node publish-release.mjs --create-key`, which publishes nothing and prints:

```
release pubkey (hex) = <64-hex>
release pubkey (npub) = npub1...
```

Paste the hex value into `RELEASE_PUBKEY_HEX` in `ReleaseTrust.kt` and in
`tools/release/release-helpers.mjs`, commit that change like any other code
change, and ship a build with it before
relying on in-app update checks — a device running an older build with the
previous (or a different) pubkey compiled in will not recognize releases
signed by the new key, by design (see `tools/release/README.md`,
"Rotating the key").

## 1a. One-time: the project key and the Lightning address

A **third** key, separate again from the signing key and the release key, and
separate on purpose: the key that says "this APK is genuine" and the key that
says "this shop chipped in" answer different questions, and one key answering
both would mean a leak of the quiet one compromised the loud one. It lives in
`protocol/.../SkativeProject.kt` and does two things (decisions-v0.2 §13,
§13a):

- it **receives** the zaps. A kind 9735 zap receipt names its recipient in `p`,
  so this pubkey is what a supporter badge is bound to and what
  `SupportSync` filters on;
- it **issues** the badges. The optional kind 31000 `dev.skative:supporter`
  attestation is read only when this key signed it, which is what lets a badge
  survive relays dropping old receipts and lets one be revoked.

Both values ship as placeholders, and `SkativeProject.isConfigured` is false
while either is:

```kotlin
const val PROJECT_PUBKEY_HEX: String =
    "0000000000000000000000000000000000000000000000000000000000000000"
const val LIGHTNING_ADDRESS: String = "support@skative.invalid"
```

64 zeros can never verify a Schnorr signature and `.invalid` is reserved by
RFC 2606 and can never resolve, so a build that ships with these cannot accept
a badge and cannot send anybody's money anywhere. Every support surface fails
quiet: Settings → About says "Not set up yet in this build", the Support screen
says "Support isn't set up yet", and no badge is drawn anywhere.

To turn it on, once:

1. **Mint a keypair for the project.** Any Nostr key generator will do; keep
   the secret out of this repo, alongside the release key in
   `~/.skative-release/` (`project-key.hex`, `chmod 600`). It is *not* the
   release key and must not be reused as one.
2. **Choose a Lightning address** (`name@domain`) and set it as `lud16` on the
   project's kind 0 profile, published under that same pubkey. §13a leaves the
   provider entirely to the owner: the app never talks to a Skative server,
   because there is none, and the receipt that proves a payment is signed by
   whichever provider hosts the address.
3. **Check the address answers LNURL-pay** before shipping it — the app
   resolves it to `https://<domain>/.well-known/lnurlp/<name>`:

   ```bash
   curl -s https://<domain>/.well-known/lnurlp/<name> | jq '{callback, minSendable, maxSendable, allowsNostr, nostrPubkey}'
   ```

   `allowsNostr: true` is the one that matters. A provider without it will
   still take a payment, but it will not embed the payer's signed kind 9734 in
   the receipt — so the money arrives and **no badge can ever be computed from
   it**. Pick a provider that supports NIP-57 zaps.
4. **Paste both values** into `SkativeProject.kt` and commit the change like
   any other code change.

Rotating this key later is disruptive in a different way from the release key:
badges already issued under the old key stop verifying, and receipts already
published name the old pubkey as recipient. The project would have to re-issue
attestations from the new key for every supporter it wants to keep badged. Mint
it once and keep it.

## 2. Bump the version

Edit `app/build.gradle.kts`:

```kotlin
defaultConfig {
    versionCode = N        // strictly greater than the last published one
    versionName = "X.Y.Z"  // semver
}
```

`versionCode` is what Android and the update channel both compare — bump it
every release, even for a notes-only respin. `versionName` is the
human-readable string shown in Settings.

## 3. Build the signed release APK

```bash
./gradlew assembleRelease
```

Output: `app/build/outputs/apk/release/app-release.apk`. This is
release-debuggable-off but **not minified** (`isMinifyEnabled = false`) —
deliberately, for now, so a dogfooding crash still comes with a readable
stack trace; revisit once there are real users to keep obfuscated code from.

## 4. Verify the signature

```bash
~/Android/Sdk/build-tools/36.0.0/apksigner verify --print-certs \
  app/build/outputs/apk/release/app-release.apk
```

Confirm the printed `Signer #1 certificate SHA-256 digest` matches the
canonical one recorded in step 0 and in the README. If it doesn't — wrong
keystore, or `keystore.properties` was missing and the build silently fell
back to the debug key — stop, do not publish, and go find out why.

## 5. Publish on Zapstore

Needs [`zsp`](https://github.com/zapstore/zsp) and two environment variables:

- `SIGN_WITH`: the `bunker://` URI of the Zapstore connection on the decented
  Heartwood. It signs as the "decented releases" persona, and only kinds
  32267 (the app listing), 30063 (the release), 3063 (the APK) and 24242
  (Blossom uploads). zsp keeps its client key, so only the first connection
  on a machine needs pairing on the device.
- `BLOSSOM_URL=https://files.decented.org`: decented's own Blossom server.
  It takes uploads only from the publisher's key, at most 256 MiB a file,
  and serves them to anyone by hash.

**Once per publisher key:**
- Run `zsp` yourself and let its wizard link the APK signing certificate to
  the publisher npub (a NIP-C1 proof). It needs the release keystore, so
  don't hand it to anyone else to run.
- Publish the persona's Blossom server list (kind 10063) naming
  `https://files.decented.org`, and its relay list (kind 10002). Zapstore
  reads listings and files from these, and zsp also copies uploads to every
  server in the 10063 list.

**Known issues (as of 2026-12-09):**
- zsp up to v2.2.0 sends NIP-46 `get_public_key` with `"params": null`, which
  Heartwood (firmware beta.50) drops without replying, so zsp times out.
  Until either side is fixed, use a zsp built with `[]string{}` in place of
  `nil` at `internal/nostr/signer.go:246` (installed locally as
  `~/.local/bin/zsp-patched`).
- The ownership proof (NIP-C1) published with 0.5.3 expires on 2028-12-08.
  Renew it before then by running the `zsp` wizard again with the keystore.

Then, from the repository root, after the release build (§3) and the
signature check (§4):

```bash
zsp publish -q
```

It reads `zapstore.yaml`, takes `app/build/outputs/apk/release/app-release.apk`,
uploads it (and the icon, when the listing changed) to `files.decented.org`,
and signs the events. Hold the Heartwood button for each approval
promptly: an upload approval is only valid for 5 minutes. A `pending`
result means the relay accepted the events and is running its own checks.

The APK's address is then `https://files.decented.org/<sha256>.apk`
(`sha256sum app/build/outputs/apk/release/app-release.apk`).

## 6. Attach the APK to a GitHub release

Optional, for people who look on GitHub. Same file, so the same hash:

```bash
cp app/build/outputs/apk/release/app-release.apk /tmp/skative-X.Y.Z.apk
gh release create vX.Y.Z /tmp/skative-X.Y.Z.apk --title "Skative X.Y.Z" --notes-file <notes>
```

## 7. Point skative.com at the release

In the `skative-site` repository, with the same APK and its
`files.decented.org` address from §5:

```bash
python3 scripts/site-release.py ../skative/app/build/outputs/apk/release/app-release.apk \
  X.Y.Z N YYYY-MM-DD https://files.decented.org/<sha256>.apk
```

Commit, merge and run its deploy workflow (see that repository's README).

## 8. Installing a release build

**Zapstore** (recommended): install the Zapstore app and search for Skative.
It offers updates as they're published.

**Direct APK / `adb`:**

```bash
~/Android/Sdk/platform-tools/adb install -r app/build/outputs/apk/release/app-release.apk
```

**Signing continuity matters here independently of everything above:**
Android refuses to install an APK over an existing install of the same
package if the signing certificates differ. A device already running a
debug-signed `app-debug.apk` needs a manual uninstall before a
release-signed `app-release.apk` will install, and vice versa. Plan that
switch deliberately, and never do it to a device someone else is actively
using without warning them (it wipes local data on that install).

## 9. Parked: announcing over Nostr

`tools/release/publish-release.mjs` announces a release as a kind-30063
event for the in-app check, and `check-release.mjs` / `reoffer-release.mjs`
read and copy it. See `tools/release/README.md`. Nothing is announced this
way while `IN_APP_UPDATES` is false; turning it back on means pinning a
release key held on the signer (section 1) and announcing every release.

## Files

- `app/build.gradle.kts` — `versionCode`/`versionName`, the release
  `signingConfig` (falls back to debug when no keystore is present), and
  `buildFeatures.buildConfig` (exposes `BuildConfig.VERSION_CODE` /
  `VERSION_NAME` at runtime, e.g. to `UpdateChecker`).
- `zapstore.yaml` — the Zapstore listing and where `zsp` finds the APK (§5).
- `tools/release/publish-release.mjs` — announces one release over Nostr (parked, §9).
- `tools/release/check-release.mjs` — reads back the latest announced release.
- `tools/release/README.md` — the channel format, all flags, key rotation.
- `protocol/.../release/ReleaseTrust.kt` — the compiled-in trust anchor
  (`RELEASE_PUBKEY_HEX`) the app checks release events against.
- `protocol/.../SkativeProject.kt` — the project's own pubkey and Lightning
  address (§1a above), which the supporter badge and the Support screen both
  read; inert while either is a placeholder.
- `app/src/main/kotlin/dev/forgesworn/skative/update/UpdateChecker.kt` — the
  in-app side that consumes the announced releases (hidden while
  `IN_APP_UPDATES` in `SettingsScreen.kt` is false).
