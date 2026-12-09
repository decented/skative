// Review round 6, P1 #2: `writeJsonAtomic` never leaves a truncated or
// partial file behind — the pattern `tools/verify/ledger.mjs` already had.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { writeJsonAtomic } from './io.mjs';

function withTmpDir(fn) {
  const dir = mkdtempSync(join(tmpdir(), 'skative-io-'));
  try {
    return fn(dir);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('writeJsonAtomic writes the value as JSON and leaves no .tmp file behind', () => {
  withTmpDir((dir) => {
    const path = join(dir, 'published.json');
    writeJsonAtomic(path, { a: 1 });
    assert.deepEqual(JSON.parse(readFileSync(path, 'utf8')), { a: 1 });
    const leftovers = readdirSync(dir).filter((f) => f.endsWith('.tmp'));
    assert.deepEqual(leftovers, []);
    assert.deepEqual(readdirSync(dir), ['published.json']);
  });
});

test('writeJsonAtomic creates the directory if it does not exist yet', () => {
  withTmpDir((dir) => {
    const path = join(dir, 'nested', 'deeper', 'denylist.json');
    writeJsonAtomic(path, { venues: [] });
    assert.ok(existsSync(path));
    assert.deepEqual(JSON.parse(readFileSync(path, 'utf8')), { venues: [] });
  });
});

test('writeJsonAtomic honours indent and a trailing newline the same as the plain writeFileSync it replaces', () => {
  withTmpDir((dir) => {
    const path = join(dir, 'denylist.json');
    writeJsonAtomic(path, { a: 1 }, { indent: 2, trailingNewline: true });
    const text = readFileSync(path, 'utf8');
    assert.equal(text, JSON.stringify({ a: 1 }, null, 2) + '\n');
  });
});

test('a second write replaces the file atomically: the target is always the old content or the new one, never a partial write', () => {
  withTmpDir((dir) => {
    const path = join(dir, 'published.json');
    writeJsonAtomic(path, { revision: 1 });
    assert.deepEqual(JSON.parse(readFileSync(path, 'utf8')), { revision: 1 });

    writeJsonAtomic(path, { revision: 2 });
    const after = JSON.parse(readFileSync(path, 'utf8'));
    assert.ok(after.revision === 1 || after.revision === 2, 'never a torn read');
    assert.deepEqual(after, { revision: 2 });

    const leftovers = readdirSync(dir).filter((f) => f.endsWith('.tmp'));
    assert.deepEqual(leftovers, []);
  });
});

test('a stray .tmp file from a hand-edit is not the write target and is left alone', () => {
  withTmpDir((dir) => {
    const path = join(dir, 'venues.json');
    writeFileSync(join(dir, `.venues.json.stray.tmp`), 'not json at all');
    writeJsonAtomic(path, { hit: {} });
    assert.deepEqual(JSON.parse(readFileSync(path, 'utf8')), { hit: {} });
  });
});
