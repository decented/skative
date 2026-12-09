// The seams between the pure layers: the venue resolver, the denylist, the
// deletion builder, and crawl.mjs's promise that one bad source never costs
// the run the rest.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { crawlSource, parseArgs as parseCrawlArgs, rawResultToWrite } from './crawl.mjs';
import { loadRaw, makeDenyPredicate, makeResolver, parseArgs as parseNormaliseArgs } from './normalise.mjs';
import { addressOf, buildDeletion, CALENDAR_RELAYS, DELETION_KIND } from './nostr.mjs';
import { describe, parseArgs as parsePublishArgs, printDiff, readJson as readPublishJson } from './publish.mjs';
import { normaliseAll } from './lib/canonical.mjs';
import { diffAgainstPublished, fingerprint } from './lib/tags.mjs';

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), 'fixtures');
const SPOTS = JSON.parse(readFileSync(join(FIXTURES, 'spots.json'), 'utf8')).spots;

const RAW = {
  source: 'adrenaline-alley',
  title: 'Halloween All-Nighter',
  startDate: '2026-10-30',
  startTime: '22:00',
  endTime: '07:30',
  endDate: null,
  description: 'An all-nighter.',
  location: 'Adrenaline Alley, Corby',
  lat: null,
  lon: null,
  url: 'https://www.adrenalinealley.co.uk/events/halloween-all-nighter-2026/',
  sourceUrl: 'https://www.adrenalinealley.co.uk/events/',
  image: null,
  price: null,
  seriesKey: null,
  rrule: null,
  confidence: 'html'
};

// ---------------------------------------------------------------- resolver

// RAW's "Adrenaline Alley, Corby" names a town, so it is confirmed by its
// geocode (H10); this is where Nominatim puts Corby's.
const CORBY = async () => ({ lat: 52.503, lon: -0.6427 });

test('the resolver matches the catalogue and takes its geohash and sports', async () => {
  const resolve = makeResolver({ spots: SPOTS, cache: {}, geocode: CORBY });
  const venue = await resolve(RAW);
  assert.equal(venue.spotId, 'classic:adrenaline-alley-corby');
  assert.equal(venue.geohash, 'gcrd9mu5');
  assert.deepEqual(venue.sports, ['skate', 'scooter', 'bmx']);
  assert.equal(venue.matchedBy, 'name+geocode');

  const bare = await makeResolver({ spots: SPOTS, cache: {}, geocode: null })({ ...RAW, location: 'Adrenaline Alley' });
  assert.equal(bare.spotId, 'classic:adrenaline-alley-corby');
  assert.equal(bare.matchedBy, 'name');
});

test('H10: a name with a town is confirmed by its geocode, and refused when that puts it elsewhere', async () => {
  const spots = [
    ...SPOTS,
    { id: 'osm:way:156945458', name: 'Woodside Skate Park', geohash: 'gcnbsy8f', lat: 50.749089, lon: -1.547873, sports: ['skate'] },
    { id: 'osm:the-house', name: 'The House', geohash: 'gcqrv000', lat: 53.38, lon: -1.47, sports: ['skate'] }
  ];
  const cache = {};
  const watford = async () => ({ lat: 51.6565, lon: -0.3903 });
  const resolve = makeResolver({ spots, cache, geocode: watford });

  const woodside = await resolve({ ...RAW, location: 'Woodside Skate Park, Watford' });
  assert.equal(woodside.spotId, undefined, 'the Woodside in Hampshire is not the one in Watford');
  assert.equal(woodside.matchedBy, 'geocode');

  const school = await resolve({ ...RAW, location: 'York House School, Rickmansworth' });
  assert.equal(school.spotId, undefined, 'not The House in Sheffield');

  // Without a geocoder neither is pinned on a spot by name alone.
  const offline = makeResolver({ spots, cache: {}, geocode: null });
  assert.equal((await offline({ ...RAW, location: 'Woodside Skate Park, Watford' })).spotId, undefined);
  assert.equal((await offline({ ...RAW, location: 'York House School' })).spotId, undefined);

  // A cached geocode that does land at the spot confirms it.
  const near = makeResolver({ spots, cache: {}, geocode: async () => ({ lat: 50.7491, lon: -1.5479 }) });
  assert.equal((await near({ ...RAW, location: 'Woodside Skate Park, Lymington' })).spotId, 'osm:way:156945458');
});

