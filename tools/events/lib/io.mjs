// One atomic write, used everywhere this tool touches `state/`, `venues.json`
// or `denylist.json` — decisions v0.2 review round 6, P1: `tools/verify/
// ledger.mjs` already had the temp-file-plus-`renameSync` pattern (added in
// round 5 for the same reason); this is that pattern, factored out so
// `crawl.mjs`, `normalise.mjs`, `fetch.mjs` and `publish.mjs` can all use it
// instead of a plain `writeFileSync` each.
//
// `rename` within one directory is atomic on Linux, so a reader — including
// this tool's own next run, or `readJson`'s catch-and-fall-back-to-`{}` — sees
// either the old file or the new one in full, never a truncated or
// half-written one from a crash or a second process mid-write.

import { mkdirSync, renameSync, writeFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import { basename, dirname, join } from 'node:path';

/**
 * Write `value` as JSON to `path`, atomically.
 *
 * `indent` and `trailingNewline` match whatever each call site already wrote
 * with plain `writeFileSync`, so this change is byte-for-byte the same output
 * — only how it lands on disk changes.
 */
export function writeJsonAtomic(path, value, { indent = 1, trailingNewline = false } = {}) {
  const dir = dirname(path);
  mkdirSync(dir, { recursive: true });
  const tmpPath = join(dir, `.${basename(path)}.${process.pid}.${randomBytes(6).toString('hex')}.tmp`);
  const text = JSON.stringify(value, null, indent) + (trailingNewline ? '\n' : '');
  writeFileSync(tmpPath, text);
  renameSync(tmpPath, path);
}
