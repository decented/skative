// Dates, times and zones, with no dependency beyond the platform's own
// `Intl` — decisions v0.2 §18c allows `nostr-tools` and nothing else at
// runtime, so the zone maths is done here rather than by a library.
//
// Everything in this file is pure and deterministic given its arguments:
// the "now" a caller works from is always passed in, never read from the
// clock, so `node --test` can pin a date and the series expansion is
// reproducible.

import { collapse, decodeEntities } from './text.mjs';

/** The zone every UK venue's opening time is quoted in. */
export const UK_TZ = 'Europe/London';

const DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/;

const MONTHS = {
  jan: 1, january: 1,
  feb: 2, february: 2,
  mar: 3, march: 3,
  apr: 4, april: 4,
  may: 5,
  jun: 6, june: 6,
  jul: 7, july: 7,
  aug: 8, august: 8,
  sep: 9, sept: 9, september: 9,
  oct: 10, october: 10,
  nov: 11, november: 11,
  dec: 12, december: 12
};

/** ISO weekday numbers: 1 is Monday, 7 is Sunday (java.time's convention). */
export const WEEKDAYS = {
  mon: 1, monday: 1, mo: 1,
  tue: 2, tues: 2, tuesday: 2, tu: 2,
  wed: 3, weds: 3, wednesday: 3, we: 3,
  thu: 4, thur: 4, thurs: 4, thursday: 4, th: 4,
  fri: 5, friday: 5, fr: 5,
  sat: 6, saturday: 6, sa: 6,
  sun: 7, sunday: 7, su: 7
};

/** `true` for a well-formed `YYYY-MM-DD` that names a real day. */
export function isDate(value) {
  const m = DATE_RE.exec(String(value ?? ''));
  if (!m) return false;
  const [, y, mo, d] = m.map(Number);
  if (mo < 1 || mo > 12 || d < 1 || d > 31) return false;
  return daysInMonth(y, mo) >= d;
}

export function daysInMonth(year, month) {
  return new Date(Date.UTC(year, month, 0)).getUTCDate();
}

export function formatDate(year, month, day) {
  return `${String(year).padStart(4, '0')}-${String(month).padStart(2, '0')}-${String(day).padStart(2, '0')}`;
}

/**
 * `YYYY-MM-DD` plus `n` days. Done in UTC on purpose: a calendar date has no
 * zone, and adding days through a local Date would shift across a DST
 * boundary.
 */
export function addDays(date, n) {
  const m = DATE_RE.exec(String(date ?? ''));
  if (!m) throw new Error(`addDays: not a date: ${date}`);
  const t = Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3])) + n * 86_400_000;
  const d = new Date(t);
  return formatDate(d.getUTCFullYear(), d.getUTCMonth() + 1, d.getUTCDate());
}

/** Whole days between two `YYYY-MM-DD` values, `b - a`. */
export function daysBetween(a, b) {
  return Math.round((Date.parse(`${b}T00:00:00Z`) - Date.parse(`${a}T00:00:00Z`)) / 86_400_000);
}

/** ISO weekday of a `YYYY-MM-DD`: 1 Monday … 7 Sunday. */
export function isoWeekday(date) {
  const day = new Date(`${date}T00:00:00Z`).getUTCDay();
  return day === 0 ? 7 : day;
}

/**
 * The first `YYYY-MM-DD` on or after `date` that falls on ISO `weekday`
 * (1 Monday … 7 Sunday) — a timetable's "From 1st June 2026" names the day a
 * PDF takes effect, not the day a Friday session first runs, so a per-source
 * parser derives the actual first occurrence from this rather than guessing.
 */
export function onOrAfterWeekday(date, weekday) {
  return addDays(date, (weekday - isoWeekday(date) + 7) % 7);
}

/**
 * A day named the way a booking widget's accessible name says it — "Wednesday
 * the 9th" — resolved to a real `YYYY-MM-DD` against `referenceDate`.
 *
 * The browser adapter (§18f's fourth door, decisions v0.2 §18c) reads a Wix
 * Bookings week one `aria-label` at a time and none of them carries a month or
 * year: the widget shows a week and trusts the visitor to know roughly when
 * "now" is. So this walks the calendar near `referenceDate` — a few days
 * behind it, to let a week that opens on the tail of one month still resolve
 * correctly, through six weeks ahead, which is comfortably more than one
 * week's worth of days — looking for the first date whose weekday and
 * day-of-month both match what the label says. A `weekday`/`dayOfMonth` pair
 * recurs roughly every five or six weeks in the same month at the earliest, so
 * a window this size never runs past the *next* date with that pair and
 * cannot be fooled into skipping a month.
 */
