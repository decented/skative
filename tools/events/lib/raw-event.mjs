// The one shape every adapter produces and the one validator every adapter's
// output goes through — decisions v0.2 §18c: "its output goes through the same
// validation as every other adapter" is a rule about the LLM adapter, and the
// only way to keep it true is for there to be exactly one validator.
//
// A raw event is deliberately *not* a NIP-52 event. It is what a page said,
// in the page's own terms: a title, a date, maybe a time, maybe a price, and
// the link. Classification, venue matching and tag building happen later, in
// normalise.mjs, so that a bad adapter can only ever produce bad facts and
// never a malformed event.

import { isDate, parseClock } from './dates.mjs';
import { AUDIENCES, SPORTS, TYPES } from './classify.mjs';
import { collapse } from './text.mjs';

/** How much the adapter believes its own extraction (§18c's ordering). */
export const CONFIDENCE = ['structured', 'html', 'inferred'];

const MAX_TITLE = 200;
const MAX_LOCATION = 200;
const MAX_DESCRIPTION = 5000;

/**
 * Validate and clean one adapter result.
 *
 * Returns `{ ok: true, value }` or `{ ok: false, reason }`. Never throws: one
 * unreadable row must not cost a crawl the rest of the page.
 *
 * The four things without which there is no event are a title, a start date,
 * a link and a source id. Everything else is optional and is dropped rather
 * than defaulted, because §18c leaves the uncertain absent.
 */
export function validateRawEvent(input, { sourceId } = {}) {
  if (input === null || typeof input !== 'object') return { ok: false, reason: 'not an object' };

  const title = collapse(String(input.title ?? ''));
  if (!title) return { ok: false, reason: 'no title' };
  if (title.length > MAX_TITLE) return { ok: false, reason: 'title too long' };

  const startDate = collapse(String(input.startDate ?? ''));
  if (!isDate(startDate)) return { ok: false, reason: `bad startDate: ${input.startDate}` };

  const endDate = input.endDate == null ? null : collapse(String(input.endDate));
  if (endDate && !isDate(endDate)) return { ok: false, reason: `bad endDate: ${input.endDate}` };
  if (endDate && endDate < startDate) return { ok: false, reason: 'endDate before startDate' };

  const startTime = normaliseClock(input.startTime);
  if (input.startTime != null && startTime === null) return { ok: false, reason: `bad startTime: ${input.startTime}` };
  const endTime = normaliseClock(input.endTime);
  if (input.endTime != null && endTime === null) return { ok: false, reason: `bad endTime: ${input.endTime}` };
  if (endTime && !startTime) return { ok: false, reason: 'endTime without startTime' };

  const url = httpsUrl(input.url);
  if (!url) return { ok: false, reason: `bad url: ${input.url}` };

  const source = collapse(String(input.source ?? sourceId ?? ''));
  if (!source) return { ok: false, reason: 'no source id' };

  const confidence = CONFIDENCE.includes(input.confidence) ? input.confidence : 'inferred';

  // §18f: a rotation whose slot recurs on a cycle other than a week — The
  // XC's four-week Friday rotation is the motivating case. In days, so an
  // adapter never has to reason in weeks; null means "not periodic", the
  // same single/multi-day handling as before this existed.
  const period = input.period == null ? null : Number(input.period);
  if (input.period != null && (!Number.isInteger(period) || period < 1)) {
    return { ok: false, reason: `bad period: ${input.period}` };
  }

  // A source-specific hint at §13's `type` — Skateboard GB's own category
  // words ("Community Event", "Skateboard Event") say what kind of thing an
  // event is without using any word `classifyType` (lib/classify.mjs) knows,
  // so an adapter that has read the venue's own taxonomy may say so directly
  // rather than leaving `normalise.mjs` to guess from prose. `null` (the
  // default) changes nothing: `toCanonical` still falls through to
  // `classifyType`.
  if (input.typeHint != null && !TYPES.includes(input.typeHint)) {
    return { ok: false, reason: `bad typeHint: ${input.typeHint}` };
  }

  // §18g: a per-source classification table (Asylum's activity→{type, sports,
  // audiences}, `sources/index.mjs`) may say the sport(s) or audience(s) an
  // activity is for directly, the same "an adapter that already knows may
  // say so" reasoning `typeHint` above already gives. `null` (the default,
  // and what an empty or absent table entry produces) changes nothing:
  // `toCanonical` (lib/canonical.mjs) still falls through to `classifySports`
  // / `classifyAudiences`.
  const sportsHint = hintList(input.sportsHint, SPORTS);
  if (input.sportsHint != null && sportsHint === null) return { ok: false, reason: `bad sportsHint: ${input.sportsHint}` };
  const audienceHint = hintList(input.audienceHint, AUDIENCES);
  if (input.audienceHint != null && audienceHint === null) return { ok: false, reason: `bad audienceHint: ${input.audienceHint}` };

  const lat = finiteOrNull(input.lat, -90, 90);
  const lon = finiteOrNull(input.lon, -180, 180);

  return {
    ok: true,
    value: {
      source,
      title,
      startDate,
      startTime,
      endDate: endDate && endDate !== startDate ? endDate : null,
      endTime,
      allDay: startTime === null,
      description: collapse(String(input.description ?? '')).slice(0, MAX_DESCRIPTION) || null,
      location: input.location == null ? null : collapse(String(input.location)).slice(0, MAX_LOCATION) || null,
      lat: lat !== null && lon !== null ? lat : null,
      lon: lat !== null && lon !== null ? lon : null,
      url,
      sourceUrl: httpsUrl(input.sourceUrl) ?? url,
      image: httpsUrl(input.image),
      price: normalisePrice(input.price),
      seriesKey: input.seriesKey == null ? null : collapse(String(input.seriesKey)) || null,
      rrule: input.rrule == null ? null : collapse(String(input.rrule)) || null,
      exdates: Array.isArray(input.exdates) ? input.exdates.filter(isDate) : [],
      period,
      typeHint: input.typeHint ?? null,
      sportsHint: sportsHint ?? [],
      audienceHint: audienceHint ?? [],
      confidence
    }
  };
}

