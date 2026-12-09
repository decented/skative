import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  BACKOFF_SCHEDULE_MS,
  emptyRelayStats,
  formatRefusals,
  formatRelaySummary,
  isLive,
  isRateLimited,
  planRetry,
  recordRelayResult,
  recordWithdrawalResult,
  relayShortName,
  selectResend,
  selectWithdrawalResend,
  tallyRelayResult
} from './relays.mjs';

const TROTTERS = 'wss://relay.trotters.cc';
const NOS = 'wss://nos.lol';
const DAMUS = 'wss://relay.damus.io';
const RELAYS = [TROTTERS, NOS, DAMUS];

// -- isRateLimited / planRetry (the backoff decision) -----------------------

test('isRateLimited recognises the NIP-01 prefix and the plain-English phrasings', () => {
  assert.equal(isRateLimited('rate-limited: slow down'), true);
  assert.equal(isRateLimited('you are sending too fast'), true);
  assert.equal(isRateLimited('please slow down cowboy'), true);
  assert.equal(isRateLimited('RATE LIMIT exceeded'), true);
});

test('isRateLimited is false for an unrelated refusal, empty, or missing reason', () => {
  assert.equal(isRateLimited('invalid: bad signature'), false);
  assert.equal(isRateLimited('timeout'), false);
  assert.equal(isRateLimited(''), false);
  assert.equal(isRateLimited(undefined), false);
});

test('planRetry gives no plan for a non-rate-limit refusal', () => {
  assert.equal(planRetry('invalid: bad signature', 0), null);
  assert.equal(planRetry('timeout', 0), null);
});

test('planRetry schedules 5s then 20s, then gives up', () => {
  const first = planRetry('rate-limited: slow down', 0);
  assert.deepEqual(first, { delayMs: 5_000, attempt: 1 });

  const second = planRetry('rate-limited: slow down', 1);
  assert.deepEqual(second, { delayMs: 20_000, attempt: 2 });

  assert.equal(planRetry('rate-limited: slow down', 2), null);
  assert.equal(BACKOFF_SCHEDULE_MS.length, 2);
});

// -- relayShortName / formatRefusals -----------------------------------------

test('relayShortName gives the three known relays a name a human recognises', () => {
  assert.equal(relayShortName(TROTTERS), 'trotters');
  assert.equal(relayShortName(NOS), 'nos.lol');
  assert.equal(relayShortName(DAMUS), 'damus');
});

test('relayShortName falls back to the bare host for an unknown relay', () => {
  assert.equal(relayShortName('wss://relay.example.invalid/'), 'relay.example.invalid');
});

test('formatRefusals lists only the relays that refused, by short name and reason', () => {
  const perRelay = [
    { url: TROTTERS, ok: true },
    { url: DAMUS, ok: false, reason: 'rate-limited' },
    { url: NOS, ok: false, reason: 'timeout' }
  ];
  assert.equal(formatRefusals(perRelay), 'damus rate-limited, nos.lol timeout');
});

test('formatRefusals is empty when every relay accepted', () => {
  assert.equal(formatRefusals([{ url: TROTTERS, ok: true }]), '');
});

// -- recordRelayResult / isLive (published.json's per-relay bookkeeping) ----

test('recordRelayResult grows a relays map on an old, pre-migration entry', () => {
  const oldEntry = { fingerprint: 'abc', kind: 31923, publishedAt: 1 };
  const withOne = recordRelayResult(oldEntry, TROTTERS, true, '', 100);
  assert.deepEqual(withOne.relays, { [TROTTERS]: { ok: true, at: 100 } });
  // the rest of the entry survives untouched
  assert.equal(withOne.fingerprint, 'abc');
});

test('recordRelayResult records a refusal with its reason', () => {
  const entry = { relays: {} };
  const next = recordRelayResult(entry, DAMUS, false, 'rate-limited: slow down', 200);
  assert.deepEqual(next.relays[DAMUS], { ok: false, reason: 'rate-limited: slow down', at: 200 });
});