export function resolveDayDate(dayLabel, referenceDate) {
  const m = /^([a-z]+)\s+the\s+(\d{1,2})(?:st|nd|rd|th)?$/i.exec(collapse(String(dayLabel ?? '')));
  if (!m || !isDate(referenceDate)) return null;
  const weekday = WEEKDAYS[m[1].toLowerCase()];
  const dayOfMonth = Number(m[2]);
  if (!weekday || dayOfMonth < 1 || dayOfMonth > 31) return null;

  let cursor = addDays(referenceDate, -3);
  for (let i = 0; i < 45; i++) {
    const day = Number(cursor.slice(8, 10));
    if (day === dayOfMonth && isoWeekday(cursor) === weekday) return cursor;
    cursor = addDays(cursor, 1);
  }
  return null;
}

/** NIP-52's `D` value for a calendar date: whole days since the epoch. */
export function epochDay(date) {
  if (!isDate(date)) return null;
  return Math.floor(Date.parse(`${date}T00:00:00Z`) / 86_400_000);
}

const OFFSET_FORMATTERS = new Map();

function offsetFormatter(timeZone) {
  let fmt = OFFSET_FORMATTERS.get(timeZone);
  if (!fmt) {
    fmt = new Intl.DateTimeFormat('en-GB', {
      timeZone,
      hour12: false,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit'
    });
    OFFSET_FORMATTERS.set(timeZone, fmt);
  }
  return fmt;
}

/**
 * The zone's offset from UTC, in milliseconds, at an instant. Derived by
 * asking `Intl` what the wall clock reads there and subtracting — the only
 * way to get a real tz database answer without shipping one.
 */
export function zoneOffsetMs(instantMs, timeZone) {
  const parts = offsetFormatter(timeZone).formatToParts(new Date(instantMs));
  const at = (type) => Number(parts.find((p) => p.type === type)?.value);
  const hour = at('hour') === 24 ? 0 : at('hour');
  return Date.UTC(at('year'), at('month') - 1, at('day'), hour, at('minute'), at('second')) - instantMs;
}

/**
 * A wall-clock reading in a zone, as unix seconds.
 *
 * Two passes, because the offset depends on the instant we are solving for.
 * The second pass settles every case except the one hour a year that does not
 * exist (01:30 on the spring-forward Sunday), where it lands on the instant
 * the clock jumps to — which is what a reader of "01:30" that day means.
 */
export function unixFromLocal({ year, month, day, hour = 0, minute = 0, second = 0 }, timeZone = UK_TZ) {
  const asUtc = Date.UTC(year, month - 1, day, hour, minute, second);
  let guess = asUtc - zoneOffsetMs(asUtc, timeZone);
  guess = asUtc - zoneOffsetMs(guess, timeZone);
  return Math.floor(guess / 1000);
}

/** `YYYY-MM-DD` and optional `HH:MM` in a zone, as unix seconds. */
export function unixFromDateTime(date, time, timeZone = UK_TZ) {
  const m = DATE_RE.exec(String(date ?? ''));
  if (!m) throw new Error(`unixFromDateTime: not a date: ${date}`);
  const t = parseClock(time) ?? { hour: 0, minute: 0 };
  return unixFromLocal(
    { year: Number(m[1]), month: Number(m[2]), day: Number(m[3]), hour: t.hour, minute: t.minute },
    timeZone
  );
}

/** Today's calendar date in a zone. `now` is milliseconds since the epoch. */
export function todayIn(now, timeZone = UK_TZ) {
  const parts = offsetFormatter(timeZone).formatToParts(new Date(now));
  const at = (type) => Number(parts.find((p) => p.type === type)?.value);
  return formatDate(at('year'), at('month'), at('day'));
}

/** `HH:MM` (24h) from `10:30`, `10.30`, `7pm`, `7:30 pm`, `1930`. */
export function parseClock(value) {
  if (value == null) return null;
  const text = collapse(decodeEntities(String(value))).toLowerCase();
  const m = /^(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm)?$/.exec(text) ?? /^(\d{2})(\d{2})$/.exec(text);
  if (!m) return null;
  let hour = Number(m[1]);
  const minute = m[2] === undefined || m[2] === '' ? 0 : Number(m[2]);
  const meridiem = m[3];
  if (!Number.isFinite(hour) || !Number.isFinite(minute) || minute > 59) return null;
  if (meridiem && (hour < 1 || hour > 12)) return null;
  if (hour === 24 && minute !== 0) return null;
  if (meridiem === 'pm' && hour < 12) hour += 12;
  if (meridiem === 'am' && hour === 12) hour = 0;
  if (hour > 24) return null;
  if (hour === 24) hour = 0;
  return { hour, minute, text: `${String(hour).padStart(2, '0')}:${String(minute).padStart(2, '0')}` };
}