test('a seeded spot with no author publishes `spot` and no `a`', async () => {
  // §18b: `a` is the spot record's coordinate, and the seeds carry no pubkey
  // to build one from. An `a` pointing at nothing would be worse than none.
  const resolve = makeResolver({ spots: SPOTS, cache: {}, geocode: CORBY });
  const venue = await resolve(RAW);
  assert.equal(venue.spotAddress, null);

  const withAuthor = makeResolver({
    spots: SPOTS.map((s) => ({ ...s, pubkey: 'a'.repeat(64) })),
    cache: {},
    geocode: CORBY
  });
  assert.equal((await withAuthor(RAW)).spotAddress, `30581:${'a'.repeat(64)}:classic:adrenaline-alley-corby`);
});

test('§21b: the resolver carries a matched spot’s own kind and indoor through, for isOutdoorSpot', async () => {
  const resolve = makeResolver({ spots: SPOTS, cache: {}, geocode: CORBY });
  const indoor = await resolve(RAW); // "Adrenaline Alley" — kind: 'indoor'
  assert.equal(indoor.kind, 'indoor');

  const outdoor = await resolve({ ...RAW, location: 'Someplace Skatepark' }); // kind: 'park'
  assert.equal(outdoor.kind, 'park');
  assert.equal(outdoor.indoor, undefined, 'the fixture names no indoor field for this one — isOutdoorSpot treats that as not indoor');
});

test('an unmatched venue is geocoded once, and the answer is cached', async () => {
  const cache = {};
  let calls = 0;
  const geocode = async () => {
    calls++;
    return { lat: 51.5, lon: -0.1 };
  };
  const resolve = makeResolver({ spots: SPOTS, cache, geocode });
  const raw = { ...RAW, location: 'A Park Nobody Has Seeded, London N1 1AA' };

  const first = await resolve(raw);
  const second = await resolve(raw);
  assert.equal(calls, 1, 'the second look-up comes from venues.json');
  assert.equal(first.geohash, second.geohash);
  assert.equal(first.spotId, undefined);
  assert.equal(Object.keys(cache).length, 1);
});

test('a venue that cannot be geocoded keeps its location and gets no g tag', async () => {
  const cache = {};
  const resolve = makeResolver({ spots: SPOTS, cache, geocode: async () => null });
  const venue = await resolve({ ...RAW, location: 'Somewhere Unfindable' });
  assert.equal(venue.geohash, null);
  assert.equal(venue.matchedBy, 'ungeocodable');
  assert.equal(cache[Object.keys(cache)[0]], null, 'a miss is cached too, so it is not retried every morning');
});

test('a source may pin its venue slug, so an address edit never rewrites a series id', async () => {
  const pinned = makeResolver({
    spots: SPOTS,
    cache: {},
    geocode: null,
    sourcesById: new Map([['x', { config: { location: 'Somewhere Long And Fussy, With A Postcode AL3 5AY', venueSlug: 'the-pioneer-club' } }]])
  });
  const venue = await pinned({ ...RAW, source: 'x', location: null });
  assert.equal(venue.slug, 'the-pioneer-club');
});

test('the resolver falls back to the source config’s own venue name', async () => {
  const resolve = makeResolver({
    spots: SPOTS,
    cache: {},
    geocode: null,
    sourcesById: new Map([['rampworx', { config: { venue: 'Rampworx Skatepark' } }]])
  });
  const venue = await resolve({ ...RAW, source: 'rampworx', location: null });
  assert.equal(venue.spotId, 'osm:way:111');
});

test('with --no-geocode nothing is looked up and nothing is invented', async () => {
  const resolve = makeResolver({ spots: SPOTS, cache: {}, geocode: null });
  const venue = await resolve({ ...RAW, location: 'A Park Nobody Has Seeded' });
  assert.equal(venue.geohash, null);
  assert.equal(venue.matchedBy, 'not geocoded');
});

