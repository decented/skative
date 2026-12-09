import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  addDays,
  daysBetween,
  epochDay,
  isDate,
  isoWeekday,
  localFromUnix,
  onOrAfterWeekday,
  parseClock,
  parseHumanDate,
  parseTimeRange,
  parseTimestamp,
  resolveDayDate,
  timestampToUnix,
  todayIn,
  UK_TZ,
  unixFromDateTime,
  unixFromLocal
} from './dates.mjs';

test('isDate rejects impossible days', () => {
  assert.equal(isDate('2026-09-19'), true);
  assert.equal(isDate('2026-02-30'), false);
  assert.equal(isDate('2024-02-29'), true);
  assert.equal(isDate('2026-13-01'), false);
  assert.equal(isDate('19/09/2026'), false);
});

test('addDays crosses months, years and the DST boundary without drift', () => {
  assert.equal(addDays('2026-09-30', 1), '2026-10-01');
  assert.equal(addDays('2026-12-31', 1), '2027-01-01');
  assert.equal(addDays('2026-03-28', 2), '2026-03-30'); // clocks go forward on the 29th
  assert.equal(addDays('2026-10-24', 2), '2026-10-26'); // and back on the 25th
  assert.equal(addDays('2026-09-01', -1), '2026-08-31');
  assert.equal(daysBetween('2026-09-01', '2026-10-01'), 30);
});

test('isoWeekday puts Monday at 1 and Sunday at 7', () => {
  assert.equal(isoWeekday('2026-09-07'), 1);
  assert.equal(isoWeekday('2026-09-13'), 7);
});

test('onOrAfterWeekday lands on the date itself when it already matches', () => {
  // 2026-06-01 is a Monday (§18f's The XC: "From 1st June 2026").
  assert.equal(onOrAfterWeekday('2026-06-01', 1), '2026-06-01');
  assert.equal(onOrAfterWeekday('2026-06-01', 5), '2026-06-05', 'the first Friday on or after the 1st');
  assert.equal(onOrAfterWeekday('2026-06-01', 7), '2026-06-07', 'the first Sunday on or after the 1st');
  // A weekday already passed this week rolls forward a full week, not back.
  assert.equal(onOrAfterWeekday('2026-06-07', 1), '2026-06-08');
});

test('epochDay matches the D tag Nip52Event.kt writes', () => {
  assert.equal(epochDay('1970-01-01'), 0);
  assert.equal(epochDay('2026-04-11'), Math.floor(Date.parse('2026-04-11T00:00:00Z') / 86_400_000));
  assert.equal(epochDay('nope'), null);
});

test('unixFromLocal resolves a wall clock through British Summer Time', () => {
  // 1 September 2026 18:00 in London is BST, so 17:00 UTC.
  assert.equal(unixFromLocal({ year: 2026, month: 9, day: 1, hour: 18 }, UK_TZ), Date.parse('2026-09-01T17:00:00Z') / 1000);
  // 1 December is GMT, so the same wall clock is 18:00 UTC.
  assert.equal(unixFromLocal({ year: 2026, month: 12, day: 1, hour: 18 }, UK_TZ), Date.parse('2026-12-01T18:00:00Z') / 1000);
});

test('unixFromLocal round-trips through localFromUnix on both sides of a DST change', () => {
  for (const date of ['2026-03-28', '2026-03-30', '2026-10-24', '2026-10-26']) {
    const unix = unixFromDateTime(date, '19:30', UK_TZ);
    assert.deepEqual(localFromUnix(unix, UK_TZ), { date, time: '19:30' });
  }
});

test('parseClock reads the shapes a venue writes', () => {
  assert.equal(parseClock('10:30').text, '10:30');
  assert.equal(parseClock('7pm').text, '19:00');
  assert.equal(parseClock('7:30 PM').text, '19:30');
  assert.equal(parseClock('12am').text, '00:00');
  assert.equal(parseClock('12pm').text, '12:00');
  assert.equal(parseClock('9.15').text, '09:15');
  assert.equal(parseClock('1930').text, '19:30');
  assert.equal(parseClock('not a time'), null);
  assert.equal(parseClock('10:75'), null);
});

test('parseTimeRange splits en dashes, hyphens and the word "to"', () => {
  assert.deepEqual(parseTimeRange('10:30 – 19:00'), { start: '10:30', end: '19:00' });
  assert.deepEqual(parseTimeRange('7pm-11pm'), { start: '19:00', end: '23:00' });
  assert.deepEqual(parseTimeRange('10am to 4pm'), { start: '10:00', end: '16:00' });
  assert.deepEqual(parseTimeRange('18:00'), { start: '18:00', end: null });
  assert.equal(parseTimeRange('doors when we feel like it'), null);
});

test('M21: parseTimeRange does not borrow pm when that would start after the end', () => {
  assert.deepEqual(parseTimeRange('10-2pm'), { start: '10:00', end: '14:00' });
  assert.deepEqual(parseTimeRange('11:30-1pm'), { start: '11:30', end: '13:00' });
  assert.deepEqual(parseTimeRange('6-9pm'), { start: '18:00', end: '21:00' });
});

