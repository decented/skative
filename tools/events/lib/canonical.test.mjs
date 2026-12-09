import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  eventId,
  expandPeriodic,
  foldCrossSourceDuplicates,
  hasLink,
  KIND_DATE,
  KIND_TIME,
  makeCoachingPredicate,
  makeExcluder,
  mergeTicketVariants,
  normaliseAll,
  occurrenceDates,
  seriesId,
  stripTicketType,
  ticketLabel,
  toCanonical
} from './canonical.mjs';
import { unixFromDateTime, UK_TZ } from './dates.mjs';
import { classifyType } from './classify.mjs';

const TODAY = '2026-09-08';

const RAW = {
  source: 'example',
  title: 'Beginners Night — skate and scooter',
  startDate: '2026-09-15',
  startTime: '18:00',
  endTime: '20:00',
  endDate: null,
  description: 'A coached session for first timers, ages 8+.',
  location: 'Example Skatepark, Someplace',
  url: 'https://example.invalid/beginners',
  sourceUrl: 'https://example.invalid/events',
  image: null,
  price: { label: 'Entry', amount: '8', currency: 'GBP' },
  seriesKey: null,
  rrule: null,
  confidence: 'structured'
};

test('occurrenceDates never looks backwards', () => {
  assert.deepEqual(occurrenceDates({ ...RAW, startDate: '2026-09-01' }, { today: TODAY }), []);
  assert.deepEqual(occurrenceDates(RAW, { today: TODAY }), ['2026-09-15']);
});

test('occurrenceDates keeps a multi-day event that has already started', () => {
  const raw = { ...RAW, startDate: '2026-09-05', endDate: '2026-09-12' };
  assert.deepEqual(occurrenceDates(raw, { today: TODAY }), ['2026-09-05']);
});

test('occurrenceDates stops at the eight-week horizon', () => {
  assert.deepEqual(occurrenceDates({ ...RAW, startDate: '2026-11-03' }, { today: TODAY }), ['2026-11-03']);
  assert.deepEqual(occurrenceDates({ ...RAW, startDate: '2026-11-04' }, { today: TODAY }), []);
});

test('an RRULE expands over the window and never before today', () => {
  const raw = { ...RAW, startDate: '2026-09-01', rrule: 'FREQ=WEEKLY;BYDAY=TU' };
  const dates = occurrenceDates(raw, { today: TODAY, windowDays: 28 });
  assert.deepEqual(dates, ['2026-09-08', '2026-09-15', '2026-09-22', '2026-09-29', '2026-10-06']);
});

// ---------------------------------------------------------------- §18f period

test('expandPeriodic steps from startDate by period, kept inside the window', () => {
  assert.deepEqual(
    expandPeriodic('2026-06-05', 28, '2026-09-08', '2026-11-03'),
    ['2026-09-25', '2026-10-23']
  );
  // The XC's "General Session" occupies weeks 2 and 4 of the same rotation —
  // two period-28 rows, phased a week apart, whose union is every 14 days.
  assert.deepEqual(
    [...expandPeriodic('2026-06-12', 28, '2026-09-08', '2026-11-03'), ...expandPeriodic('2026-06-26', 28, '2026-09-08', '2026-11-03')].sort(),
    ['2026-09-18', '2026-10-02', '2026-10-16', '2026-10-30']
  );
});

test('expandPeriodic never emits before the window, however old the anchor', () => {
  assert.deepEqual(expandPeriodic('2010-01-01', 7, '2026-09-08', '2026-09-22'), ['2026-09-11', '2026-09-18']);
});

test('expandPeriodic refuses a bad period rather than looping forever', () => {
  assert.deepEqual(expandPeriodic('2026-09-08', 0, '2026-09-08', '2026-10-08'), []);
  assert.deepEqual(expandPeriodic('2026-09-08', -7, '2026-09-08', '2026-10-08'), []);
  assert.deepEqual(expandPeriodic('not-a-date', 7, '2026-09-08', '2026-10-08'), []);
});

