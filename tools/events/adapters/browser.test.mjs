// decisions v0.2 §18f's browser adapter. Two layers, tested the way the file
// itself splits them: `rawEventsFromDayGroups` is pure and runs against a
// real, trimmed capture of Flo's own page (`fixtures/flo-derby-week.json`);
// `crawl`'s own multi-week orchestration is tested against a fake browser —
// no real Chromium involved — through the same `ctx.launchChromium` seam a
// real run overrides only to point at the real one. One further test drives
// real, headless Chromium against a small synthetic page built from the real
// attribute names Playwright's own inspector found on the live site, and
// skips itself with a clear reason on a machine with no Chromium installed —
// the same "never a stack trace" contract `crawl` itself gives a real run.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  ASYLUM_ACTIVITY_SELECT,
  asylumActivityOptionsFromPage,
  asylumSlotsFromPage,
  crawl,
  crawlAsylumTimetable,
  crawlRollerProducts,
  dayGroupsFromPage,
  EXTRACTORS,
  openingHoursFromAsylumSlots,
  rawEventsFromAsylumSlots,
  rawEventsFromDayGroups,
  rollerDayProductsFromPage,
  rollerEventRowsForProduct,
  rollerProductDetailFromPage
} from './browser.mjs';

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), '..', 'fixtures');
const FLO_WEEK = JSON.parse(readFileSync(join(FIXTURES, 'flo-derby-week.json'), 'utf8')).dayGroups;

// ---------------------------------------------------------------- rawEventsFromDayGroups

test('rawEventsFromDayGroups reads Flo’s real week, dates resolved against its own Tuesday', () => {
  // The fixture's own reference point: 2026-09-08 is the "Tuesday the 8th"
  // the widget showed when it was captured.
  const { events, rejected } = rawEventsFromDayGroups(FLO_WEEK, {
    referenceDate: '2026-09-08',
    sourceId: 'flo-derby',
    url: 'https://www.floskatepark.com/book-online',
    location: 'Flo Skatepark, Derby'
  });
  assert.equal(rejected.length, 0);
  // Tuesday's one slot, Wednesday's two, Saturday's four.
  assert.equal(events.length, 7);

  const women = events.find((e) => e.title === 'Women and Girls - Skateboard Only');
  assert.equal(women.startDate, '2026-09-09');
  assert.equal(women.startTime, '17:00');
  assert.equal(women.endTime, null, 'the widget’s own duration is opening hours, not the session length');
  assert.equal(women.location, 'Flo Skatepark, Derby');
  assert.equal(women.url, 'https://www.floskatepark.com/book-online');
  assert.equal(women.seriesKey, 'flo-derby:wednesday:17:00:women-and-girls-skateboard-only');
  assert.equal(women.confidence, 'structured');

  // §18f: sold out is still an event — Tuesday's slot has `bookable: false`
  // in the fixture and is published exactly like any other.
  const tuesday = events.find((e) => e.startDate === '2026-09-08');
  assert.ok(tuesday, 'a bookable=false session is still published');

  const taster = events.find((e) => e.title.startsWith('Skateboarding Taster'));
  assert.equal(taster.startDate, '2026-09-12');
});

test('rawEventsFromDayGroups drops a group whose label will not resolve, rather than guessing a date', () => {
  const { events } = rawEventsFromDayGroups(
    [{ label: 'Whenever the umpteenth', sessions: [{ time: '10:00', name: 'Open Session', bookable: true }] }],
    { referenceDate: '2026-09-08', sourceId: 'flo-derby', url: 'https://example.invalid' }
  );
  assert.equal(events.length, 0);
});

test('rawEventsFromDayGroups drops a session with no time or no name', () => {
  const { events, rejected } = rawEventsFromDayGroups(
    [
      {
        label: 'Wednesday the 9th',
        sessions: [
          { time: null, name: 'Skateboard Only', bookable: true },
          { time: '17:00', name: '', bookable: true },
          { time: 'not a time', name: 'Skateboard Only', bookable: true }
        ]
      }
    ],
    { referenceDate: '2026-09-08', sourceId: 'flo-derby', url: 'https://example.invalid' }
  );
  assert.equal(events.length, 0);
  assert.equal(rejected.length, 0, 'these never became a candidate row at all');
});

test('EXTRACTORS names every registered extractor, the registry §18g’s config.extract picks from', () => {
  assert.equal(EXTRACTORS.wixBookingsWeek.read, dayGroupsFromPage);
  assert.equal(EXTRACTORS.wixBookingsWeek.toRawEvents, rawEventsFromDayGroups);
  // asylumTimetable is a `{ drive }` extractor (§18g's rework) — it takes
  // the whole page over itself rather than fitting the `read`/`toRawEvents`
  // shape the other two use.
  assert.equal(EXTRACTORS.asylumTimetable.drive, crawlAsylumTimetable);
  // rollerSessions is a { drive } extractor too, since its own rework —
  // a day-by-day walk needs the whole page driven, the same reason
  // asylumTimetable is not a { read, toRawEvents } pair either.
  assert.equal(EXTRACTORS.rollerSessions.drive, crawlRollerProducts);
});

// ---------------------------------------------------------------- asylumTimetable (§18g)

const ASYLUM_FIXTURE = JSON.parse(readFileSync(join(FIXTURES, 'asylum-timetable.json'), 'utf8'));
const ASYLUM_SKATEPARK_GRID = ASYLUM_FIXTURE.grids.Skatepark;
const ASYLUM_LESSONS_GRID = ASYLUM_FIXTURE.grids.Lessons;

test('rawEventsFromAsylumSlots reads Asylum’s real title and onclick attributes, no reference date needed', () => {
  const { events, rejected } = rawEventsFromAsylumSlots(ASYLUM_SKATEPARK_GRID, {
    sourceId: 'asylum-huthwaite',
    url: 'https://www.asylumskatepark.co.uk/book/timetableactivity.aspx?parkid=1',
    location: 'Asylum Skatepark, Huthwaite',
    activityLabel: 'Skatepark'
  });
  assert.equal(rejected.length, 0);
  // Seven real slots in the fixture; Monday the 14th carries none at all.
  assert.equal(events.length, 7);
  assert.equal(events.every((e) => e.startDate !== '2026-09-14'), true);

  const weekday = events.find((e) => e.startDate === '2026-09-09');
  // The slot's own label ("Skatepark Entry") already starts with the
  // activity's name, so it is kept verbatim rather than prefixed again.
  assert.equal(weekday.title, 'Skatepark Entry');
  assert.equal(weekday.startTime, '16:00');
  assert.equal(weekday.endTime, '22:00');
  assert.equal(weekday.location, 'Asylum Skatepark, Huthwaite');
  assert.equal(weekday.confidence, 'structured');
  // 2026-09-09 is a Wednesday — the series groups this slot with every
  // other Wednesday 16:00 "Skatepark Entry", the same shape
  // rawEventsFromDayGroups gives Flo's own sessions.
  assert.equal(weekday.seriesKey, 'asylum-huthwaite:wednesday:16:00:skatepark-entry');
  // The onclick's own fourth argument, made absolute, with slotDate's space
  // turned into a `+` the way a browser itself would encode it.
  assert.match(weekday.url, /^https:\/\/www\.asylumskatepark\.co\.uk\/Book\/BookByHour\.aspx\?.*slotDate=09\/09\/2026\+16:00:00$/);

  const weekend = events.find((e) => e.startDate === '2026-09-12');
  assert.equal(weekend.startTime, '10:00');
  assert.equal(weekend.endTime, '20:00');
});

