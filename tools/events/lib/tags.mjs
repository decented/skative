// Canonical events to NIP-52 tags — exactly the tags
// `protocol/.../Nip52Event.kt` reads, in the order its own `toTags()` writes
// them, plus §18a's three additions (`audience`, `source`, `series`).
//
// The order is not decoration. Two runs that produce the same event must
// produce byte-identical tags, because the diff in publish.mjs is a hash over
// them: a set that reorders would republish the whole calendar every morning.

import { createHash } from 'node:crypto';
import { epochDay } from './dates.mjs';
import { KIND_DATE, KIND_TIME } from './canonical.mjs';

/** SkativeSpot.kt: precision 8, with 6 and 4 as the regional prefixes. */
export const GEOHASH_PRECISION = 8;
export const PREFIX_PRECISIONS = [6, 4];

/** SkativeEvent.HASHTAG — the `t` value that makes a calendar event Skative's. */
export const HASHTAG = 'skative';

/** SkativeClaim.CLIENT. */
export const CLIENT = 'skative';

/** SkativeEvent.MAX_DAY_TAGS. */
const MAX_DAY_TAGS = 31;

const GEOHASH_RE = /^[0123456789bcdefghjkmnpqrstuvwxyz]{1,12}$/;

/** SkativeSpot.normaliseGeohash: lower-cased, capped at precision 8, or null. */
export function normaliseGeohash(geohash) {
  const value = String(geohash ?? '').trim().toLowerCase();
  return GEOHASH_RE.test(value) ? value.slice(0, GEOHASH_PRECISION) : null;
}

/** SkativeSpot.geohashTags: the cell, then the prefixes shorter than it. */
export function geohashTags(geohash) {
  const own = normaliseGeohash(geohash);
  if (!own) return [];
  return [...new Set([own, ...PREFIX_PRECISIONS.filter((p) => p < own.length).map((p) => own.slice(0, p))])];
}

/** SkativeSpot.Price.encode: `label|amount|currency`, pipes stripped. */
export function encodePrice(price) {
  if (!price) return null;
  const parts = [price.label ?? 'Entry', price.amount, price.currency ?? 'GBP'];
  if (parts.some((p) => p === undefined || p === null || String(p).trim() === '')) return null;
  return parts.map((p) => String(p).replace(/\|/g, '/').trim()).join('|');
}

/** SkativeEvent's `D` tags: one per day the event covers, capped at a month. */
export function dayTags(canonical) {
  const first =
    canonical.kind === KIND_DATE ? epochDay(canonical.start) : Math.floor(canonical.start / 86_400);
  if (first === null) return [];
  const last =
    canonical.end === null || canonical.end === undefined
      ? first
      : canonical.kind === KIND_DATE
        ? (epochDay(canonical.end) ?? first) - 1
        : Math.floor((canonical.end - 1) / 86_400);
  const end = last >= first ? last : first;
  if (end - first >= MAX_DAY_TAGS) return [String(first)];
  const out = [];
  for (let day = first; day <= end; day++) out.push(String(day));
  return out;
}

/**
 * The tags for one canonical event.
 *
 * Order follows Nip52Event.kt's `toTags()`: d, title, summary, image, start,
 * end, the zones, D, location, g, sport, type, spot, a, price, r, t, client —
 * with `audience` beside `type` (it says who the event is for, and belongs
 * next to what it is), `weather` (§21b) and §22's `topic` and `funded_by`
 * right after it for the same reason, and `source`/`series` before the `t`
 * that marks the event as Skative's.
 */