test('recordRelayResult does not disturb another relay already recorded', () => {
  const entry = { relays: { [TROTTERS]: { ok: true, at: 1 } } };
  const next = recordRelayResult(entry, NOS, false, 'timeout', 2);
  assert.deepEqual(next.relays[TROTTERS], { ok: true, at: 1 });
  assert.deepEqual(next.relays[NOS], { ok: false, reason: 'timeout', at: 2 });
});

test('isLive: an entry from before this change (no relays map) counts as live', () => {
  assert.equal(isLive({ fingerprint: 'abc' }), true);
});

test('isLive: true once at least one relay says ok', () => {
  assert.equal(isLive({ relays: { [TROTTERS]: { ok: true, at: 1 }, [NOS]: { ok: false, reason: 'x', at: 1 } } }), true);
});

test('isLive: false when every relay on record refused', () => {
  assert.equal(isLive({ relays: { [NOS]: { ok: false, reason: 'x', at: 1 } } }), false);
});

test('isLive: false for a missing entry', () => {
  assert.equal(isLive(undefined), false);
});

// -- selectResend (the resend selection) -------------------------------------

test('selectResend picks up a live entry missing a relay record entirely', () => {
  const published = {
    'a:1': { relays: { [TROTTERS]: { ok: true, at: 1 } } } // nos.lol, damus never recorded
  };
  const [row] = selectResend(published, RELAYS);
  assert.equal(row.d, 'a:1');
  assert.deepEqual(row.relays.sort(), [DAMUS, NOS].sort());
});

test('selectResend picks up a live entry with an explicit ok:false record', () => {
  const published = {
    'a:1': {
      relays: {
        [TROTTERS]: { ok: true, at: 1 },
        [NOS]: { ok: false, reason: 'rate-limited', at: 1 },
        [DAMUS]: { ok: false, reason: 'rate-limited', at: 1 }
      }
    }
  };
  const [row] = selectResend(published, RELAYS);
  assert.deepEqual(row.relays.sort(), [DAMUS, NOS].sort());
});

test('selectResend skips a dead entry (no relay ever accepted it)', () => {
  const published = { 'a:1': { relays: { [NOS]: { ok: false, reason: 'timeout', at: 1 } } } };
  assert.deepEqual(selectResend(published, RELAYS), []);
});

test('selectResend skips a live entry that already has every relay', () => {
  const published = {
    'a:1': {
      relays: { [TROTTERS]: { ok: true, at: 1 }, [NOS]: { ok: true, at: 1 }, [DAMUS]: { ok: true, at: 1 } }
    }
  };
  assert.deepEqual(selectResend(published, RELAYS), []);
});

test('selectResend narrows to the given relay list (as --relay does)', () => {
  const published = { 'a:1': { relays: { [TROTTERS]: { ok: true, at: 1 } } } };
  const [row] = selectResend(published, [NOS]);
  assert.deepEqual(row.relays, [NOS]);
});

test('selectResend treats a pre-migration entry (no relays map) as live and missing every relay', () => {
  const published = { 'a:1': { fingerprint: 'abc' } };
  const [row] = selectResend(published, RELAYS);
  assert.deepEqual(row.relays.sort(), [...RELAYS].sort());
});

// -- the withdrawal's own relay record (§18i.1) -----------------------------
//
// A venue asks for Saturday's session to come down, two relays take the kind 5
// and one refuses. The entry is withdrawn -- so it is not live, so
// `--resend-missing` skips it -- and until these two functions there was no
// run of anything that would ever go back to the relay that still has the
// listing up. The venue's request was half done, permanently.

test('recordWithdrawalResult keeps the deletion apart from where the event is', () => {
  const entry = { relays: { [TROTTERS]: { ok: true, at: 1 } }, withdrawn: { at: 2, reason: 'coach off sick' } };
  const next = recordWithdrawalResult(entry, TROTTERS, true, '', 3);

  assert.deepEqual(next.withdrawn.relays, { [TROTTERS]: { ok: true, at: 3 } });
  // The publication's own record is untouched: it says where the listing is,
  // which is a different question from who has been told to drop it.
  assert.deepEqual(next.relays, { [TROTTERS]: { ok: true, at: 1 } });
  assert.equal(next.withdrawn.reason, 'coach off sick');
  assert.equal(entry.withdrawn.relays, undefined, 'nothing here mutates its input');
});

