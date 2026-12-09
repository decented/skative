// Pure builders for the three kind-31000 (NIP-VA) attestations the verifier
// key issues, and the NIP-09 deletion that revokes one.
//
// No network, no filesystem, no signing here — everything below returns an
// *unsigned* event shape (`{ kind, created_at, tags, content }`), the same
// contract `tools/events/nostr.mjs`'s `sign()` expects. That split is what
// `node --test` exercises without a key or a socket.
//
// Tag shapes are lifted straight from the Kotlin the app already parses:
//
//  - `owner` mirrors `VerifierAttestation` in
//    `protocol/src/main/kotlin/dev/forgesworn/skative/protocol/Ownership.kt`
//    tag-for-tag (`d`, `type`, `p`, `spot`, `L`, `l`, `client`) — decisions
//    v0.2 §12's "verifier" fallback.
//  - `qualified` and `dbs` follow the same NIP-VA convention every other
//    Skative attestation uses — `SponsorAttestation.kt` and `SupporterAttestation.kt` are the
//    closest kin: a namespaced `type`, an addressable `d` = `<type>:<subject>`
//    so an issuer has one live word per subject, a `p` tag naming who it is
//    about, `L`/`l` NIP-32 labels under the `nip-va` namespace, and a
//    `client` tag. `CoachAttestations` in `protocol/` reads these tags back
//    exactly.
//
// Two things about expiry and revocation are load-bearing, because the app
// only understands one spelling of each:
//
//  - an award that lapses carries **`expiration`, in unix seconds** (NIP-40),
//    which is the only expiry `NipVa.parse` reads. The human `expires` tag is
//    published alongside it so a person reading the raw event sees the date,
//    but nothing acts on it;
//  - a revocation is a **re-publish of the same `d` with `status` =
//    `revoked`**, which is how NIP-VA withdraws a statement and the only form
//    `NipVa.parse`, `SpotsRepository.ingestOwnership` and
//    `CoachAttestations` act on. A kind 5 deletion asks relays to forget the
//    event; it does not tell a device that already wrote the owner into
//    `spot_owners` to stop trusting them, and that table is what decides who
//    may cancel a venue's events. [buildRevocation] is still sent as an
//    extra, because asking the relays to drop it is worth doing — it is just
//    not the part that works.

import { nip19 } from 'nostr-tools';

/** The NIP-VA label namespace — `NipVa.LABEL_NAMESPACE` in Kotlin. */
export const LABEL_NAMESPACE = 'nip-va';

/** `SkativeKinds.ATTESTATION` / `NipVa.KIND`. */
export const ATTESTATION_KIND = 31000;

/** `SkativeKinds.DELETION` — NIP-09. */
export const DELETION_KIND = 5;

/** `SkativeClaim.CLIENT`. */
export const CLIENT = 'skative';

const HEX64 = /^[0-9a-f]{64}$/i;

/**
 * Accepts a hex pubkey or an `npub1…` and returns lower-case 64-hex.
 * Throws with a message meant to be read on a terminal, not caught.
 */
export function resolvePubkey(value) {
  const trimmed = String(value ?? '').trim();
  if (HEX64.test(trimmed)) return trimmed.toLowerCase();
  if (trimmed.startsWith('npub1')) {
    let decoded;
    try {
      decoded = nip19.decode(trimmed);
    } catch (err) {
      throw new Error(`not a valid npub: ${trimmed} (${err.message})`);
    }
    if (decoded.type !== 'npub') throw new Error(`not an npub: ${trimmed}`);
    return decoded.data;
  }
  throw new Error(`expected a 64-hex pubkey or an npub1… address, got: ${value}`);
}

function requireNonBlank(value, label) {
  const s = String(value ?? '').trim();
  if (!s) throw new Error(`${label} is required and must not be blank`);
  return s;
}

const DATE = /^\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])$/;

/**
 * This date ends up on a signed attestation as a DBS check date or an award's
 * `expires`, so a value that merely *looks* like YYYY-MM-DD is not enough —
 * the regex above accepts `2028-02-30` and `2027-04-31` because it only
 * range-checks the month and day fields independently, and `Date.parse`
 * quietly rolls an impossible date into the next real one rather than
 * refusing it. Round-tripping through `Date.UTC` and reading the fields back
 * catches that: an impossible day comes back as a different month or day
 * than went in. Done in UTC, not local time, so a verifier running this tool
 * west of Greenwich does not have the day itself shifted before it is even
 * checked.
 */
function requireDate(value, label) {
  const s = requireNonBlank(value, label);
  if (!DATE.test(s)) throw new Error(`${label} must be YYYY-MM-DD, got: ${value}`);
  const [y, m, d] = s.split('-').map(Number);
  const roundTripped = new Date(Date.UTC(y, m - 1, d));
  if (roundTripped.getUTCFullYear() !== y || roundTripped.getUTCMonth() !== m - 1 || roundTripped.getUTCDate() !== d) {
    throw new Error(`${label} is not a real date, got: ${value}`);
  }
  return s;
}