/**
 * A start and (optional) end time from a range as venues write it:
 * "10:30 – 19:00", "7pm-11pm", "10am to 4pm", "18:00".
 */
export function parseTimeRange(value) {
  const text = collapse(decodeEntities(String(value ?? '')))
    .toLowerCase()
    .replace(/[–—]/g, '-')
    .replace(/\bto\b|\buntil\b|\btill\b/g, '-');
  const m = /(\d{1,2}(?:[:.]\d{2})?\s*(?:am|pm)?)\s*-\s*(\d{1,2}(?:[:.]\d{2})?\s*(?:am|pm)?)/.exec(text);
  if (m) {
    const start = parseClock(m[1]);
    const end = parseClock(m[2]);
    if (start) {
      // "7-10pm" (a real Roller description's own shorthand): the start
      // names no meridiem of its own and borrows the end's, the way a
      // reader would — a bare, sub-noon hour in front of a "pm" end is
      // always meant as the afternoon, never a small-hours one. Unless the
      // afternoon reading would start after the end: "10-2pm" is 10:00 to
      // 14:00, not 22:00 to 14:00.
      const borrowsPm =
        end &&
        start.hour < 12 &&
        !/am|pm/i.test(m[1]) &&
        /pm/i.test(m[2]) &&
        (start.hour + 12) * 60 + start.minute < end.hour * 60 + end.minute;
      const startText = borrowsPm ? `${String(start.hour + 12).padStart(2, '0')}:${String(start.minute).padStart(2, '0')}` : start.text;
      return { start: startText, end: end ? end.text : null };
    }
  }
  const single = /(\d{1,2}(?:[:.]\d{2})?\s*(?:am|pm))|(\d{1,2}[:.]\d{2})/.exec(text);
  if (single) {
    const start = parseClock(single[0]);
    if (start) return { start: start.text, end: null };
  }
  return null;
}

/**
 * A calendar date out of the shapes a UK venue's page actually carries:
 * `2026-09-19`, `19TH SEP 2026`, `Sat 19 September 2026`, `19/09/2026`,
 * `September 19, 2026`. `defaultYear` fills in a date written without one.
 *
 * Deliberately conservative: a bare `19/09` with no year and no default is
 * left unparsed rather than guessed, because §18c says anything uncertain is
 * absent rather than invented.
 */
export function parseHumanDate(value, defaultYear = null) {
  const text = collapse(decodeEntities(String(value ?? '')))
    .toLowerCase()
    .replace(/(\d)(st|nd|rd|th)\b/g, '$1')
    .replace(/,/g, ' ');
  if (!text) return null;

  const iso = /(\d{4})-(\d{1,2})-(\d{1,2})/.exec(text);
  if (iso) return validDate(Number(iso[1]), Number(iso[2]), Number(iso[3]));

  const monthNames = Object.keys(MONTHS).sort((a, b) => b.length - a.length).join('|');

  const dmy = new RegExp(`\\b(\\d{1,2})\\s+(${monthNames})\\b(?:\\s+(\\d{4}))?`).exec(text);
  if (dmy) {
    const year = dmy[3] ? Number(dmy[3]) : defaultYear;
    if (year) return validDate(year, MONTHS[dmy[2]], Number(dmy[1]));
  }

  const mdy = new RegExp(`\\b(${monthNames})\\s+(\\d{1,2})\\b(?:\\s+(\\d{4}))?`).exec(text);
  if (mdy) {
    const year = mdy[3] ? Number(mdy[3]) : defaultYear;
    if (year) return validDate(year, MONTHS[mdy[1]], Number(mdy[2]));
  }

  // UK order: 19/09/2026 is the 19th of September, never the 9th of the 19th.
  const numeric = /\b(\d{1,2})[/.](\d{1,2})(?:[/.](\d{2,4}))?\b/.exec(text);
  if (numeric) {
    const rawYear = numeric[3];
    const year = rawYear ? (rawYear.length === 2 ? 2000 + Number(rawYear) : Number(rawYear)) : defaultYear;
    if (year) return validDate(year, Number(numeric[2]), Number(numeric[1]));
  }
  return null;
}