test('recordWithdrawalResult keeps a refusal and its reason', () => {
  const next = recordWithdrawalResult({ withdrawn: { at: 2 } }, NOS, false, 'rate-limited', 3);
  assert.deepEqual(next.withdrawn.relays[NOS], { ok: false, reason: 'rate-limited', at: 3 });
});

test('selectWithdrawalResend picks the relays that never took the deletion', () => {
  const published = {
    'a:1': {
      withdrawn: {
        at: 2,
        relays: { [TROTTERS]: { ok: true, at: 2 }, [NOS]: { ok: false, reason: 'rate-limited', at: 2 } }
      }
    }
  };
  const [row] = selectWithdrawalResend(published, RELAYS);
  assert.equal(row.d, 'a:1');
  assert.deepEqual(row.relays.sort(), [DAMUS, NOS].sort(), 'the refusal and the relay never asked');
});

test('selectWithdrawalResend leaves a withdrawal every relay took alone', () => {
  const published = {
    'a:1': {
      withdrawn: { at: 2, relays: { [TROTTERS]: { ok: true }, [NOS]: { ok: true }, [DAMUS]: { ok: true } } }
    }
  };
  assert.deepEqual(selectWithdrawalResend(published, RELAYS), []);
});

test('selectWithdrawalResend ignores entries that were never withdrawn', () => {
  const published = { 'a:1': { relays: { [TROTTERS]: { ok: false, reason: 'x', at: 1 } } } };
  assert.deepEqual(selectWithdrawalResend(published, RELAYS), []);
});

test('selectWithdrawalResend re-sends a withdrawal from before deletions were recorded', () => {
  // Nothing is known about where its kind 5 landed, so it is sent once more
  // and its record then says so.
  const published = { 'a:1': { withdrawn: { at: 2, reason: '' } } };
  const [row] = selectWithdrawalResend(published, RELAYS);
  assert.deepEqual(row.relays.sort(), [...RELAYS].sort());
});

test('selectWithdrawalResend narrows to the given relay list (as --relay does)', () => {
  const published = { 'a:1': { withdrawn: { at: 2, relays: { [TROTTERS]: { ok: true } } } } };
  const [row] = selectWithdrawalResend(published, [NOS]);
  assert.deepEqual(row.relays, [NOS]);
});

// -- tallyRelayResult / formatRelaySummary (the end-of-run summary) ---------

test('tallyRelayResult sorts an accepted, a timeout and a refusal into the right buckets', () => {
  const stats = emptyRelayStats();
  tallyRelayResult(stats, { ok: true });
  tallyRelayResult(stats, { ok: false, reason: 'timeout' });
  tallyRelayResult(stats, { ok: false, reason: 'rate-limited' });
  tallyRelayResult(stats, { ok: false, reason: 'rate-limited' });
  assert.equal(stats.accepted, 1);
  assert.equal(stats.timedOut, 1);
  assert.deepEqual(stats.refused, { 'rate-limited': 2 });
});

test('formatRelaySummary prints one line per relay, accepted / refused / timed out', () => {
  const relayStats = {
    [TROTTERS]: { accepted: 312, refused: {}, timedOut: 0 },
    [NOS]: { accepted: 210, refused: { 'rate-limited': 102 }, timedOut: 0 },
    [DAMUS]: { accepted: 5, refused: { 'rate-limited': 300 }, timedOut: 7 }
  };
  const lines = formatRelaySummary(relayStats, RELAYS);
  assert.deepEqual(lines, [
    'trotters: 312 accepted',
    'nos.lol: 210 accepted, 102 refused (rate-limited x102)',
    'damus: 5 accepted, 300 refused (rate-limited x300), 7 timed out'
  ]);
});

test('formatRelaySummary fills in an empty line for a relay with no stats recorded at all', () => {
  assert.deepEqual(formatRelaySummary({}, [TROTTERS]), ['trotters: 0 accepted']);
});