test('occurrenceDates expands a period the same way an RRULE would, without one', () => {
  const raw = { ...RAW, startDate: '2026-09-04', period: 14, rrule: null };
  assert.deepEqual(occurrenceDates(raw, { today: TODAY, windowDays: 28 }), ['2026-09-18', '2026-10-02']);
});

test('an RRULE, when both are somehow set, still wins over period', () => {
  const raw = { ...RAW, startDate: '2026-09-01', period: 3, rrule: 'FREQ=WEEKLY;BYDAY=TU' };
  assert.deepEqual(occurrenceDates(raw, { today: TODAY, windowDays: 14 }), ['2026-09-08', '2026-09-15', '2026-09-22']);
});

test('seriesId is §18a’s <source>:<venue>:<slug>', () => {
  assert.equal(seriesId({ ...RAW, seriesKey: 'example:ev-sld4' }, 'the-pioneer-club'), 'example:the-pioneer-club:ev-sld4');
  assert.equal(seriesId({ ...RAW, seriesKey: 'Beginners Night' }, 'example-park'), 'example:example-park:beginners-night');
  assert.equal(seriesId(RAW, 'example-park'), null);
});

test('the d tag is stable for a one-off and dated for an occurrence', () => {
  assert.equal(eventId(RAW, { series: null, date: '2026-09-15' }), 'example:beginners-night-skate-and-scooter-2026-09-15');
  assert.equal(eventId(RAW, { series: 'example:park:beginners', date: '2026-09-15' }), 'example:park:beginners:2026-09-15');
  // Same inputs, same id — a rerun must replace, not duplicate.
  assert.equal(
    eventId(RAW, { series: null, date: '2026-09-15' }),
    eventId({ ...RAW }, { series: null, date: '2026-09-15' })
  );
});

test('a timed event is 31923 with unix seconds and a zone', () => {
  const c = toCanonical(RAW, { date: '2026-09-15' });
  assert.equal(c.kind, KIND_TIME);
  assert.equal(c.start, unixFromDateTime('2026-09-15', '18:00', UK_TZ));
  assert.equal(c.end, unixFromDateTime('2026-09-15', '20:00', UK_TZ));
  assert.equal(c.tzid, 'Europe/London');
});

test('an all-day event is 31922 with dates and no zone', () => {
  const c = toCanonical({ ...RAW, startTime: null, endTime: null }, { date: '2026-09-15' });
  assert.equal(c.kind, KIND_DATE);
  assert.equal(c.start, '2026-09-15');
  assert.equal(c.end, null);
  assert.equal(c.tzid, null);
});

test('a multi-day all-day event ends the day after its last, as NIP-52 asks', () => {
  const c = toCanonical(
    { ...RAW, startTime: null, endTime: null, startDate: '2026-09-19', endDate: '2026-09-20' },
    { date: '2026-09-19' }
  );
  assert.equal(c.start, '2026-09-19');
  assert.equal(c.end, '2026-09-21');
});

test('a night that runs past midnight ends on the next day', () => {
  const c = toCanonical({ ...RAW, startTime: '22:00', endTime: '07:30' }, { date: '2026-10-30' });
  assert.equal(c.end - c.start, 9.5 * 3600);
});

test('classification comes off the title, and the venue fills the gap', () => {
  const c = toCanonical(RAW, { date: '2026-09-15', venue: { sports: ['bmx'] } });
  assert.deepEqual(c.sports, ['skate', 'scooter']);
  // The title says "Night" (session) but the description says "coached"
  // (lesson), and the shape of the event beats the time of day it runs.
  assert.equal(c.type, 'lesson');
  assert.deepEqual(c.audiences, ['beginners']);

  const silent = toCanonical({ ...RAW, title: 'Halloween All-Nighter', description: '' }, {
    date: '2026-10-30',
    venue: { sports: ['skate', 'scooter', 'bmx'] }
  });
  assert.deepEqual(silent.sports, ['skate', 'scooter', 'bmx']);
});

