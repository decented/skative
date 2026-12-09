import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  buildEventTags,
  buildUnsignedEvent,
  dayTags,
  diffAgainstPublished,
  encodePrice,
  fingerprint,
  geohashTags,
  massWithdrawals,
  normaliseGeohash
} from './tags.mjs';
import { KIND_DATE, KIND_TIME } from './canonical.mjs';

const TIMED = {
  d: 'example:park:beginners:2026-09-15',
  kind: KIND_TIME,
  date: '2026-09-15',
  title: 'Beginners Night',
  start: 1_789_408_800,
  end: 1_789_416_000,
  tzid: 'Europe/London',
  sports: ['skate', 'scooter'],
  type: 'lesson',
  audiences: ['beginners'],
  location: 'Example Skatepark, Someplace',
  geohash: 'gcrd9mu5',
  spotId: 'classic:example',
  spotAddress: null,
  image: 'https://example.invalid/i.png',
  urls: ['https://example.invalid/beginners'],
  prices: [{ label: 'Entry', amount: '8', currency: 'GBP' }],
  summary: 'A coached session … https://example.invalid/beginners',
  description: '',
  source: 'https://example.invalid/events',
  series: 'example:park:beginners',
  sourceId: 'example'
};

const names = (tags) => tags.map((t) => t[0]);
const value = (tags, name) => tags.find((t) => t[0] === name)?.[1];
const all = (tags, name) => tags.filter((t) => t[0] === name).map((t) => t[1]);

test('normaliseGeohash matches SkativeSpot.kt: lowercase, capped at 8', () => {
  assert.equal(normaliseGeohash('GCRD9MU5XX'), 'gcrd9mu5');
  assert.equal(normaliseGeohash('not-a-geohash'), null);
  assert.equal(normaliseGeohash(null), null);
});

test('geohashTags repeats at 8, 6 and 4, as the app queries', () => {
  assert.deepEqual(geohashTags('gcrd9mu5'), ['gcrd9mu5', 'gcrd9m', 'gcrd']);
  assert.deepEqual(geohashTags('gcr'), ['gcr']);
  assert.deepEqual(geohashTags(null), []);
});

test('encodePrice matches SkativeSpot.Price.encode', () => {
  assert.equal(encodePrice({ label: 'Entry', amount: '8', currency: 'GBP' }), 'Entry|8|GBP');
  assert.equal(encodePrice({ label: 'A|B', amount: '8', currency: 'GBP' }), 'A/B|8|GBP');
  assert.equal(encodePrice({ label: 'Entry', amount: '', currency: 'GBP' }), null);
  assert.equal(encodePrice(null), null);
});

test('the tag order follows Nip52Event.kt so a rerun hashes the same', () => {
  const tags = buildEventTags(TIMED);
  assert.deepEqual(names(tags).slice(0, 8), [
    'd', 'title', 'summary', 'image', 'start', 'end', 'start_tzid', 'end_tzid'
  ]);
  assert.equal(names(tags).at(-2), 't');
  assert.equal(names(tags).at(-1), 'client');
  assert.deepEqual(buildEventTags(TIMED), buildEventTags({ ...TIMED }));
});

test('every tag the app reads is present and correct', () => {
  const tags = buildEventTags(TIMED);
  assert.equal(value(tags, 'd'), TIMED.d);
  assert.equal(value(tags, 'title'), 'Beginners Night');
  assert.equal(value(tags, 'start'), String(TIMED.start));
  assert.equal(value(tags, 'start_tzid'), 'Europe/London');
  assert.deepEqual(all(tags, 'g'), ['gcrd9mu5', 'gcrd9m', 'gcrd']);
  assert.deepEqual(all(tags, 'sport'), ['skate', 'scooter']);
  assert.equal(value(tags, 'type'), 'lesson');
  assert.deepEqual(all(tags, 'audience'), ['beginners']);
  assert.equal(value(tags, 'spot'), 'classic:example');
  assert.deepEqual(all(tags, 'price'), ['Entry|8|GBP']);
  assert.deepEqual(all(tags, 'r'), ['https://example.invalid/beginners']);
  assert.equal(value(tags, 'source'), 'https://example.invalid/events');
  assert.equal(value(tags, 'series'), 'example:park:beginners');
  assert.equal(value(tags, 't'), 'skative');
});

test('§22: topic and funded_by follow weather, and neither is emitted when absent', () => {
  const tagged = buildEventTags({ ...TIMED, type: 'workshop', topic: 'engineering', fundedBy: 'Sport England' });
  assert.equal(value(tagged, 'topic'), 'engineering');
  assert.equal(value(tagged, 'funded_by'), 'Sport England');
  const order = names(tagged);
  assert.ok(order.indexOf('topic') > order.indexOf('type'), 'topic sits with what the thing is');
  assert.ok(order.indexOf('funded_by') > order.indexOf('topic'));
  const bare = names(buildEventTags(TIMED));
  assert.equal(bare.includes('topic'), false);
  assert.equal(bare.includes('funded_by'), false);
});