// ---------------------------------------------------------------- denylist

test('the denylist matches by spot id, source id or venue name', () => {
  const isDenied = makeDenyPredicate({
    venues: ['adrenaline alley, corby'],
    spotIds: ['osm:way:111'],
    sourceIds: ['slamcity']
  });
  assert.equal(isDenied({ location: 'Adrenaline  Alley, Corby!' }), true, 'punctuation and case do not matter');
  assert.equal(isDenied({ spotId: 'osm:way:111' }), true);
  assert.equal(isDenied({ sourceId: 'slamcity' }), true);
  assert.equal(isDenied({ location: 'Unit 23', sourceId: 'unit23' }), false);
});

test('an empty denylist denies nothing', () => {
  const isDenied = makeDenyPredicate({ venues: [], spotIds: [], sourceIds: [] });
  assert.equal(isDenied({ location: 'Anywhere', sourceId: 'x', spotId: 'y' }), false);
  assert.equal(makeDenyPredicate(undefined)({ location: 'Anywhere' }), false);
});

// ---------------------------------------------------------------- deletions

test('a withdrawal is a kind 5 addressed by coordinate, not by event id', () => {
  const deletion = buildDeletion({
    addresses: [addressOf(31923, 'b'.repeat(64), 'example:a'), addressOf(31922, 'b'.repeat(64), 'example:b')],
    kinds: [31923, 31922],
    reason: 'gone',
    createdAt: 1_700_000_000
  });
  assert.equal(deletion.kind, DELETION_KIND);
  assert.deepEqual(deletion.tags.filter((t) => t[0] === 'a').map((t) => t[1]), [
    `31923:${'b'.repeat(64)}:example:a`,
    `31922:${'b'.repeat(64)}:example:b`
  ]);
  assert.deepEqual(deletion.tags.filter((t) => t[0] === 'k').map((t) => t[1]), ['31922', '31923']);
  assert.equal(deletion.content, 'gone');
});

test('buildDeletion refuses to withdraw nothing', () => {
  assert.throws(() => buildDeletion({ addresses: [], kinds: [], createdAt: 1 }), /at least one address/);
  assert.throws(() => buildDeletion({ addresses: ['a'], kinds: [1] }), /createdAt required/);
});

test('the relay set is §18c’s, with the project’s own relay first', () => {
  assert.deepEqual(CALENDAR_RELAYS, ['wss://relay.trotters.cc', 'wss://nos.lol', 'wss://relay.damus.io']);
});

// ---------------------------------------------------------------- crawl

test('crawlSource never throws, whatever the adapter does', async () => {
  const result = await crawlSource(
    { id: 'broken', name: 'Broken', adapter: 'rss', config: { url: 'https://x.invalid/f' } },
    {
      fetcher: {
        fetch: async () => {
          throw new Error('DNS is having a day');
        }
      }
    }
  );
  assert.deepEqual(result.events, []);
  assert.match(result.error, /DNS is having a day/);
});

test('crawlSource reports an adapter that does not exist rather than crashing', async () => {
  const result = await crawlSource({ id: 'x', adapter: 'telepathy', config: {} }, { fetcher: { fetch: async () => ({}) } });
  assert.match(result.error, /no such adapter/);
});

test('crawlSource no longer threads consent into a fetch — §18g made it a record, not a gate', async () => {
  const seen = [];
  const fetcher = { fetch: async (url, options) => (seen.push(options), { body: null, status: 0, note: 'stub' }) };

  await crawlSource(
    { id: 'b', adapter: 'jsonld', config: { url: 'https://x.invalid/e' }, consent: { by: 'x', on: '2026-09-01', how: 'email' } },
    { fetcher }
  );
  assert.equal(seen[0].consent, undefined);
  assert.equal(seen[0].sourceId, 'b');
});

// --------------------------------------- P1: a failed crawl keeps last run's events