test('an unmatched venue keeps its location and gets no geohash', () => {
  const c = toCanonical(RAW, { date: '2026-09-15', venue: {} });
  assert.equal(c.location, 'Example Skatepark, Someplace');
  assert.equal(c.geohash, null);
  assert.equal(c.spotId, null);
  assert.equal(c.spotAddress, null);
});

test('the summary is capped and carries the link, per §18c', () => {
  const c = toCanonical({ ...RAW, description: 'word '.repeat(300) }, { date: '2026-09-15' });
  assert.ok(c.summary.length <= 300);
  assert.ok(c.summary.endsWith(RAW.url));
  // The venue's prose is never copied whole into content either — `summary`
  // is already the capped, link-carrying version, and content is that plus
  // the disclaimer line, never the raw description.
  assert.ok(c.description.startsWith(c.summary));
});

test('content ends with a Double-check line naming the host and the source url', () => {
  const c = toCanonical(RAW, { date: '2026-09-15' });
  assert.equal(c.source, RAW.sourceUrl);
  assert.ok(
    c.description.endsWith(`Double-check example.invalid for confirmation and details: ${RAW.sourceUrl}`)
  );
  // The line is the last thing in content, after a blank line from the summary.
  assert.equal(c.description.split('\n\n').at(-1), `Double-check example.invalid for confirmation and details: ${RAW.sourceUrl}`);
});

test('hasLink is true whenever a source or an r url survives, false for neither', () => {
  assert.equal(hasLink({ source: 'https://x.invalid/events', urls: [] }), true);
  assert.equal(hasLink({ source: null, urls: ['https://x.invalid/e/1'] }), true);
  assert.equal(hasLink({ source: null, urls: [] }), false);
  assert.equal(hasLink({}), false);
});

test('a phone number and email in the source text never reach title, summary or content', () => {
  const dirty = {
    ...RAW,
    title: 'Beginners Night — call 01623 559 494',
    description: 'A coached session, email info@example.invalid for more.'
  };
  const c = toCanonical(dirty, { date: '2026-09-15' });
  assert.equal(c.title, 'Beginners Night — call');
  assert.equal(c.summary.includes('info@example.invalid'), false);
  assert.equal(c.description.includes('01623 559 494'), false);
  assert.equal(c.description.includes('info@example.invalid'), false);
  assert.equal(c._piiStripped, 2);
});

test("a typeHint from the adapter wins over classifyType's own guess", () => {
  const c = toCanonical({ ...RAW, title: 'Community Event', description: '', typeHint: 'comp' }, { date: '2026-09-15' });
  assert.equal(c.type, 'comp');
  // Absent, classifyType still decides — the hint changes nothing by default.
  assert.equal(toCanonical(RAW, { date: '2026-09-15' }).type, classifyType(`${RAW.title} | ${RAW.description}`));
});

test('sportsHint and audienceHint from the adapter win over the generic classifier, blank falls through', () => {
  const c = toCanonical(
    { ...RAW, title: 'Summer Scooter Camp', description: '', sportsHint: ['scooter'], audienceHint: ['kids'] },
    { date: '2026-09-15' }
  );
  assert.deepEqual(c.sports, ['scooter']);
  assert.deepEqual(c.audiences, ['kids']);
  // Absent (or the table leaving a field blank, `[]`), the generic classifier
  // still decides — same "changes nothing by default" as typeHint above.
  const blank = toCanonical({ ...RAW, title: 'Scoot GB', description: '', sportsHint: [] }, { date: '2026-09-15' });
  assert.deepEqual(blank.sports, ['scooter']);
});

// ---------------------------------------------------------------- §21b: weather

test('toCanonical reads weather: dependent from the source’s own words, regardless of the venue or the source', () => {
  const c = toCanonical({ ...RAW, description: 'Outdoor coaching, weather permitting.' }, { date: '2026-09-15' });
  assert.equal(c.weather, 'dependent');
  assert.equal(toCanonical(RAW, { date: '2026-09-15' }).weather, null, 'no weather words, no coaching source: absent');
});

