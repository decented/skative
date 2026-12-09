# Skative verifier tooling

The owner's command-line tool for issuing Skative **verifier attestations**:
kind **31000** (NIP-VA) records, signed by a pinned verifier key, that stand
behind three things a rider or business cannot prove about themselves —

- **§12's "verifier" fallback** — a business with no website claiming a spot
  or shop listing, checked by hand instead of the `/.well-known/skative.json`
  domain flow (`OwnershipVerifier` in `protocol/`).
- **§21d "Qualified"** — a coach's award and level, shown only when the
  verifier has seen the certificate. Never self-declared.
- **§21d "DBS"** — that a coach's DBS check and date were seen. Also never
  self-declared.

None of these are accreditation. They are one person — the project owner, or
later a second pinned verifier — saying "I checked this, on this date, this
way", and everyone who trusts that key can see the same note. It implements
decisions §12, §21d and §21e of the project's internal design decisions (v0.2).

## The rule

**Nothing is issued without a `--checked` note.** Every `owner`, `qualified`
and `dbs` command requires `--checked "<what was checked>"`, and that text
becomes the event's `content` — it travels with the attestation, so anyone
looking at it later (including the owner, months on) can see what standard it
was issued to. `list` shows the same note back.

## Setup

```bash
cd tools/verify
npm install
```

Requires Node 22+ (this tool's relay publishing uses the global
`WebSocket`, as `tools/release` and `tools/events` do).

## One-time key ceremony (§21e)

> **Done.** The ceremony ran on 2026-09-09: `SkativeVerifiers.MAINTAINER` in
> `Ownership.kt` is a real, pinned key, not the all-zero placeholder. Kept
> below as the record of how it was done, and as the runbook for pinning a
> second verifier later — it is the release key's ceremony either way:
> generate outside the repo, pin the pubkey in `Ownership.kt`, ship.

```bash
node verify.mjs key
```

The first run generates a key at `~/.skative-verifier/verifier-key.hex`
(`0700` directory, `0600` file — never committed, never printed) and prints:

```
verifier pubkey (hex)  = <64-hex>
verifier pubkey (npub) = npub1...
```

**Paste the hex pubkey into `SkativeVerifiers.pinned`** in
`protocol/src/main/kotlin/dev/forgesworn/skative/protocol/Ownership.kt`
(joining the existing entry, for a second verifier) so the app trusts
attestations signed by this key, then ship that as a normal code change. Do
this once, before the first attestation matters to a device in the field.
Every later run of `node verify.mjs key` reads the same file back and prints
the same pubkey — nothing regenerates it automatically.

The issuing commands (`owner`, `qualified`, `dbs`, `revoke`) never create a
key, and refuse to sign unless the key at
`~/.skative-verifier/verifier-key.hex` is the pinned one
(`VERIFIER_PUBKEY_HEX` in `nostr.mjs`, the same value as
`SkativeVerifiers.MAINTAINER`). A missing file stops them; restore it from
backup. Rotating means `key`, then updating both pins and shipping.

A second verifier (Skateboard GB, if they will) is a second entry appended
to `SkativeVerifiers.pinned` later; it signs on its own machine with its own
pin in this tool.

## What the owner checks before issuing (§21e)

| Command | What §21e says to check |
|---|---|
| `owner` | For a spot claim with no domain: that the person is who they say — **a call to the venue's listed number**. |
| `qualified` | **The certificate itself.** |
| `dbs` | **The certificate and date.** |

Write what was actually done in `--checked`, in your own words — the
examples below are illustrative, not a template to copy verbatim.

## Commands

All of `owner`, `qualified`, `dbs` and `revoke` default to `--dry-run`
(signs and prints the event; nothing is sent, nothing is recorded in the
ledger). Pass `--publish` to actually send it, and get it recorded.

### `key`

```bash
node verify.mjs key
```

Bootstraps the key if absent, otherwise just prints the existing pubkey and
the pin-it-in-`Ownership.kt` reminder, and says so when it is not the pinned
key. It is the only command that creates a key. Never prints the secret.

### `owner` — §12's verifier fallback

```bash
node verify.mjs owner <spot id> <owner pubkey hex|npub> \
  --checked "called the venue's listed number on 2026-09-10" \
  [--dry-run|--publish] [--relay <url>]
```

Issues `type = verifier`, `p = <owner>`, `spot = <spot id>`. Tag shape
matches `VerifierAttestation` in `Ownership.kt` exactly — that is what the
app already parses. `<spot id>` is whatever the spot record's `d` tag says
(e.g. `osm:way:123456`, or a UUID for a community-added spot).

### `qualified` — §21d

```bash
node verify.mjs qualified <pubkey> \
  --body "Skateboard GB" --level "Level 2 coach" [--expires 2028-06-30] \
  --checked "saw the certificate at the park, 2026-09-10" \
  [--dry-run|--publish] [--relay <url>]
```

