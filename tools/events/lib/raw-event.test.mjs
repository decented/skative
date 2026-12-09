import { test } from 'node:test';
import assert from 'node:assert/strict';

import { normalisePrice, validateAll, validateRawEvent } from './raw-event.mjs';

const GOOD = {
  title: 'Autumn Comp Night',
  startDate: '2026-09-11',
  startTime: '16:00',
  endTime: '21:00',
  url: 'https://example.invalid/event/autumn',
  source: 'example'
};

test('a well-formed row survives with its fields intact', () => {
  const result = validateRawEvent(GOOD);
  assert.equal(result.ok, true);
  assert.equal(result.value.title, 'Autumn Comp Night');
  assert.equal(result.value.startTime, '16:00');
  assert.equal(result.value.allDay, false);
  assert.equal(result.value.sourceUrl, GOOD.url);
});

test('the four things without which there is no event', () => {
  assert.equal(validateRawEvent({ ...GOOD, title: '' }).reason, 'no title');
  assert.match(validateRawEvent({ ...GOOD, startDate: 'soon' }).reason, /bad startDate/);
  assert.match(validateRawEvent({ ...GOOD, url: 'ftp://x/y' }).reason, /bad url/);
  assert.equal(validateRawEvent({ ...GOOD, source: '' }).reason, 'no source id');
  assert.equal(validateRawEvent(null).reason, 'not an object');
});

test('an end before the start is a refusal, not a swap', () => {
  assert.equal(validateRawEvent({ ...GOOD, endDate: '2026-09-10' }).reason, 'endDate before startDate');
});

test('an all-day event is one with no start time', () => {
  const result = validateRawEvent({ ...GOOD, startTime: null, endTime: null });
  assert.equal(result.value.allDay, true);
  assert.equal(result.value.startTime, null);
});

test('an end time without a start time is refused', () => {
  assert.equal(validateRawEvent({ ...GOOD, startTime: null }).reason, 'endTime without startTime');
});

test('times are normalised to 24-hour, whatever the page wrote', () => {
  assert.equal(validateRawEvent({ ...GOOD, startTime: '7pm', endTime: '11pm' }).value.startTime, '19:00');
});

test('an endDate equal to the startDate is dropped as noise', () => {
  assert.equal(validateRawEvent({ ...GOOD, endDate: '2026-09-11' }).value.endDate, null);
});

test('period (§18f) is a positive integer of days, or absent', () => {
  assert.equal(validateRawEvent({ ...GOOD }).value.period, null);
  assert.equal(validateRawEvent({ ...GOOD, period: 28 }).value.period, 28);
  assert.equal(validateRawEvent({ ...GOOD, period: '14' }).value.period, 14);
  assert.match(validateRawEvent({ ...GOOD, period: 0 }).reason, /bad period/);
  assert.match(validateRawEvent({ ...GOOD, period: -7 }).reason, /bad period/);
  assert.match(validateRawEvent({ ...GOOD, period: 3.5 }).reason, /bad period/);
  assert.match(validateRawEvent({ ...GOOD, period: 'weekly' }).reason, /bad period/);
});

test('coordinates only survive as a pair, and only inside the world', () => {
  assert.equal(validateRawEvent({ ...GOOD, lat: 51.5, lon: null }).value.lat, null);
  assert.equal(validateRawEvent({ ...GOOD, lat: 51.5, lon: -0.1 }).value.lon, -0.1);
  assert.equal(validateRawEvent({ ...GOOD, lat: 951.5, lon: -0.1 }).value.lat, null);
});

test('validateAll keeps the good rows and says why it dropped the rest', () => {
  const { events, rejected } = validateAll([GOOD, { ...GOOD, startDate: 'nope' }, null], { sourceId: 'example' });
  assert.equal(events.length, 1);
  assert.equal(rejected.length, 2);
  assert.match(rejected[0].reason, /bad startDate/);
});

test('validateAll fills the source id in from its context', () => {
  const { events } = validateAll([{ ...GOOD, source: undefined }], { sourceId: 'from-context' });
  assert.equal(events[0].source, 'from-context');
});

test('typeHint passes through one of §13’s five values, or is rejected', () => {
  assert.equal(validateRawEvent({ ...GOOD, typeHint: 'comp' }).value.typeHint, 'comp');
  assert.equal(validateRawEvent({ ...GOOD }).value.typeHint, null, 'absent means no hint, same as before this existed');
  assert.equal(validateRawEvent({ ...GOOD, typeHint: 'carnival' }).ok, false);
});

test('sportsHint and audienceHint pass through a value in the vocabulary, or are rejected', () => {
  assert.deepEqual(validateRawEvent({ ...GOOD, sportsHint: ['scooter'] }).value.sportsHint, ['scooter']);
  assert.deepEqual(validateRawEvent({ ...GOOD }).value.sportsHint, [], 'absent means no hint, same as before this existed');
  assert.equal(validateRawEvent({ ...GOOD, sportsHint: ['unicycle'] }).ok, false);
  assert.deepEqual(validateRawEvent({ ...GOOD, audienceHint: ['kids'] }).value.audienceHint, ['kids']);
  assert.deepEqual(validateRawEvent({ ...GOOD }).value.audienceHint, []);
  assert.equal(validateRawEvent({ ...GOOD, audienceHint: ['toddlers'] }).ok, false);
  // A single string, not just an array — the shape a source's classification
  // table is more naturally written in.
  assert.deepEqual(validateRawEvent({ ...GOOD, sportsHint: 'scooter' }).value.sportsHint, ['scooter']);
});

test('normalisePrice reads what venues write', () => {
  assert.deepEqual(normalisePrice('£10'), { label: 'Entry', amount: '10', currency: 'GBP' });
  assert.deepEqual(normalisePrice('Free'), { label: 'Entry', amount: '0', currency: 'GBP' });
  assert.deepEqual(normalisePrice('26.60'), { label: 'Entry', amount: '26.6', currency: 'GBP' });
  assert.deepEqual(normalisePrice({ price: '20', priceCurrency: 'GBP' }), {
    label: 'Entry',
    amount: '20',
    currency: 'GBP'
  });
  assert.equal(normalisePrice('ask at the desk'), null);
  assert.equal(normalisePrice(null), null);
});
