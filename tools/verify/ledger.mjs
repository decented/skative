// `~/.skative-verifier/issued.json`: a flat append log of every attestation
// this key has issued, what was checked and when (decisions v0.2 §21e:
// "nothing is issued without a `--checked` note").
//
// Pure file I/O plus a few small pure helpers — no signing, no network, so
// `node --test` covers the shape of the ledger without touching a real key.

import { chmodSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import { homedir } from 'node:os';
import { basename, join } from 'node:path';

export const DEFAULT_LEDGER_FILE = join(homedir(), '.skative-verifier', 'issued.json');

/** Reads the ledger, or `[]` if it does not exist yet. Never throws on a missing file. */
export function loadLedger(path = DEFAULT_LEDGER_FILE) {
  if (!existsSync(path)) return [];
  const text = readFileSync(path, 'utf8').trim();
  if (!text) return [];
  const parsed = JSON.parse(text);
  if (!Array.isArray(parsed)) throw new Error(`${path} is not a JSON array`);
  return parsed;
}

/**
 * This file is the only record of who this machine has vouched for --
 * people's names, whether their DBS check was seen, what qualification they
 * hold -- so two things about how it hits disk matter more than they would
 * for ordinary output:
 *
 *  - written to a temp file in the same directory and `rename`d into place,
 *    so a crash or a second `verify` process running at the same moment
 *    never leaves the ledger half-written or racing another writer's half-
 *    written copy. `rename` within one directory is atomic on Linux: readers
 *    see either the old ledger or the new one, never a partial one;
 *  - kept at mode 0600 (owner read/write only), because `writeFileSync`'s
 *    `mode` option only applies the first time a path is created and every
 *    write here actually creates a fresh temp path, so the `chmod` after is
 *    the part that also re-asserts 0600 if something upstream (a stray
 *    `umask`, a copy) ever left it looser.
 */
function save(path, entries) {
  const dir = join(path, '..');
  mkdirSync(dir, { recursive: true });
  const tmpPath = join(dir, `.${basename(path)}.${process.pid}.${randomBytes(6).toString('hex')}.tmp`);
  writeFileSync(tmpPath, JSON.stringify(entries, null, 2) + '\n', { mode: 0o600 });
  chmodSync(tmpPath, 0o600);
  renameSync(tmpPath, path);
}

/**
 * Appends one issuance record and returns it. `entry` is written as given
 * plus `issuedAt`/`issuedAtIso` if not already set — every call site passes
 * the event's own `created_at`, so the ledger's timestamp always matches the
 * signed event's rather than "whenever this happened to run".
 */
export function appendEntry(entry, path = DEFAULT_LEDGER_FILE) {
  const entries = loadLedger(path);
  const record = {
    issuedAt: entry.issuedAt,
    issuedAtIso: entry.issuedAtIso ?? new Date(entry.issuedAt * 1000).toISOString(),
    ...entry
  };
  entries.push(record);
  save(path, entries);
  return record;
}

/**
 * The entry an event id or an address names, or null.
 *
 * `revoke` needs the whole entry rather than a flag, because withdrawing an
 * attestation means re-publishing it with `status` = `revoked`, and the tags
 * have to be the ones that went out the first time.
 */
export function findEntry(target, path = DEFAULT_LEDGER_FILE) {
  const entries = loadLedger(path);
  const idx = indexOfTarget(entries, target);
  return idx === -1 ? null : entries[idx];
}

/**
 * An event id names one issuance. An address names whatever is live under it,
 * which after a re-issue is the *newest* entry: revoking by address used to
 * act on the oldest, rebuilding the withdrawal from tags that had since been
 * replaced and marking the wrong record. Ties on `issuedAt` go to the later
 * line, the order they were appended in.
 */
function indexOfTarget(entries, target) {
  const byId = entries.findIndex((e) => e.id === target);
  if (byId !== -1) return byId;
  let best = -1;
  entries.forEach((e, i) => {
    if (e.address !== target) return;
    if (best === -1 || (e.issuedAt ?? 0) >= (entries[best].issuedAt ?? 0)) best = i;
  });
  return best;
}

/**
 * Marks the entry an event id or an address names revoked, in place.
 * Returns the updated entry, or `null` when nothing in the ledger matches --
 * the caller may still have sent the NIP-09 deletion (it could be revoking
 * something issued before the ledger existed, or on another machine), it just
 * cannot mark a local record.
 */
export function markRevoked(target, { revokedEventId, revokedAt }, path = DEFAULT_LEDGER_FILE) {
  const entries = loadLedger(path);
  const idx = indexOfTarget(entries, target);
  if (idx === -1) return null;
  entries[idx] = {
    ...entries[idx],
    revoked: true,
    revokedEventId,
    revokedAt,
    revokedAtIso: new Date(revokedAt * 1000).toISOString()
  };
  save(path, entries);
  return entries[idx];
}

/** One line per entry, newest first, for the `list` command. */
export function formatLedger(entries) {
  if (entries.length === 0) return 'no attestations issued yet';
  const rows = [...entries].sort((a, b) => (b.issuedAt ?? 0) - (a.issuedAt ?? 0));
  return rows
    .map((e) => {
      const bits = [`[${e.issuedAtIso ?? '?'}]`, e.type, subjectLine(e)];
      if (e.revoked) bits.push(`REVOKED ${e.revokedAtIso ?? ''}`.trim());
      bits.push(`— checked: ${e.checked ?? ''}`);
      bits.push(`(${e.id ?? e.address ?? 'no id'})`);
      return bits.filter(Boolean).join('  ');
    })
    .join('\n');
}

function subjectLine(e) {
  if (e.type === 'verifier') return `spot=${e.spot} owner=${e.subject}`;
  if (e.type === 'dev.skative:qualified') return `pubkey=${e.subject} body="${e.body}" level=${e.level}${e.expires ? ` expires=${e.expires}` : ''}`;
  if (e.type === 'dev.skative:dbs') return `pubkey=${e.subject} date=${e.date}`;
  return `subject=${e.subject ?? '?'}`;
}