/** Validate a batch, returning the good ones and why each bad one was dropped. */
export function validateAll(rows, context) {
  const events = [];
  const rejected = [];
  for (const row of Array.isArray(rows) ? rows : []) {
    const result = validateRawEvent(row, context);
    if (result.ok) events.push(result.value);
    else rejected.push({ reason: result.reason, title: row?.title ?? null });
  }
  return { events, rejected };
}

function normaliseClock(value) {
  if (value == null || value === '') return null;
  const parsed = parseClock(value);
  return parsed ? parsed.text : null;
}

function httpsUrl(value) {
  if (typeof value !== 'string' || value.trim() === '') return null;
  try {
    const url = new URL(value.trim());
    return url.protocol === 'https:' || url.protocol === 'http:' ? url.toString() : null;
  } catch {
    return null;
  }
}

/**
 * `sportsHint`/`audienceHint`: an array (or a single string) of values drawn
 * from `vocabulary`, deduplicated and order-preserved as the vocabulary's own
 * order — the same shape `classifySports`/`classifyAudiences` return. `null`
 * or `undefined` means "no hint" and is left alone; anything naming a value
 * outside the vocabulary is rejected rather than silently dropped, so a typo
 * in a source's own classification table fails loudly at crawl time instead
 * of quietly losing the hint.
 */
function hintList(value, vocabulary) {
  if (value == null) return null;
  const values = Array.isArray(value) ? value : [value];
  const set = new Set();
  for (const v of values) {
    const item = collapse(String(v ?? '')).toLowerCase();
    if (!vocabulary.includes(item)) return null;
    set.add(item);
  }
  return vocabulary.filter((v) => set.has(v));
}

function finiteOrNull(value, min, max) {
  const n = typeof value === 'string' ? Number(value) : value;
  return Number.isFinite(n) && n >= min && n <= max ? n : null;
}

/**
 * `{ label, amount, currency }` in SkativeSpot.Price's terms, from whatever
 * the page offered: a number, `"£8"`, `"Free"`, or a schema.org Offer.
 */
export function normalisePrice(value) {
  if (value == null) return null;
  if (typeof value === 'object' && !Array.isArray(value)) {
    const amount = normalisePrice(value.price ?? value.amount ?? value.lowPrice);
    if (!amount) return null;
    const currency = collapse(String(value.priceCurrency ?? value.currency ?? amount.currency ?? 'GBP')).toUpperCase();
    return { label: collapse(String(value.label ?? amount.label ?? 'Entry')), amount: amount.amount, currency: /^[A-Z]{3}$/.test(currency) ? currency : 'GBP' };
  }
  const text = collapse(String(value)).toLowerCase();
  if (!text) return null;
  if (/^(free|no charge|0|0\.00|£0)$/.test(text)) return { label: 'Entry', amount: '0', currency: 'GBP' };
  const m = /(?:£|gbp\s*)?(\d{1,5}(?:\.\d{1,2})?)/.exec(text);
  if (!m) return null;
  const currency = /€|eur/.test(text) ? 'EUR' : /\$|usd/.test(text) ? 'USD' : 'GBP';
  return { label: 'Entry', amount: String(Number(m[1])), currency };
}
