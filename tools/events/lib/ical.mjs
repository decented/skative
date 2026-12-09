// A small iCalendar reader: enough of RFC 5545 to read a skatepark's feed,
// and nothing more. Pure — `parseIcs` and `expandRecurrence` take strings and
// return plain objects, so `node --test` covers them from fixtures.

import { addDays, daysBetween, daysInMonth, formatDate, isDate, isoWeekday, parseTimestamp, WEEKDAYS } from './dates.mjs';

/** Undo RFC 5545 line folding: a continuation line begins with space or tab. */
export function unfold(text) {
  return String(text ?? '')
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    .replace(/\n[ \t]/g, '');
}

/** Unescape a TEXT value: `\n`, `\,`, `\;`, `\\`. */
export function unescapeText(value) {
  return String(value ?? '')
    .replace(/\\n/gi, '\n')
    .replace(/\\([,;\\])/g, '$1');
}

/**
 * Split one content line into `{ name, params, value }`.
 *
 * Parameters may be quoted and may contain colons (`TZID="Europe/London"`),
 * so the name/value split cannot be a naive `indexOf(':')`.
 */
export function parseLine(line) {
  let i = 0;
  let quoted = false;
  for (; i < line.length; i++) {
    const c = line[i];
    if (c === '"') quoted = !quoted;
    else if (c === ':' && !quoted) break;
  }
  if (i >= line.length) return null;
  const head = line.slice(0, i);
  const value = line.slice(i + 1);
  const [name, ...paramParts] = head.split(';');
  const params = {};
  for (const part of paramParts) {
    const eq = part.indexOf('=');
    if (eq === -1) continue;
    params[part.slice(0, eq).toUpperCase()] = part.slice(eq + 1).replace(/^"|"$/g, '');
  }
  return { name: name.toUpperCase(), params, value };
}

/**
 * Every VEVENT in a calendar, as `{ props }` where each property is
 * `{ value, params }`. Repeatable properties (EXDATE, RDATE) collect into
 * arrays under `props.multi`.
 */
export function parseIcs(text) {
  const events = [];
  let current = null;
  let depth = 0;
  for (const raw of unfold(text).split('\n')) {
    const line = raw.trim();
    if (line === '') continue;
    const parsed = parseLine(line);
    if (!parsed) continue;
    if (parsed.name === 'BEGIN') {
      depth++;
      if (parsed.value.toUpperCase() === 'VEVENT' && depth >= 1) current = { props: {}, multi: {} };
      continue;
    }
    if (parsed.name === 'END') {
      depth--;
      if (parsed.value.toUpperCase() === 'VEVENT' && current) {
        events.push(current);
        current = null;
      }
      continue;
    }
    if (!current) continue;
    if (parsed.name === 'EXDATE' || parsed.name === 'RDATE') {
      (current.multi[parsed.name] ??= []).push(parsed);
    } else if (current.props[parsed.name] === undefined) {
      current.props[parsed.name] = parsed;
    }
  }
  return events;
}

/**
 * Parse an RRULE value into a plain object with upper-cased keys, `BYDAY`
 * split into `{ ordinal, weekday }` entries.
 */
export function parseRRule(value) {
  const rule = {};
  for (const part of String(value ?? '').split(';')) {
    const eq = part.indexOf('=');
    if (eq === -1) continue;
    rule[part.slice(0, eq).toUpperCase()] = part.slice(eq + 1);
  }
  if (!rule.FREQ) return null;
  const interval = Number(rule.INTERVAL ?? 1);
  const count = rule.COUNT === undefined ? null : Number(rule.COUNT);
  if (!Number.isSafeInteger(interval) || interval < 1) return null;
  if (count !== null && (!Number.isSafeInteger(count) || count < 1)) return null;
  const out = {
    freq: rule.FREQ.toUpperCase(),
    interval,
    count,
    until: rule.UNTIL ? (parseTimestamp(rule.UNTIL)?.date ?? null) : null,
    byDay: [],
    byMonthDay: rule.BYMONTHDAY ? rule.BYMONTHDAY.split(',').map(Number).filter(Number.isFinite) : []
  };
  if (rule.BYDAY) {
    for (const token of rule.BYDAY.split(',')) {
      const m = /^([+-]?\d)?([A-Za-z]{2})$/.exec(token.trim());
      if (!m) continue;
      const weekday = WEEKDAYS[m[2].toLowerCase()];
      if (!weekday) continue;
      out.byDay.push({ ordinal: m[1] ? Number(m[1]) : null, weekday });
    }
  }
  return out;
}

const MAX_OCCURRENCES = 400;