export function buildEventTags(canonical) {
  const tags = [];
  const push = (name, value) => {
    if (value === null || value === undefined || String(value) === '') return;
    tags.push([name, String(value)]);
  };

  push('d', canonical.d);
  push('title', canonical.title);
  push('summary', canonical.summary);
  push('image', canonical.image);
  push('start', canonical.start);
  push('end', canonical.end);
  if (canonical.kind === KIND_TIME) {
    push('start_tzid', canonical.tzid);
    push('end_tzid', canonical.end === null ? null : canonical.tzid);
  }
  for (const day of dayTags(canonical)) tags.push(['D', day]);
  push('location', canonical.location);
  for (const g of geohashTags(canonical.geohash)) tags.push(['g', g]);
  for (const sport of canonical.sports ?? []) push('sport', sport);
  push('type', canonical.type);
  for (const audience of canonical.audiences ?? []) push('audience', audience);
  // decisions §21b: `["weather","dependent"]` — the app side reading it is
  // still roadmap, but the wire carries it from here regardless.
  push('weather', canonical.weather);
  // decisions v0.2 §22: what a workshop is about, and who paid for it. Beside
  // `type` for `audience`'s reason -- all three say what the thing is.
  push('topic', canonical.topic);
  push('funded_by', canonical.fundedBy);
  push('spot', canonical.spotId);
  push('a', canonical.spotAddress);
  // Repeatable: a jam with a rider pass and a spectator pass is one event
  // with two prices, and SkativeEvent.kt parses `all("price")`.
  for (const price of canonical.prices ?? []) push('price', encodePrice(price));
  for (const url of canonical.urls ?? []) push('r', url);
  push('source', canonical.source);
  push('series', canonical.series);
  tags.push(['t', HASHTAG]);
  tags.push(['client', CLIENT]);
  return tags;
}

/** The unsigned event, ready for `finalizeEvent`. */
export function buildUnsignedEvent(canonical, createdAt) {
  if (canonical.kind !== KIND_DATE && canonical.kind !== KIND_TIME) {
    throw new Error(`not a calendar kind: ${canonical.kind}`);
  }
  if (!canonical.d || !canonical.title) throw new Error('an event needs a d and a title');
  return {
    kind: canonical.kind,
    created_at: createdAt,
    tags: buildEventTags(canonical),
    content: canonical.description ?? ''
  };
}

/**
 * The fingerprint the diff compares: sha256 over the kind, the tags and the
 * content, and nothing else.
 *
 * `created_at` and the signature are deliberately outside it. A run that
 * changes nothing must hash to what the last run hashed, or every event is
 * republished daily — which would be both rude to the relays and a lie about
 * when the venue last changed anything.
 */
export function fingerprint(canonical) {
  const material = JSON.stringify([canonical.kind, buildEventTags(canonical), canonical.description ?? '']);
  return createHash('sha256').update(material).digest('hex');
}

/**
 * What changed since `state/published.json`.
 *
 * `published` maps `d` to `{ fingerprint, kind, ... }`. Returns the events to
 * send, and the entries to withdraw with a kind 5 (§18a: "Occurrences the
 * venue removes are withdrawn with a kind 5 deletion").
 *
 * `denied` is the set of venue names or spot ids in `denylist.json`; anything
 * matching is withdrawn if it was ever published and never sent again — §18b:
 * a venue "may ask for its listings to be withdrawn, which the tool honours".
 *
 * An entry `--withdraw` already pulled carries `withdrawn` (review round 6,
 * P1 #2: this is now checked *first* and is authoritative on its own — see
 * `stillListed` below) and is left alone here (§18i.1): its kind 5 has gone,
 * and the denylist's `events` section is what keeps it from being created
 * again.
 *
 * `erroredSources` (review round 6, P1 #1) is the set of source ids whose
 * crawl errored this run — `normalise.mjs`'s `erroredSources`, read off
 * `state/normalised.json`. A source's own crawl failing must never be read as
 * "this venue now lists nothing": an empty result from an errored source
 * carries no evidence about the venue at all, so that source's previously
 * published `d`s are reported separately, in `suppressedErrors`, rather than
 * withdrawn — the diff still shows them, so the owner sees a crawl failure is
 * why nothing sent this week, but no kind 5 goes out for them.
 */
