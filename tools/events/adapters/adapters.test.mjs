// One test file for the adapters, because they all answer the same question
// — "what did this page say?" — and all answer it in the same raw-event shape.
// The fixtures are trimmed copies of the real pages, captured 2026-09-08.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { eventsFromJsonLd, readLocation, readOffer, readSchedule } from './jsonld.mjs';
import { eventsFromIcs } from './ical.mjs';
import { eventsFromTribe, tribeUrl } from './tribe.mjs';
import { dateFromItem, eventsFromFeed, parseFeed } from './rss.mjs';
import { eventsFromHtml, itemBlocks } from './html.mjs';
import { eventsFromPdfText, rowToRaw } from './pdf.mjs';
import { sitemapUrls } from './sitemap.mjs';
import { normaliseAll, occurrenceDates } from '../lib/canonical.mjs';
import { SOURCES } from '../sources/index.mjs';

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), '..', 'fixtures');
const read = (name) => readFileSync(join(FIXTURES, name), 'utf8');

const sourceConfig = (id) => SOURCES.find((s) => s.id === id).config;

// ---------------------------------------------------------------- JSON-LD

test('jsonld reads Unit 23’s real events page', () => {
  const { events, rejected } = eventsFromJsonLd(read('unit23-events.html'), {
    url: 'https://unit23skatepark.co.uk/pages/events',
    sourceId: 'unit23'
  });
  assert.equal(rejected.length, 0);
  assert.equal(events.length, 4);

  const coaching = events.find((e) => e.title === 'BMX Coaching');
  assert.equal(coaching.startDate, '2026-04-04');
  assert.equal(coaching.allDay, true, 'the page gives a date and no time');
  assert.deepEqual(coaching.price, { label: 'Entry', amount: '20', currency: 'GBP' });
  assert.equal(coaching.confidence, 'structured');
  assert.equal(coaching.url, 'https://unit23skatepark.co.uk/pages/events');
});

test('jsonld reads a PostalAddress and a geo block', () => {
  assert.deepEqual(
    readLocation({
      '@type': 'Place',
      name: 'Copeland Park',
      address: { streetAddress: '133 Rye Lane', addressLocality: 'London', postalCode: 'SE15 3SN' },
      geo: { latitude: 51.4703, longitude: -0.0685 }
    }),
    { name: 'Copeland Park, 133 Rye Lane, London, SE15 3SN', lat: 51.4703, lon: -0.0685 }
  );
  assert.deepEqual(readLocation('Just a string'), { name: 'Just a string', lat: null, lon: null });
  assert.deepEqual(readLocation(null), { name: null, lat: null, lon: null });
});

test('jsonld takes the cheapest offer when a page lists several', () => {
  assert.deepEqual(readOffer([{ price: '26.60', priceCurrency: 'GBP' }, { price: '5', priceCurrency: 'GBP' }]), {
    label: 'Entry',
    amount: '5',
    currency: 'GBP'
  });
  assert.equal(readOffer(null), null);
  assert.equal(readOffer({ price: 'call us' }), null);
});

test('jsonld turns an eventSchedule into an RRULE for the expander', () => {
  const schedule = readSchedule({
    '@type': 'Schedule',
    startDate: '2026-09-01',
    byDay: ['https://schema.org/Tuesday'],
    startTime: '18:00',
    endTime: '20:00',
    endDate: '2026-12-01'
  });
  assert.equal(schedule.rrule, 'FREQ=WEEKLY;BYDAY=TU;UNTIL=20261201');
  assert.equal(schedule.startTime, '18:00');
  assert.equal(readSchedule(null), null);
});

// ---------------------------------------------------------------- iCal