/**
 * The dates a rule generates inside `[windowStart, windowEnd]`, as
 * `YYYY-MM-DD` strings.
 *
 * DAILY, WEEKLY (with or without BYDAY) and MONTHLY (BYMONTHDAY, or BYDAY with
 * an ordinal) are supported, which is every shape a skatepark's "every
 * Tuesday" or "first Saturday of the month" needs. Anything else returns just
 * the start date if it is in the window — §18c's rule that the uncertain is
 * left out rather than guessed applies to recurrence too.
 *
 * COUNT and UNTIL are honoured from the rule's own start, not from the window,
 * so a series that ran out before the window opens yields nothing.
 */
export function expandRecurrence({ start, rule, exdates = [] }, windowStart, windowEnd) {
  if (!isDate(start) || !isDate(windowStart) || !isDate(windowEnd) || start > windowEnd || windowStart > windowEnd) return [];
  if (!rule) return start >= windowStart && start <= windowEnd ? [start] : [];

  const skip = new Set(exdates);
  const out = [];
  let emitted = 0;
  if (!Number.isSafeInteger(rule.interval) || rule.interval < 1) return [];

  const emit = (date) => {
    emitted++;
    if (skip.has(date)) return true;
    if (date > windowEnd) return false;
    if (date >= windowStart) out.push(date);
    return true;
  };

  if (rule.freq === 'DAILY') {
    const first = Math.max(0, Math.ceil(daysBetween(start, windowStart) / rule.interval));
    const last = Math.floor(daysBetween(start, windowEnd) / rule.interval);
    for (let i = first; i <= last && out.length < MAX_OCCURRENCES; i++) {
      if (rule.count && i >= rule.count) break;
      const date = addDays(start, i * rule.interval);
      if (rule.until && date > rule.until) break;
      emit(date);
    }
    return out;
  }

  if (rule.freq === 'WEEKLY') {
    const startDay = isoWeekday(start);
    const weekdays = rule.byDay.length ? rule.byDay.map((d) => d.weekday) : [startDay];
    const days = [...new Set(weekdays)].sort((a, b) => a - b);
    const anchor = addDays(start, 1 - startDay);
    const period = 7 * rule.interval;
    const firstWeek = Math.max(0, Math.floor(daysBetween(anchor, windowStart) / period));
    const lastWeek = Math.floor(daysBetween(anchor, windowEnd) / period);
    // COUNT includes occurrences before the window, except dates before DTSTART in week one.
    if (firstWeek > 0) emitted = firstWeek * days.length - days.filter((day) => day < startDay).length;
    for (let week = firstWeek; week <= lastWeek; week++) {
      for (const weekday of days) {
        const date = addDays(anchor, week * period + weekday - 1);
        if (date < start) continue;
        if (rule.until && date > rule.until) return out;
        if (rule.count && emitted >= rule.count) return out;
        if (!emit(date) || out.length >= MAX_OCCURRENCES) return out;
      }
    }
    return out;
  }

  if (rule.freq === 'MONTHLY') {
    const monthIndex = (date) => Number(date.slice(0, 4)) * 12 + Number(date.slice(5, 7)) - 1;
    const anchor = monthIndex(start);
    const last = monthIndex(windowEnd);
    // With COUNT, the number of occurrences in earlier months depends on the rule.
    const skipped = rule.count ? 0 : Math.max(0, Math.floor((monthIndex(windowStart) - anchor) / rule.interval));
    for (let month = anchor + skipped * rule.interval; month <= last; month += rule.interval) {
      for (const date of monthlyDates(Math.floor(month / 12), month % 12 + 1, rule, start)) {
        if (date < start) continue;
        if (rule.until && date > rule.until) return out;
        if (rule.count && emitted >= rule.count) return out;
        if (!emit(date) || out.length >= MAX_OCCURRENCES) return out;
      }
    }
    return out;
  }

  return start >= windowStart && start <= windowEnd ? [start] : [];
}

function monthlyDates(year, month, rule, start) {
  const last = daysInMonth(year, month);
  if (rule.byMonthDay.length) {
    return rule.byMonthDay
      .map((d) => (d < 0 ? last + 1 + d : d))
      .filter((d) => d >= 1 && d <= last)
      .sort((a, b) => a - b)
      .map((d) => formatDate(year, month, d));
  }
  if (rule.byDay.length) {
    const dates = [];
    for (const { ordinal, weekday } of rule.byDay) {
      const matching = [];
      for (let day = 1; day <= last; day++) {
        if (isoWeekday(formatDate(year, month, day)) === weekday) matching.push(day);
      }
      if (ordinal === null) dates.push(...matching);
      else {
        const day = ordinal > 0 ? matching[ordinal - 1] : matching[matching.length + ordinal];
        if (day) dates.push(day);
      }
    }
    return [...new Set(dates)].sort((a, b) => a - b).map((d) => formatDate(year, month, d));
  }
  const day = Number(start.split('-')[2]);
  return day <= last ? [formatDate(year, month, day)] : [];
}
