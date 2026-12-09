// Key handling and relay publishing for the calendar key.
//
// Ported, near-verbatim, from `tools/release/publish-release.mjs` — the key
// bootstrap (0700 directory, 0600 file, npub printed, secret never printed)
// and `publishToRelay`'s OK-frame handling are that file's, and are reproduced
// rather than imported because they are not exported there and
// `tools/release` is not this task's to change. Where the two differ, the
// difference is deliberate and is commented.
//
// decisions v0.2 §18b: the calendar key is "separate from the release key (§8)
// and the project key (§13a), because it lives on a laptop that runs a crawler
// and must be rotatable without a release".

import { finalizeEvent, generateSecretKey, getPublicKey, verifyEvent } from 'nostr-tools/pure';
import { nip19 } from 'nostr-tools';
import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';

import {
  emptyRelayStats,
  formatRefusals,
  planRetry,
  relayShortName,
  tallyRelayResult
} from './lib/relays.mjs';

/** §18b: `~/.skative-calendar/calendar-key.hex`. */
export const DEFAULT_KEY_FILE = join(homedir(), '.skative-calendar', 'calendar-key.hex');

/** §18c's relays, the same set `tools/release` announces on. */
export const CALENDAR_RELAYS = ['wss://relay.trotters.cc', 'wss://nos.lol', 'wss://relay.damus.io'];

/**
 * The gap between one event and the next, per relay — §18c's etiquette is
 * about being a good guest, and this is that same idea applied to a burst of
 * hundreds of calendar events rather than a hundred page fetches. Observed
 * 2026-09-09: a 312-event run with no pacing at all got itself rate-limited
 * on two of the three relays. `--pace <ms>` overrides it.
 */
export const DEFAULT_PACE_MS = 350;

/** The real wait, threaded through as `sleep` below so a test can pass a
 * stub instead and not sit through 25s of backoff to check the logic. */
export const realSleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** NIP-09 event deletion — §18a's "withdrawn with a kind 5 deletion". */
export const DELETION_KIND = 5;

const HEX64 = /^[0-9a-f]{64}$/;

/**
 * `SkativeCalendar.CALENDAR_PUBKEY_HEX`: the key bootstrapped on the owner's
 * machine on 2026-09-08. Rotating it means changing both, and shipping.
 */
export const CALENDAR_PUBKEY_HEX = '0daaf67de4d094623de651b7abbb795144cb41857978014269a7065a6ee8a35c';

/**
 * Load the calendar key, refused unless its pubkey is `expected` (the pinned
 * one). A missing file stops the run: it used to be generated here and used
 * in the same run, so a wrong HOME or key path published the calendar under
 * a key no device recognises. Creating one is `createCalendarKey`, a step of
 * its own (`publish.mjs --create-key`).
 *
 * The secret is never printed, never logged and never written anywhere but
 * this file.
 */
export function loadCalendarKey(keyFile = DEFAULT_KEY_FILE, expected = CALENDAR_PUBKEY_HEX) {
  if (!existsSync(keyFile)) {
    throw new Error(
      `no calendar key at ${keyFile}. Restore it from backup (the pinned calendar pubkey is ${expected}); ` +
        'only to rotate the key, run `node publish.mjs --create-key` and update the pin.'
    );
  }
  const hex = readFileSync(keyFile, 'utf8').trim();
  if (!HEX64.test(hex)) throw new Error(`${keyFile} is not a 64-hex secret`);
  const sk = Uint8Array.from(Buffer.from(hex, 'hex'));
  const pubkey = getPublicKey(sk);
  if (pubkey !== expected) {
    throw new Error(`${keyFile} holds the key for ${pubkey}, not the pinned calendar key ${expected}; refusing to sign with it`);
  }
  return { sk, pubkey };
}

/**
 * A new calendar key at `keyFile` (0700 directory, 0600 file), never over an
 * existing one. Signs and sends nothing; the pin has to change before any run
 * will use it.
 */
