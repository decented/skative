// Per-relay bookkeeping for `state/published.json`, and the pure decisions
// that drive `nostr.mjs`'s pacing and backoff — split out from `nostr.mjs`
// because none of it needs a socket to test.
//
// Observed 2026-09-09: a 312-event `--publish` printed "1/3 relay(s)" on
// every line. Reading back by author, relay.trotters.cc had all 312,
// nos.lol 210, relay.damus.io 5 — the two public relays had rate-limited the
// burst, and because `published.json` only ever recorded "some relay took
// it", a rerun saw every entry as already live and never went back for the
// ones the other two refused. This file is what fixes that: a `relays` map
// per entry, and the predicates that decide when a refusal is worth a retry.

/** §-none, just the three relays' own names, for a log line a human can scan. */
const RELAY_SHORT_NAMES = {
  'wss://relay.trotters.cc': 'trotters',
  'wss://nos.lol': 'nos.lol',
  'wss://relay.damus.io': 'damus'
};

/** A short display name for a relay URL — the three known relays get a name
 * a human recognises at a glance; anything else keeps its bare host. */
export function relayShortName(url) {
  return RELAY_SHORT_NAMES[url] ?? String(url).replace(/^wss?:\/\//, '').replace(/\/+$/, '');
}

/**
 * Whether an OK frame's reason is a relay asking us to slow down, per NIP-01's
 * machine-readable prefix convention plus the plain-English phrasings the
 * three calendar relays are known to use.
 */
export function isRateLimited(reason) {
  if (!reason) return false;
  const r = String(reason).toLowerCase();
  return r.startsWith('rate-limited') || r.includes('rate limit') || r.includes('slow down') || r.includes('too fast');
}

/**
 * The backoff schedule for a rate-limited relay: wait 5s and retry once,
 * then 20s and retry once more, then give up. `attemptsSoFar` is how many
 * retries have already happened for this send (0 on the first refusal).
 *
 * Returns `null` when the reason is not a rate limit, or the schedule is
 * exhausted — either way, the caller records the refusal and moves on.
 */
export const BACKOFF_SCHEDULE_MS = [5_000, 20_000];

export function planRetry(reason, attemptsSoFar = 0) {
  if (!isRateLimited(reason)) return null;
  const delayMs = BACKOFF_SCHEDULE_MS[attemptsSoFar];
  if (!delayMs) return null;
  return { delayMs, attempt: attemptsSoFar + 1 };
}

/**
 * Merge one relay's result into a published entry, growing a `relays` map
 * the first time an entry from before this change is touched. Nothing walks
 * `published.json` rewriting every row at once — an old entry just gains a
 * `relays` map the next time one of its relays reports in, which is the
 * "migrate lazily" §-note above asks for. `at` is a unix timestamp.
 */
export function recordRelayResult(entry, url, ok, reason, at) {
  const relays = { ...(entry.relays ?? {}) };
  relays[url] = ok ? { ok: true, at } : { ok: false, reason: reason ?? '', at };
  return { ...entry, relays };
}

/**
 * Merge one relay's result for a **deletion** into a withdrawn entry.
 *
 * Kept apart from [recordRelayResult]'s `relays` map on purpose: that one says
 * which relays hold the event, this one says which relays were told to drop
 * it, and writing the second over the first would lose the only record of
 * where the listing still is. `at` is a unix timestamp.
 */
export function recordWithdrawalResult(entry, url, ok, reason, at) {
  const withdrawn = { ...(entry?.withdrawn ?? {}) };
  const relays = { ...(withdrawn.relays ?? {}) };
  relays[url] = ok ? { ok: true, at } : { ok: false, reason: reason ?? '', at };
  return { ...entry, withdrawn: { ...withdrawn, relays } };
}

/**
 * Which (`d`, relay) pairs `--resend-withdrawals` should send: every withdrawn
 * entry, for every relay in `relays` that has not taken the deletion.
 *
 * This is the gap [isLive] left. A withdrawn entry is not live -- that is what
 * stops `--resend-missing` putting a pulled listing back -- but it also meant a
 * relay that *refused* the kind 5 could never be gone back to: the venue asked
 * for the session to come down, one relay still has it up, and no rerun of any
 * flag would ever try that relay again. An entry withdrawn before deletions
 * were recorded per relay has no `withdrawn.relays` map at all, so nothing is
 * known about where the kind 5 landed, and it is re-sent once; after that its
 * record says so and it settles.
 */
export function selectWithdrawalResend(published, relays) {
  const out = [];
  for (const [d, entry] of Object.entries(published)) {
    if (!entry?.withdrawn) continue;
    const missing = relays.filter((url) => entry.withdrawn.relays?.[url]?.ok !== true);
    if (missing.length) out.push({ d, entry, relays: missing });
  }
  return out;
}

/**
 * An entry is live when at least one relay has accepted it — the same rule
 * `publish.mjs` always used, now spelled out per relay. An entry with no
 * `relays` map at all predates this change: it was written back when
 * `published.json` only recorded success, so its mere presence already meant
 * some relay took it.
 */
export function isLive(entry) {
  if (!entry) return false;
  // §18i.1: `--withdraw` leaves the entry in place as the record that it was
  // pulled and why. It is not live, whatever its relay map still says -- a
  // kind 5 went out for it, and a resend that put it back would undo the one
  // thing the venue asked for.
  if (entry.withdrawn) return false;
  if (!entry.relays) return true;
  return Object.values(entry.relays).some((r) => r?.ok === true);
}

/**
 * Which (`d`, relay) pairs `--resend-missing` should send: every live
 * entry, for every relay in `relays` whose record is absent or `ok: false`.
 * Pure — takes the `published` map and the relay list to consider (already
 * narrowed by `--relay`, if given) and returns what to do, not how.
 */
export function selectResend(published, relays) {
  const out = [];
  for (const [d, entry] of Object.entries(published)) {
    if (!isLive(entry)) continue;
    const missing = relays.filter((url) => {
      const r = entry.relays?.[url];
      return !r || r.ok !== true;
    });
    if (missing.length) out.push({ d, entry, relays: missing });
  }
  return out;
}

/** The refused relays from one event's per-relay results, compact enough for
 * the per-event log line: `damus rate-limited, nos.lol timeout`. */
export function formatRefusals(perRelay) {
  return perRelay
    .filter((r) => !r.ok)
    .map((r) => `${relayShortName(r.url)} ${r.reason || 'unknown'}`)
    .join(', ');
}

/** A fresh, empty per-relay stats accumulator for `formatRelaySummary`. */
export function emptyRelayStats() {
  return { accepted: 0, refused: {}, timedOut: 0 };
}

/** Fold one relay's result for one event into its running stats, in place. */
export function tallyRelayResult(stats, result) {
  if (result.ok) {
    stats.accepted++;
  } else if (result.reason === 'timeout') {
    stats.timedOut++;
  } else {
    const key = result.reason || 'unknown';
    stats.refused[key] = (stats.refused[key] ?? 0) + 1;
  }
  return stats;
}

/**
 * The one-line-per-relay summary printed at the end of a run: accepted,
 * refused broken down by reason, timed out. `relayStats` maps relay url to
 * an `emptyRelayStats()`-shaped accumulator; `relays` orders the output.
 */
export function formatRelaySummary(relayStats, relays) {
  return relays.map((url) => {
    const s = relayStats[url] ?? emptyRelayStats();
    const bits = [`${s.accepted} accepted`];
    const refusedTotal = Object.values(s.refused).reduce((a, b) => a + b, 0);
    if (refusedTotal > 0) {
      const byReason = Object.entries(s.refused)
        .map(([reason, count]) => `${reason} x${count}`)
        .join(', ');
      bits.push(`${refusedTotal} refused (${byReason})`);
    }
    if (s.timedOut > 0) bits.push(`${s.timedOut} timed out`);
    return `${relayShortName(url)}: ${bits.join(', ')}`;
  });
}