test('rawResultToWrite keeps the previous run’s events when this run errored', () => {
  const previous = { id: 'unit23', adapter: 'html', events: [{ title: 'Womens Night' }], rejected: [], notes: [], openingHours: [], error: null, crawledAt: '2026-09-01T18:00:00.000Z' };
  const failed = { id: 'unit23', adapter: 'html', events: [], rejected: [], notes: [], openingHours: [], error: 'DNS is having a day' };

  const toWrite = rawResultToWrite(failed, previous);
  assert.deepEqual(toWrite.events, previous.events);
  assert.equal(toWrite.error, 'DNS is having a day', 'the new error is still recorded');
  assert.equal(toWrite.staleSince, previous.crawledAt);
});

test('rawResultToWrite does not resurrect events from before an error streak started', () => {
  const previousAlsoErrored = { id: 'unit23', events: [{ title: 'Stale' }], error: 'already broken last time' };
  const failed = { id: 'unit23', events: [], error: 'DNS is having a day' };
  assert.deepEqual(rawResultToWrite(failed, previousAlsoErrored), failed);
  assert.deepEqual(rawResultToWrite(failed, null), failed, 'no previous run at all');
});

test('rawResultToWrite leaves a healthy result exactly alone', () => {
  const result = { id: 'unit23', events: [{ title: 'Womens Night' }], error: null };
  assert.equal(rawResultToWrite(result, { events: [{ title: 'stale' }], error: null }), result);
});

