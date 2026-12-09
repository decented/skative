import { test } from 'node:test';
import assert from 'node:assert/strict';
import { nip19 } from 'nostr-tools';

import {
  buildOwnerAttestation,
  buildQualifiedAttestation,
  buildDbsAttestation,
  buildRevocation,
  buildRevocationReplacement,
  endOfDaySeconds,
  resolvePubkey,
  parseAddress,
  addressOf,
  ATTESTATION_KIND,
  DELETION_KIND,
  CLIENT,
  LABEL_NAMESPACE
} from './builders.mjs';

const OWNER = 'a'.repeat(64);
const COACH = 'b'.repeat(64);
const CREATED_AT = 1_700_000_000;

function tag(event, name) {
  return event.tags.find((t) => t[0] === name);
}
function value(event, name) {
  return tag(event, name)?.[1];
}

// ---- resolvePubkey -------------------------------------------------------

test('resolvePubkey accepts lower-case hex as-is', () => {
  assert.equal(resolvePubkey(OWNER), OWNER);
});

test('resolvePubkey lower-cases hex', () => {
  assert.equal(resolvePubkey(OWNER.toUpperCase()), OWNER);
});

test('resolvePubkey decodes an npub', () => {
  const npub = nip19.npubEncode(OWNER);
  assert.equal(resolvePubkey(npub), OWNER);
});

test('resolvePubkey rejects garbage', () => {
  assert.throws(() => resolvePubkey('not-a-key'), /64-hex pubkey or an npub/);
});

test('resolvePubkey rejects an nsec (not hex, not an npub prefix)', () => {
  const nsec = nip19.nsecEncode(new Uint8Array(32).fill(1));
  assert.throws(() => resolvePubkey(nsec), /64-hex pubkey or an npub1/);
});

test('resolvePubkey rejects something that merely starts with npub1 but does not decode', () => {
  assert.throws(() => resolvePubkey('npub1notreallyanpub'), /not a valid npub/);
});

// ---- owner (§12 "verifier" attestation) ----------------------------------

test('buildOwnerAttestation matches VerifierAttestation.toTags() in Ownership.kt tag-for-tag', () => {
  const event = buildOwnerAttestation({ spotId: 'osm:way:9', ownerPubkey: OWNER, checked: 'called the venue', createdAt: CREATED_AT });
  assert.equal(event.kind, ATTESTATION_KIND);
  assert.equal(event.created_at, CREATED_AT);
  assert.equal(value(event, 'd'), 'verifier:osm:way:9');
  assert.equal(value(event, 'type'), 'verifier');
  assert.equal(value(event, 'p'), OWNER);
  assert.equal(value(event, 'spot'), 'osm:way:9');
  assert.equal(value(event, 'L'), LABEL_NAMESPACE);
  const l = tag(event, 'l');
  assert.deepEqual(l, ['l', 'verifier', LABEL_NAMESPACE]);
  assert.equal(value(event, 'client'), CLIENT);
  assert.equal(event.content, 'called the venue');
});

test('buildOwnerAttestation accepts an npub owner pubkey and normalises it', () => {
  const event = buildOwnerAttestation({
    spotId: 'x',
    ownerPubkey: nip19.npubEncode(OWNER),
    checked: 'checked',
    createdAt: CREATED_AT
  });
  assert.equal(value(event, 'p'), OWNER);
});

test('buildOwnerAttestation requires --checked', () => {
  assert.throws(() => buildOwnerAttestation({ spotId: 'x', ownerPubkey: OWNER, checked: '', createdAt: CREATED_AT }), /--checked/);
});

test('buildOwnerAttestation requires a spot id', () => {
  assert.throws(() => buildOwnerAttestation({ spotId: '  ', ownerPubkey: OWNER, checked: 'x', createdAt: CREATED_AT }), /spot id/);
});

// ---- qualified (§21d) -----------------------------------------------------

test('buildQualifiedAttestation carries body, level and expires', () => {
  const event = buildQualifiedAttestation({
    pubkey: COACH,
    body: "Skateboard GB",
    level: 'Level 2',
    expires: '2028-06-30',
    checked: 'saw the certificate',
    createdAt: CREATED_AT
  });
  assert.equal(value(event, 'd'), `dev.skative:qualified:${COACH}`);
  assert.equal(value(event, 'type'), 'dev.skative:qualified');
  assert.equal(value(event, 'p'), COACH);
  assert.equal(value(event, 'body'), 'Skateboard GB');
  assert.equal(value(event, 'level'), 'Level 2');
  assert.equal(value(event, 'expires'), '2028-06-30');
  assert.equal(value(event, 'L'), LABEL_NAMESPACE);
  assert.deepEqual(tag(event, 'l'), ['l', 'dev.skative:qualified', LABEL_NAMESPACE]);
  assert.equal(value(event, 'client'), CLIENT);
  assert.equal(event.content, 'saw the certificate');
});