test('toCanonical defaults weather: dependent for a coaching source’s own event at a genuinely outdoor spot', () => {
  const outdoor = toCanonical(RAW, { date: '2026-09-15', venue: { kind: 'park', indoor: false }, isCoachingSource: true });
  assert.equal(outdoor.weather, 'dependent');

  // Not a coaching source: the venue being outdoor alone is not enough —
  // an ordinary park's own listing never guesses weather dependency.
  const notCoaching = toCanonical(RAW, { date: '2026-09-15', venue: { kind: 'park', indoor: false }, isCoachingSource: false });
  assert.equal(notCoaching.weather, null);

  // A coaching source, but the spot itself is indoor: no default.
  const indoor = toCanonical(RAW, { date: '2026-09-15', venue: { kind: 'indoor' }, isCoachingSource: true });
  assert.equal(indoor.weather, null);
});

// ---------------------------------------------------------------- §22: workshops

test('toCanonical puts a topic on a workshop and on nothing else', () => {
  const workshop = toCanonical(
    { ...RAW, title: 'Deck painting workshop', description: 'Bring a blank.' },
    { date: '2026-09-15' }
  );
  assert.equal(workshop.type, 'workshop');
  assert.equal(workshop.topic, 'art');

  // A `topic` on a jam would be a word about something the event is not, so
  // it is only ever looked for once the type says workshop.
  const jam = toCanonical({ ...RAW, title: 'Bowl jam', description: 'Deck painting after.' }, { date: '2026-09-15' });
  assert.equal(jam.type, 'jam');
  assert.equal(jam.topic, null);
});

test('toCanonical leaves an uncertain topic absent', () => {
  const c = toCanonical({ ...RAW, title: 'Skateboarding workshop', description: '' }, { date: '2026-09-15' });
  assert.equal(c.type, 'workshop');
  assert.equal(c.topic, null, '§22 never guesses a topic');
});

test('toCanonical reads funded_by whatever the type is', () => {
  // Funding is not a topic: a council-funded jam is as free as a
  // council-funded workshop.
  const jam = toCanonical(
    { ...RAW, title: 'Bowl jam', description: 'Free entry, funded by Sport England.' },
    { date: '2026-09-15' }
  );
  assert.equal(jam.type, 'jam');
  assert.equal(jam.fundedBy, 'Sport England');
  assert.equal(toCanonical(RAW, { date: '2026-09-15' }).fundedBy, null);
});

test('makeCoachingPredicate reads config.coachingCompany off the registry, nothing else', () => {
  const sourcesById = new Map([
    ['abc-skateboarding', { config: { coachingCompany: true } }],
    ['asylum-huthwaite', { config: {} }]
  ]);
  const isCoachingSource = makeCoachingPredicate(sourcesById);
  assert.equal(isCoachingSource({ source: 'abc-skateboarding' }), true);
  assert.equal(isCoachingSource({ source: 'asylum-huthwaite' }), false);
  assert.equal(isCoachingSource({ source: 'unknown' }), false);
});

test('normaliseAll threads isCoachingSource through to toCanonical for the right raw event only', () => {
  const parkRow = { ...RAW, source: 'abc-skateboarding', title: 'Group Coaching', description: '', sportsHint: ['skate'] };
  const otherRow = { ...RAW, source: 'other-source', title: 'Group Coaching', description: '', sportsHint: ['skate'] };
  const out = normaliseAll([parkRow, otherRow], {
    today: TODAY,
    resolveVenue: () => ({ kind: 'park', indoor: false }),
    isCoachingSource: (raw) => raw.source === 'abc-skateboarding'
  });
  assert.equal(out.find((c) => c.sourceId === 'abc-skateboarding').weather, 'dependent');
  assert.equal(out.find((c) => c.sourceId === 'other-source').weather, null);
});