export function createCalendarKey(keyFile = DEFAULT_KEY_FILE, log = console.log) {
  if (existsSync(keyFile)) throw new Error(`${keyFile} already exists; refusing to overwrite the calendar key`);
  mkdirSync(join(keyFile, '..'), { recursive: true, mode: 0o700 });
  const sk = generateSecretKey();
  writeFileSync(keyFile, Buffer.from(sk).toString('hex') + '\n', { mode: 0o600, flag: 'wx' });
  chmodSync(keyFile, 0o600);
  const pk = getPublicKey(sk);
  log(`generated a new calendar key at ${keyFile}; nothing was published`);
  log('');
  log(`  calendar pubkey (hex)  = ${pk}`);
  log(`  calendar pubkey (npub) = ${nip19.npubEncode(pk)}`);
  log('');
  log('To use it, set the hex pubkey above as CALENDAR_PUBKEY_HEX in both');
  log('  protocol/src/main/kotlin/dev/forgesworn/skative/protocol/SkativeCalendar.kt');
  log('  tools/events/nostr.mjs');
  log('and ship a build; until then publish.mjs refuses it.');
  log(`The secret stays in ${keyFile} (mode 0600) — it is not printed here and never should be.`);
  return pk;
}

/** Sign an unsigned event and refuse to hand back one that will not verify. */
export function sign(unsigned, sk) {
  const event = finalizeEvent(unsigned, sk);
  if (!verifyEvent(event)) throw new Error(`signed event ${event.id} did not verify`);
  return event;
}

/**
 * A NIP-09 deletion request for addressable events.
 *
 * `a` tags, not `e`: an addressable event is identified by its coordinate, and
 * a deletion aimed at one particular signed copy would leave every other copy
 * of the same coordinate standing. `k` names the kind being withdrawn, as
 * NIP-09 asks.
 */
export function buildDeletion({ addresses, kinds, reason = '', createdAt }) {
  if (!Array.isArray(addresses) || addresses.length === 0) throw new Error('a deletion needs at least one address');
  if (!Number.isInteger(createdAt) || createdAt <= 0) throw new Error('createdAt required');
  const tags = addresses.map((a) => ['a', a]);
  for (const kind of [...new Set(kinds ?? [])].sort()) tags.push(['k', String(kind)]);
  return { kind: DELETION_KIND, created_at: createdAt, tags, content: reason };
}

/** `<kind>:<pubkey>:<d>` — SkativeSpot.parseAddress's shape. */
export function addressOf(kind, pubkey, d) {
  return `${kind}:${pubkey}:${d}`;
}

/**
 * Send one event to one relay and wait for its OK frame.
 *
 * Verbatim from `tools/release/publish-release.mjs`, including the treatment
 * of a close before OK as a failure: a socket that closed without answering
 * has not accepted anything, whatever it did with the bytes.
 */
export function publishToRelay(url, event, timeoutMs = 10_000) {
  return new Promise((resolve) => {
    let settled = false;
    let ws;
    const done = (ok, reason) => {
      if (settled) return;
      settled = true;
      try {
        ws?.close();
      } catch {
        /* already closed */
      }
      resolve({ url, ok, reason });
    };
    try {
      ws = new WebSocket(url);
    } catch (err) {
      done(false, err.message);
      return;
    }
    const timer = setTimeout(() => done(false, 'timeout'), timeoutMs);
    ws.onopen = () => ws.send(JSON.stringify(['EVENT', event]));
    ws.onmessage = (m) => {
      try {
        const [type, id, ok, reason] = JSON.parse(m.data);
        if (type === 'OK' && id === event.id) {
          clearTimeout(timer);
          done(Boolean(ok), reason ?? '');
        }
      } catch {
        /* ignore non-JSON frames */
      }
    };
    ws.onerror = () => {
      clearTimeout(timer);
      done(false, 'socket error');
    };
    ws.onclose = () => {
      clearTimeout(timer);
      done(false, 'closed-before-ok');
    };
  });
}

/**
 * Send one event to one relay, and if it comes back rate-limited, back off
 * and try again: 5s then retry, 20s then retry once more, then give up and
 * hand back the last refusal. `lib/relays.mjs`'s `planRetry` is the pure
 * decision of whether and how long to wait; this is just the loop around it.
 */