test('§21b: a weather tag is emitted right after audience, and absent when the event carries none', () => {
  const withWeather = buildEventTags({ ...TIMED, weather: 'dependent' });
  assert.equal(value(withWeather, 'weather'), 'dependent');
  assert.equal(names(withWeather)[names(withWeather).indexOf('audience') + 1], 'weather');
  assert.equal(names(buildEventTags(TIMED)).includes('weather'), false);
});

test('an absent field means an absent tag, never an empty one', () => {
  const bare = buildEventTags({
    ...TIMED,
    image: null,
    geohash: null,
    spotId: null,
    spotAddress: null,
    prices: [],
    type: null,
    audiences: [],
    series: null,
    sports: []
  });
  for (const name of ['image', 'g', 'spot', 'a', 'price', 'type', 'audience', 'series', 'sport']) {
    assert.equal(names(bare).includes(name), false, `${name} should be absent`);
  }
  assert.equal(bare.every((t) => t[1] !== ''), true);
});

test('a date-based event carries no zone tags', () => {
  const tags = buildEventTags({ ...TIMED, kind: KIND_DATE, start: '2026-09-19', end: null });
  assert.equal(names(tags).includes('start_tzid'), false);
  assert.equal(value(tags, 'start'), '2026-09-19');
});

test('D tags cover the event, and cap at a month', () => {
  assert.deepEqual(dayTags({ kind: KIND_DATE, start: '2026-09-19', end: '2026-09-21' }), [
    String(Math.floor(Date.parse('2026-09-19T00:00:00Z') / 86_400_000)),
    String(Math.floor(Date.parse('2026-09-20T00:00:00Z') / 86_400_000))
  ]);
  assert.equal(dayTags({ kind: KIND_DATE, start: '2026-01-01', end: '2026-12-31' }).length, 1);
  assert.deepEqual(dayTags({ kind: KIND_TIME, start: 86400, end: 172800 }), ['1']);
  assert.equal(dayTags({ kind: KIND_TIME, start: TIMED.start, end: TIMED.end }).length, 1);
});

test('buildUnsignedEvent refuses an event with no identity', () => {
  assert.throws(() => buildUnsignedEvent({ ...TIMED, d: '' }, 1), /needs a d and a title/);
  assert.throws(() => buildUnsignedEvent({ ...TIMED, kind: 1 }, 1), /not a calendar kind/);
  const unsigned = buildUnsignedEvent(TIMED, 1_700_000_000);
  assert.equal(unsigned.kind, KIND_TIME);
  assert.equal(unsigned.created_at, 1_700_000_000);
  assert.equal(unsigned.content, '');
});

test('the fingerprint ignores created_at and notices any tag change', () => {
  assert.equal(fingerprint(TIMED), fingerprint({ ...TIMED }));
  assert.notEqual(fingerprint(TIMED), fingerprint({ ...TIMED, title: 'Beginners Nite' }));
  assert.notEqual(fingerprint(TIMED), fingerprint({ ...TIMED, audiences: [] }));
});

test('an event with two ticket products carries two price tags', () => {
  const tags = buildEventTags({
    ...TIMED,
    prices: [
      { label: 'Rider pass', amount: '25', currency: 'GBP' },
      { label: 'Spectator', amount: '5.95', currency: 'GBP' }
    ],
    urls: ['https://example.invalid/rider', 'https://example.invalid/spectator']
  });
  assert.deepEqual(all(tags, 'price'), ['Rider pass|25|GBP', 'Spectator|5.95|GBP']);
  assert.deepEqual(all(tags, 'r'), ['https://example.invalid/rider', 'https://example.invalid/spectator']);
});

test('the diff separates new, changed, unchanged and withdrawn', () => {
  const other = { ...TIMED, d: 'example:one-off', series: null };
  const published = {
    [TIMED.d]: { fingerprint: fingerprint(TIMED), kind: KIND_TIME },
    'example:gone': { fingerprint: 'x', kind: KIND_DATE }
  };
  const diff = diffAgainstPublished([TIMED, other], published);
  assert.deepEqual(diff.unchanged.map((r) => r.canonical.d), [TIMED.d]);
  assert.deepEqual(diff.create.map((r) => r.canonical.d), ['example:one-off']);
  assert.deepEqual(diff.withdraw.map((r) => r.d), ['example:gone']);
  assert.equal(diff.update.length, 0);
});