test('rawEventsFromAsylumSlots puts the activity name first when the slot’s own label does not already carry it', () => {
  const { events } = rawEventsFromAsylumSlots(
    [{ title: 'Click to book Scoot GB at 10:00 - 16:00 at Asylum', onclick: "bookingClickDependencyCheck('Scoot GB','0','None','/x?slotDate=09/09/2026 10:00:00');" }],
    { sourceId: 'asylum-huthwaite', url: 'https://example.invalid', activityLabel: 'Scoot GB' }
  );
  assert.equal(events[0].title, 'Scoot GB');

  const { events: prefixed } = rawEventsFromAsylumSlots(
    [{ title: 'Click to book Beginner Group at 10:00 - 11:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=09/09/2026 10:00:00');" }],
    { sourceId: 'asylum-huthwaite', url: 'https://example.invalid', activityLabel: 'Lessons' }
  );
  assert.equal(prefixed[0].title, 'Lessons – Beginner Group');
});

test('rawEventsFromAsylumSlots carries typeHint/sportsHint/audienceHint straight through to the validated row', () => {
  const { events } = rawEventsFromAsylumSlots(
    [{ title: 'Click to book Summer Scooter Camp at 10:00 - 15:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=09/09/2026 10:00:00');" }],
    {
      sourceId: 'asylum-huthwaite',
      url: 'https://example.invalid',
      activityLabel: 'Summer Scooter Camp',
      typeHint: 'lesson',
      sportsHint: ['scooter'],
      audienceHint: ['kids']
    }
  );
  assert.equal(events[0].typeHint, 'lesson');
  assert.deepEqual(events[0].sportsHint, ['scooter']);
  assert.deepEqual(events[0].audienceHint, ['kids']);
});

test('rawEventsFromAsylumSlots drops a slot whose title or onclick does not match the real shape', () => {
  const { events } = rawEventsFromAsylumSlots(
    [{ title: 'Book now', onclick: '' }, { title: '', onclick: '' }, null],
    { sourceId: 'asylum-huthwaite', url: 'https://example.invalid' }
  );
  assert.equal(events.length, 0);
});

test('rawEventsFromAsylumSlots reads an empty grid — Lessons had no bookable slot in this window, checked live — as no events at all, not an error', () => {
  const { events, rejected } = rawEventsFromAsylumSlots(ASYLUM_LESSONS_GRID, {
    sourceId: 'asylum-huthwaite',
    url: 'https://example.invalid',
    activityLabel: 'Lessons'
  });
  assert.deepEqual(events, []);
  assert.deepEqual(rejected, []);
});

test('openingHoursFromAsylumSlots reduces "Skatepark" general entry to one {date, open, close} row per day', () => {
  const rows = openingHoursFromAsylumSlots(ASYLUM_SKATEPARK_GRID);
  assert.equal(rows.length, 7);
  assert.deepEqual(rows.find((r) => r.date === '2026-09-09'), { date: '2026-09-09', open: '16:00', close: '22:00' });
  assert.deepEqual(rows.find((r) => r.date === '2026-09-12'), { date: '2026-09-12', open: '10:00', close: '20:00' });
  // Monday the 14th is closed — simply absent, not a guessed row.
  assert.equal(rows.some((r) => r.date === '2026-09-14'), false);
  // Sorted by date, the same order every other list in this codebase keeps.
  assert.deepEqual(rows.map((r) => r.date), [...rows.map((r) => r.date)].sort());
});

test('openingHoursFromAsylumSlots widens to the earliest open and latest close when a day carries more than one slot', () => {
  const rows = openingHoursFromAsylumSlots([
    { title: 'Click to book Skatepark Entry at 16:00 - 18:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=09/09/2026 16:00:00');" },
    { title: 'Click to book Skatepark Entry at 18:00 - 22:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=09/09/2026 18:00:00');" }
  ]);
  assert.deepEqual(rows, [{ date: '2026-09-09', open: '16:00', close: '22:00' }]);
});

test('asylumSlotsFromPage reads a.bookingClick’s title and onclick, nothing else', async () => {
  const page = {
    async evaluate(fn) {
      // Mirrors what the real function would find in the DOM, run outside a
      // browser: two matching links and one unrelated one.
      return [
        { title: 'Click to book Skatepark Entry at 16:00 - 22:00 at Asylum', onclick: "bookingClickDependencyCheck('Skatepark Entry','0','None','/x?slotDate=09/09/2026 16:00:00');" }
      ];
    }
  };
  const slots = await asylumSlotsFromPage(page);
  assert.equal(slots.length, 1);
  assert.match(slots[0].title, /Skatepark Entry/);
});

test('asylumActivityOptionsFromPage reads the Activity dropdown’s real options, value and label both', async () => {
  const page = {
    async evaluate(fn, sel) {
      assert.equal(sel, ASYLUM_ACTIVITY_SELECT);
      return ASYLUM_FIXTURE.activities;
    }
  };
  const activities = await asylumActivityOptionsFromPage(page);
  assert.deepEqual(activities.map((a) => a.label), [
    'Bouldering',
    'Lessons',
    'Scoot GB',
    'Skatepark',
    'Spanner Shutdown',
    'Spanner Tour',
    'Summer Scooter Camp'
  ]);
});

/**
 * A fake page for `crawlAsylumTimetable`: no real Chromium, exercising the
 * activity iteration itself — reload between activities, select, step
 * "+8 Days" — against `gridsByActivity`, `{ [label]: [page0Slots, page1Slots, …] }`.
 * Distinguishes `asylumActivityOptionsFromPage`'s own `page.evaluate(fn, sel)`
 * call (`sel` the activity selector string) from `snapshotForAdvance`'s
 * (`sel` always `null` here, since no test sets `config.advanceSelector`)
 * and from `asylumSlotsFromPage`'s (no second argument at all).
 */
function fakeAsylumPage({ activities, gridsByActivity, activitySelector = ASYLUM_ACTIVITY_SELECT }) {
  let selected = null;
  let pageIndex = 0;
  const gotoUrls = [];
  const selectCalls = [];

  const page = {
    async goto(url) {
      gotoUrls.push(url);
      pageIndex = 0;
    },
    async selectOption(selector, opts) {
      assert.equal(selector, activitySelector);
      selected = opts.label;
      selectCalls.push(opts.label);
    },
    getByRole(_role, opts) {
      const isControl = opts?.name instanceof RegExp;
      return {
        async count() {
          if (!isControl) return 0; // the "Accept" cookie dismiss: never present here
          const pages = gridsByActivity[selected] ?? [];
          return pageIndex + 1 < pages.length ? 1 : 0;
        },
        async click() {
          if (isControl) pageIndex += 1;
        },
        first() {
          return this;
        }
      };
    },
    async waitForSelector() {},
    async waitForLoadState() {},
    async waitForFunction() {},
    getByText() {
      return { async waitFor() {} };
    },
    async evaluate(fn, sel) {
      if (sel === undefined) return (gridsByActivity[selected] ?? [])[pageIndex] ?? [];
      if (sel === activitySelector) return activities;
      return `${selected}-${pageIndex}`;
    }
  };
  return { page, gotoUrls, selectCalls };
}

test('crawlAsylumTimetable reads every activity but the default-skipped one, resetting to today (a reload) between each', async () => {
  const gridsByActivity = {
    Bouldering: [[{ title: 'Click to book Bouldering at 10:00 - 20:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=09/09/2026 10:00:00');" }]],
    Lessons: [ASYLUM_LESSONS_GRID],
    'Scoot GB': [[{ title: 'Click to book Scoot GB at 10:00 - 16:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=03/10/2026 10:00:00');" }]],
    Skatepark: [ASYLUM_SKATEPARK_GRID],
    'Spanner Shutdown': [[]],
    'Spanner Tour': [[{ title: 'Click to book Spanner Tour at 12:00 - 16:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=10/10/2026 12:00:00');" }]],
    'Summer Scooter Camp': [[{ title: 'Click to book Summer Scooter Camp at 09:00 - 15:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=15/06/2026 09:00:00');" }]]
  };
  const { page, gotoUrls, selectCalls } = fakeAsylumPage({ activities: ASYLUM_FIXTURE.activities, gridsByActivity });
  const config = {
    url: 'https://www.asylumskatepark.co.uk/book/timetableactivity.aspx?parkid=1',
    maxPages: 1,
    location: 'Asylum Skatepark, Huthwaite',
    waitFor: ASYLUM_ACTIVITY_SELECT,
    classification: {
      lessons: { type: 'lesson' },
      'scoot gb': { type: 'comp', sports: ['scooter'] },
      'spanner tour': { type: 'demo', sports: ['scooter'] },
      'spanner shutdown': { type: 'comp', sports: ['scooter'] },
      'summer scooter camp': { type: 'lesson', sports: ['scooter'], audiences: ['kids'] }
    }
  };
  const { events, notes, openingHours } = await crawlAsylumTimetable(page, config, { wait: async () => {}, sourceId: 'asylum-huthwaite' });

  // Bouldering is skipped by default — never selected, never read.
  assert.equal(selectCalls.includes('Bouldering'), false);
  assert.deepEqual(new Set(selectCalls), new Set(['Lessons', 'Scoot GB', 'Skatepark', 'Spanner Shutdown', 'Spanner Tour', 'Summer Scooter Camp']));
  // One reload before the dropdown is even read, then one more per activity
  // actually read — never one continuous walk across all of them.
  assert.equal(gotoUrls.length, 1 + 6);
  assert.equal(gotoUrls.every((u) => u === config.url), true);

  // "Skatepark" is general entry: opening hours, not an event.
  assert.equal(events.some((e) => e.title.startsWith('Skatepark')), false);
  assert.equal(openingHours.length, 7);

  // The classification table's own say, for activities the generic
  // keyword table alone would not have caught from "Scoot GB" or "Spanner
  // Tour" text.
  const scootGb = events.find((e) => e.title === 'Scoot GB');
  assert.equal(scootGb.typeHint, 'comp');
  assert.deepEqual(scootGb.sportsHint, ['scooter']);

  const spannerTour = events.find((e) => e.title.includes('Spanner Tour'));
  assert.equal(spannerTour.typeHint, 'demo');
  assert.deepEqual(spannerTour.sportsHint, ['scooter']);

  const camp = events.find((e) => e.title === 'Summer Scooter Camp');
  assert.equal(camp.typeHint, 'lesson');
  assert.deepEqual(camp.audienceHint, ['kids']);

  // Spanner Shutdown carried an empty grid in this run — a real finding,
  // noted rather than treated as a failure.
  assert.match(notes.join('\n'), /Spanner Shutdown: no slots in the horizon/);
});

test('crawlAsylumTimetable honours a per-source skipActivities/entryActivities override', async () => {
  const gridsByActivity = {
    Bouldering: [[{ title: 'Click to book Bouldering at 10:00 - 20:00 at Asylum', onclick: "bookingClickDependencyCheck('x','0','None','/x?slotDate=09/09/2026 10:00:00');" }]],
    Lessons: [[]],
    'Scoot GB': [[]],
    Skatepark: [ASYLUM_SKATEPARK_GRID],
    'Spanner Shutdown': [[]],
    'Spanner Tour': [[]],
    'Summer Scooter Camp': [[]]
  };
  const { page, selectCalls } = fakeAsylumPage({ activities: ASYLUM_FIXTURE.activities, gridsByActivity });
  const config = {
    url: 'https://example.invalid',
    maxPages: 1,
    waitFor: ASYLUM_ACTIVITY_SELECT,
    // Only Skatepark and Bouldering this time, and Bouldering is the one
    // read as opening hours instead — the opposite of the real defaults,
    // proving both knobs are actually read from config rather than fixed.
    skipActivities: '^(lessons|scoot gb|spanner shutdown|spanner tour|summer scooter camp)$',
    entryActivities: '^bouldering$'
  };
  const { events, openingHours } = await crawlAsylumTimetable(page, config, { wait: async () => {}, sourceId: 'asylum-huthwaite' });
  assert.deepEqual(new Set(selectCalls), new Set(['Bouldering', 'Skatepark']));
  // Bouldering, not Skatepark, is the one routed to openingHours this time —
  // its own fixture grid's single slot reduces to one {date, open, close} row.
  assert.deepEqual(openingHours, [{ date: '2026-09-09', open: '10:00', close: '20:00' }]);
  assert.equal(events.some((e) => e.title.startsWith('Skatepark')), true, 'Skatepark is read as an ordinary event now that entryActivities points elsewhere');
});

test('crawlAsylumTimetable notes an activity with no activity dropdown found, rather than throwing', async () => {
  const page = {
    async goto() {},
    getByRole() {
      return { async count() { return 0; }, async click() {}, first() { return this; } };
    },
    async waitForSelector() {},
    async evaluate() {
      return [];
    }
  };
  const { events, notes } = await crawlAsylumTimetable(page, { url: 'https://example.invalid', maxPages: 1 }, { wait: async () => {}, sourceId: 'asylum-huthwaite' });
  assert.deepEqual(events, []);
  assert.match(notes[0], /no activity dropdown found/);
});

// ---------------------------------------------------------------- rollerSessions (§18g)

const ROLLER_FIXTURE = JSON.parse(readFileSync(join(FIXTURES, 'roller-products.json'), 'utf8'));

test('rollerDayProductsFromPage reads category, name, description and sold-out state off a day’s real cards', async () => {
  const page = { async evaluate(fn) { return ROLLER_FIXTURE.f51Day; } };
  const cards = await rollerDayProductsFromPage(page);
  assert.deepEqual(cards, ROLLER_FIXTURE.f51Day);
  assert.equal(cards.find((c) => c.name === '1:1 Lesson').soldOut, true);
});

test('rollerProductDetailFromPage reads a product’s own title, description and real bookable times', async () => {
  const page = { async evaluate(fn) { return ROLLER_FIXTURE.f51SessionDetail; } };
  const detail = await rollerProductDetailFromPage(page);
  assert.deepEqual(detail.times, ['14:00', '16:00', '18:00']);
});

test('rollerEventRowsForProduct emits one row per real bookable time, typeHint "session" outside the Lessons category', () => {
  const rows = rollerEventRowsForProduct({
    sourceId: 'f51-folkestone',
    url: 'https://ecom.roller.app/f51/mainsitev1/en/product/631256?date=2026-09-09',
    location: 'F51, Folkestone',
    date: '2026-09-09',
    category: 'Skate Park',
    detail: ROLLER_FIXTURE.f51SessionDetail
  });
  assert.equal(rows.length, 3);
  assert.deepEqual(rows.map((r) => r.startTime), ['14:00', '16:00', '18:00']);
  assert.equal(rows.every((r) => r.startDate === '2026-09-09' && r.title === '2 Hour Session'), true);
  assert.equal(rows.every((r) => r.typeHint === 'session'), true);
  // 2026-09-09 is a Wednesday — one series per time, so a rerun replaces
  // rather than duplicating each of the day's three slots independently.
  assert.deepEqual(new Set(rows.map((r) => r.seriesKey)), new Set([
    'f51-folkestone:wednesday:14:00:2-hour-session',
    'f51-folkestone:wednesday:16:00:2-hour-session',
    'f51-folkestone:wednesday:18:00:2-hour-session'
  ]));
});

test('rollerEventRowsForProduct reads typeHint "lesson" from the Lessons category', () => {
  const rows = rollerEventRowsForProduct({
    sourceId: 'f51-folkestone',
    url: 'https://example.invalid',
    date: '2026-09-09',
    category: 'Lessons',
    detail: ROLLER_FIXTURE.f51LessonDetail
  });
  assert.equal(rows.length, 1);
  assert.equal(rows[0].startTime, '17:00');
  assert.equal(rows[0].typeHint, 'lesson');
});

test('rollerEventRowsForProduct emits one all-day row when the product’s own page shows no bookable time', () => {
  const rows = rollerEventRowsForProduct({
    sourceId: 'graystone-manchester',
    url: 'https://example.invalid',
    date: '2026-09-02',
    category: 'EVENTS',
    detail: { title: '🍂 GIRLS NIGHT 2nd SEPTEMBER: NEW SEASON, NEW GOALS 🍂🛹', description: '', times: [] }
  });
  assert.equal(rows.length, 1);
  assert.equal(rows[0].startTime, null);
  assert.match(rows[0].seriesKey, /:allday:/);
});

test('rollerEventRowsForProduct reads comp/jam off lib/classify.mjs’s own keyword table before falling back to "session"', () => {
  const rows = rollerEventRowsForProduct({
    sourceId: 'graystone-manchester',
    url: 'https://example.invalid',
    date: '2026-09-12',
    category: 'EVENTS',
    detail: { title: 'GRAYSTONE CLASH 2026 | Scooter Comp', description: 'GRAYSTONE CLASH 🛴 Saturday 12th September 2026 | 2pm to 9pm', times: [] }
  });
  assert.equal(rows[0].typeHint, 'comp');
});

test('rollerEventRowsForProduct reads workshop off the same keyword table, not just comp/jam/demo', () => {
  // The type branch used to only let comp/jam/demo through and fall back to
  // "session" for everything else, which put a Roller venue's own "Deck
  // Painting Workshop" listing under EVENTS out as a session.
  const rows = rollerEventRowsForProduct({
    sourceId: 'graystone-manchester',
    url: 'https://example.invalid',
    date: '2026-09-12',
    category: 'EVENTS',
    detail: { title: 'Deck Painting Workshop', description: 'Bring your own deck and get creative.', times: [] }
  });
  assert.equal(rows[0].typeHint, 'workshop');
});

test('rollerEventRowsForProduct drops a detail read with no title at all', () => {
  assert.deepEqual(rollerEventRowsForProduct({ sourceId: 'x', url: 'https://example.invalid', date: '2026-09-09', category: 'EVENTS', detail: { title: '', times: [] } }), []);
});

/**
 * A fake page for `crawlRollerProducts`: no real Chromium. `cardsByDate` is
 * `{ [date]: [{category, name, description, soldOut}, …] }`, one day's own
 * listing; `detailByProduct` is `{ [name]: {title, description, times} }`,
 * what each kept product's own page shows — a description or title naming
 * a real date is how a fixed one-off's own real date reaches
 * `crawlRollerProducts`, the same as the live site. Distinguishes
 * `rollerDayProductsFromPage`'s `page.evaluate(fn)` (no second argument)
 * from `clickRollerCard`'s `page.evaluate(fn, {category, name})` by the
 * second argument's shape, then tracks which product (if any) the page is
 * currently showing so a *third*, otherwise-identical no-argument
 * `page.evaluate(fn)` (`rollerProductDetailFromPage`'s own) reads that
 * product's detail instead of the day's card list.
 */
function fakeRollerPage({ cardsByDate, detailByProduct = {} }) {
  let currentUrl = null;
  let currentDate = null;
  let viewingProduct = null;
  const gotoUrls = [];
  const opened = [];

  const page = {
    url: () => currentUrl,
    async goto(url) {
      gotoUrls.push(url);
      currentUrl = url;
      const match = /[?&]date=(\d{4}-\d{2}-\d{2})/.exec(url);
      if (match) currentDate = match[1];
      viewingProduct = null;
    },
    async waitForSelector() {},
    async waitForLoadState() {},
    async evaluate(fn, arg) {
      if (arg && typeof arg === 'object' && 'category' in arg) {
        const card = (cardsByDate[currentDate] ?? []).find((c) => c.category === arg.category && c.name === arg.name);
        if (!card) return false;
        opened.push({ date: currentDate, name: arg.name });
        viewingProduct = arg.name;
        currentUrl = `https://example.invalid/product/${encodeURIComponent(arg.name)}?date=${currentDate}`;
        return true;
      }
      if (viewingProduct) return detailByProduct[viewingProduct] ?? { title: null, description: null, times: [] };
      return cardsByDate[currentDate] ?? [];
    }
  };
  return { page, gotoUrls, opened };
}

test('crawlRollerProducts reads only the categories config.eventCategories matches, one navigation per day plus one per product', async () => {
  const cardsByDate = { '2026-09-09': ROLLER_FIXTURE.f51Day };
  const detailByProduct = {
    'Intro To Skateboarding – Ages 12-17': ROLLER_FIXTURE.f51LessonDetail,
    '1:1 Lesson': { title: '1:1 Lesson', description: 'Book a 1:1 lesson…', times: [] }
  };
  const { page, gotoUrls, opened } = fakeRollerPage({ cardsByDate, detailByProduct });
  const config = { url: 'https://ecom.roller.app/f51/mainsitev1/en/products', maxDays: 1, location: 'F51, Folkestone' };
  const { events, notes } = await crawlRollerProducts(page, config, { today: '2026-09-09', wait: async () => {}, sourceId: 'f51-folkestone' });

  // Only "Lessons" matches the default eventCategories on F51's own
  // headings — Skate Park, Memberships, Gift Vouchers and Birthday Parties
  // are never even opened.
  assert.deepEqual(new Set(opened.map((o) => o.name)), new Set(['Intro To Skateboarding – Ages 12-17', '1:1 Lesson']));
  assert.equal(gotoUrls[0], 'https://ecom.roller.app/f51/mainsitev1/en/products?date=2026-09-09');

  const intro = events.find((e) => e.title.startsWith('Intro To Skateboarding'));
  assert.equal(intro.typeHint, 'lesson');
  assert.equal(intro.startTime, '17:00');

  // A sold-out product (§18f: "still an event") is opened and read exactly
  // like any other — this one's own page happened to show no bookable time,
  // so it becomes one all-day row rather than being skipped for being sold out.
  const oneToOne = events.find((e) => e.title === '1:1 Lesson');
  assert.ok(oneToOne, 'a sold-out card is still opened and read');
  assert.equal(oneToOne.startTime, null);
  assert.deepEqual(notes, []);
});

test('crawlRollerProducts keeps a venue’s own "EVENTS" heading and drops general entry that only excludeProducts catches', async () => {
  const cardsByDate = { '2026-09-12': ROLLER_FIXTURE.graystoneEventsDay };
  const detailByProduct = {
    'GRAYSTONE CLASH 2026 | Scooter Comp': { title: 'GRAYSTONE CLASH 2026 | Scooter Comp', description: 'GRAYSTONE CLASH 🛴 Saturday 12th September 2026 | 2pm to 9pm', times: ['14:00'] },
    'SKATE NIGHT!': { title: 'SKATE NIGHT!', description: 'Every Thursday 7-10pm', times: ['19:00'] },
    '🍂 GIRLS NIGHT 2nd SEPTEMBER: NEW SEASON, NEW GOALS 🍂🛹': { title: '🍂 GIRLS NIGHT 2nd SEPTEMBER: NEW SEASON, NEW GOALS 🍂🛹', description: '', times: [] }
  };
  const { page, opened } = fakeRollerPage({ cardsByDate, detailByProduct });
  const config = { url: 'https://ecom.roller.app/graystoneactionsports/booknow/en/products', maxDays: 1, location: 'Graystone Action Sports, Salford' };
  const { events } = await crawlRollerProducts(page, config, { today: '2026-09-12', wait: async () => {}, sourceId: 'graystone-manchester' });

  // "OPEN SESSION" matches config.eventCategories by name alone (it
  // contains "session"), but every one of its own products — "2 HR OPEN
  // SESSION", "4 HR…", "6 HR…" — matches the default excludeProducts
  // pattern's duration-and-unit limb, so none of the three is ever opened.
  assert.equal(opened.some((o) => /OPEN SESSION/.test(o.name)), false);
  assert.deepEqual(new Set(opened.map((o) => o.name)), new Set(['GRAYSTONE CLASH 2026 | Scooter Comp', 'SKATE NIGHT!', '🍂 GIRLS NIGHT 2nd SEPTEMBER: NEW SEASON, NEW GOALS 🍂🛹']));
  assert.equal(events.length, 3);
  assert.equal(events.find((e) => e.title.startsWith('GRAYSTONE CLASH')).typeHint, 'comp');
});

test('crawlRollerProducts reads a card’s own real date from its own text, and only opens it once', async () => {
  // "GRAYSTONE CLASH" sits under the EVENTS heading on every day's own card
  // list (checked live) — its own description, not the url its click
  // happens to land on (checked live too: that always names whichever day
  // it was opened from), is what actually says it is really 12 September.
  const cardsByDate = {
    '2026-09-09': [{ category: 'EVENTS', name: 'GRAYSTONE CLASH', description: '', soldOut: false }],
    '2026-09-10': [{ category: 'EVENTS', name: 'GRAYSTONE CLASH', description: '', soldOut: false }],
    '2026-09-11': [{ category: 'EVENTS', name: 'GRAYSTONE CLASH', description: '', soldOut: false }]
  };
  const detailByProduct = {
    'GRAYSTONE CLASH': { title: 'GRAYSTONE CLASH', description: 'GRAYSTONE CLASH 🛴 Saturday 12th September 2026 | 2pm to 9pm', times: [] }
  };
  const { page, opened } = fakeRollerPage({ cardsByDate, detailByProduct });
  const config = { url: 'https://example.invalid', maxDays: 3 };
  const { events } = await crawlRollerProducts(page, config, { today: '2026-09-09', wait: async () => {}, sourceId: 'graystone-manchester' });

  // Opened once, on the first day it was seen — never reopened on the two
  // later days once its own fixed date is known.
  assert.equal(opened.length, 1);
  assert.equal(events.length, 1);
  assert.equal(events[0].startDate, '2026-09-12');
});

test('crawlRollerProducts still recognises a fixed one-off once the walk reaches its own real date, and does not start reopening it again afterward', async () => {
  // A regression case: the day the walk happens to coincide with the
  // product's own real date must not be read as "this is day-varying after
  // all" and forget what every day before it already established.
  const cardsByDate = {};
  for (const day of ['2026-09-09', '2026-09-10', '2026-09-11', '2026-09-12', '2026-09-13', '2026-09-14']) {
    cardsByDate[day] = [{ category: 'EVENTS', name: 'GRAYSTONE CLASH', description: '', soldOut: false }];
  }
  const detailByProduct = {
    'GRAYSTONE CLASH': { title: 'GRAYSTONE CLASH', description: 'Saturday 12th September 2026 | 2pm to 9pm', times: [] }
  };
  const { page, opened } = fakeRollerPage({ cardsByDate, detailByProduct });
  const config = { url: 'https://example.invalid', maxDays: 6 };
  const { events } = await crawlRollerProducts(page, config, { today: '2026-09-09', wait: async () => {}, sourceId: 'graystone-manchester' });

  // Opened on day one (09-09, its real date not yet known) and again on
  // 09-12 (the walk's own date happens to match its real one) — never on
  // 09-10, 09-11, 09-13 or 09-14, and never twice for the same reason.
  assert.equal(opened.length, 2);
  assert.deepEqual(events.map((e) => e.startDate), ['2026-09-12', '2026-09-12']);
});

test('crawlRollerProducts reads a card’s own date from its title when it has no description', async () => {
  const cardsByDate = {
    '2026-09-09': [{ category: 'EVENTS', name: 'GIRLS NIGHT', description: '', soldOut: false }],
    '2026-09-10': [{ category: 'EVENTS', name: 'GIRLS NIGHT', description: '', soldOut: false }]
  };
  const detailByProduct = { 'GIRLS NIGHT': { title: '🍂 GIRLS NIGHT 2nd SEPTEMBER: NEW SEASON 🍂', description: '', times: [] } };
  const { page, opened } = fakeRollerPage({ cardsByDate, detailByProduct });
  const config = { url: 'https://example.invalid', maxDays: 2 };
  const { events } = await crawlRollerProducts(page, config, { today: '2026-09-09', wait: async () => {}, sourceId: 'graystone-manchester' });
  assert.equal(opened.length, 1);
  assert.equal(events[0].startDate, '2026-09-02');
});

test('crawlRollerProducts reads "every <weekday>" as a weekly period anchored at the next real occurrence, not a fresh one-off every day it is seen', async () => {
  // A regression case: "SKATE NIGHT!" (real, Graystone's own "EVENTS"
  // heading) names no calendar date anywhere, only "Every Thursday", and
  // — checked live — sits on every single day's own card list regardless
  // of the actual weekday. Reading it fresh on all six of these days
  // (2026-09-09 is a Wednesday) would publish it on every one of them,
  // most of which are not really Thursdays at all.
  const cardsByDate = {};
  for (const day of ['2026-09-09', '2026-09-10', '2026-09-11', '2026-09-12', '2026-09-13', '2026-09-14']) {
    cardsByDate[day] = [{ category: 'EVENTS', name: 'SKATE NIGHT!', description: '', soldOut: false }];
  }
  const detailByProduct = {
    'SKATE NIGHT!': { title: 'SKATE NIGHT!', description: 'Access to all areas & Playground is reserved for skateboarders ONLY.\n\nEvery Thursday 7-10pm', times: ['19:00'] }
  };
  const { page, opened } = fakeRollerPage({ cardsByDate, detailByProduct });
  const config = { url: 'https://example.invalid', maxDays: 6 };
  const { events } = await crawlRollerProducts(page, config, { today: '2026-09-09', wait: async () => {}, sourceId: 'graystone-manchester' });

  // Opened on day one (09-09, a Wednesday — its own weekly rhythm not yet
  // known) and again on 09-10 (the walk's own date happens to be the
  // Thursday itself) — never on the four days that are not a Thursday.
  assert.equal(opened.length, 2);
  assert.equal(events.every((e) => e.startDate === '2026-09-10'), true, 'anchored at the next real Thursday, not the day it happened to be opened from');
  assert.equal(events.every((e) => e.period === 7), true);
});

test('crawlRollerProducts stops with a note once config.maxPages is reached, rather than reading every remaining day', async () => {
  const cardsByDate = {
    '2026-09-09': [{ category: 'Lessons', name: 'A', description: '', soldOut: false }],
    '2026-09-10': [{ category: 'Lessons', name: 'B', description: '', soldOut: false }],
    '2026-09-11': [{ category: 'Lessons', name: 'C', description: '', soldOut: false }]
  };
  const detailByProduct = {
    A: { title: 'A', description: '', times: ['10:00'] },
    B: { title: 'B', description: '', times: ['10:00'] },
    C: { title: 'C', description: '', times: ['10:00'] }
  };
  const { page } = fakeRollerPage({ cardsByDate, detailByProduct });
  const config = { url: 'https://example.invalid', maxDays: 3, maxPages: 2 };
  const { events, notes } = await crawlRollerProducts(page, config, { today: '2026-09-09', wait: async () => {}, sourceId: 'x' });
  // Budget of 2 navigations: one day listing, one product open — day two
  // and three are never reached.
  assert.equal(events.length, 1);
  assert.match(notes.join('\n'), /reached config\.maxPages/);
});

// ---------------------------------------------------------------- §18g consent is a record, not a gate

test('crawl runs without consent — §18g retired the gate this file used to enforce', async () => {
  const weeks = [[{ label: 'Tuesday the 8th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }]];
  const source = {
    id: 'no-consent-source',
    config: { url: 'https://example.invalid', extract: 'wixBookingsWeek', maxPages: 1 }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => fakeBrowser(weeks) };
  const { events } = await crawl(source, ctx);
  assert.equal(events.length, 1);
});

test('crawl still logs consent when a source carries one, purely as a record', async () => {
  const weeks = [[{ label: 'Tuesday the 8th', sessions: [] }]];
  const source = {
    id: 'flo-derby',
    consent: { by: 'venue owner, by text', on: '2026-09-08', how: 'in person' },
    config: { url: 'https://example.invalid', extract: 'wixBookingsWeek', maxPages: 1 }
  };
  const lines = [];
  const ctx = { today: '2026-09-08', launchChromium: async () => fakeBrowser(weeks), log: (l) => lines.push(l) };
  await crawl(source, ctx);
  assert.ok(lines.some((l) => l.includes('consent: in person 2026-09-08')));
});

// ---------------------------------------------------------------- orchestration, against a fake browser

/** A fake `page`/`browser` pair: no real Chromium, so this runs everywhere `node --test` does. */
function fakeBrowser(weeks, { waitForCalls = [] } = {}) {
  let index = 0;
  return {
    async newPage() {
      return {
        async goto() {},
        getByRole(_role, opts) {
          const isNextWeek = opts?.name instanceof RegExp;
          return {
            async count() {
              return isNextWeek && index + 1 < weeks.length ? 1 : 0;
            },
            async click() {
              if (isNextWeek) index += 1;
            },
            first() {
              return this;
            }
          };
        },
        async waitForSelector(selector) {
          waitForCalls.push(selector);
        },
        async waitForLoadState() {},
        async waitForFunction() {},
        getByText() {
          return { async waitFor() {} };
        },
        async evaluate() {
          return weeks[index];
        },
        async content() {
          return `<html>${index}</html>`;
        }
      };
    },
    async close() {}
  };
}

test('crawl walks one week at a time, up to maxPages, calling the named extractor each time', async () => {
  const weeks = [
    [{ label: 'Tuesday the 8th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }],
    [{ label: 'Tuesday the 15th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }],
    [{ label: 'Tuesday the 22nd', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }]
  ];
  const source = {
    id: 'flo-derby',
    consent: { by: 'x', on: '2026-09-08', how: 'in person' },
    config: { url: 'https://www.floskatepark.com/book-online', extract: 'wixBookingsWeek', maxPages: 2 }
  };
  const ticks = [];
  const ctx = {
    today: '2026-09-08',
    launchChromium: async () => fakeBrowser(weeks),
    sleep: async (ms) => ticks.push(ms)
  };
  const { events, notes } = await crawl(source, ctx);
  // maxPages: 2 stops after the first "next week" click, i.e. two weeks read.
  assert.deepEqual(events.map((e) => e.startDate), ['2026-09-08', '2026-09-15']);
  assert.deepEqual(ticks, [1000], 'one pause, between the two navigations maxPages allowed');
  assert.deepEqual(notes, []);
});

test('crawl uses config.nextControlName instead of "next week" when a source names one', async () => {
  const weeks = [
    [{ label: 'Tuesday the 8th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }],
    [{ label: 'Tuesday the 15th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }]
  ];
  const source = {
    id: 'asylum-huthwaite',
    config: { url: 'https://example.invalid', extract: 'wixBookingsWeek', maxPages: 2, nextControlName: '+8 Days' }
  };
  // fakeBrowser's getByRole only recognises a RegExp name — asylum's own
  // config names a plain string, so this drives the real clickNextControl
  // matching logic (escaped, case-insensitive) against a bespoke fake.
  let clicked = 0;
  const fakePage = {
    async goto() {},
    getByRole(_role, opts) {
      // Distinguishes the real "+8 Days" lookup from the best-effort cookie
      // "Accept" dismiss `crawl` also tries every run — only the former may
      // ever report a match or advance `clicked`.
      const matches = opts?.name instanceof RegExp && opts.name.test('+8 Days');
      return {
        async count() {
          return matches && clicked === 0 ? 1 : 0;
        },
        async click() {
          if (matches) clicked += 1;
        },
        first() {
          return this;
        }
      };
    },
    async waitForSelector() {},
    async waitForLoadState() {},
    async waitForFunction() {},
    async content() {
      return `<html>${clicked}</html>`;
    },
    getByText() {
      return { async waitFor() {} };
    },
    async evaluate() {
      return weeks[clicked];
    }
  };
  const ctx = {
    today: '2026-09-08',
    launchChromium: async () => ({ newPage: async () => fakePage, close: async () => {} }),
    sleep: async () => {}
  };
  const { events } = await crawl(source, ctx);
  assert.equal(clicked, 1);
  assert.deepEqual(events.map((e) => e.startDate), ['2026-09-08', '2026-09-15']);
});

test('crawl waits config.postClickDelayMs after a click settles, for a postback that lags networkidle', async () => {
  const weeks = [
    [{ label: 'Tuesday the 8th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }],
    [{ label: 'Tuesday the 15th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }]
  ];
  const source = {
    id: 'asylum-huthwaite',
    config: { url: 'https://example.invalid', extract: 'wixBookingsWeek', maxPages: 2, postClickDelayMs: 2_500 }
  };
  const ticks = [];
  const ctx = { today: '2026-09-08', launchChromium: async () => fakeBrowser(weeks), sleep: async (ms) => ticks.push(ms) };
  await crawl(source, ctx);
  // NAV_INTERVAL_MS's own pause, then the extra settle this config asks for.
  assert.deepEqual(ticks, [1000, 2500]);
});

test('crawl narrows its before/after advance check to config.advanceSelector when a source names one', async () => {
  // Real Asylum shape: `document.documentElement` keeps "changing" on every
  // read regardless of the click (an analytics pixel, in real life), so a
  // whole-page diff would report an advance immediately whether or not the
  // grid actually moved on. `advanceSelector` is what asks the narrower,
  // honest question instead — checked here by asserting the exact selector
  // reaches both the before-click snapshot and the after-click wait.
  const weeks = [
    [{ label: 'Tuesday the 8th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }],
    [{ label: 'Tuesday the 15th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }]
  ];
  const source = {
    id: 'asylum-huthwaite',
    config: { url: 'https://example.invalid', extract: 'wixBookingsWeek', maxPages: 2, advanceSelector: 'a.bookingClick' }
  };
  let index = 0;
  const snapshotSelectors = [];
  const waitSelectors = [];
  const fakePage = {
    async goto() {},
    getByRole(_role, opts) {
      const isNext = opts?.name instanceof RegExp;
      return {
        async count() {
          return isNext && index + 1 < weeks.length ? 1 : 0;
        },
        async click() {
          if (isNext) index += 1;
        },
        first() {
          return this;
        }
      };
    },
    async waitForSelector() {},
    async waitForLoadState() {},
    async waitForFunction(fn, arg) {
      waitSelectors.push(arg?.sel);
    },
    getByText() {
      return { async waitFor() {} };
    },
    async evaluate(fn, sel) {
      if (sel !== undefined) {
        snapshotSelectors.push(sel);
        return `slot-${index}`;
      }
      return weeks[index];
    }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => ({ newPage: async () => fakePage, close: async () => {} }), sleep: async () => {} };
  const { events } = await crawl(source, ctx);
  assert.deepEqual(snapshotSelectors, ['a.bookingClick']);
  assert.deepEqual(waitSelectors, ['a.bookingClick']);
  assert.deepEqual(events.map((e) => e.startDate), ['2026-09-08', '2026-09-15']);
});

test('crawl stops early, with a note, when the widget has no further "next week" control', async () => {
  const weeks = [[{ label: 'Tuesday the 8th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }]];
  const source = {
    id: 'flo-derby',
    consent: { by: 'x', on: '2026-09-08', how: 'in person' },
    config: { url: 'https://www.floskatepark.com/book-online', extract: 'wixBookingsWeek', maxPages: 8 }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => fakeBrowser(weeks), sleep: async () => {} };
  const { events, notes } = await crawl(source, ctx);
  assert.equal(events.length, 1);
  assert.match(notes[0], /no "next week" control found/);
});

test('crawl reads config.waitFor as a selector before extracting', async () => {
  const weeks = [[{ label: 'Tuesday the 8th', sessions: [] }]];
  const waitForCalls = [];
  const source = {
    id: 'flo-derby',
    consent: { by: 'x', on: '2026-09-08', how: 'in person' },
    config: {
      url: 'https://www.floskatepark.com/book-online',
      extract: 'wixBookingsWeek',
      maxPages: 1,
      waitFor: '[role="group"][aria-label]'
    }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => fakeBrowser(weeks, { waitForCalls }) };
  await crawl(source, ctx);
  assert.deepEqual(waitForCalls, ['[role="group"][aria-label]']);
});

test('crawl does not treat a `networkidle` timeout alone as fatal once config.waitFor is set', async () => {
  const weeks = [[{ label: 'Tuesday the 8th', sessions: [{ time: '12:00', name: 'Skateboard Only', bookable: true }] }]];
  const browser = fakeBrowser(weeks);
  const originalNewPage = browser.newPage;
  browser.newPage = async (...args) => {
    const page = await originalNewPage.call(browser, ...args);
    // Real Wix pages can keep the network from ever truly idling — this
    // simulates exactly that: `goto` rejects with a Playwright-shaped
    // timeout, even though the widget (as far as `waitFor` is concerned) is
    // really there.
    page.goto = async () => {
      throw new Error('page.goto: Timeout 30000ms exceeded.');
    };
    return page;
  };
  const source = {
    id: 'flo-derby',
    consent: { by: 'x', on: '2026-09-08', how: 'in person' },
    config: {
      url: 'https://www.floskatepark.com/book-online',
      extract: 'wixBookingsWeek',
      maxPages: 1,
      waitFor: '[role="group"][aria-label]'
    }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => browser };
  const { events, notes } = await crawl(source, ctx);
  assert.equal(events.length, 1, 'waitForConfigured, not the networkidle timeout, decided readiness');
  assert.deepEqual(notes, []);
});

test('crawl still stops on a `networkidle` timeout when there is no config.waitFor to fall back on', async () => {
  const browser = fakeBrowser([[{ label: 'Tuesday the 8th', sessions: [] }]]);
  const originalNewPage = browser.newPage;
  browser.newPage = async (...args) => {
    const page = await originalNewPage.call(browser, ...args);
    page.goto = async () => {
      throw new Error('page.goto: Timeout 30000ms exceeded.');
    };
    return page;
  };
  const source = {
    id: 'flo-derby',
    consent: { by: 'x', on: '2026-09-08', how: 'in person' },
    config: { url: 'https://www.floskatepark.com/book-online', extract: 'wixBookingsWeek', maxPages: 1 }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => browser };
  const { events, notes } = await crawl(source, ctx);
  assert.equal(events.length, 0);
  assert.match(notes[0], /Timeout 30000ms exceeded/);
});

test('crawl reports plainly when Chromium is not available, rather than throwing', async () => {
  const source = {
    id: 'flo-derby',
    consent: { by: 'x', on: '2026-09-08', how: 'in person' },
    config: { url: 'https://www.floskatepark.com/book-online', extract: 'wixBookingsWeek' }
  };
  const ctx = {
    today: '2026-09-08',
    launchChromium: async () => {
      const err = new Error('Chromium is not available for Playwright — run `npx playwright install chromium`');
      err.code = 'CHROMIUM_MISSING';
      throw err;
    }
  };
  const { events, notes } = await crawl(source, ctx);
  assert.deepEqual(events, []);
  assert.match(notes[0], /npx playwright install chromium/);
});

test('crawl falls back to the html adapter’s own reading when config.extract is absent and config.html is given', async () => {
  const source = {
    id: 'flo-derby',
    consent: { by: 'x', on: '2026-09-08', how: 'in person' },
    config: {
      url: 'https://example.invalid/book',
      maxPages: 1,
      html: { item: { class: 'card2' }, fields: { title: { class: 'title' }, url: { anchor: true }, date: { class: 'date', as: 'date' } } }
    }
  };
  const fakePage = {
    async goto() {},
    getByRole() {
      return { async count() { return 0; }, async click() {}, first() { return this; } };
    },
    async waitForSelector() {},
    async content() {
      return '<div class="card2"><a class="title" href="/e/1">Skate Night</a><span class="date">19 September</span></div>';
    }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => ({ newPage: async () => fakePage, close: async () => {} }) };
  const { events } = await crawl(source, ctx);
  assert.equal(events.length, 1);
  assert.equal(events[0].title, 'Skate Night');
});

test('crawl reads British Cycling’s real BMX Freestyle row through the registry’s own config.html', async () => {
  const { SOURCES } = await import('../sources/index.mjs');
  const source = SOURCES.find((s) => s.id === 'british-cycling-bmx');
  const html = readFileSync(join(FIXTURES, 'british-cycling-bmx-freestyle.html'), 'utf8');
  const fakePage = {
    async goto() {},
    getByRole() {
      return { async count() { return 0; }, async click() {}, first() { return this; } };
    },
    async waitForSelector() {},
    async content() {
      return html;
    }
  };
  const ctx = { today: '2026-09-08', launchChromium: async () => ({ newPage: async () => fakePage, close: async () => {} }) };
  const { events } = await crawl(source, ctx);
  assert.equal(events.length, 1);
  const event = events[0];
  assert.equal(event.title, '2026 Lloyds National BMX Freestyle Championships');
  assert.equal(event.startDate, '2026-09-26');
  assert.equal(event.location, 'RAF Shawbury - Hanger 59, Shrewsbury');
  assert.equal(event.description, 'BMX Freestyle');
  assert.match(event.url, /\/events\/details\/340198\//);
});

// ---------------------------------------------------------------- real Chromium, if it is on this machine

test('dayGroupsFromPage reads a real page the way the live widget is shaped', async (t) => {
  let chromium;
  try {
    ({ chromium } = await import('playwright'));
  } catch {
    t.skip('playwright is not installed');
    return;
  }

  let browser;
  try {
    browser = await chromium.launch({ headless: true });
  } catch (err) {
    t.skip(`Chromium is not installed: ${err.message}`);
    return;
  }

  try {
    const page = await browser.newPage();
    // The real attribute names Playwright's own inspector found on
    // https://www.floskatepark.com/book-online (2026-09-08) — see the class
    // comment above `dayGroupsFromPage` for why `data-hook`, not a class name.
    await page.setContent(`
      <div role="group" aria-label="Monday the 7th"></div>
      <div role="group" aria-label="Wednesday the 9th">
        <div data-hook="agenda-slot-1">
          <p data-hook="agenda-slot-time">17:00</p>
          <p data-hook="agenda-slot-service-name">Women and Girls - Skateboard Only</p>
          <button data-hook="agenda-slot-cta" aria-disabled="false">Book</button>
        </div>
        <div data-hook="agenda-slot-2">
          <p data-hook="agenda-slot-time">12:00</p>
          <p data-hook="agenda-slot-service-name">Skateboard/ Quad/ Inline/ Scooters</p>
          <button data-hook="agenda-slot-cta" aria-disabled="true" disabled>Book</button>
        </div>
      </div>
    `);
    const dayGroups = await dayGroupsFromPage(page);
    assert.deepEqual(
      dayGroups.map((g) => g.label),
      ['Monday the 7th', 'Wednesday the 9th'],
      'both real day groups are read, whether or not a day has any sessions in it'
    );
    assert.deepEqual(dayGroups[0].sessions, [], 'a day with no slots is an empty group, not a missing one');
    assert.equal(dayGroups[1].sessions.length, 2);
    assert.equal(dayGroups[1].sessions[0].name, 'Women and Girls - Skateboard Only');
    assert.equal(dayGroups[1].sessions[0].bookable, true);
    assert.equal(dayGroups[1].sessions[1].bookable, false, 'aria-disabled="true" reads as not bookable');
  } finally {
    await browser.close();
  }
});

test('rollerProductDetailFromPage strips a real "N left" capacity count off a time button, real DOM', async (t) => {
  let chromium;
  try {
    ({ chromium } = await import('playwright'));
  } catch {
    t.skip('playwright is not installed');
    return;
  }

  let browser;
  try {
    browser = await chromium.launch({ headless: true });
  } catch (err) {
    t.skip(`Chromium is not installed: ${err.message}`);
    return;
  }

  try {
    const page = await browser.newPage();
    // Roller's own live shape, checked on Graystone's product page
    // (2026-09-09): a button whose text is the time, then — only when more
    // than one session runs that hour — a remaining-capacity count right
    // after it with no separator of its own.
    await page.setContent(`
      <h1 id="product-details-title">SKATE NIGHT!</h1>
      <p id="product-details-short-product-description">Every Thursday 7-10pm</p>
      <table class="attending-table">
        <tr><td><button class="select-session">7:00 pm 125 left</button></td></tr>
        <tr><td><button class="select-session">8:00pm</button></td></tr>
      </table>
    `);
    const detail = await rollerProductDetailFromPage(page);
    assert.deepEqual(detail.times, ['7:00 pm', '8:00pm']);
  } finally {
    await browser.close();
  }
});