/**
 * §12's "verifier" fallback attestation — `type` = `verifier`, `p` = the
 * owner, `spot` = the spot id. Tag order matches
 * `VerifierAttestation.toTags()` in Ownership.kt exactly.
 */
export function buildOwnerAttestation({ spotId, ownerPubkey, checked, revoked = false, reason = '', createdAt }) {
  const spot = requireNonBlank(spotId, 'spot id');
  const owner = resolvePubkey(ownerPubkey);
  const content = requireNonBlank(checked, '--checked');
  const tags = [
    ['d', `verifier:${spot}`],
    ['type', 'verifier'],
    ['p', owner],
    ['spot', spot],
    ['L', LABEL_NAMESPACE],
    ['l', 'verifier', LABEL_NAMESPACE]
  ];
  pushRevocation(tags, revoked, reason);
  tags.push(['client', CLIENT]);
  return { kind: ATTESTATION_KIND, created_at: requireCreatedAt(createdAt), tags, content };
}

/**
 * The last second of [date] in [timeZone], as unix seconds.
 *
 * An award "expires 2028-06-30" is valid *through* that day, so the instant
 * that ends it is the following midnight where the certificate was issued --
 * Europe/London, since these are UK awarding bodies. Computed through `Intl`
 * rather than assumed to be UTC, because half the year it is not.
 */
export function endOfDaySeconds(date, timeZone = 'Europe/London') {
  const [y, m, d] = date.split('-').map(Number);
  // Midnight at the *start of the next day*: the first instant the award is
  // no longer valid, which is exactly what NIP-40's `expiration` means.
  let guess = Date.UTC(y, m - 1, d + 1);
  // Two passes, because the offset has to be read at an instant and the
  // instant depends on the offset. The second pass settles every case except
  // a date whose midnight falls inside the one hour a DST change removes,
  // which the UK does not have (its change is at 01:00).
  for (let i = 0; i < 2; i++) guess = Date.UTC(y, m - 1, d + 1) - zoneOffsetMs(guess, timeZone);
  return Math.floor(guess / 1000);
}

/** How far ahead of UTC [timeZone] is at [utcMs], in milliseconds. */
function zoneOffsetMs(utcMs, timeZone) {
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone,
    hour12: false,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit'
  })
    .formatToParts(new Date(utcMs))
    .filter((p) => p.type !== 'literal');
  const at = Object.fromEntries(parts.map((p) => [p.type, Number(p.value)]));
  const asIfUtc = Date.UTC(at.year, at.month - 1, at.day, at.hour % 24, at.minute, at.second);
  return asIfUtc - utcMs;
}

/**
 * §21d's "Qualified" attestation — `type` = `dev.skative:qualified`, issued
 * only by the pinned verifier key after the owner has seen the certificate.
 * `body` = the awarding body, `level`, optional `expires` (YYYY-MM-DD).
 */
export function buildQualifiedAttestation({ pubkey, body, level, expires, checked, revoked = false, reason = '', createdAt }) {
  const subject = resolvePubkey(pubkey);
  const awardingBody = requireNonBlank(body, '--body');
  const lvl = requireNonBlank(level, '--level');
  const content = requireNonBlank(checked, '--checked');
  const tags = [
    ['d', `dev.skative:qualified:${subject}`],
    ['type', 'dev.skative:qualified'],
    ['p', subject],
    ['body', awardingBody],
    ['level', lvl]
  ];
  if (expires !== undefined && expires !== null && expires !== '') {
    const date = requireDate(expires, '--expires');
    // Both, and in this order. `expiration` is the one that works — NIP-40
    // unix seconds, the only expiry `NipVa.parse` reads, so a lapsed award
    // reads as lapsed in the app. `expires` is the same date in words, for a
    // person reading the raw event; nothing acts on it.
    tags.push(['expiration', String(endOfDaySeconds(date))]);
    tags.push(['expires', date]);
  }
  tags.push(['L', LABEL_NAMESPACE], ['l', 'dev.skative:qualified', LABEL_NAMESPACE]);
  pushRevocation(tags, revoked, reason);
  tags.push(['client', CLIENT]);
  return { kind: ATTESTATION_KIND, created_at: requireCreatedAt(createdAt), tags, content };
}

/**
 * §21d's DBS attestation — `type` = `dev.skative:dbs`, `date` only, "never
 * self-declared": a listing shows a DBS only from the verifier, or nothing.
 */
