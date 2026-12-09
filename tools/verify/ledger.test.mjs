import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readdirSync, rmSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, join } from 'node:path';

import { loadLedger, appendEntry, findEntry, markRevoked, formatLedger } from './ledger.mjs';

function withTempLedger(fn) {
  const dir = mkdtempSync(join(tmpdir(), 'skative-verify-ledger-'));
  const path = join(dir, 'nested', 'issued.json');
  try {
    return fn(path);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('loadLedger returns an empty array when the file does not exist', () => {
  withTempLedger((path) => {
    assert.deepEqual(loadLedger(path), []);
  });
});

test('appendEntry creates the directory and file, and fills in issuedAtIso', () => {
  withTempLedger((path) => {
    const entry = appendEntry({ id: 'e1', type: 'verifier', checked: 'called them', issuedAt: 1_700_000_000 }, path);
    assert.equal(entry.id, 'e1');
    assert.ok(entry.issuedAtIso.startsWith('2023-'));
    const loaded = loadLedger(path);
    assert.equal(loaded.length, 1);
    assert.equal(loaded[0].id, 'e1');
  });
});

// The ledger names people, their DBS checks and their qualifications, so it
// is written at 0600 (owner read/write only) rather than whatever the
// process umask would otherwise leave it at.
test('appendEntry leaves the ledger file at mode 0600', () => {
  withTempLedger((path) => {
    appendEntry({ id: 'e1', type: 'verifier', issuedAt: 1 }, path);
    const mode = statSync(path).mode & 0o777;
    assert.equal(mode, 0o600, `expected mode 0600, got ${mode.toString(8)}`);
  });
});

// Written to a temp file and `rename`d into place, so a crash mid-write
// never leaves the ledger half-written. A second write over an existing
// ledger should leave the directory holding just the one file -- no
// abandoned `.tmp` sibling from either write.
test('appendEntry leaves no temp file behind, including when overwriting an existing ledger', () => {
  withTempLedger((path) => {
    appendEntry({ id: 'e1', type: 'verifier', issuedAt: 1 }, path);
    appendEntry({ id: 'e2', type: 'verifier', issuedAt: 2 }, path);
    const dir = join(path, '..');
    assert.deepEqual(readdirSync(dir), [basename(path)]);
  });
});

test('appendEntry accumulates across calls', () => {
  withTempLedger((path) => {
    appendEntry({ id: 'e1', type: 'verifier', issuedAt: 1 }, path);
    appendEntry({ id: 'e2', type: 'dev.skative:dbs', issuedAt: 2 }, path);
    assert.equal(loadLedger(path).length, 2);
  });
});

test('markRevoked finds an entry by id and marks it', () => {
  withTempLedger((path) => {
    appendEntry({ id: 'e1', address: 'addr1', type: 'verifier', issuedAt: 1 }, path);
    const updated = markRevoked('e1', { revokedEventId: 'rev1', revokedAt: 2 }, path);
    assert.equal(updated.revoked, true);
    assert.equal(updated.revokedEventId, 'rev1');
    const loaded = loadLedger(path);
    assert.equal(loaded[0].revoked, true);
  });
});

test('markRevoked finds an entry by address too', () => {
  withTempLedger((path) => {
    appendEntry({ id: 'e1', address: 'addr1', type: 'verifier', issuedAt: 1 }, path);
    const updated = markRevoked('addr1', { revokedEventId: 'rev1', revokedAt: 2 }, path);
    assert.equal(updated.revoked, true);
  });
});

test('markRevoked returns null when nothing matches, without throwing', () => {
  withTempLedger((path) => {
    appendEntry({ id: 'e1', address: 'addr1', type: 'verifier', issuedAt: 1 }, path);
    assert.equal(markRevoked('nope', { revokedEventId: 'r', revokedAt: 2 }, path), null);
  });
});

test('M23: after a re-issue, an address names the newest entry for find and revoke', () => {
  withTempLedger((path) => {
    appendEntry({ id: 'old', address: 'addr1', type: 'dev.skative:qualified', level: '1', issuedAt: 1 }, path);
    appendEntry({ id: 'new', address: 'addr1', type: 'dev.skative:qualified', level: '2', issuedAt: 5 }, path);
    assert.equal(findEntry('addr1', path).id, 'new');
    assert.equal(findEntry('old', path).level, '1', 'an id still names its own issuance');

    const updated = markRevoked('addr1', { revokedEventId: 'rev', revokedAt: 6 }, path);
    assert.equal(updated.id, 'new');
    const [first, second] = loadLedger(path);
    assert.equal(first.revoked, undefined);
    assert.equal(second.revoked, true);
  });
});

test('formatLedger says so when nothing has been issued', () => {
  assert.match(formatLedger([]), /no attestations issued yet/);
});

test('formatLedger lists newest first and includes the checked note', () => {
  const entries = [
    { id: 'e1', type: 'verifier', spot: 's1', subject: 'a'.repeat(64), checked: 'first', issuedAt: 1, issuedAtIso: '2023-01-01T00:00:00.000Z' },
    { id: 'e2', type: 'dev.skative:dbs', subject: 'b'.repeat(64), date: '2026-01-01', checked: 'second', issuedAt: 2, issuedAtIso: '2023-01-02T00:00:00.000Z' }
  ];
  const out = formatLedger(entries);
  const lines = out.split('\n');
  assert.match(lines[0], /e2/);
  assert.match(lines[0], /second/);
  assert.match(lines[1], /first/);
});

test('formatLedger marks a revoked entry', () => {
  const entries = [
    {
      id: 'e1',
      type: 'verifier',
      spot: 's1',
      subject: 'a'.repeat(64),
      checked: 'x',
      issuedAt: 1,
      issuedAtIso: '2023-01-01T00:00:00.000Z',
      revoked: true,
      revokedAtIso: '2023-02-01T00:00:00.000Z'
    }
  ];
  assert.match(formatLedger(entries), /REVOKED/);
});

// `revoke` rebuilds the attestation it is withdrawing from the ledger, so it
// needs the whole entry -- the subject, the spot, the body and level -- not
// just the knowledge that a row exists.
test('findEntry returns the whole entry by id or by address', () => {
  withTempLedger((path) => {
    appendEntry(
      {
        id: 'e'.repeat(64),
        address: '31000:' + 'a'.repeat(64) + ':verifier:osm:way:9',
        type: 'verifier',
        spot: 'osm:way:9',
        subject: 'b'.repeat(64),
        checked: 'called the venue',
        issuedAt: 1
      },
      path
    );
    assert.equal(findEntry('e'.repeat(64), path)?.spot, 'osm:way:9');
    assert.equal(findEntry('31000:' + 'a'.repeat(64) + ':verifier:osm:way:9', path)?.subject, 'b'.repeat(64));
    assert.equal(findEntry('nothing-like-it', path), null);
  });
});