test('ical expands a weekly rule, skips the EXDATE and keeps the zone', () => {
  const { events } = eventsFromIcs(read('sessions.ics'), {
    url: 'https://example.invalid/cal.ics',
    sourceId: 'example',
    now: Date.parse('2026-09-08T09:00:00Z'),
    windowDays: 28
  });
  const beginners = events.filter((e) => e.title.startsWith('Beginners Night'));
  assert.deepEqual(beginners.map((e) => e.startDate), ['2026-09-08', '2026-09-15', '2026-09-29', '2026-10-06']);
  assert.equal(beginners[0].startTime, '18:00');
  assert.equal(beginners[0].endTime, '20:00');
  assert.equal(beginners[0].url, 'https://example.invalid/beginners');
  assert.ok(beginners[0].seriesKey);
});

// H11: a stamp with its own zone used to be read as London wall-clock time.
test('ical turns a UTC or foreign-zone stamp into London time, per occurrence across the clock change', () => {
  const ics = [
    'BEGIN:VCALENDAR',
    'BEGIN:VEVENT',
    'UID:utc-weekly',
    'SUMMARY:Late Session',
    'DTSTART:20261021T170000Z',
    'DTEND:20261021T190000Z',
    'RRULE:FREQ=WEEKLY;COUNT=2',
    'END:VEVENT',
    'BEGIN:VEVENT',
    'UID:ny',
    'SUMMARY:Visiting Jam',
    'DTSTART;TZID=America/New_York:20261010T120000',
    'DTEND;TZID=America/New_York:20261010T140000',
    'END:VEVENT',
    'END:VCALENDAR'
  ].join('\r\n');
  const { events } = eventsFromIcs(ics, { url: 'https://example.invalid/c.ics', sourceId: 'x', now: Date.parse('2026-10-01T09:00:00Z') });
  const late = events.filter((e) => e.title === 'Late Session');
  // 17:00Z is 18:00 BST before 25 October, 17:00 GMT after.
  assert.deepEqual(late.map((e) => [e.startDate, e.startTime, e.endTime]), [
    ['2026-10-21', '18:00', '20:00'],
    ['2026-10-28', '17:00', '19:00']
  ]);
  const jam = events.find((e) => e.title === 'Visiting Jam');
  assert.deepEqual([jam.startDate, jam.startTime, jam.endTime], ['2026-10-10', '17:00', '19:00']);
});

test('jsonld and tribe turn zoned stamps into London time', () => {
  const html = `<script type="application/ld+json">${JSON.stringify({
    '@type': 'Event',
    name: 'Summer Jam',
    url: 'https://example.invalid/jam',
    startDate: '2026-07-04T17:00:00Z',
    endDate: '2026-07-04T21:00:00+02:00',
    location: { '@type': 'Place', name: 'Somewhere' }
  })}</script>`;
  const [jam] = eventsFromJsonLd(html, { url: 'https://example.invalid/', sourceId: 'x' }).events;
  assert.equal(jam.startTime, '18:00');
  assert.equal(jam.endTime, '20:00');

  const { events } = eventsFromTribe(
    { events: [{ title: 'Night', url: 'https://example.invalid/n', utc_start_date: '2026-07-04 17:00:00', utc_end_date: '2026-07-04 19:00:00' }] },
    { url: 'https://example.invalid/', sourceId: 'x' }
  );
  assert.equal(events[0].startTime, '18:00');
  assert.equal(events[0].endTime, '20:00');
});

test('ical reads a VALUE=DATE event as all day with an inclusive last day', () => {
  const { events } = eventsFromIcs(read('sessions.ics'), {
    url: 'https://example.invalid/cal.ics',
    sourceId: 'example',
    now: Date.parse('2026-09-08T09:00:00Z')
  });
  const jam = events.find((e) => e.title === 'Autumn BMX Jam');
  assert.equal(jam.startDate, '2026-09-19');
  assert.equal(jam.endDate, '2026-09-20', 'DTEND is exclusive in iCal, inclusive here');
  assert.equal(jam.allDay, true);
});

