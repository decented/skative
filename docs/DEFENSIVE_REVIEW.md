# Skative defensive review

17 December 2026 · Skative 0.5.3 (21) · working tree based on `8ed25096`

## Scope

This review covers defensive configuration, regression tests and functional fixes in the Android app and its supporting modules. It does not certify the app as secure. It excludes penetration testing, dependency vulnerability assessment, independent cryptographic review, live service behaviour and production signing infrastructure.

## Changes and evidence

| Area | Change | Evidence |
| --- | --- | --- |
| Automatic backup integrity | Compute SHA-256 while writing and compare it with the entire file read back before promoting a temporary ZIP. Keep manifest, entry CRC and clip checks. | `AutoBackupRunnerTest` reproduces a provider returning a ZIP without the final 22 bytes. The previous backup survives a failed check. |
| Backup identity | The worker uses the owner of its database. The fingerprint covers the public identity, folder and the same manifest that is written. Changing the order of selected sports has no effect. | `BackupFingerprintTest` and `AutoBackupRunnerTest` cover identity changes, sorting and replacement when the legacy key flag is set. |
| Retention | Order ties by the numeric sequence. Only consider recognised names for the current prefix when pruning backups and stale temporary files. | `AutoBackupRetentionTest` covers shared folders, an adjusted clock, equal timestamps and unrelated files with a matching prefix. |
| Device data | Exclude the entire SharedPreferences directory alongside internal files, databases and external files in both sets of [Android backup rules](https://developer.android.com/identity/data/autobackup). | `BackupExclusionsTest` checks the manifest references and both cloud and device transfer sections. |
| Diagnostics | Filter known key formats, pairing links, media URIs, URL credentials, queries, fragments and IP addresses when recording a crash. Apply the filter on display and copy for older reports. Log only the exception class on a failed media permission request. | `CrashRecordTest` and `LogScrubTest` cover nested and suppressed exceptions, thread names and repeated filtering. See [Android logging guidance](https://developer.android.com/privacy-and-security/risks/log-info-disclosure). |
| Sharing | Allow the clip thumbnail fallback for “Send sticker” on both storage layouts. Keep the [FileProvider](https://developer.android.com/reference/androidx/core/content/FileProvider) private and grant read access for the selected file. | `SendFileTest` checks rider thumbnails, clips and parts. Raw takes and restore staging remain outside the configured directories. |
| Dates | Reject invalid calendar days and midnight written as 24:00 in camera metadata and ICS feeds. The importer can then fall back to MediaStore and the calendar keeps the other events. | `MediaMathTest` and `IcsFeedTest` cover invalid dates and a valid leap day. |
| Offline directory | Put area choices in the scrollable list so a map error and the Add button cannot cover them. The first-open location prompt is unchanged. | On a fresh Android 14 emulator in airplane mode, the final debug APK showed both choices, listed 2,772 spots and restored Bristol after a cold restart with location denied. |

## Existing controls checked

- The merged release manifest disables Android backup and omits both debug receivers. The launcher handles signer links. The file provider and both update receivers are private.
- `IdentityStoreTest` covers logout, profile separation, removal of retired local identity keys and transport-key persistence. `SignetQueueTest` covers queued work during a change of rider.
- `PublishGateTest`, `PublisherTest` and `UnpublishPlanTest` exercise visibility changes, cancelling queued publication and withdrawal handling. `BlossomClientTest` covers transfer limits and blob hash checks.
- Protocol tests include Schnorr, NIP-44, NIP-46, NIP-59 and release metadata. App tests include APK signing-certificate comparisons and version checks. These are local checks. They cannot establish that a third-party relay erased a copy or that an installed app originated from a specific release.

## Operational limits

- The fingerprint format changed. The next enabled automatic run may write a new ZIP even when the scrapbook is unchanged. Provider-renamed files outside the recognised pattern and backups under older or different rider prefixes are left alone.
- The read-back digest checks the bytes at write time. It provides no confidentiality or later tamper detection. Treat backup ZIPs as private. They can include media, notes, friend records and content keys. The current identity entry contains the public key only.
- Redaction is pattern-based. Review free-form exception messages before sharing a trace. Existing crash files are filtered on read and remain unchanged on disk until cleared or overwritten.

## Verification

| Check | Result |
| --- | --- |
| Core and protocol JVM suites | 621 and 945 passed |
| Android app | Debug APK built. Each of the debug and release JVM suites passed 2,865 standard tests. All four opt-in graphics tests passed in a separate JVM for each variant. |
| Contacts SDK at `5638aefa` | 317 core and 8 Nostr tests passed using [conformance fixtures at 79f6744](https://github.com/forgesworn/signet-contacts-conformance/tree/79f6744/vectors) |
| Node suites | 389 events, 15 release and 79 verifier tests passed. Used the locally available Chromium headless shell build 1248 for the two DOM tests because Playwright build 1243 was absent. |
| Catalogue | All three catalogues valid. The validator reported 126 progression warnings. No progression data changed. |
| Android lint | 0 errors, 164 warnings and 7 hints on the build before the last Spots layout and file-sharing test adjustments. Full output in `app/build/reports/lint-results-debug.html`. |
| Standalone checks | 70 JavaScript modules and the icon generation script passed syntax checks. |

The emulator initially reported a System UI stall and two activity start timeouts during the concurrent build. Both launches eventually displayed the directory. The final build returned successful warm and cold launches. These checks used a disposable guest installation with no real account. They did not exercise a live Signet pairing, production relay or storage service, physical camera, real device transfer or a signed ARM64 release.