test('normaliseAll deduplicates by d, keeping the better-evidenced row', () => {
  const structured = { ...RAW, confidence: 'structured', title: 'Autumn Jam', startTime: null, endTime: null };
  const inferred = { ...structured, confidence: 'inferred', description: 'from a blog post' };
  const out = normaliseAll([inferred, structured], { today: TODAY, resolveVenue: () => ({}) });
  assert.equal(out.length, 1);
  assert.equal(out[0].confidence, 'structured');
});

// ------------------------------------------- cross-source dedup (review round 6, P2)

test('foldCrossSourceDuplicates folds two sources’ copies of the same event to the higher-confidence one', () => {
  const venue = { spotId: 'classic:example', geohash: 'gcrd9mu5' };
  const fromVenue = toCanonical({ ...RAW, source: 'venue-page', confidence: 'structured' }, { date: '2026-09-15', venue });
  const fromBlog = toCanonical(
    { ...RAW, source: 'shop-blog', confidence: 'inferred', title: 'Beginners Night – Skate & Scooter!' },
    { date: '2026-09-15', venue }
  );
  assert.notEqual(fromVenue.d, fromBlog.d, 'different sources never collide on d');

  const { kept, folds } = foldCrossSourceDuplicates([fromVenue, fromBlog]);
  assert.deepEqual(kept.map((c) => c.d), [fromVenue.d]);
  assert.deepEqual(folds, [{ loser: fromBlog.d, winner: fromVenue.d, winnerSource: 'venue-page' }]);
});

test('foldCrossSourceDuplicates leaves two same-titled events with no place to anchor on alone', () => {
  const a = toCanonical({ ...RAW, source: 'venue-page', confidence: 'structured' }, { date: '2026-09-15', venue: {} });
  const b = toCanonical({ ...RAW, source: 'shop-blog', confidence: 'inferred' }, { date: '2026-09-15', venue: {} });
  const { kept, folds } = foldCrossSourceDuplicates([a, b]);
  assert.equal(kept.length, 2);
  assert.deepEqual(folds, []);
});

test('foldCrossSourceDuplicates keeps the already-published copy, even when the other source ranks higher', () => {
  const venue = { spotId: 'classic:example', geohash: 'gcrd9mu5' };
  const fromVenue = toCanonical({ ...RAW, source: 'venue-page', confidence: 'structured' }, { date: '2026-09-15', venue });
  const fromBlog = toCanonical(
    { ...RAW, source: 'shop-blog', confidence: 'inferred', title: 'Beginners Night – Skate & Scooter!' },
    { date: '2026-09-15', venue }
  );

  // Last week only the blog's (lower-confidence) copy had ever been
  // published — a second, better-evidenced source turning up this run must
  // not withdraw the one that is actually live.
  const { kept, folds } = foldCrossSourceDuplicates([fromVenue, fromBlog], {
    publishedIds: new Set([fromBlog.d])
  });
  assert.deepEqual(kept.map((c) => c.d), [fromBlog.d]);
  assert.deepEqual(folds, [{ loser: fromVenue.d, winner: fromBlog.d, winnerSource: 'shop-blog' }]);
});

test('normaliseAll sorts by date and expands a series into one event a week', () => {
  const series = {
    ...RAW,
    startDate: '2026-09-01',
    rrule: 'FREQ=WEEKLY;BYDAY=TU',
    seriesKey: 'example:beginners-night'
  };
  const out = normaliseAll([series], {
    today: TODAY,
    windowDays: 21,
    resolveVenue: () => ({ slug: 'example-park' })
  });
  assert.deepEqual(out.map((c) => c.date), ['2026-09-08', '2026-09-15', '2026-09-22', '2026-09-29']);
  assert.deepEqual(new Set(out.map((c) => c.series)), new Set(['example:example-park:beginners-night']));
  assert.equal(out[0].d, 'example:example-park:beginners-night:2026-09-08');
});

// ------------------------------------------------- ticket variants (§18c)