export function diffAgainstPublished(
  canonicals,
  published = {},
  { isDenied = () => false, erroredSources = new Set() } = {}
) {
  const create = [];
  const update = [];
  const unchanged = [];
  const withdraw = [];
  const suppressed = [];
  const suppressedErrors = [];
  const stillListed = [];

  const wanted = new Map();
  for (const canonical of canonicals) {
    if (isDenied(canonical)) {
      suppressed.push(canonical);
      continue;
    }
    wanted.set(canonical.d, canonical);
  }

  for (const canonical of wanted.values()) {
    const previous = published[canonical.d];
    // Review round 6, P1 #2a: a withdrawal holds on its own. `previous
    // .withdrawn` is authoritative regardless of what this run's crawl saw —
    // a `d` that was pulled by hand and reappears in the venue's own listing
    // (a phoned-in cancellation the venue's site was never edited for is the
    // exact case) is neither created nor updated here. It is reported so the
    // owner sees the venue is still listing something that was withdrawn,
    // rather than the withdrawal silently being undone by the ordinary
    // create/update path on fingerprint alone.
    //
    // `withdrawn.auto` is different: an ordinary run's own withdrawal (the
    // venue stopped listing it) that some relay refused, kept only so
    // `--resend-withdrawals` can go back to that relay. Nobody asked for it to
    // stay down, so a venue listing it again simply gets it published again.
    if (previous?.withdrawn && !previous.withdrawn.auto) {
      stillListed.push({ canonical, previous });
      continue;
    }
    const hash = fingerprint(canonical);
    if (!previous || previous.withdrawn) create.push({ canonical, fingerprint: hash });
    else if (previous.fingerprint !== hash) update.push({ canonical, fingerprint: hash });
    else unchanged.push({ canonical, fingerprint: hash });
  }

  for (const [d, entry] of Object.entries(published)) {
    if (wanted.has(d)) continue;
    // Already pulled by hand (§18i.1's `--withdraw`). The kind 5 has been
    // sent and the `d` is on the denylist; a second deletion every week for
    // ever tells nobody anything and is three more frames on three relays.
    if (entry?.withdrawn) continue;
    // This entry's own source errored this run rather than genuinely
    // dropping it — see the function comment above.
    if (entry?.sourceId && erroredSources.has(entry.sourceId)) {
      suppressedErrors.push({ d, ...entry });
      continue;
    }
    withdraw.push({ d, ...entry });
  }

  return { create, update, unchanged, withdraw, suppressed, suppressedErrors, stillListed };
}

/**
 * Sources this run would withdraw most of their upcoming calendar from — the
 * shape a soft crawl failure takes when nothing flagged it as an error (a page
 * that changed shape, a selector that stopped matching, a half-read listing).
 * A venue genuinely cancelling most of its next eight weeks is rare; a broken
 * reader doing it is not. `publish.mjs` refuses such a run without
 * `--allow-mass-withdraw`.
 *
 * Only upcoming entries count (`date` on or after `today`, or no `date` at
 * all, for an entry from before titles and dates were stored): past
 * occurrences drop out of the window every week and are withdrawn by design.
 * `'*'` is the whole calendar, for a run that loses a little from every
 * source at once.
 */
export function massWithdrawals(withdraw, published = {}, { today, share = 0.5, minimum = 3 } = {}) {
  const upcoming = (entry) => !entry?.withdrawn && (!entry?.date || !today || entry.date >= today);
  const tally = new Map();
  const bump = (key, field) => {
    const row = tally.get(key) ?? { sourceId: key, live: 0, withdrawing: 0 };
    row[field] += 1;
    tally.set(key, row);
  };
  for (const entry of Object.values(published)) {
    if (!upcoming(entry)) continue;
    bump(entry.sourceId ?? '?', 'live');
    bump('*', 'live');
  }
  for (const row of withdraw) {
    if (!upcoming(row)) continue;
    bump(row.sourceId ?? '?', 'withdrawing');
    bump('*', 'withdrawing');
  }
  return [...tally.values()].filter((row) => row.withdrawing >= minimum && row.withdrawing > row.live * share);
}
