// The WordPress Events Calendar REST route — decisions v0.2 §18c's third
// choice, and the shape a great many UK venue sites already serve at
// `/wp-json/tribe/events/v1/events`.
//
// The route answers `{ events: [...], total_pages, next_rest_url }`; each
// event carries `start_date` / `end_date` as `YYYY-MM-DD HH:MM:SS` in the
// site's own zone, a `venue` object with an address and sometimes coordinates,
// a `cost`, and `categories`. Paginating is the adapter's own business (§18c
// allows an adapter that "paginates by design"), capped so a site with four
// hundred archived events cannot turn one run into four hundred requests.

import { parseTimestamp, toLocalTimestamp } from '../lib/dates.mjs';
import { validateAll } from '../lib/raw-event.mjs';
import { absoluteUrl, collapse, stripTags } from '../lib/text.mjs';

/** Never walk more than this many pages of a single site's archive. */
export const MAX_PAGES = 6;
export const PER_PAGE = 50;

/** The listing URL for one page of upcoming events. */
export function tribeUrl(base, { startDate, page = 1, perPage = PER_PAGE }) {
  const url = new URL(base);
  url.searchParams.set('start_date', startDate);
  url.searchParams.set('per_page', String(perPage));
  url.searchParams.set('page', String(page));
  url.searchParams.set('status', 'publish');
  return url.toString();
}

/** Raw events from one page of the route's JSON. */
export function eventsFromTribe(body, { url, sourceId }) {
  const list = Array.isArray(body?.events) ? body.events : [];
  const rows = list.map((event) => {
    // `start_date` is the site's own wall clock; `utc_*` (no zone suffix on
    // the wire) is UTC, and is converted rather than read as local.
    const stamp = (local, utc) =>
      local ? parseTimestamp(local) : utc ? toLocalTimestamp(parseTimestamp(`${String(utc).trim()}Z`)) : null;
    const start = stamp(event.start_date, event.utc_start_date);
    const end = stamp(event.end_date, event.utc_end_date);
    const venue = event.venue && typeof event.venue === 'object' ? event.venue : null;
    const lat = Number(venue?.geo_lat);
    const lon = Number(venue?.geo_lng);

    return {
      source: sourceId,
      title: collapse(stripTags(String(event.title ?? ''))),
      startDate: start?.date ?? null,
      startTime: event.all_day ? null : (start?.hasTime ? start.time : null),
      endDate: end?.date ?? null,
      endTime: event.all_day ? null : (end?.hasTime ? end.time : null),
      description: collapse(stripTags(String(event.description ?? event.excerpt ?? ''))),
      location: venue
        ? collapse([venue.venue, venue.address, venue.city, venue.zip].filter(Boolean).join(', '))
        : null,
      lat: Number.isFinite(lat) && lat !== 0 ? lat : null,
      lon: Number.isFinite(lon) && lon !== 0 ? lon : null,
      url: absoluteUrl(event.url ?? event.rest_url, url) ?? url,
      sourceUrl: url,
      image: absoluteUrl(typeof event.image === 'object' ? event.image?.url : event.image, url),
      price: event.cost ?? null,
      confidence: 'structured'
    };
  });

  const { events, rejected } = validateAll(rows, { sourceId });
  return {
    events,
    rejected,
    nextUrl: typeof body?.next_rest_url === 'string' ? body.next_rest_url : null,
    totalPages: Number(body?.total_pages) || 1
  };
}

export async function crawl(source, ctx) {
  const base = source.config.url;
  const startDate = ctx.today;
  const events = [];
  const rejected = [];
  const notes = [];
  let unread = 0;

  let next = tribeUrl(base, { startDate, page: 1, perPage: source.config.perPage ?? PER_PAGE });
  for (let page = 1; page <= (source.config.maxPages ?? MAX_PAGES) && next; page++) {
    const response = await ctx.fetch(next, { accept: 'application/json', paginated: true });
    if (!response.body) {
      notes.push(response.note ?? 'not modified');
      break;
    }
    let body;
    try {
      body = JSON.parse(response.body);
    } catch (err) {
      notes.push(`page ${page}: not JSON (${err.message})`);
      unread += 1;
      break;
    }
    const parsed = eventsFromTribe(body, { url: next, sourceId: source.id });
    events.push(...parsed.events);
    rejected.push(...parsed.rejected);
    if (parsed.events.length === 0 && parsed.rejected.length === 0) break;
    next = parsed.nextUrl;
  }

  return { events, rejected, notes, unread };
}