test('parseTimeRange borrows the end’s pm for a bare start hour, a real Roller shorthand', () => {
  assert.deepEqual(parseTimeRange('Every Thursday 7-10pm'), { start: '19:00', end: '22:00' });
  assert.deepEqual(parseTimeRange('2pm to 9pm'), { start: '14:00', end: '21:00' });
  // A start that already names its own meridiem, or an am end, is untouched.
  assert.deepEqual(parseTimeRange('9am-10pm'), { start: '09:00', end: '22:00' });
  assert.deepEqual(parseTimeRange('9-10am'), { start: '09:00', end: '10:00' });
});

test('parseHumanDate reads UK order and ordinal suffixes', () => {
  assert.equal(parseHumanDate('19TH SEP 2026'), '2026-09-19');
  assert.equal(parseHumanDate('Sat 19 September 2026'), '2026-09-19');
  assert.equal(parseHumanDate('September 19, 2026'), '2026-09-19');
  assert.equal(parseHumanDate('19/09/2026'), '2026-09-19');
  assert.equal(parseHumanDate('2026-09-19'), '2026-09-19');
});

test('parseHumanDate uses a default year only when one is offered', () => {
  assert.equal(parseHumanDate('19 September', 2026), '2026-09-19');
  assert.equal(parseHumanDate('19 September'), null);
});

test('parseHumanDate refuses a date that is not a day', () => {
  assert.equal(parseHumanDate('31 February 2026'), null);
  assert.equal(parseHumanDate('a Tuesday in spring'), null);
});

test('parseTimestamp separates a floating time from one that carries a zone', () => {
  assert.deepEqual(parseTimestamp('2026-09-19'), { date: '2026-09-19', time: null, offsetMinutes: null, hasTime: false });
  assert.deepEqual(parseTimestamp('2026-09-11 16:00:00'), {
    date: '2026-09-11',
    time: '16:00',
    offsetMinutes: null,
    hasTime: true
  });
  assert.deepEqual(parseTimestamp('2026-09-11T16:00:00Z'), {
    date: '2026-09-11',
    time: '16:00',
    offsetMinutes: 0,
    hasTime: true
  });
  assert.equal(parseTimestamp('2026-09-11T16:00:00+02:00').offsetMinutes, 120);
  assert.equal(parseTimestamp('20260919T103000Z').time, '10:30');
  assert.equal(parseTimestamp('2026-09-11T16:00:00.123+02:00').offsetMinutes, 120);
  for (const invalid of ['2026-09-11T25:00', '20260911T126000Z', '2026-09-11T12:00+01:90', '2026-09-11bad', 'nonsense']) {
    assert.equal(parseTimestamp(invalid), null);
  }
});

test('timestampToUnix reads a floating time as the venue local one', () => {
  const floating = timestampToUnix(parseTimestamp('2026-09-11 16:00:00'), UK_TZ);
  assert.equal(floating, Date.parse('2026-09-11T15:00:00Z') / 1000);
  const zoned = timestampToUnix(parseTimestamp('2026-09-11T16:00:00Z'), UK_TZ);
  assert.equal(zoned, Date.parse('2026-09-11T16:00:00Z') / 1000);
});

test('todayIn reads the London date, not the process one', () => {
  // 23:30 UTC on 30 June is already 1 July in London (BST).
  assert.equal(todayIn(Date.parse('2026-06-30T23:30:00Z'), UK_TZ), '2026-07-01');
  assert.equal(todayIn(Date.parse('2026-12-30T23:30:00Z'), UK_TZ), '2026-12-30');
});

// ---------------------------------------------------------------- resolveDayDate (§18f, the browser adapter)

test('resolveDayDate reads a booking widget’s "Weekday the Nth" against a reference date', () => {
  // 2026-09-08 is a Tuesday; the label names the very next day.
  assert.equal(resolveDayDate('Wednesday the 9th', '2026-09-08'), '2026-09-09');
  // The reference date can be the day itself.
  assert.equal(resolveDayDate('Tuesday the 8th', '2026-09-08'), '2026-09-08');
});

test('resolveDayDate crosses a month boundary when the widget’s week does', () => {
  // 2026-09-28 is a Monday; "Thursday the 1st" is three days later, in
  // October — the search must not wait for the *next* 1st that is a
  // Thursday, months away.
  assert.equal(resolveDayDate('Thursday the 1st', '2026-09-28'), '2026-10-01');
});

test('resolveDayDate crosses a year boundary the same way', () => {
  // 2026-12-29 is a Tuesday; "Friday the 1st" is three days later, in
  // January 2027.
  assert.equal(resolveDayDate('Friday the 1st', '2026-12-29'), '2027-01-01');
});

test('resolveDayDate is tolerant of case and takes any ordinal suffix', () => {
  assert.equal(resolveDayDate('wednesday THE 9TH', '2026-09-08'), '2026-09-09');
  assert.equal(resolveDayDate('Wednesday the 9', '2026-09-08'), '2026-09-09');
});

test('resolveDayDate refuses a label or a reference date it cannot read', () => {
  assert.equal(resolveDayDate('Someday the 9th', '2026-09-08'), null, 'not a real weekday name');
  assert.equal(resolveDayDate('Wednesday', '2026-09-08'), null, 'no day-of-month at all');
  assert.equal(resolveDayDate('Wednesday the 9th', 'not-a-date'), null);
  assert.equal(resolveDayDate('Wednesday the 9th', null), null);
});
