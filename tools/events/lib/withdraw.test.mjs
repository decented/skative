import assert from 'node:assert/strict';
import test from 'node:test';

import { isLive, selectWithdrawalResend } from './relays.mjs';
import { diffAgainstPublished } from './tags.mjs';
import {
  addWithdrawnEvents,
  describeWithdrawal,
  isSourceTarget,
  markWithdrawn,
  recordAutoWithdrawal,
  resolveWithdrawals,
  sameSource
} from './withdraw.mjs';
import { makeDenyPredicate } from '../normalise.mjs';

const PUBLISHED = {
  'unit23:unit23:beginners:2026-09-12': {
    fingerprint: 'a'.repeat(64),
    kind: 31923,
    title: 'Beginners night',
    date: '2026-09-12',
    sourceId: 'unit23',
    publishedAt: 1_788_000_000,
    relays: { 'wss://relay.trotters.cc': { ok: true, at: 1_788_000_001 } }
  },
  'unit23:unit23:womens:2026-09-13': {
    fingerprint: 'b'.repeat(64),
    kind: 31923,
    title: 'Women & girls session',
    date: '2026-09-13',
    sourceId: 'unit23',
    publishedAt: 1_788_000_000,
    relays: { 'wss://relay.trotters.cc': { ok: true, at: 1_788_000_001 } }
  },
  'rampworx:rampworx:jam:2026-09-19': {
    fingerprint: 'c'.repeat(64),
    kind: 31922,
    title: 'Autumn jam',
    date: '2026-09-19',
    sourceId: 'rampworx',
    publishedAt: 1_788_000_000,
    relays: { 'wss://nos.lol': { ok: true, at: 1_788_000_001 } }
  }
};

const CANONICALS = [
  { d: 'unit23:unit23:beginners:2026-09-12', source: 'https://unit23.co.uk/whats-on/' },
  { d: 'unit23:unit23:womens:2026-09-13', source: 'https://unit23.co.uk/whats-on/' },
  { d: 'rampworx:rampworx:jam:2026-09-19', source: 'https://www.rampworx.co.uk/events' }
];

test('a d names one entry and a source url names every event read off that page', () => {
  const one = resolveWithdrawals(['unit23:unit23:womens:2026-09-13'], {
    published: PUBLISHED,
    canonicals: CANONICALS
  });
  assert.deepEqual(one.found.map((f) => f.d), ['unit23:unit23:womens:2026-09-13']);
  assert.deepEqual(one.unmatched, []);
  assert.equal(one.found[0].kind, 31923);

  const page = resolveWithdrawals(['https://unit23.co.uk/whats-on/'], {
    published: PUBLISHED,
    canonicals: CANONICALS
  });
  assert.deepEqual(page.found.map((f) => f.d).sort(), [
    'unit23:unit23:beginners:2026-09-12',
    'unit23:unit23:womens:2026-09-13'
  ]);
});

test('several targets are one list, deduplicated, and anything unmatched is reported not dropped', () => {
  const { found, unmatched } = resolveWithdrawals(
    [
      'https://unit23.co.uk/whats-on',
      'unit23:unit23:womens:2026-09-13',
      'rampworx:rampworx:jam:2026-09-19',
      'unit23:unit23:never-published:2026-09-14',
      'https://someone-else.invalid/events'
    ],
    { published: PUBLISHED, canonicals: CANONICALS }
  );
  assert.deepEqual(found.map((f) => f.d).sort(), [
    'rampworx:rampworx:jam:2026-09-19',
    'unit23:unit23:beginners:2026-09-12',
    'unit23:unit23:womens:2026-09-13'
  ]);
  assert.deepEqual(unmatched, ['unit23:unit23:never-published:2026-09-14', 'https://someone-else.invalid/events']);
});

test('a source url is recognised by its scheme and compared forgivingly', () => {
  assert.equal(isSourceTarget('https://unit23.co.uk/whats-on'), true);
  assert.equal(isSourceTarget('HTTP://unit23.co.uk'), true);
  // A `d` carries colons but never a scheme, so the two never collide.
  assert.equal(isSourceTarget('unit23:unit23:beginners:2026-09-12'), false);

  assert.equal(sameSource('https://Unit23.co.uk/whats-on/', 'https://unit23.co.uk/whats-on'), true);
  // The path's case is the server's business, and a query names a different page.
  assert.equal(sameSource('https://unit23.co.uk/Whats-On', 'https://unit23.co.uk/whats-on'), false);
  assert.equal(sameSource('https://unit23.co.uk/whats-on?cat=jams', 'https://unit23.co.uk/whats-on'), false);
  assert.equal(sameSource('', 'https://unit23.co.uk'), false);
});