const RIDER = {
  ...RAW,
  title: '24TH ANNIVERSARY EVENT – RIDER PASS',
  startDate: '2026-09-19',
  startTime: '10:30',
  endTime: '19:00',
  seriesKey: null,
  url: 'https://example.invalid/events/anniversary-rider-pass/',
  price: { label: 'Entry', amount: '25', currency: 'GBP' }
};
const SPECTATOR = {
  ...RIDER,
  title: '24TH ANNIVERSARY EVENT – SPECTATOR PASS',
  url: 'https://example.invalid/events/anniversary-spectator-pass/',
  price: { label: 'Entry', amount: '5.95', currency: 'GBP' }
};

test('stripTicketType removes a ticket segment and leaves everything else alone', () => {
  assert.deepEqual(stripTicketType('24TH ANNIVERSARY EVENT – RIDER PASS'), {
    title: '24TH ANNIVERSARY EVENT',
    ticket: 'RIDER PASS'
  });
  assert.deepEqual(stripTicketType('SPECTATOR – HALLOWEEN ALL-NIGHTER 2026'), {
    title: 'HALLOWEEN ALL-NIGHTER 2026',
    ticket: 'SPECTATOR'
  });
  // A hyphenated word is one word: ALL-NIGHTER must survive whole.
  assert.deepEqual(stripTicketType('HALLOWEEN ALL-NIGHTER 2026'), {
    title: 'HALLOWEEN ALL-NIGHTER 2026',
    ticket: null
  });
  assert.deepEqual(stripTicketType('Skate Party - 1 hr 45 mins'), {
    title: 'Skate Party - 1 hr 45 mins',
    ticket: null
  });
  // A title that is nothing but ticket words is not stripped to nothing.
  assert.deepEqual(stripTicketType('Rider pass – Spectator pass'), {
    title: 'Rider pass – Spectator pass',
    ticket: null
  });
});

test('ticketLabel names the price after the product it came from', () => {
  assert.equal(ticketLabel('RIDER PASS'), 'Rider pass');
  assert.equal(ticketLabel('SPECTATOR'), 'Spectator');
  assert.equal(ticketLabel(null), 'Entry');
});

test('two tickets for one evening merge into one event with both links and prices', () => {
  const merged = mergeTicketVariants([RIDER, SPECTATOR]);
  assert.equal(merged.length, 1);
  assert.equal(merged[0].title, '24TH ANNIVERSARY EVENT');
  assert.deepEqual(merged[0].urls, [RIDER.url, SPECTATOR.url]);
  assert.deepEqual(merged[0].prices, [
    { label: 'Rider pass', amount: '25', currency: 'GBP' },
    { label: 'Spectator pass', amount: '5.95', currency: 'GBP' }
  ]);
});

test('the rider-facing variant wins, whichever order they arrive in', () => {
  for (const order of [[RIDER, SPECTATOR], [SPECTATOR, RIDER]]) {
    const [merged] = mergeTicketVariants(order);
    assert.equal(merged.url, RIDER.url, 'the rider’s own page is the event’s link');
    assert.equal(merged.prices[0].label, 'Rider pass');
  }
});

test('the merged d is stable, and is the one a rerun replaces', () => {
  const of = (rows) =>
    normaliseAll(rows, { today: '2026-09-08', resolveVenue: () => ({}) }).map((c) => c.d);
  assert.deepEqual(of([RIDER, SPECTATOR]), of([SPECTATOR, RIDER]));
  assert.deepEqual(of([RIDER, SPECTATOR]), ['example:24th-anniversary-event-2026-09-19']);
});

