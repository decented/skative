// iCal feeds — decisions v0.2 §18c's second choice.
//
// A VEVENT with an RRULE is expanded here, over the same rolling window
// normalise.mjs uses for every other series (§18a: 8 weeks ahead, never
// behind), because a feed is the one place a recurrence rule arrives whole
// and expanding it anywhere else would mean carrying RFC 5545 into the
// canonical model.

import { expandRecurrence, parseIcs, parseRRule, unescapeText } from '../lib/ical.mjs';
import { addDays, parseTimestamp, todayIn, toLocalTimestamp, UK_TZ } from '../lib/dates.mjs';
import { validateAll } from '../lib/raw-event.mjs';
import { absoluteUrl, collapse, slugify } from '../lib/text.mjs';

/** §18a's window: today, and eight weeks of it. */
export const WINDOW_DAYS = 56;

function firstUrl(text) {
  const m = /(https?:\/\/[^\s<>"']+)/.exec(String(text ?? ''));
  return m ? m[1] : null;
}

/**
 * Raw events from one iCalendar document.
 *
 * `now` is milliseconds since the epoch and is always passed in, so the
 * expansion a test asserts on is the expansion the tool produces.
 */
export function eventsFromIcs(text, { url, sourceId, now = Date.now(), windowDays = WINDOW_DAYS } = {}) {
  const windowStart = todayIn(now, UK_TZ);
  const windowEnd = addDays(windowStart, windowDays);
  const rows = [];

  for (const vevent of parseIcs(text)) {
    const { props, multi } = vevent;
    const dtstart = props.DTSTART;
    if (!dtstart) continue;
    const start = parseTimestamp(dtstart.value);
    if (!start) continue;

    const dtend = props.DTEND ? parseTimestamp(props.DTEND.value) : null;
    // VALUE=DATE, or a bare `YYYYMMDD`, is an all-day event; DTEND is
    // exclusive there, so a one-day event's DTEND is the next morning.
    const allDay = dtstart.params.VALUE === 'DATE' || !start.hasTime;
    // Recurrence is expanded in the feed's own zone (a `Z` stamp, a TZID);
    // each occurrence is then turned into London wall-clock time, which is
    // what `startDate`/`startTime` mean downstream. Converting per occurrence
    // keeps a UTC-stamped weekly session right across a clock change.
    const zone = dtstart.params.TZID || null;
    const local = (parsed, date) => toLocalTimestamp({ ...parsed, date }, UK_TZ, zone);
    const endShift = dtend?.hasTime ? daysBetweenSafe(start.date, dtend.date) : 0;

    const summary = collapse(unescapeText(props.SUMMARY?.value ?? ''));
    const description = collapse(unescapeText(props.DESCRIPTION?.value ?? ''));
    const location = collapse(unescapeText(props.LOCATION?.value ?? ''));
    const uid = collapse(props.UID?.value ?? '');
    const link = absoluteUrl(props.URL?.value, url) ?? firstUrl(description) ?? url;

    const rule = props.RRULE ? parseRRule(props.RRULE.value) : null;
    const exdates = (multi.EXDATE ?? [])
      .flatMap((line) => line.value.split(','))
      .map((v) => parseTimestamp(v)?.date)
      .filter(Boolean);

    const dates = rule
      ? expandRecurrence({ start: start.date, rule, exdates }, windowStart, windowEnd)
      : [start.date];

    const durationDays =
      dtend && !allDay ? 0 : dtend ? Math.max(0, daysBetweenSafe(start.date, dtend.date) - 1) : 0;

    for (const date of dates) {
      const begins = allDay ? null : local(start, date);
      const ends = allDay || !dtend?.hasTime ? null : local(dtend, addDays(date, endShift));
      rows.push({
        source: sourceId,
        title: summary,
        startDate: begins ? begins.date : date,
        startTime: begins ? begins.time : null,
        endDate: durationDays > 0 ? addDays(date, durationDays) : null,
        endTime: ends ? ends.time : null,
        description,
        location: location || null,
        url: link,
        sourceUrl: url,
        seriesKey: rule ? `${sourceId}:${slugify(uid || summary)}` : null,
        tzid: UK_TZ,
        confidence: 'structured'
      });
    }
  }

  return validateAll(rows, { sourceId });
}

function daysBetweenSafe(a, b) {
  return Math.round((Date.parse(`${b}T00:00:00Z`) - Date.parse(`${a}T00:00:00Z`)) / 86_400_000);
}

export async function crawl(source, ctx) {
  const url = source.config.url;
  const page = await ctx.fetch(url, { accept: 'text/calendar, text/plain;q=0.9, */*;q=0.8' });
  if (!page.body) return { events: [], rejected: [], notes: [page.note ?? 'not modified'] };
  const { events, rejected } = eventsFromIcs(page.body, { url, sourceId: source.id, now: ctx.now });
  return { events, rejected, notes: [] };
}