test('ical unfolds a summary that the calendar wrapped', () => {
  const { events } = eventsFromIcs(read('sessions.ics'), {
    url: 'https://example.invalid/cal.ics',
    sourceId: 'example',
    now: Date.parse('2026-09-08T09:00:00Z')
  });
  assert.ok(events.some((e) => e.title.includes('folded across two lines')));
});

test('ical expands a recurrence forward only, never behind the window', () => {
  // A one-off in the past still comes back — the adapter reports what the feed
  // says, and normalise.mjs applies §18a's window to every source alike. What
  // an adapter must not do is *generate* occurrences that already happened.
  const { events } = eventsFromIcs(read('sessions.ics'), {
    url: 'https://example.invalid/cal.ics',
    sourceId: 'example',
    now: Date.parse('2026-10-20T09:00:00Z')
  });
  const recurring = events.filter((e) => e.seriesKey);
  assert.ok(recurring.length > 0);
  assert.equal(recurring.every((e) => e.startDate >= '2026-10-20'), true);
});

// ---------------------------------------------------------------- Tribe

test('tribe reads the Events Calendar route and drops what has no date', () => {
  const body = JSON.parse(read('tribe-events.json'));
  const { events, rejected } = eventsFromTribe(body, {
    url: 'https://example.invalid/wp-json/tribe/events/v1/events',
    sourceId: 'example'
  });
  assert.equal(events.length, 2);
  assert.equal(rejected.length, 1);

  const comp = events[0];
  assert.equal(comp.title, 'Autumn Comp Night');
  assert.equal(comp.startDate, '2026-09-11');
  assert.equal(comp.startTime, '16:00');
  assert.equal(comp.endTime, '21:00');
  assert.deepEqual(comp.price, { label: 'Entry', amount: '10', currency: 'GBP' });
  assert.equal(comp.location, 'Copeland Park, 133 Rye Lane, London, SE15 3SN');
  assert.equal(comp.lat, 51.4703);
  assert.equal(comp.confidence, 'structured');
});

test('tribe treats an all_day event as one, whatever times the route sends', () => {
  const body = JSON.parse(read('tribe-events.json'));
  const { events } = eventsFromTribe(body, { url: 'https://example.invalid/x', sourceId: 'example' });
  const jam = events.find((e) => e.title === 'Skatepark Opening Jam');
  assert.equal(jam.allDay, true);
  assert.equal(jam.startTime, null);
});

test('tribeUrl asks for upcoming events, a page at a time', () => {
  const url = new URL(tribeUrl('https://example.invalid/wp-json/tribe/events/v1/events', { startDate: '2026-09-08', page: 2 }));
  assert.equal(url.searchParams.get('start_date'), '2026-09-08');
  assert.equal(url.searchParams.get('page'), '2');
  assert.equal(url.searchParams.get('per_page'), '50');
});

// ---------------------------------------------------------------- RSS / Atom