test('a pair merges even when only one half names a ticket type', () => {
  // Adrenaline Alley's Halloween pair is "HALLOWEEN ALL-NIGHTER 2026" and
  // "SPECTATOR – HALLOWEEN ALL-NIGHTER 2026". Gating group membership on
  // carrying a ticket segment left the plain-titled half on its own.
  const plain = { ...RIDER, title: 'HALLOWEEN ALL-NIGHTER 2026', url: 'https://example.invalid/e/halloween' };
  const spectator = {
    ...RIDER,
    title: 'SPECTATOR – HALLOWEEN ALL-NIGHTER 2026',
    url: 'https://example.invalid/e/halloween-spectator',
    price: { label: 'Entry', amount: '5.95', currency: 'GBP' }
  };
  for (const order of [[plain, spectator], [spectator, plain]]) {
    const merged = mergeTicketVariants(order);
    assert.equal(merged.length, 1, 'one event, two products');
    assert.equal(merged[0].title, 'HALLOWEEN ALL-NIGHTER 2026');
    assert.equal(merged[0].url, plain.url);
    assert.deepEqual(new Set(merged[0].urls), new Set([plain.url, spectator.url]));
  }
});

test('two events that merely share a day are not merged', () => {
  const other = { ...RIDER, title: 'A COMPLETELY DIFFERENT JAM – RIDER PASS', url: 'https://example.invalid/e/other' };
  assert.equal(mergeTicketVariants([RIDER, other]).length, 2);
});

test('M22: two sessions of the same title on the same day, at different times, stay two events', () => {
  const morning = { ...RIDER, title: 'Beginners', startTime: '10:00', endTime: '12:00', url: 'https://example.invalid/e/am' };
  const afternoon = { ...morning, startTime: '14:00', endTime: '16:00', url: 'https://example.invalid/e/pm' };
  assert.equal(mergeTicketVariants([morning, afternoon]).length, 2);

  const canonicals = normaliseAll([morning, afternoon], { today: '2026-09-08', resolveVenue: () => ({}) });
  assert.equal(canonicals.length, 2);
  assert.deepEqual(canonicals.map((c) => c.d).sort(), [
    'example:beginners-2026-09-19',
    'example:beginners-2026-09-19-1400'
  ]);
  // The same session seen twice is still one.
  assert.equal(normaliseAll([morning, { ...morning }], { today: '2026-09-08', resolveVenue: () => ({}) }).length, 1);
});

test('a series occurrence is never merged', () => {
  const weekly = { ...RIDER, seriesKey: 'adrenaline-alley:weekly', title: 'Weekly Night – RIDER PASS' };
  const merged = mergeTicketVariants([weekly, { ...weekly, url: 'https://example.invalid/e/2' }]);
  assert.equal(merged.length, 2);
});

test('prices reach the canonical event as a repeatable list', () => {
  const [canonical] = normaliseAll([RIDER, SPECTATOR], { today: '2026-09-08', resolveVenue: () => ({}) });
  assert.equal(canonical.prices.length, 2);
  assert.equal(canonical.urls.length, 2);
});

// ------------------------------------------------- per-source exclude (§18c)

test('a source’s exclude pattern drops what is not an event at all', () => {
  const isExcluded = makeExcluder(
    new Map([['pioneer-stalbans', { config: { exclude: 'skate party|birthday' } }]])
  );
  assert.equal(isExcluded({ source: 'pioneer-stalbans', title: 'Skate Party - 1 hr 45 mins' }), true);
  assert.equal(isExcluded({ source: 'pioneer-stalbans', title: 'Birthday Party' }), true);
  assert.equal(isExcluded({ source: 'pioneer-stalbans', title: 'Shrednesday (Skateboard Only 16+)' }), false);
  // The pattern belongs to one source and never leaks to another.
  assert.equal(isExcluded({ source: 'unit23', title: 'Skate Party' }), false);
  assert.equal(makeExcluder(new Map())({ source: 'x', title: 'anything' }), false);
});

test('normaliseAll honours the excluder before anything else happens', () => {
  const party = { ...RIDER, title: 'Skate Party - 1 hr 45 mins', url: 'https://example.invalid/e/party' };
  const out = normaliseAll([RIDER, party], {
    today: '2026-09-08',
    resolveVenue: () => ({}),
    isExcluded: (raw) => /skate party/i.test(raw.title)
  });
  assert.deepEqual(out.map((c) => c.title), ['24TH ANNIVERSARY EVENT']);
});
