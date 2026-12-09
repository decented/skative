// `publishToRelay`/`publishAll`/etc. are re-exported from
// `tools/events/nostr.mjs` untouched and already covered there
// (`tools/events/nostr.test.mjs`) — this file only tests what's actually new
// here: the verifier key bootstrap, and that `sign` still does what it says
// once threaded through this module's re-export.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { verifyEvent } from 'nostr-tools/pure';
import { nip19 } from 'nostr-tools';

import { VERIFIER_PUBKEY_HEX, loadOrCreateVerifierKey, loadVerifierKey, sign } from './nostr.mjs';

function withTempKeyFile(fn) {
  const dir = mkdtempSync(join(tmpdir(), 'skative-verify-key-'));
  const path = join(dir, 'nested', 'verifier-key.hex');
  try {
    return fn(path);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('loadOrCreateVerifierKey generates a key on first run', () => {
  withTempKeyFile((path) => {
    const logs = [];
    const { sk, pubkey, created } = loadOrCreateVerifierKey(path, (line) => logs.push(line));
    assert.equal(created, true);
    assert.equal(sk.length, 32);
    assert.match(pubkey, /^[0-9a-f]{64}$/);
    assert.ok(existsSync(path));
    // The secret itself must never appear in the log output.
    const hex = readFileSync(path, 'utf8').trim();
    assert.equal(logs.some((l) => l.includes(hex)), false);
    assert.ok(logs.some((l) => l.includes(pubkey)));
    assert.ok(logs.some((l) => l.includes('SkativeVerifiers.pinned')));
  });
});

test('loadOrCreateVerifierKey writes 0600 file / 0700 directory permissions', () => {
  withTempKeyFile((path) => {
    loadOrCreateVerifierKey(path, () => {});
    const fileMode = statSync(path).mode & 0o777;
    const dirMode = statSync(join(path, '..')).mode & 0o777;
    assert.equal(fileMode, 0o600);
    assert.equal(dirMode, 0o700);
  });
});

test('loadOrCreateVerifierKey reuses the same key on a second call', () => {
  withTempKeyFile((path) => {
    const first = loadOrCreateVerifierKey(path, () => {});
    const second = loadOrCreateVerifierKey(path, () => {});
    assert.equal(second.created, false);
    assert.equal(second.pubkey, first.pubkey);
    assert.deepEqual(Array.from(second.sk), Array.from(first.sk));
  });
});

test('loadOrCreateVerifierKey rejects a key file that is not 64-hex', () => {
  withTempKeyFile((path) => {
    loadOrCreateVerifierKey(path, () => {}); // creates the directory
    writeFileSync(path, 'not-a-valid-hex-secret\n');
    assert.throws(() => loadOrCreateVerifierKey(path, () => {}), /not a 64-hex secret/);
  });
});

test('loadOrCreateVerifierKey pubkey round-trips through npub', () => {
  withTempKeyFile((path) => {
    const { pubkey } = loadOrCreateVerifierKey(path, () => {});
    const npub = nip19.npubEncode(pubkey);
    assert.equal(nip19.decode(npub).data, pubkey);
  });
});

test('sign produces a verifiable event', () => {
  withTempKeyFile((path) => {
    const { sk } = loadOrCreateVerifierKey(path, () => {});
    const event = sign({ kind: 31000, created_at: 1, tags: [['d', 'x']], content: '' }, sk);
    assert.equal(verifyEvent(event), true);
  });
});

// M1: an issuing command must not make a key and sign with it in one run.
test('loadVerifierKey never creates a key, and refuses any key but the pinned one', () => {
  withTempKeyFile((path) => {
    assert.equal(VERIFIER_PUBKEY_HEX, '5ff1dbf2ab9e5b67e735189abe1fd059edfb99aff20695687de0619d1dfafadb');
    assert.throws(() => loadVerifierKey(path), /no verifier key/);
    assert.equal(existsSync(path), false, 'nothing was created');

    const { pubkey } = loadOrCreateVerifierKey(path, () => {});
    assert.throws(() => loadVerifierKey(path), /not the pinned verifier key/);
    assert.equal(loadVerifierKey(path, pubkey).pubkey, pubkey);
  });
});
