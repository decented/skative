import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { dirname } from 'node:path';

import { expandRecurrence, parseIcs, parseLine, parseRRule, unescapeText, unfold } from './ical.mjs';

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), '..', 'fixtures');
const ICS = readFileSync(join(FIXTURES, 'sessions.ics'), 'utf8');

test('unfold rejoins continuation lines', () => {
  assert.equal(unfold('SUMMARY:one\n two'), 'SUMMARY:onetwo');
  assert.equal(unfold('SUMMARY:one\r\n\ttwo'), 'SUMMARY:onetwo');
});

test('parseLine keeps a colon inside a quoted parameter', () => {
  const line = 'DTSTART;TZID="Europe/London":20260901T180000';
  assert.deepEqual(parseLine(line), {
    name: 'DTSTART',
    params: { TZID: 'Europe/London' },
    value: '20260901T180000'
  });
});

test('unescapeText undoes the escapes RFC 5545 requires', () => {
  assert.equal(unescapeText('first timers\\, ages 8+.\\nBook'), 'first timers, ages 8+.\nBook');
});

test('parseIcs finds every VEVENT and unfolds its summary', () => {
  const events = parseIcs(ICS);
  assert.equal(events.length, 4);
  assert.equal(events[0].props.SUMMARY.value, 'Beginners Night — skate and scooter');
  assert.equal(events[0].props.DTSTART.params.TZID, 'Europe/London');
  assert.equal(events[1].props.DTSTART.params.VALUE, 'DATE');
  assert.ok(events[2].props.SUMMARY.value.includes('calendar folded across two lines'));
  assert.equal(events[0].multi.EXDATE.length, 1);
});

test('parseRRule reads FREQ, INTERVAL, COUNT, UNTIL and BYDAY ordinals', () => {
  assert.deepEqual(parseRRule('FREQ=WEEKLY;BYDAY=TU;INTERVAL=2'), {
    freq: 'WEEKLY',
    interval: 2,
    count: null,
    until: null,
    byDay: [{ ordinal: null, weekday: 2 }],
    byMonthDay: []
  });
  const monthly = parseRRule('FREQ=MONTHLY;BYDAY=1SA;COUNT=4');
  assert.deepEqual(monthly.byDay, [{ ordinal: 1, weekday: 6 }]);
  assert.equal(monthly.count, 4);
  assert.equal(parseRRule('FREQ=WEEKLY;UNTIL=20261001T000000Z').until, '2026-10-01');
  assert.equal(parseRRule('nonsense'), null);
});

test('weekly expansion honours the window and skips EXDATEs', () => {
  const rule = parseRRule('FREQ=WEEKLY;BYDAY=TU');
  const dates = expandRecurrence(
    { start: '2026-09-01', rule, exdates: ['2026-09-22'] },
    '2026-09-08',
    '2026-10-06'
  );
  assert.deepEqual(dates, ['2026-09-08', '2026-09-15', '2026-09-29', '2026-10-06']);
});

test('weekly INTERVAL counts from the start week, not the window', () => {
  const rule = parseRRule('FREQ=WEEKLY;BYDAY=TU;INTERVAL=2');
  assert.deepEqual(expandRecurrence({ start: '2026-09-01', rule }, '2026-09-01', '2026-10-01'), [
    '2026-09-01',
    '2026-09-15',
    '2026-09-29'
  ]);
});

test('a weekly rule with several BYDAYs comes out in day order', () => {
  const rule = parseRRule('FREQ=WEEKLY;BYDAY=SA,WE');
  assert.deepEqual(expandRecurrence({ start: '2026-09-01', rule }, '2026-09-01', '2026-09-14'), [
    '2026-09-02',
    '2026-09-05',
    '2026-09-09',
    '2026-09-12'
  ]);
});

test('daily expansion respects COUNT from the rule start, not the window', () => {
  const rule = parseRRule('FREQ=DAILY;COUNT=3');
  assert.deepEqual(expandRecurrence({ start: '2026-09-01', rule }, '2026-09-02', '2026-12-01'), [
    '2026-09-02',
    '2026-09-03'
  ]);
});

test('monthly BYDAY picks the nth weekday and stops at COUNT', () => {
  const rule = parseRRule('FREQ=MONTHLY;BYDAY=1SA;COUNT=4');
  assert.deepEqual(expandRecurrence({ start: '2026-09-05', rule }, '2026-09-01', '2027-02-01'), [
    '2026-09-05',
    '2026-10-03',
    '2026-11-07',
    '2026-12-05'
  ]);
});

test('monthly BYMONTHDAY supports counting back from the end of the month', () => {
  const rule = parseRRule('FREQ=MONTHLY;BYMONTHDAY=-1');
  assert.deepEqual(expandRecurrence({ start: '2026-09-30', rule }, '2026-09-01', '2026-12-01'), [
    '2026-09-30',
    '2026-10-31',
    '2026-11-30'
  ]);
});

test('a rule this reader does not know falls back to the start date alone', () => {
  const rule = parseRRule('FREQ=YEARLY');
  assert.deepEqual(expandRecurrence({ start: '2026-09-01', rule }, '2026-01-01', '2027-01-01'), ['2026-09-01']);
});

test('no rule at all is one date, and only inside the window', () => {
  assert.deepEqual(expandRecurrence({ start: '2026-09-01', rule: null }, '2026-09-01', '2026-10-01'), ['2026-09-01']);
  assert.deepEqual(expandRecurrence({ start: '2026-08-01', rule: null }, '2026-09-01', '2026-10-01'), []);
});

test('long-running series still appear in the window and keep the original count', () => {
  const dates = (start, rrule) => expandRecurrence({ start, rule: parseRRule(rrule) }, '2026-09-07', '2026-09-13');
  assert.equal(dates('2010-01-01', 'FREQ=DAILY').length, 7);
  assert.deepEqual(dates('2010-01-01', 'FREQ=WEEKLY;BYDAY=MO,FR'), ['2026-09-07', '2026-09-11']);
  assert.deepEqual(dates('2010-01-01', 'FREQ=WEEKLY;BYDAY=MO,FR;COUNT=5'), []);
  assert.deepEqual(dates('1970-01-08', 'FREQ=MONTHLY'), ['2026-09-08']);
  assert.equal(parseRRule('FREQ=MONTHLY;INTERVAL=0.5'), null);
});