Issues `type = dev.skative:qualified`, `p = <pubkey>`, `body`, `level`, and,
when `--expires` is given, **two** expiry tags: `expiration` in unix seconds
(NIP-40, the last instant of that day in Europe/London) and a human `expires`
of the date itself. The app reads `expiration` and only `expiration` —
`NipVa.parse` knows nothing about a `YYYY-MM-DD` — so an award published with
only the readable spelling would never lapse. `--expires` is optional; not
every award does lapse.

### `dbs` — §21d

```bash
node verify.mjs dbs <pubkey> --date 2026-01-15 \
  --checked "saw the certificate and date, 2026-09-10" \
  [--dry-run|--publish] [--relay <url>]
```

Issues `type = dev.skative:dbs`, `p = <pubkey>`, `date` only — no body, no
level, no expiry: §21d is explicit that a DBS check is date-only.

### `revoke`

```bash
node verify.mjs revoke <event id or address> [--reason "…"] [--dry-run|--publish]
```

**Withdraws** one of this tool's own attestations by re-publishing it with
`status` = `revoked` — the same `d`, the same `p`, the same `spot`/`body`/
`date`, plus the revocation — and then asks the relays to delete the old copy
with a NIP-09 kind 5 as well.

The re-publish is the part that works. Nothing in Skative reads a kind 5 for
an attestation: `NipVa.parse` looks for `["status","revoked"]`, and
`SpotsRepository.ingestOwnership` reads `p` and `spot` off the *revoked
record* to know whose row to take out of `spot_owners` — the table that
decides who may cancel a venue's events. A deletion carries neither, and a
device that had already believed the attestation would go on believing it
forever. So the deletion is sent as a tidy-up, after the withdrawal, and a
relay refusing it costs nothing.

Because the withdrawal has to carry the original tags, `revoke` works only on
something **this machine's ledger holds**. Accepts the attestation's event id
(64-hex) or its addressable coordinate (`31000:<verifier pubkey>:<d tag>`) —
`list` prints both. On `--publish` the matching ledger entry is marked revoked
with the withdrawal's event id and timestamp; a target the ledger does not
know is refused with an explanation rather than half-revoked.

### `list`

```bash
node verify.mjs list
```

Prints every attestation this key has issued (from
`~/.skative-verifier/issued.json`), newest first: type, subject, the
`--checked` note, when, and REVOKED where applicable. Read-only; no key
needed, no network.

## Relays

Default `wss://relay.trotters.cc`, `wss://relay.damus.io`, `wss://nos.lol` —
the same three the release and calendar tools publish to. Override with one
or more `--relay <url>` (repeatable).

## The ledger, `~/.skative-verifier/issued.json`

A flat JSON array, one object per issuance, written only on a successful
`--publish` (a `--dry-run` records nothing — nothing was actually issued).
Each entry carries the event id, its addressable coordinate, the type, the
subject, the type-specific fields (`spot`/`body`/`level`/`expires`/`date`),
the `--checked` note, and the time. `revoke --publish` adds `revoked`,
`revokedEventId` (the id of the `status = revoked` re-publish) and `revokedAt`
to the matching entry in place — nothing is
ever deleted from the ledger file itself, so it stays a complete history of
what this key has said, including what it later took back.

## Files

- `builders.mjs` — pure event builders for the three attestation types, the
  `status = revoked` re-publish that withdraws one, the NIP-09 deletion that
  tidies up after it, `endOfDaySeconds` (a `YYYY-MM-DD` as the NIP-40
  `expiration` it means in Europe/London) and `resolvePubkey` (hex or npub in,
  lower-case hex out). No network, no filesystem.
- `args.mjs` — the command-line parser. Pure.
- `ledger.mjs` — reads, appends to and searches `issued.json`. Filesystem
  only, no network, no signing.
- `nostr.mjs` — the verifier key bootstrap (own code, since its ceremony
  points at `Ownership.kt` rather than `SkativeCalendar.kt`) plus
  `sign`/`publishToRelay`/`publishAll` and friends, **re-exported from
  `../events/nostr.mjs`** rather than copied: that module is already a
  small library of pure exports with no calendar-specific assumption baked
  in, so importing it keeps one implementation of "sign, then send paced,
  with backoff, and report per-relay what happened" rather than a third
  copy. See the comment at the top of `nostr.mjs` for the full reasoning,
  including why `loadOrCreateCalendarKey` specifically was *not* reused.
- `verify.mjs` — the CLI entrypoint tying the above together.
- `*.test.mjs` — `node --test` unit tests for every builder (tags exact),
  the argument parser, the ledger, and the key bootstrap.

## Testing without network or a real key

```bash
node --test
```

Every test uses a temp directory for any key or ledger file it touches —
none of them read or write `~/.skative-verifier/`. `--dry-run` on the real
CLI is likewise safe to run any time: it signs with whatever key is at
`~/.skative-verifier/verifier-key.hex` (bootstrapping one if absent) and
prints the event, but never opens a socket and never touches the ledger.