test('buildQualifiedAttestation omits both expiry tags when absent', () => {
  const event = buildQualifiedAttestation({ pubkey: COACH, body: 'X', level: 'Y', checked: 'z', createdAt: CREATED_AT });
  assert.equal(tag(event, 'expires'), undefined);
  assert.equal(tag(event, 'expiration'), undefined);
});

// The one the app actually reads: `NipVa.parse` looks for `expiration` in
// unix seconds (NIP-40) and knows nothing about a `YYYY-MM-DD` `expires`, so
// an award published with only the human spelling would never lapse.
test('buildQualifiedAttestation carries a NIP-40 expiration in unix seconds', () => {
  const event = buildQualifiedAttestation({
    pubkey: COACH,
    body: 'Skateboard GB',
    level: 'Level 2',
    expires: '2028-06-30',
    checked: 'saw it',
    createdAt: CREATED_AT
  });
  const expiration = Number(value(event, 'expiration'));
  assert.ok(Number.isInteger(expiration) && expiration > 0);
  // The first instant the award is no longer valid: midnight London on the
  // first of July, which in British Summer Time is 23:00 UTC on the 30th.
  assert.equal(new Date(expiration * 1000).toISOString(), '2028-06-30T23:00:00.000Z');
});

test('endOfDaySeconds respects British Summer Time either side of the change', () => {
  // GMT in January, BST in July: the same wall-clock midnight, an hour apart.
  assert.equal(new Date(endOfDaySeconds('2027-01-15') * 1000).toISOString(), '2027-01-16T00:00:00.000Z');
  assert.equal(new Date(endOfDaySeconds('2027-07-15') * 1000).toISOString(), '2027-07-15T23:00:00.000Z');
});

test('buildQualifiedAttestation rejects a malformed expires date', () => {
  assert.throws(
    () => buildQualifiedAttestation({ pubkey: COACH, body: 'X', level: 'Y', expires: '30/06/2028', checked: 'z', createdAt: CREATED_AT }),
    /--expires/
  );
});

test('buildQualifiedAttestation requires body, level and checked', () => {
  assert.throws(() => buildQualifiedAttestation({ pubkey: COACH, level: 'Y', checked: 'z', createdAt: CREATED_AT }), /--body/);
  assert.throws(() => buildQualifiedAttestation({ pubkey: COACH, body: 'X', checked: 'z', createdAt: CREATED_AT }), /--level/);
  assert.throws(() => buildQualifiedAttestation({ pubkey: COACH, body: 'X', level: 'Y', createdAt: CREATED_AT }), /--checked/);
});

// ---- dbs (§21d) -------------------------------------------------------------

test('buildDbsAttestation carries only date, never self-declared body/level', () => {
  const event = buildDbsAttestation({ pubkey: COACH, date: '2026-01-15', checked: 'saw the certificate and date', createdAt: CREATED_AT });
  assert.equal(value(event, 'd'), `dev.skative:dbs:${COACH}`);
  assert.equal(value(event, 'type'), 'dev.skative:dbs');
  assert.equal(value(event, 'p'), COACH);
  assert.equal(value(event, 'date'), '2026-01-15');
  assert.equal(value(event, 'L'), LABEL_NAMESPACE);
  assert.deepEqual(tag(event, 'l'), ['l', 'dev.skative:dbs', LABEL_NAMESPACE]);
  assert.equal(value(event, 'client'), CLIENT);
  assert.equal(event.tags.some((t) => t[0] === 'body' || t[0] === 'level'), false);
});

test('buildDbsAttestation rejects a malformed date', () => {
  assert.throws(() => buildDbsAttestation({ pubkey: COACH, date: '15-01-2026', checked: 'x', createdAt: CREATED_AT }), /--date/);
});

// requireDate's regex alone would let these through — it range-checks month
// and day independently and has no idea April has 30 days or that 2027 is
// not a leap year. This date goes onto a signed attestation as the DBS check
// date, so a day that does not exist must not reach it.
test('buildDbsAttestation accepts a real date', () => {
  const event = buildDbsAttestation({ pubkey: COACH, date: '2026-03-17', checked: 'x', createdAt: CREATED_AT });
  assert.equal(value(event, 'date'), '2026-03-17');
});

test('buildDbsAttestation rejects 30 February', () => {
  assert.throws(() => buildDbsAttestation({ pubkey: COACH, date: '2028-02-30', checked: 'x', createdAt: CREATED_AT }), /--date/);
});

test('buildDbsAttestation rejects 31 April', () => {
  assert.throws(() => buildDbsAttestation({ pubkey: COACH, date: '2027-04-31', checked: 'x', createdAt: CREATED_AT }), /--date/);
});

test('buildDbsAttestation rejects month 13', () => {
  assert.throws(() => buildDbsAttestation({ pubkey: COACH, date: '2026-13-01', checked: 'x', createdAt: CREATED_AT }), /--date/);
});