test('a source whose crawl fails never gets its previously-published calendar withdrawn, and a healthy source’s diff is unaffected', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'skative-pipeline-raw-'));
  try {
    const healthyRaw = { ...RAW, source: 'healthy', title: 'Healthy Session' };
    const failedRaw = { ...RAW, source: 'unit23', title: 'Unit23 Womens Night' };

    // crawlSource never throws (the contract the test above this one already
    // covers) — a DNS blip comes back as `events: []` plus an `error`.
    const failedResult = await crawlSource(
      { id: 'unit23', adapter: 'rss', config: { url: 'https://unit23.invalid/feed' } },
      { fetcher: { fetch: async () => { throw new Error('DNS is having a day'); } } }
    );
    assert.deepEqual(failedResult.events, []);
    assert.match(failedResult.error, /DNS is having a day/);

    writeFileSync(join(dir, 'healthy.json'), JSON.stringify({ id: 'healthy', adapter: 'jsonld', events: [healthyRaw], error: null }));
    writeFileSync(join(dir, 'unit23.json'), JSON.stringify({ id: 'unit23', adapter: 'rss', events: failedResult.events, error: failedResult.error }));

    const { events: raw, perSource } = loadRaw(dir);
    const erroredSources = new Set(perSource.filter((s) => s.error).map((s) => s.id));
    assert.deepEqual([...erroredSources], ['unit23']);

    // This run: only the healthy source produced anything.
    const canonicals = normaliseAll(raw, { today: '2026-09-08', resolveVenue: () => ({}) });
    const healthyCanonical = canonicals.find((c) => c.sourceId === 'healthy');
    assert.ok(healthyCanonical);
    assert.equal(canonicals.find((c) => c.sourceId === 'unit23'), undefined);

    // Last week's `--publish` had both sources live.
    const [unit23Canonical] = normaliseAll([failedRaw], { today: '2026-09-08', resolveVenue: () => ({}) });
    const published = {
      [healthyCanonical.d]: { fingerprint: fingerprint(healthyCanonical), kind: healthyCanonical.kind, sourceId: 'healthy' },
      [unit23Canonical.d]: { fingerprint: fingerprint(unit23Canonical), kind: unit23Canonical.kind, sourceId: 'unit23' }
    };

    const diff = diffAgainstPublished(canonicals, published, { erroredSources });
    assert.deepEqual(diff.withdraw, [], 'a crawl error must never withdraw the venue’s calendar');
    assert.deepEqual(diff.suppressedErrors.map((r) => r.d), [unit23Canonical.d]);
    assert.deepEqual(diff.unchanged.map((r) => r.canonical.d), [healthyCanonical.d], 'the healthy source’s diff is unaffected');

    // P3: the suppressed row still carries enough for the owner to eyeball —
    // printDiff shows it rather than silently dropping it.
    const lines = [];
    printDiff(diff, (line) => lines.push(line));
    assert.ok(lines.some((l) => l.includes('crawl failed')));
    assert.ok(lines.some((l) => l.includes(unit23Canonical.d)));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

// --------------------------------------- P3: withdrawal rows show title/date

test('printDiff shows a withdrawal’s title and date, and falls back to the bare d for an old entry with neither', () => {
  const withTitle = { d: 'unit23:unit23:womens:2026-09-13', title: 'Womens Night', date: '2026-09-13', kind: 31923 };
  const bareOld = { d: 'unit23:unit23:beginners:2026-09-06', kind: 31923 };

  const lines = [];
  printDiff({ create: [], update: [], unchanged: [], suppressed: [], suppressedErrors: [], stillListed: [], withdraw: [withTitle, bareOld] }, (l) => lines.push(l));

  const body = lines.join('\n');
  assert.ok(body.includes('Womens Night'), 'title carried through');
  assert.ok(body.includes('2026-09-13'), 'date carried through');
  assert.ok(body.includes(bareOld.d), 'an entry with neither falls back to the bare d');
});

// ---------------------------------------------------------------- arguments

test('the three entry points parse their own flags', () => {
  assert.equal(parseCrawlArgs(['--source', 'unit23']).source, 'unit23');
  assert.equal(parseCrawlArgs(['--include-disabled']).includeDisabled, true);
  assert.throws(() => parseCrawlArgs(['--nonsense']), /unknown argument/);

  assert.equal(parseNormaliseArgs(['--no-geocode']).geocode, false);
  assert.equal(parseNormaliseArgs(['--today', '2026-09-08']).today, '2026-09-08');

  const publishArgs = parsePublishArgs(['--dry-run', '--relay', 'wss://a.invalid']);
  assert.equal(publishArgs.dryRun, true);
  assert.equal(publishArgs.publish, false);
  assert.deepEqual(publishArgs.relays, ['wss://a.invalid']);
  assert.equal(publishArgs.pace, 350); // DEFAULT_PACE_MS
  assert.equal(publishArgs.resendMissing, false);

  assert.equal(parsePublishArgs(['--pace', '1000']).pace, 1000);
  assert.equal(parsePublishArgs(['--resend-missing']).resendMissing, true);
  assert.throws(() => parsePublishArgs(['--pace', 'soon']), /non-negative number/);
  assert.throws(() => parsePublishArgs(['--pace', '-1']), /non-negative number/);

  // §18i.1's `--withdraw`: greedy, so a venue pulling three of Saturday's
  // sessions is one flag, and repeatable for anyone who prefers it spelled out.
  const pull = parsePublishArgs([
    '--withdraw',
    'a:b:c:2026-09-12',
    'https://unit23.co.uk/whats-on',
    '--reason',
    'coach off sick',
    '--publish'
  ]);
  assert.deepEqual(pull.withdraw, ['a:b:c:2026-09-12', 'https://unit23.co.uk/whats-on']);
  assert.equal(pull.reason, 'coach off sick');
  assert.equal(pull.publish, true);
  assert.deepEqual(
    parsePublishArgs(['--withdraw', 'a:b:c:2026-09-12', '--withdraw', 'd:e:f:2026-09-13']).withdraw,
    ['a:b:c:2026-09-12', 'd:e:f:2026-09-13']
  );
  assert.deepEqual(parsePublishArgs(['--dry-run']).withdraw, []);
  // The one that mattered: `--withdraw --publish` with the `d` missing used
  // to fall through to an ordinary publish of the whole calendar, because an
  // empty `withdraw` looks exactly like a run that never asked to withdraw.
  assert.throws(() => parsePublishArgs(['--withdraw', '--publish']), /withdrew nothing/);
  assert.throws(() => parsePublishArgs(['--withdraw']), /withdrew nothing/);
  assert.throws(
    () => parsePublishArgs(['--withdraw', 'a:b:c:2026-09-12', '--resend-missing']),
    /two different runs/
  );

  // §18i.1's morning-after flag: the kind 5s one relay refused, sent again.
  assert.equal(parsePublishArgs(['--resend-withdrawals']).resendWithdrawals, true);
  assert.equal(parsePublishArgs(['--dry-run']).resendWithdrawals, false);
  assert.throws(
    () => parsePublishArgs(['--resend-withdrawals', '--resend-missing']),
    /two different runs/
  );
  assert.throws(
    () => parsePublishArgs(['--withdraw', 'a:b:c:2026-09-12', '--resend-withdrawals']),
    /two different runs/
  );
});

test('describe writes the one line the owner eyeballs', () => {
  const [canonical] = normaliseAll([RAW], {
    today: '2026-09-08',
    resolveVenue: () => ({ spotId: 'classic:adrenaline-alley-corby', geohash: 'gcrd9mu5', sports: ['skate'] })
  });
  const line = describe(canonical);
  assert.match(line, /^2026-10-30 \(timed\) Halloween All-Nighter/);
  assert.match(line, /spot classic:adrenaline-alley-corby/);
});

// --------------------------------------- H9: a soft crawl failure is an error

test('crawlSource reads an HTTP error that left an adapter with nothing as an error, not an empty venue', async () => {
  const result = await crawlSource(
    { id: 'unit23', adapter: 'jsonld', config: { url: 'https://unit23.invalid/events' } },
    { fetcher: { fetch: async () => ({ body: null, status: 503, note: 'HTTP 503' }) } }
  );
  assert.deepEqual(result.events, []);
  assert.match(result.error, /could not be read/);
  assert.match(result.error, /HTTP 503/);
});

test('crawlSource reads an adapter’s own unread count (a browser, the model) the same way', async () => {
  const result = await crawlSource(
    { id: 'x', adapter: 'llm', config: { url: 'https://x.invalid/' } },
    { env: {}, fetcher: { fetch: async () => ({ body: '<p>x</p>', status: 200 }) } }
  );
  assert.deepEqual(result.events, []);
  assert.match(result.error, /could not be read/);
});

test('crawlSource leaves a page that read fine and listed nothing as no error', async () => {
  const result = await crawlSource(
    { id: 'unit23', adapter: 'jsonld', config: { url: 'https://unit23.invalid/events' } },
    { fetcher: { fetch: async () => ({ body: '<html><body>Nothing on</body></html>', status: 200, note: null }) } }
  );
  assert.deepEqual(result.events, []);
  assert.equal(result.error, null);
});

test('loadRaw refuses a missing or empty raw directory rather than reading it as "nothing listed"', () => {
  const dir = mkdtempSync(join(tmpdir(), 'skative-raw-empty-'));
  try {
    assert.throws(() => loadRaw(join(dir, 'typo')), /no raw crawl output/);
    assert.throws(() => loadRaw(dir), /no source files/);
    writeFileSync(join(dir, 'unit23.json'), '{ not json');
    const { perSource } = loadRaw(dir);
    assert.equal(perSource[0].id, 'unit23');
    assert.match(perSource[0].error, /unreadable/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

// ------------------------------------------- M19, LOW: publish.mjs's own input

test('publish.mjs refuses --dry-run and --publish together', () => {
  assert.throws(() => parsePublishArgs(['--dry-run', '--publish']), /only one of/);
  assert.throws(() => parsePublishArgs(['--publish', '--dry-run']), /only one of/);
  assert.equal(parsePublishArgs(['--publish', '--allow-mass-withdraw']).allowMassWithdraw, true);
});

test('publish.mjs’s readJson falls back only for a missing file, never for a corrupt one', () => {
  const dir = mkdtempSync(join(tmpdir(), 'skative-publish-json-'));
  try {
    assert.deepEqual(readPublishJson(join(dir, 'absent.json'), { x: 1 }), { x: 1 });
    writeFileSync(join(dir, 'published.json'), '{"a": ');
    assert.throws(() => readPublishJson(join(dir, 'published.json'), {}), /not valid JSON/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