export function buildDbsAttestation({ pubkey, date, checked, revoked = false, reason = '', createdAt }) {
  const subject = resolvePubkey(pubkey);
  const checkedOn = requireDate(date, '--date');
  const content = requireNonBlank(checked, '--checked');
  const tags = [
    ['d', `dev.skative:dbs:${subject}`],
    ['type', 'dev.skative:dbs'],
    ['p', subject],
    ['date', checkedOn],
    ['L', LABEL_NAMESPACE],
    ['l', 'dev.skative:dbs', LABEL_NAMESPACE]
  ];
  pushRevocation(tags, revoked, reason);
  tags.push(['client', CLIENT]);
  return { kind: ATTESTATION_KIND, created_at: requireCreatedAt(createdAt), tags, content };
}

/**
 * `status` = `revoked`, and the reason, in the two slots NIP-VA puts them —
 * before `client`, exactly as `SponsorAttestation.toTags()` in Kotlin writes
 * them, so the same event round-trips through the same parser.
 *
 * A revocation is the **same `d` re-published**, not a separate record: kind
 * 31000 is addressable, so this replaces the statement it withdraws and no
 * client can end up holding both.
 */
function pushRevocation(tags, revoked, reason) {
  if (!revoked) return;
  tags.push(['status', 'revoked']);
  const why = String(reason ?? '').trim();
  if (why) tags.push(['reason', why]);
}

/**
 * The withdrawal of a previously issued attestation, rebuilt from what the
 * ledger recorded about it: the same `d`, the same subject, plus `status` =
 * `revoked`.
 *
 * Driven off the ledger entry rather than off the target string, because the
 * app needs the *contents* back — `SpotsRepository` reads `p` and `spot` off
 * a revoked `verifier` attestation to know whose ownership row to delete, and
 * a bare `d` would not tell it.
 */
export function buildRevocationReplacement({ entry, reason = '', createdAt }) {
  if (!entry) throw new Error('nothing in the local ledger matches that id or address');
  const common = { checked: entry.checked || 'withdrawn', revoked: true, reason, createdAt };
  switch (entry.type) {
    case 'verifier':
      return buildOwnerAttestation({ spotId: entry.spot, ownerPubkey: entry.subject, ...common });
    case 'dev.skative:qualified':
      return buildQualifiedAttestation({
        pubkey: entry.subject,
        body: entry.body,
        level: entry.level,
        expires: entry.expires,
        ...common
      });
    case 'dev.skative:dbs':
      return buildDbsAttestation({ pubkey: entry.subject, date: entry.date, ...common });
    default:
      throw new Error(`this tool does not know how to revoke a ${entry.type ?? 'record with no type'}`);
  }
}

function requireCreatedAt(createdAt) {
  const at = createdAt ?? Math.floor(Date.now() / 1000);
  if (!Number.isInteger(at) || at <= 0) throw new Error('createdAt must be a positive integer (unix seconds)');
  return at;
}

/** `kind:pubkey:d` — the addressable coordinate, matching `SkativeSpot.parseAddress`'s shape. */
export function addressOf(kind, pubkey, d) {
  return `${kind}:${pubkey}:${d}`;
}

/**
 * The **extra**, not the mechanism: a NIP-09 deletion for one of this tool's
 * own attestations, asking relays to drop it.
 *
 * On its own this withdraws nothing, because no Skative client reads kind 5
 * for an attestation — see the note at the top of this file.
 * [buildRevocationReplacement] is what actually takes a statement back, and
 * `revoke` sends this alongside it.
 *
 * Identified either by its **event id** (64-hex, an `e` tag) or its
 * **addressable coordinate** (`kind:pubkey:d`, an `a` tag) — the `revoke`
 * command accepts either, since `list` prints both.
 *
 * A `k` tag names the kind being withdrawn, as NIP-09 asks; for an `e`-tag
 * revoke the kind is optional (the tool may not always have it to hand) and
 * is omitted when absent rather than guessed.
 */
export function buildRevocation({ target, kind, reason = '', createdAt }) {
  const value = requireNonBlank(target, 'event id or address');
  const at = requireCreatedAt(createdAt);
  const tags = [];
  if (HEX64.test(value)) {
    tags.push(['e', value.toLowerCase()]);
    if (kind !== undefined && kind !== null) tags.push(['k', String(kind)]);
  } else {
    const parts = value.split(':');
    if (parts.length < 3 || !/^\d+$/.test(parts[0])) {
      throw new Error(`not a 64-hex event id or a kind:pubkey:d address: ${value}`);
    }
    tags.push(['a', value]);
    tags.push(['k', String(kind ?? parts[0])]);
  }
  return { kind: DELETION_KIND, created_at: at, tags, content: reason };
}

/** Parses `kind:pubkey:d` back into its parts, or throws. */
export function parseAddress(address) {
  const parts = String(address ?? '').split(':');
  if (parts.length < 3 || !/^\d+$/.test(parts[0]) || !HEX64.test(parts[1])) {
    throw new Error(`not a valid address (kind:pubkey:d): ${address}`);
  }
  return { kind: Number(parts[0]), pubkey: parts[1].toLowerCase(), d: parts.slice(2).join(':') };
}