test('buildDbsAttestation accepts 29 February in a leap year', () => {
  const event = buildDbsAttestation({ pubkey: COACH, date: '2028-02-29', checked: 'x', createdAt: CREATED_AT });
  assert.equal(value(event, 'date'), '2028-02-29');
});

test('buildDbsAttestation rejects 29 February in a non-leap year', () => {
  assert.throws(() => buildDbsAttestation({ pubkey: COACH, date: '2027-02-29', checked: 'x', createdAt: CREATED_AT }), /--date/);
});

// ---- revoke -----------------------------------------------------------------

test('buildRevocation with an event id builds an e-tag deletion', () => {
  const id = 'c'.repeat(64);
  const event = buildRevocation({ target: id, reason: 'mistaken', createdAt: CREATED_AT });
  assert.equal(event.kind, DELETION_KIND);
  assert.deepEqual(tag(event, 'e'), ['e', id]);
  assert.equal(event.content, 'mistaken');
});

test('buildRevocation with an address builds an a-tag deletion plus a k tag', () => {
  const address = addressOf(31000, OWNER, 'verifier:osm:way:9');
  const event = buildRevocation({ target: address, createdAt: CREATED_AT });
  assert.deepEqual(tag(event, 'a'), ['a', address]);
  assert.deepEqual(tag(event, 'k'), ['k', '31000']);
});

test('buildRevocation rejects something that is neither', () => {
  assert.throws(() => buildRevocation({ target: 'not-an-id-or-address', createdAt: CREATED_AT }), /64-hex event id or a kind:pubkey:d address/);
});

// A withdrawal is a re-publish, not a deletion. Nothing in Skative reads a
// kind 5 for an attestation: `NipVa.parse` looks for `['status','revoked']`
// and `SpotsRepository.ingestOwnership` reads `p` and `spot` off the revoked
// record to know whose ownership row to take away. A deletion carries
// neither, so on its own it would leave a verified owner verified forever.
test('buildRevocationReplacement re-publishes a verifier attestation with status revoked', () => {
  const entry = { type: 'verifier', spot: 'osm:way:9', subject: OWNER, checked: 'called the venue' };
  const event = buildRevocationReplacement({ entry, reason: 'sold the shop', createdAt: CREATED_AT });
  assert.equal(event.kind, ATTESTATION_KIND);
  assert.equal(value(event, 'd'), 'verifier:osm:way:9');
  assert.equal(value(event, 'type'), 'verifier');
  assert.equal(value(event, 'p'), OWNER);
  assert.equal(value(event, 'spot'), 'osm:way:9');
  assert.equal(value(event, 'status'), 'revoked');
  assert.equal(value(event, 'reason'), 'sold the shop');
  // `client` stays last, as every Skative attestation writes it.
  assert.equal(event.tags[event.tags.length - 1][0], 'client');
});

test('buildRevocationReplacement keeps a qualified attestation whole', () => {
  const entry = {
    type: 'dev.skative:qualified',
    subject: COACH,
    body: 'Skateboard GB',
    level: 'Level 2',
    expires: '2028-06-30',
    checked: 'saw the certificate'
  };
  const event = buildRevocationReplacement({ entry, createdAt: CREATED_AT });
  assert.equal(value(event, 'd'), `dev.skative:qualified:${COACH}`);
  assert.equal(value(event, 'body'), 'Skateboard GB');
  assert.equal(value(event, 'status'), 'revoked');
  assert.equal(tag(event, 'reason'), undefined, 'no reason given, so no empty reason tag');
});

test('buildRevocationReplacement withdraws a DBS by date, keeping the same slot', () => {
  const entry = { type: 'dev.skative:dbs', subject: COACH, date: '2026-01-15', checked: 'saw it' };
  const event = buildRevocationReplacement({ entry, createdAt: CREATED_AT });
  assert.equal(value(event, 'd'), `dev.skative:dbs:${COACH}`);
  assert.equal(value(event, 'date'), '2026-01-15');
  assert.equal(value(event, 'status'), 'revoked');
});

test('buildRevocationReplacement refuses what it cannot rebuild', () => {
  assert.throws(() => buildRevocationReplacement({ entry: null, createdAt: CREATED_AT }), /ledger/);
  assert.throws(
    () => buildRevocationReplacement({ entry: { type: 'something-else', subject: COACH }, createdAt: CREATED_AT }),
    /does not know how to revoke/
  );
});

test('an unrevoked attestation carries no status tag at all', () => {
  const event = buildOwnerAttestation({ spotId: 'osm:way:9', ownerPubkey: OWNER, checked: 'x', createdAt: CREATED_AT });
  assert.equal(tag(event, 'status'), undefined);
  assert.equal(tag(event, 'reason'), undefined);
});

test('parseAddress round-trips addressOf', () => {
  const address = addressOf(31000, OWNER, 'dev.skative:dbs:' + COACH);
  const parsed = parseAddress(address);
  assert.equal(parsed.kind, 31000);
  assert.equal(parsed.pubkey, OWNER);
  assert.equal(parsed.d, 'dev.skative:dbs:' + COACH);
});