test('a withdrawn entry stays in published.json, stops being live, and is not withdrawn twice', () => {
  const ds = ['unit23:unit23:womens:2026-09-13'];
  const next = markWithdrawn(PUBLISHED, ds, { reason: 'coach off sick', at: 1_788_100_000 });

  // Kept, as the record of what was pulled and why.
  assert.ok(next['unit23:unit23:womens:2026-09-13']);
  assert.deepEqual(next['unit23:unit23:womens:2026-09-13'].withdrawn, {
    at: 1_788_100_000,
    reason: 'coach off sick'
  });
  // The original is untouched: nothing here mutates its input.
  assert.equal(PUBLISHED['unit23:unit23:womens:2026-09-13'].withdrawn, undefined);

  // Not live any more, so `--resend-missing` will not put it back.
  assert.equal(isLive(next['unit23:unit23:womens:2026-09-13']), false);
  assert.equal(isLive(next['unit23:unit23:beginners:2026-09-12']), true);

  // And the weekly diff does not send it a second kind 5.
  const diff = diffAgainstPublished([], next, {});
  assert.deepEqual(diff.withdraw.map((w) => w.d).sort(), [
    'rampworx:rampworx:jam:2026-09-19',
    'unit23:unit23:beginners:2026-09-12'
  ]);
});

test('the denylist gains an events section that stops a rerun republishing', () => {
  const denylist = { venues: [], spotIds: [], sourceIds: [], events: [] };
  const withOne = addWithdrawnEvents(denylist, ['unit23:unit23:womens:2026-09-13']);
  assert.deepEqual(withOne.events, ['unit23:unit23:womens:2026-09-13']);
  // The other three sections survive untouched.
  assert.deepEqual(withOne.venues, []);

  // Sorted and deduplicated, so two withdrawals a week apart diff readably.
  const withMore = addWithdrawnEvents(withOne, [
    'unit23:unit23:beginners:2026-09-12',
    'unit23:unit23:womens:2026-09-13'
  ]);
  assert.deepEqual(withMore.events, [
    'unit23:unit23:beginners:2026-09-12',
    'unit23:unit23:womens:2026-09-13'
  ]);

  // A file written before §18i has no `events` key at all and still works.
  assert.deepEqual(addWithdrawnEvents({ venues: [] }, ['x:y:z:2026-01-01']).events, ['x:y:z:2026-01-01']);
});

test('the per-event denylist entry is what a rerun reads', () => {
  const isDenied = makeDenyPredicate({
    venues: [],
    spotIds: [],
    sourceIds: [],
    events: ['unit23:unit23:womens:2026-09-13']
  });
  assert.ok(isDenied({ d: 'unit23:unit23:womens:2026-09-13', sourceId: 'unit23' }));
  // Only that one occurrence: the venue asked for Saturday, not for every week.
  assert.ok(!isDenied({ d: 'unit23:unit23:womens:2026-09-20', sourceId: 'unit23' }));
});

test('the summary line names the event a venue would recognise', () => {
  assert.equal(
    describeWithdrawal({ d: 'unit23:unit23:womens:2026-09-13', title: 'Women & girls session', date: '2026-09-13' }),
    'unit23:unit23:womens:2026-09-13 — Women & girls session (2026-09-13)'
  );
});

// M20: one relay taking a run's own withdrawal must not forget the others.
test('recordAutoWithdrawal drops entries every relay took, and keeps the rest for --resend-withdrawals', () => {
  const published = { 'a:1': { kind: 31923, sourceId: 'x' }, 'a:2': { kind: 31923, sourceId: 'x' } };
  const took = [{ url: 'wss://one', ok: true }, { url: 'wss://two', ok: true }];
  assert.deepEqual(recordAutoWithdrawal(published, ['a:1'], took, 100), { 'a:2': published['a:2'] });

  const partly = [{ url: 'wss://one', ok: true }, { url: 'wss://two', ok: false, reason: 'rate-limited' }];
  const next = recordAutoWithdrawal(published, ['a:1'], partly, 100);
  assert.equal(next['a:1'].withdrawn.auto, true);
  assert.equal(isLive(next['a:1']), false);
  assert.deepEqual(
    selectWithdrawalResend(next, ['wss://one', 'wss://two']).map((r) => [r.d, r.relays]),
    [['a:1', ['wss://two']]]
  );
});