export async function publishToRelayWithBackoff(url, event, { timeoutMs = 10_000, log = () => {}, sleep = realSleep } = {}) {
  let attempt = 0;
  let result = await publishToRelay(url, event, timeoutMs);
  for (;;) {
    if (result.ok) return result;
    const plan = planRetry(result.reason, attempt);
    if (!plan) return result;
    log(`  ${relayShortName(url)}: ${result.reason || 'refused'} — backing off ${Math.round(plan.delayMs / 1000)}s, retry ${plan.attempt}`);
    await sleep(plan.delayMs);
    result = await publishToRelay(url, event, timeoutMs);
    attempt = plan.attempt;
  }
}

/** One event, sent to a set of relays concurrently, each with its own backoff. */
export function publishEventToRelays(event, relays, { timeoutMs = 10_000, log = () => {}, sleep = realSleep } = {}) {
  return Promise.all(relays.map((url) => publishToRelayWithBackoff(url, event, { timeoutMs, log, sleep })));
}

/** The per-event line printed as a batch goes out — the compact refusal list
 * only when fewer than all relays took it, so a clean run stays one line each. */
function describeSend(event, perRelay, relayCount, label = 'ok') {
  const accepted = perRelay.filter((r) => r.ok).length;
  const d = event.tags.find((t) => t[0] === 'd')?.[1] ?? event.id.slice(0, 8);
  const status = accepted > 0 ? 'ok  ' : 'FAIL';
  return (
    `${status} ${event.kind} ${label === 'resend' ? `${d} (resend)` : d} — ${accepted}/${relayCount}` +
    (accepted < relayCount ? `: ${formatRefusals(perRelay)}` : '')
  );
}

/**
 * Send a batch to every relay, one event at a time, pacing `pace`
 * milliseconds between events (§note by `DEFAULT_PACE_MS` above). Sequential
 * across events on purpose: §18c's etiquette is about being a good guest, and
 * a hundred events fired at three relays at once is the opposite. An event
 * that exhausts its backoff and still refused is reported rather than
 * retried further — the next run, or `--resend-missing`, will pick it up,
 * because the diff (or the `relays` map) still shows it as unpublished there.
 *
 * `relayStats` is an in/out accumulator (`{ [url]: emptyRelayStats() }`) so a
 * caller sending several batches — the events, then a deletion — can print
 * one summary across the whole run rather than one per call.
 */
export async function publishAll(
  events,
  relays,
  { log = () => {}, timeoutMs = 10_000, pace = DEFAULT_PACE_MS, relayStats = {}, sleep = realSleep } = {}
) {
  const results = [];
  for (const [i, event] of events.entries()) {
    const perRelay = await publishEventToRelays(event, relays, { timeoutMs, log, sleep });
    for (const r of perRelay) tallyRelayResult(relayStats[r.url] ?? (relayStats[r.url] = emptyRelayStats()), r);
    const accepted = perRelay.filter((r) => r.ok).length;
    results.push({ id: event.id, accepted, perRelay });
    log(describeSend(event, perRelay, relays.length));
    if (pace > 0 && i < events.length - 1) await sleep(pace);
  }
  return { results, relayStats };
}

/**
 * `--resend-missing`'s send loop: each item names its own event and its own
 * (already-narrowed) list of relays to try — the relays that never accepted
 * it, or were never asked. Paced and backed off exactly as `publishAll`;
 * kept separate because a resend's relay list differs event to event, where
 * a normal publish sends every event to the same set.
 */
export async function publishResend(
  items,
  { log = () => {}, timeoutMs = 10_000, pace = DEFAULT_PACE_MS, relayStats = {}, sleep = realSleep } = {}
) {
  const results = [];
  for (const [i, { d, event, relays }] of items.entries()) {
    const perRelay = await publishEventToRelays(event, relays, { timeoutMs, log, sleep });
    for (const r of perRelay) tallyRelayResult(relayStats[r.url] ?? (relayStats[r.url] = emptyRelayStats()), r);
    results.push({ d, event, perRelay });
    log(describeSend(event, perRelay, relays.length, 'resend'));
    if (pace > 0 && i < items.length - 1) await sleep(pace);
  }
  return { results, relayStats };
}
