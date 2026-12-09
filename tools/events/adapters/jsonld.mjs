// schema.org `Event` in a page's JSON-LD — decisions v0.2 §18c's first choice
// of adapter, because it is the venue publishing its own facts in a form it
// meant to be read.
//
// Unit 23's Shopify events page is the live example: one `Event` block per
// event with `name`, `description`, `startDate` and an `offers.price`.

import { extractJsonLd, pageTitle } from '../lib/html.mjs';
import { parseTimestamp, toLocalTimestamp } from '../lib/dates.mjs';
import { validateAll } from '../lib/raw-event.mjs';
import { absoluteUrl, collapse, stripTags } from '../lib/text.mjs';

const EVENT_TYPES = new Set([
  'Event', 'SportsEvent', 'Festival', 'SocialEvent', 'EducationEvent',
  'ExhibitionEvent', 'ChildrensEvent', 'CourseInstance', 'BusinessEvent'
]);

function isEvent(node) {
  const type = node?.['@type'];
  const types = Array.isArray(type) ? type : [type];
  return types.some((t) => typeof t === 'string' && EVENT_TYPES.has(t));
}

/** A schema.org `location`, flattened to a display string plus coordinates. */
export function readLocation(location) {
  if (location == null) return { name: null, lat: null, lon: null };
  if (typeof location === 'string') return { name: collapse(location), lat: null, lon: null };
  if (Array.isArray(location)) return readLocation(location[0]);

  const address = location.address;
  const addressText =
    typeof address === 'string'
      ? collapse(address)
      : address && typeof address === 'object'
        ? collapse(
            [address.streetAddress, address.addressLocality, address.addressRegion, address.postalCode]
              .filter((p) => typeof p === 'string' && p.trim())
              .join(', ')
          )
        : null;

  const name = collapse([location.name, addressText].filter(Boolean).join(', ')) || null;
  const geo = location.geo && typeof location.geo === 'object' ? location.geo : null;
  const lat = geo ? Number(geo.latitude) : NaN;
  const lon = geo ? Number(geo.longitude) : NaN;
  return {
    name,
    lat: Number.isFinite(lat) ? lat : null,
    lon: Number.isFinite(lon) ? lon : null
  };
}

/** The cheapest offer in a schema.org `offers`, in raw-event price shape. */
export function readOffer(offers) {
  const list = Array.isArray(offers) ? offers : offers == null ? [] : [offers];
  let best = null;
  for (const offer of list) {
    if (offer == null) continue;
    const raw = typeof offer === 'object' ? (offer.price ?? offer.lowPrice) : offer;
    if (raw == null || raw === '') continue;
    const amount = Number(raw);
    if (!Number.isFinite(amount)) continue;
    if (best === null || amount < best.amount) {
      best = { amount, currency: typeof offer === 'object' ? offer.priceCurrency : null };
    }
  }
  return best ? { label: 'Entry', amount: String(best.amount), currency: best.currency ?? 'GBP' } : null;
}

/**
 * Raw events from one page's JSON-LD.
 *
 * `eventSchedule` is read for its `startDate`/`byDay` when the event carries
 * one, and the RRULE it implies is handed on for normalise.mjs to expand —
 * schema.org's `Schedule` is the only recurrence a venue's own markup ever
 * offers, so it is the only one this adapter passes through.
 */
export function eventsFromJsonLd(html, { url, sourceId }) {
  const nodes = extractJsonLd(html).filter(isEvent);
  const rows = nodes.map((node) => {
    // `2026-07-04T17:00:00Z` is 18:00 in London in July; read as a wall
    // clock it was published an hour early.
    const start = toLocalTimestamp(parseTimestamp(node.startDate));
    const end = toLocalTimestamp(parseTimestamp(node.endDate));
    const location = readLocation(node.location);
    const schedule = readSchedule(node.eventSchedule);

    return {
      source: sourceId,
      title: collapse(String(node.name ?? '')),
      startDate: start?.date ?? schedule?.startDate ?? null,
      startTime: start?.hasTime ? start.time : (schedule?.startTime ?? null),
      endDate: end?.date ?? null,
      endTime: end?.hasTime ? end.time : (schedule?.endTime ?? null),
      description: collapse(stripTags(String(node.description ?? ''))),
      location: location.name,
      lat: location.lat,
      lon: location.lon,
      url: absoluteUrl(node.url, url) ?? url,
      sourceUrl: url,
      image: absoluteUrl(firstImage(node.image), url),
      price: readOffer(node.offers),
      rrule: schedule?.rrule ?? null,
      seriesKey: schedule ? `${sourceId}:${collapse(String(node.name ?? ''))}` : null,
      confidence: 'structured'
    };
  });

  const { events, rejected } = validateAll(rows, { sourceId });
  return { events, rejected, blockCount: nodes.length, pageTitle: pageTitle(html) };
}

function firstImage(image) {
  if (typeof image === 'string') return image;
  if (Array.isArray(image)) return firstImage(image[0]);
  if (image && typeof image === 'object') return firstImage(image.url ?? image.contentUrl);
  return null;
}

const SCHEMA_DAYS = {
  monday: 'MO', tuesday: 'TU', wednesday: 'WE', thursday: 'TH',
  friday: 'FR', saturday: 'SA', sunday: 'SU'
};

/** A schema.org `Schedule` reduced to the RRULE fields this tool expands. */
export function readSchedule(schedule) {
  const node = Array.isArray(schedule) ? schedule[0] : schedule;
  if (!node || typeof node !== 'object') return null;
  const start = parseTimestamp(node.startDate);
  const byDay = (Array.isArray(node.byDay) ? node.byDay : node.byDay == null ? [] : [node.byDay])
    .map((d) => SCHEMA_DAYS[String(d).split('/').pop().toLowerCase()])
    .filter(Boolean);
  // A zoned `startTime` ("18:00Z") is converted on the schedule's own first
  // date, so the summer or winter offset is the right one.
  const clock = (value) =>
    value ? toLocalTimestamp(parseTimestamp(`${start?.date ?? '2000-01-01'}T${value}`))?.time ?? null : null;
  const startTime = clock(node.startTime);
  const endTime = clock(node.endTime);
  const freq = byDay.length ? 'WEEKLY' : node.repeatFrequency === 'P1D' ? 'DAILY' : null;
  if (!freq) return null;

  const parts = [`FREQ=${freq}`];
  if (byDay.length) parts.push(`BYDAY=${byDay.join(',')}`);
  if (node.repeatCount) parts.push(`COUNT=${Number(node.repeatCount)}`);
  const until = parseTimestamp(node.endDate)?.date;
  if (until) parts.push(`UNTIL=${until.replace(/-/g, '')}`);

  return { startDate: start?.date ?? null, startTime, endTime, rrule: parts.join(';') };
}

/** Adapter entry point: fetch the configured page and read its JSON-LD. */
export async function crawl(source, ctx) {
  const url = source.config.url;
  const page = await ctx.fetch(url);
  if (!page.body) return { events: [], rejected: [], notes: [page.note ?? 'not modified'] };
  const result = eventsFromJsonLd(page.body, { url, sourceId: source.id });
  const notes = result.blockCount === 0 ? ['no schema.org Event blocks on the page'] : [];
  return { events: result.events, rejected: result.rejected, notes };
}