test('a change to an event shows up as changed, not as new', () => {
  const published = { [TIMED.d]: { fingerprint: 'stale', kind: KIND_TIME } };
  const diff = diffAgainstPublished([TIMED], published);
  assert.equal(diff.create.length, 0);
  assert.deepEqual(diff.update.map((r) => r.canonical.d), [TIMED.d]);
});

test('a denied venue is suppressed and never sent', () => {
  const diff = diffAgainstPublished([TIMED], {}, { isDenied: (c) => c.spotId === 'classic:example' });
  assert.equal(diff.create.length, 0);
  assert.deepEqual(diff.suppressed.map((c) => c.d), [TIMED.d]);
});

// ---------------------------------------------- P1 #2a: a withdrawal holds on its own

test('a withdrawn d the venue still lists is neither created nor updated — the withdrawal is authoritative', () => {
  const published = {
    [TIMED.d]: { fingerprint: 'stale', kind: KIND_TIME, withdrawn: { at: 1_700_000_000, reason: 'coach off sick' } }
  };
  // This run's crawl still reads the session off the venue's own page — a
  // different fingerprint from what was withdrawn, exactly the "the venue's
  // site was never edited" case the finding describes — and no matching
  // denylist entry is modelled here at all (`isDenied` defaults to false).
  const diff = diffAgainstPublished([TIMED], published);
  assert.equal(diff.create.length, 0);
  assert.equal(diff.update.length, 0);
  assert.equal(diff.unchanged.length, 0);
  assert.equal(diff.withdraw.length, 0);
  assert.deepEqual(diff.stillListed.map((r) => r.canonical.d), [TIMED.d]);
});

// ---------------------------------------------- P1 #1: a crawl error never withdraws

test('diffAgainstPublished never withdraws an errored source’s entries, and reports them separately', () => {
  const publishedHealthy = { fingerprint: fingerprint(TIMED), kind: KIND_TIME, sourceId: TIMED.sourceId };
  const gone = { fingerprint: 'x', kind: KIND_DATE, sourceId: 'unit23' };
  const published = { [TIMED.d]: publishedHealthy, 'unit23:unit23:womens:2026-09-13': gone };

  const diff = diffAgainstPublished([TIMED], published, { erroredSources: new Set(['unit23']) });
  assert.deepEqual(diff.withdraw, []);
  assert.deepEqual(diff.suppressedErrors.map((r) => r.d), ['unit23:unit23:womens:2026-09-13']);
  // The healthy source is unaffected — still reported as unchanged, as ever.
  assert.deepEqual(diff.unchanged.map((r) => r.canonical.d), [TIMED.d]);
});

test('an automatic withdrawal a relay refused is republished when the venue lists it again', () => {
  const published = {
    [TIMED.d]: { fingerprint: fingerprint(TIMED), kind: KIND_TIME, withdrawn: { at: 1, reason: '', auto: true } }
  };
  const diff = diffAgainstPublished([TIMED], published);
  assert.deepEqual(diff.create.map((r) => r.canonical.d), [TIMED.d]);
  assert.equal(diff.stillListed.length, 0);
  // And while it stays unlisted it is not withdrawn a second time.
  assert.deepEqual(diffAgainstPublished([], published).withdraw, []);
});

// ---------------------------------------------- H9: most of a source's calendar at once

test('massWithdrawals flags a source losing most of its upcoming calendar, and ignores past dates', () => {
  const published = {};
  for (let i = 10; i < 16; i++) published[`a:${i}`] = { sourceId: 'unit23', date: `2026-09-${i}` };
  published['b:1'] = { sourceId: 'flo', date: '2026-09-20' };
  published['old:1'] = { sourceId: 'flo', date: '2026-09-01' };
  const today = '2026-09-08';
  const rows = (ds) => ds.map((d) => ({ d, ...published[d] }));

  // Four of unit23's six upcoming, plus a past occurrence ageing out.
  const flagged = massWithdrawals(rows(['a:10', 'a:11', 'a:12', 'a:13', 'old:1']), published, { today });
  assert.deepEqual(flagged.map((r) => r.sourceId), ['unit23', '*']);
  assert.deepEqual(flagged[0], { sourceId: 'unit23', live: 6, withdrawing: 4 });

  // Two of six is ordinary churn; a past occurrence alone is the window moving.
  assert.deepEqual(massWithdrawals(rows(['a:10', 'a:11']), published, { today }), []);
  assert.deepEqual(massWithdrawals(rows(['old:1']), published, { today }), []);
});

test('an entry with no sourceId (before this field existed) is still withdrawn normally', () => {
  const published = { 'example:gone': { fingerprint: 'x', kind: KIND_DATE } };
  const diff = diffAgainstPublished([], published, { erroredSources: new Set(['unit23']) });
  assert.deepEqual(diff.withdraw.map((r) => r.d), ['example:gone']);
});