function validDate(year, month, day) {
  if (!Number.isInteger(year) || year < 1970 || year > 2100) return null;
  if (!Number.isInteger(month) || month < 1 || month > 12) return null;
  if (!Number.isInteger(day) || day < 1 || day > daysInMonth(year, month)) return null;
  return formatDate(year, month, day);
}

/**
 * A schema.org / iCal timestamp split into the parts this tool works in.
 *
 * Returns `{ date, time, offsetMinutes, hasTime }` — `time` is `HH:MM` local
 * to whatever the string said, and `offsetMinutes` is non-null only when the
 * string carried a zone. A caller that gets `offsetMinutes: null` and
 * `hasTime: true` is holding a *floating* wall-clock time, which for a UK
 * venue means Europe/London.
 */
export function parseTimestamp(value) {
  const text = collapse(String(value ?? ''));
  if (!text) return null;

  const iso = /^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?(Z|[+-]\d{2}:?\d{2})?)?$/i;
  const basic = /^(\d{4})(\d{2})(\d{2})(?:T(\d{2})(\d{2})(\d{2})?(Z)?)?$/i;
  const match = iso.exec(text) ?? basic.exec(text);
  if (!match) return null;
  const [, year, month, day, hour, minute, second, zone] = match;
  const date = validDate(Number(year), Number(month), Number(day));
  if (!date) return null;
  if (hour === undefined) return { date, time: null, offsetMinutes: null, hasTime: false };
  if (Number(hour) > 23 || Number(minute) > 59 || Number(second ?? 0) > 59) return null;
  const offsetMinutes = parseOffset(zone?.toUpperCase());
  if (zone && offsetMinutes === null) return null;
  return { date, time: `${hour}:${minute}`, offsetMinutes, hasTime: true };
}

function parseOffset(raw) {
  if (!raw) return null;
  if (raw === 'Z') return 0;
  const m = /^([+-])(\d{2}):?(\d{2})$/.exec(raw);
  if (!m || Number(m[2]) > 23 || Number(m[3]) > 59) return null;
  const minutes = Number(m[2]) * 60 + Number(m[3]);
  return m[1] === '-' ? -minutes : minutes;
}

/**
 * Unix seconds for a parsed timestamp, resolving a floating time in `tz`.
 * A timestamp that carried its own offset keeps it; one that did not is read
 * as local to the venue.
 */
export function timestampToUnix(parsed, timeZone = UK_TZ) {
  if (!parsed || !parsed.hasTime) return null;
  const [hour, minute] = parsed.time.split(':').map(Number);
  const [year, month, day] = parsed.date.split('-').map(Number);
  if (parsed.offsetMinutes === null) {
    return unixFromLocal({ year, month, day, hour, minute }, timeZone);
  }
  return Math.floor(Date.UTC(year, month - 1, day, hour, minute) / 1000) - parsed.offsetMinutes * 60;
}

/**
 * A parsed timestamp as wall-clock date and time in `timeZone` — what every
 * raw event's `startDate`/`startTime` mean downstream (`canonical.mjs` reads
 * them as local to the venue). A stamp with its own offset (`Z`, `+01:00`) is
 * converted; so is a floating one with a `sourceZone` (an iCal `TZID`) other
 * than `timeZone`. Anything else, including a `sourceZone` Intl does not know,
 * is returned unchanged: it already is local.
 */
export function toLocalTimestamp(parsed, timeZone = UK_TZ, sourceZone = null) {
  if (!parsed?.hasTime) return parsed;
  let unix = null;
  if (parsed.offsetMinutes !== null) unix = timestampToUnix(parsed, timeZone);
  else if (sourceZone && sourceZone !== timeZone) {
    try {
      unix = timestampToUnix(parsed, sourceZone);
    } catch {
      unix = null;
    }
  }
  if (unix === null) return parsed;
  const local = localFromUnix(unix, timeZone);
  return { ...parsed, date: local.date, time: local.time, offsetMinutes: null };
}

/** The wall-clock date and time in `tz` for an instant given in unix seconds. */
export function localFromUnix(unixSeconds, timeZone = UK_TZ) {
  const parts = offsetFormatter(timeZone).formatToParts(new Date(unixSeconds * 1000));
  const at = (type) => Number(parts.find((p) => p.type === type)?.value);
  const hour = at('hour') === 24 ? 0 : at('hour');
  return {
    date: formatDate(at('year'), at('month'), at('day')),
    time: `${String(hour).padStart(2, '0')}:${String(at('minute')).padStart(2, '0')}`
  };
}
