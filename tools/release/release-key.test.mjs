// M1: the release key is loaded and checked against the pinned pubkey, and
// only ever created by an explicit step that publishes nothing.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createReleaseKey, loadReleaseKey } from './release-key.mjs';

function withTempDir(fn) {
  const dir = mkdtempSync(join(tmpdir(), 'skative-release-key-'));
  try {
    return fn(dir);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('loadReleaseKey refuses a missing file instead of creating one', () => {
  withTempDir((dir) => {
    const path = join(dir, 'k', 'release-key.hex');
    assert.throws(() => loadReleaseKey(path), /no release key/);
    assert.throws(() => statSync(path), /ENOENT/, 'nothing was created');
  });
});

test('loadReleaseKey refuses a key that is not the pinned one, and accepts the one that is', () => {
  withTempDir((dir) => {
    const path = join(dir, 'k', 'release-key.hex');
    const pubkey = createReleaseKey(path);
    assert.throws(() => loadReleaseKey(path), /not the pinned release key/);
    assert.equal(loadReleaseKey(path, pubkey).pubkey, pubkey);
  });
});

test('createReleaseKey writes 0600 and never overwrites an existing key', () => {
  withTempDir((dir) => {
    const path = join(dir, 'k', 'release-key.hex');
    createReleaseKey(path);
    assert.equal(statSync(path).mode & 0o777, 0o600);
    assert.throws(() => createReleaseKey(path), /already exists/);
    writeFileSync(path, 'nonsense\n');
    assert.throws(() => loadReleaseKey(path), /not a 64-hex secret/);
  });
});