test('rss reads RSS 2.0 items and Atom entries alike', () => {
  const rss = parseFeed(read('shop-news.rss'));
  assert.equal(rss.length, 3);
  assert.equal(rss[0].title, 'Go Skateboarding Day jam, 21 June 2027');
  assert.equal(rss[0].link, 'https://example.invalid/blog/gsd-jam');

  const atom = parseFeed(read('routeone-news.atom'));
  assert.equal(atom.length, 3);
  assert.equal(atom[0].title, 'Corsham Ramp Antics 2026 Event Information');
  assert.match(atom[0].link, /^https:\/\/www\.routeone\.co\.uk\/blogs\/news\//);
});

test('rss takes only items whose own words name a future date', () => {
  const { events } = eventsFromFeed(read('shop-news.rss'), {
    url: 'https://example.invalid/feed',
    sourceId: 'example',
    now: Date.parse('2026-06-05T09:00:00Z')
  });
  assert.deepEqual(events.map((e) => e.title), ['Go Skateboarding Day jam, 21 June 2027']);
  assert.equal(events[0].startDate, '2027-06-21');
  assert.equal(events[0].startTime, '12:00');
  assert.equal(events[0].endTime, '18:00');
  assert.equal(events[0].confidence, 'inferred', 'a blog post is never as good as a listing');
});

test('rss ignores a recap, even one with a date in it', () => {
  const { events } = eventsFromFeed(read('shop-news.rss'), {
    url: 'https://example.invalid/feed',
    sourceId: 'example',
    now: Date.parse('2026-06-05T09:00:00Z')
  });
  assert.equal(events.some((e) => e.title.includes('recap')), false);
});

test('rss defaults a bare date to the post’s year, not to next year', () => {
  const item = { title: 'Jam on 19 August', description: '', published: 'Mon, 07 Sep 2026 10:00:00 +0100' };
  assert.equal(dateFromItem(item, 2026), '2026-08-19');
});

test('the real Route One feed yields nothing, because its dates are past', () => {
  // The Corsham post is published in September and names "Saturday 19th
  // August" — a date already gone. §18a's window never runs backwards, so the
  // honest answer is no events, not a stale one.
  const { events } = eventsFromFeed(read('routeone-news.atom'), {
    url: 'https://www.routeone.co.uk/blogs/news.atom',
    sourceId: 'routeone',
    now: Date.parse('2026-09-08T09:00:00Z')
  });
  assert.deepEqual(events, []);
});

// ---------------------------------------------------------------- HTML

test('html reads Adrenaline Alley’s real cards with the registry’s own config', () => {
  const { events, rejected } = eventsFromHtml(read('alley-events.html'), {
    url: 'https://www.adrenalinealley.co.uk/events/',
    sourceId: 'adrenaline-alley',
    config: sourceConfig('adrenaline-alley'),
    year: 2026
  });
  assert.equal(rejected.length, 0);
  assert.equal(events.length, 3);

  const first = events[0];
  assert.equal(first.title, '24TH ANNIVERSARY EVENT – RIDER PASS');
  assert.equal(first.startDate, '2026-09-19');
  assert.equal(first.startTime, '10:30');
  assert.equal(first.endTime, '19:00');
  assert.match(first.url, /^https:\/\/www\.adrenalinealley\.co\.uk\/events\//);
  assert.match(first.image, /^https:\/\/www\.adrenalinealley\.co\.uk\/wp-content\//);
  assert.equal(first.location, 'Adrenaline Alley, Corby');
  assert.equal(first.confidence, 'html');
});

test('html reads Bookwhen’s agenda, one dated row per occurrence', () => {
  const { events, rejected } = eventsFromHtml(read('bookwhen-agenda.html'), {
    url: 'https://bookwhen.com/thepioneerclub-skatepark',
    sourceId: 'pioneer-stalbans',
    config: sourceConfig('pioneer-stalbans'),
    year: 2026
  });
  assert.equal(rejected.length, 0);
  assert.equal(events.length, 5);

  const shrednesday = events.find((e) => e.title.startsWith('Shrednesday'));
  assert.equal(shrednesday.startDate, '2026-09-09');
  assert.equal(shrednesday.startTime, '19:00');
  assert.equal(shrednesday.seriesKey, 'pioneer-stalbans:ev-sld4');
  assert.equal(shrednesday.url, 'https://bookwhen.com/thepioneerclub-skatepark/e/ev-sld4-20260909190000');
  assert.equal(shrednesday.location, 'The Pioneer Club, Heathlands Drive, Harpenden Road, St Albans AL3 5AY');
  assert.equal(shrednesday.confidence, 'structured');
});

test('html reads ABC Skateboarding’s real agenda, one venue matched per row from its own title text', () => {
  const { events, rejected } = eventsFromHtml(read('abc-agenda.html'), {
    url: 'https://bookwhen.com/abcskateboarding',
    sourceId: 'abc-skateboarding',
    config: sourceConfig('abc-skateboarding'),
    year: 2026
  });
  assert.equal(rejected.length, 0);
  assert.equal(events.length, 6);
  // Every row here is coaching — config.typeHint says so once rather than
  // leaving "…Skateboarding Session" (no "lesson"/"course" word) to read as
  // a generic session on the word "Session" alone.
  assert.equal(events.every((e) => e.typeHint === 'lesson'), true);

  const xc = events.find((e) => e.title.startsWith('XC Skatepark Beginners'));
  assert.equal(xc.location, 'The XC, Hemel Hempstead');
  assert.equal(xc.startDate, '2026-09-09');

  // "Adult Midweek Roll - Wednesdays: The XC Hemel Lessons" — the same
  // venue, matched by the table's second XC pattern.
  const adultRoll = events.find((e) => e.title.includes('Adult Midweek Roll'));
  assert.equal(adultRoll.location, 'The XC, Hemel Hempstead');

  const ware = events.find((e) => e.title.startsWith('Ware Skatepark'));
  assert.equal(ware.location, 'Priory Skatepark, Ware, Hertfordshire');

  const pioneer = events.find((e) => e.title.startsWith('Pioneer Skatepark'));
  assert.equal(pioneer.location, 'The Pioneer Club, Heathlands Drive, Harpenden Road, St Albans AL3 5AY');

  // A generic "St Albans" row with no specific park named still resolves,
  // via the table's own last-resort entry, to ABC's St Albans base.
  const stAlbans = events.find((e) => e.title.startsWith('St Albans - Mondays'));
  assert.equal(stAlbans.location, 'The Pioneer Club, Heathlands Drive, Harpenden Road, St Albans AL3 5AY');

  const croxley = events.find((e) => e.title.startsWith('Croxley'));
  assert.equal(croxley.location, 'Croxley Green, Hertfordshire');
});

test('html’s venue reader leaves location absent when no table entry matches, rather than guessing', () => {
  const { events } = eventsFromHtml(
    '<tr data-hook="agenda_list_item" data-event="ev-x-20260909160000"><td class="summary"><button>Somewhere Else Skateboarding Course</button></td></tr>',
    {
      url: 'https://example.invalid',
      sourceId: 'abc-skateboarding',
      config: sourceConfig('abc-skateboarding'),
      year: 2026
    }
  );
  assert.equal(events[0].location, null);
});

test('html’s item selector takes elements, not a regex over the whole page', () => {
  assert.equal(itemBlocks(read('alley-events.html'), { class: 'card2' }).length, 3);
  assert.equal(itemBlocks(read('bookwhen-agenda.html'), sourceConfig('pioneer-stalbans').item).length, 5);
  assert.deepEqual(itemBlocks('<div>x</div>', null), []);
});

test('html drops a block that has no date rather than inventing one', () => {
  const html = '<div class="card2"><h3 class="title"><a href="/x">No date here</a></h3></div>';
  const { events, rejected } = eventsFromHtml(html, {
    url: 'https://www.adrenalinealley.co.uk/events/',
    sourceId: 'adrenaline-alley',
    config: sourceConfig('adrenaline-alley'),
    year: 2026
  });
  assert.equal(events.length, 0);
  assert.equal(rejected.length, 1);
});

test('the real Adrenaline Alley cards fold their two ticket products into one event', () => {
  const { events } = eventsFromHtml(read('alley-events.html'), {
    url: 'https://www.adrenalinealley.co.uk/events/',
    sourceId: 'adrenaline-alley',
    config: sourceConfig('adrenaline-alley'),
    year: 2026
  });
  assert.deepEqual(events.map((e) => e.title), [
    '24TH ANNIVERSARY EVENT – RIDER PASS',
    '24TH ANNIVERSARY EVENT – SPECTATOR PASS',
    'SCOOTJAM UK 2026 – INVITE ONLY'
  ]);

  const canonical = normaliseAll(events, { today: '2026-09-08', resolveVenue: () => ({}) });
  assert.deepEqual(canonical.map((c) => c.title), ['24TH ANNIVERSARY EVENT', 'SCOOTJAM UK 2026 – INVITE ONLY']);
  assert.equal(canonical[0].d, 'adrenaline-alley:24th-anniversary-event-2026-09-19');
  assert.deepEqual(canonical[0].urls, [
    'https://www.adrenalinealley.co.uk/events/24th-anniversary-event-rider-pass/',
    'https://www.adrenalinealley.co.uk/events/24th-anniversary-event-spectator-pass/'
  ]);
  // "INVITE ONLY" is not a ticket type — "invite" is not a ticket word — so
  // that title survives whole.
  assert.equal(canonical[1].urls.length, 1);
  // And the body's "U13, 13+, and PRO" heats no longer read as an audience.
  assert.deepEqual(canonical[0].audiences, []);
  assert.deepEqual(canonical[1].audiences, []);
});

// ---------------------------------------------------------------- PDF (§18f)

test('pdf reads The XC’s real timetable text and every configured row is still on it', () => {
  const config = sourceConfig('thexc-hemel');
  const { events, rejected, notes } = eventsFromPdfText(read('thexc-timetable.txt'), {
    sourceId: 'thexc-hemel',
    url: config.url,
    config
  });
  assert.deepEqual(notes, [], 'every row’s match text is really on the real PDF’s real text');
  assert.equal(rejected.length, 0);
  assert.equal(events.length, config.rows.length);

  const bmx = events.find((e) => e.title === 'BMX Only');
  assert.equal(bmx.startDate, '2026-06-19', 'phase 2 of the rotation: two weeks after week 1');
  assert.equal(bmx.period, 28);
  assert.equal(bmx.startTime, '18:00');

  const girlsNight = events.find((e) => e.title === 'Girls Night');
  assert.equal(girlsNight.startDate, '2026-06-05', 'week 1: the first Friday on or after effectiveFrom');

  const general = events.filter((e) => e.title === 'General Session');
  assert.equal(general.length, 2, 'weeks 2 and 4 are two rows');
  assert.deepEqual(general.map((e) => e.startDate).sort(), ['2026-06-12', '2026-06-26']);
  assert.equal(general[0].seriesKey, general[1].seriesKey, 'same day, time and title: one series');

  const monday = events.find((e) => e.title === 'Standard Skate Session' && e.startTime === '14:00' && e.endTime === '22:00');
  assert.equal(monday.startDate, '2026-06-01', 'the first Monday on or after effectiveFrom is the 1st itself');
  assert.equal(monday.period, 7, 'a plain weekly row still needs period, or it would publish once');
});

test('pdf expands the four-week Friday rotation to the right Fridays over the 8-week window', () => {
  const config = sourceConfig('thexc-hemel');
  const { events } = eventsFromPdfText(read('thexc-timetable.txt'), { sourceId: 'thexc-hemel', url: config.url, config });
  const today = '2026-09-08';
  const windowDays = 56; // §18a: 8 weeks ahead

  const datesFor = (title) =>
    events
      .filter((e) => e.title === title)
      .flatMap((e) => occurrenceDates(e, { today, windowDays }))
      .sort();

  assert.deepEqual(datesFor('Girls Night'), ['2026-09-25', '2026-10-23']);
  assert.deepEqual(datesFor('BMX Only'), ['2026-09-11', '2026-10-09']);
  // Weeks 2 and 4 together: General Session every fortnight, not every 4 weeks.
  assert.deepEqual(datesFor('General Session'), ['2026-09-18', '2026-10-02', '2026-10-16', '2026-10-30']);
});

test('pdf skips a row whose text has left the page, with a note, rather than publishing on faith', () => {
  const config = { ...sourceConfig('thexc-hemel'), rows: [{ day: 'FR', start: '18:00', end: '22:00', title: 'Girls Night', match: 'Boys Night Out' }] };
  const { events, notes } = eventsFromPdfText(read('thexc-timetable.txt'), { sourceId: 'thexc-hemel', url: config.url, config });
  assert.equal(events.length, 0);
  assert.match(notes[0], /Boys Night Out.*not found/);
});

test('rowToRaw needs a day, a title and a start time, or it is not a row', () => {
  const ctx = { sourceId: 'x', url: 'https://x.invalid', effectiveFrom: '2026-06-01' };
  assert.equal(rowToRaw({ day: 'nonsense', start: '10:00', title: 'x' }, ctx), null);
  assert.equal(rowToRaw({ day: 'mo', start: '10:00', title: '' }, ctx), null);
  assert.equal(rowToRaw({ day: 'mo', title: 'x' }, ctx), null);
});

test('crawl says plainly when pdftotext itself is missing, rather than an ENOENT stack trace', async () => {
  const { crawl } = await import('./pdf.mjs');
  const source = { id: 'thexc-hemel', config: sourceConfig('thexc-hemel') };
  const ctx = {
    fetch: async () => ({ body: Buffer.from('not a real pdf'), status: 200, note: null }),
    env: { SKATIVE_PDFTOTEXT: 'pdftotext-definitely-does-not-exist' }
  };
  const result = await crawl(source, ctx);
  assert.deepEqual(result.events, []);
  assert.match(result.notes[0], /pdftotext not found/);
});

// ---------------------------------------------------------------- sitemap (§18f)

test('sitemapUrls reads every <loc>, filtered and capped', () => {
  const xml = read('skateboardgb-sitemap.xml');
  assert.deepEqual(sitemapUrls(xml), [
    'https://skateboardgb.org/event/london-copelands-autumn-comp-night/',
    'https://skateboardgb.org/event/croxley-jam/',
    'https://skateboardgb.org/membership/'
  ]);
  assert.deepEqual(sitemapUrls(xml, { filter: /\/event\// }), [
    'https://skateboardgb.org/event/london-copelands-autumn-comp-night/',
    'https://skateboardgb.org/event/croxley-jam/'
  ]);
  assert.equal(sitemapUrls(xml, { filter: /\/event\//, limit: 1 }).length, 1);
});

test('sitemapUrls, order: lastmod-desc, reads newest first — §18g’s "newest/soonest first"', () => {
  const xml = read('skateboardgb-sitemap.xml');
  // The fixture's own lastmods: Copelands 2026-09-07, Croxley 2026-08-02,
  // membership 2026-01-04 — Copelands was touched most recently.
  assert.deepEqual(sitemapUrls(xml, { filter: /\/event\//, order: 'lastmod-desc' }), [
    'https://skateboardgb.org/event/london-copelands-autumn-comp-night/',
    'https://skateboardgb.org/event/croxley-jam/'
  ]);
  assert.deepEqual(sitemapUrls(xml, { order: 'lastmod-desc' })[0], 'https://skateboardgb.org/event/london-copelands-autumn-comp-night/');
});

test('html’s item: { whole: true } treats a single-event page as its own one block', () => {
  assert.equal(itemBlocks('<html>x</html>', { whole: true }).length, 1);
  assert.equal(itemBlocks('<html>x</html>', { whole: true })[0], '<html>x</html>');
});

test('sitemap reads Skateboard GB’s real event page with the registry’s own config', () => {
  const config = sourceConfig('skateboard-gb');
  const { events, rejected } = eventsFromHtml(read('skateboardgb-event.html'), {
    url: 'https://skateboardgb.org/event/london-copelands-autumn-comp-night/',
    sourceId: 'skateboard-gb',
    config: { ...config, item: { whole: true } },
    year: 2026
  });
  assert.equal(rejected.length, 0);
  assert.equal(events.length, 1);
  const event = events[0];
  assert.equal(event.title, 'London – Copelands Autumn Comp Night');
  assert.equal(event.startDate, '2026-09-11');
  assert.equal(event.location, 'Copelands, Unit 2B Copeland Park');
  // The related-events widget further down the real page carries its own
  // `class="date"` divs — the config must take the *first* match, this
  // event's own, not one of those.
  assert.notEqual(event.startDate, '2026-09-12');
});

test('sitemap crawl visits every url the sitemap names, and drops what urlPattern excludes', async () => {
  const config = { ...sourceConfig('skateboard-gb'), fetchVia: null };
  const pages = {
    [config.sitemapUrl]: read('skateboardgb-sitemap.xml'),
    'https://skateboardgb.org/event/london-copelands-autumn-comp-night/': read('skateboardgb-event.html'),
    'https://skateboardgb.org/event/croxley-jam/': read('skateboardgb-event-2.html')
  };
  const fetched = [];
  const ctx = {
    today: '2026-09-08',
    fetch: async (url) => {
      fetched.push(url);
      return pages[url] ? { body: pages[url], status: 200, note: null } : { body: null, status: 0, note: 'not in this test' };
    }
  };
  const { crawl } = await import('./sitemap.mjs');
  const { events, notes } = await crawl({ id: 'skateboard-gb', config }, ctx);
  assert.equal(events.length, 2);
  assert.deepEqual(events.map((e) => e.title).sort(), ['Croxley Jam', 'London – Copelands Autumn Comp Night']);
  // /membership/ is in the sitemap fixture but not /event/, so urlPattern
  // drops it before a page is ever fetched for it.
  assert.equal(fetched.includes('https://skateboardgb.org/membership/'), false);
  assert.match(notes[0], /2 event page\(s\)/);
});

test('sitemap crawl reads through a browser when config.fetchVia is "browser" — the registry’s own setting for Skateboard GB', async () => {
  const config = sourceConfig('skateboard-gb');
  assert.equal(config.fetchVia, 'browser', 'this test is only meaningful while the registry actually asks for it');

  const pages = {
    [config.sitemapUrl]: read('skateboardgb-sitemap.xml'),
    'https://skateboardgb.org/event/london-copelands-autumn-comp-night/': read('skateboardgb-event.html'),
    'https://skateboardgb.org/event/croxley-jam/': read('skateboardgb-event-2.html')
  };
  const navigated = [];
  const fakePage = {
    async goto(url) {
      navigated.push(url);
      if (!pages[url]) throw new Error(`no fixture for ${url}`);
      return { text: async () => pages[url] };
    }
  };
  const fakeBrowser = { newPage: async () => fakePage, close: async () => {} };
  const ctx = { today: '2026-09-08', launchChromium: async () => fakeBrowser, sleep: async () => {}, fetch: async () => assert.fail('must not use fetch.mjs when fetchVia is browser') };

  const { crawl } = await import('./sitemap.mjs');
  const { events, notes } = await crawl({ id: 'skateboard-gb', config }, ctx);
  assert.equal(events.length, 2);
  assert.deepEqual(events.map((e) => e.title).sort(), ['Croxley Jam', 'London – Copelands Autumn Comp Night']);
  assert.equal(navigated[0], config.sitemapUrl);
  assert.match(notes[0], /2 event page\(s\)/);
});

test('sitemap crawl via browser reports plainly when Chromium is not available', async () => {
  const config = sourceConfig('skateboard-gb');
  const ctx = {
    today: '2026-09-08',
    launchChromium: async () => {
      const err = new Error('Chromium is not available for Playwright');
      err.code = 'CHROMIUM_MISSING';
      throw err;
    }
  };
  const { crawl } = await import('./sitemap.mjs');
  const { events, notes } = await crawl({ id: 'skateboard-gb', config }, ctx);
  assert.deepEqual(events, []);
  assert.match(notes[0], /Chromium is not available/);
});
