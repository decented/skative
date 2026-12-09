// Venue matching against the seeded spot catalogue — decisions v0.2 §18c:
// "by name similarity and distance against `catalogue/spots/*.json`; an
// unmatched venue is geocoded once through Nominatim … and gets `g` tags and
// `location` but no `spot`."
//
// The matching itself is pure. Loading the catalogue and calling Nominatim are
// the caller's job (normalise.mjs), so every rule below is testable from a
// handful of fixture spots.

import { haversineMeters, normaliseName } from '../../spots/osm-common.mjs';

/** Words that say nothing about *which* park this is. */
const STOP_WORDS = new Set([
  'skatepark', 'skate', 'park', 'skateboarding', 'skateboard', 'scooter', 'bmx',
  'the', 'a', 'and', 'of', 'at', 'in', 'on', 'centre', 'center', 'ltd', 'limited',
  'uk', 'gb', 'indoor', 'outdoor', 'action', 'sports', 'sport', 'arena', 'club'
]);

/** §18c's distance rule: a name match is confirmed at 500 m, and no further. */
export const MATCH_RADIUS_M = 500;

/** Below this the names are not the same place, whatever the distance says. */
const MIN_NAME_SCORE = 0.45;

/**
 * Past this, coordinates overrule any name.
 *
 * 500 m is the distance at which a name match is *confirmed*; it is far too
 * tight to be the distance at which one is *refused*, because a page's
 * geocode routinely lands on a venue's postcode rather than its ramp. But two
 * places 25 km apart are two places, whatever they are called — that is what
 * stops a "Unit 23" in Aberdeen matching the "Unit 23" in Dumbarton.
 */
const DIFFERENT_PLACE_M = 25_000;

/** Distinctive tokens of a venue name, stop words removed. */
export function nameTokens(name) {
  const normalised = normaliseName(name);
  if (!normalised) return [];
  const tokens = normalised.split(' ').filter((t) => t.length > 1 && !STOP_WORDS.has(t));
  return tokens.length ? tokens : normalised.split(' ').filter((t) => t.length > 1);
}

/**
 * Similarity of two venue names, 0..1.
 *
 * Sørensen–Dice over the distinctive tokens, with a bonus when one name's
 * tokens are wholly contained in the other's — "Rampworx" and "Rampworx
 * Skatepark Liverpool" are the same place, and a plain Dice score would put
 * them at 0.5.
 */
export function nameSimilarity(a, b) {
  const left = new Set(nameTokens(a));
  const right = new Set(nameTokens(b));
  if (left.size === 0 || right.size === 0) return 0;
  let shared = 0;
  for (const token of left) if (right.has(token)) shared++;
  const dice = (2 * shared) / (left.size + right.size);
  const containment = shared / Math.min(left.size, right.size);
  return Math.max(dice, containment === 1 ? 0.95 : containment * 0.9);
}

/**
 * The best catalogue spot for a venue, or null.
 *
 * `name` is what the page called the place; `coords` is `{ lat, lon }` when
 * the page or a geocode gave one. The rules, in §18c's order:
 *
 *  - a strong name match is a match within 25 km; with no coordinates at
 *    all, only the spot's own name, unique in the catalogue and with no town
 *    after a comma, is (see `sameNameNoPlace`);
 *  - a weaker name match is a match only if the coordinates agree to within
 *    500 m, which is what stops "Unit 23" in Aberdeen matching "Unit 23" in
 *    Nottingham;
 *  - coordinates alone are never enough. Two parks can share a car park, and
 *    a listing on the wrong one is worse than a listing on none.
 */
export function matchVenue(name, coords, spots) {
  if (!name && !coords) return null;
  let best = null;
  let nameOnlyCandidates = 0;

  for (const spot of spots) {
    const score = name ? nameSimilarity(name, spot.name) : 0;
    if (score < MIN_NAME_SCORE) continue;

    let distance = null;
    if (coords && Number.isFinite(spot.lat) && Number.isFinite(spot.lon)) {
      distance = haversineMeters(coords.lat, coords.lon, spot.lat, spot.lon);
    }

    // Coordinates we have both of, and that disagree by more than a town,
    // settle it: this is a different place with a similar name.
    if (distance !== null && distance > DIFFERENT_PLACE_M) continue;

    // A near-identical name stands on its own; anything weaker needs the
    // coordinates to back it up.
    const strongName = score >= 0.8;
    if (!strongName && (distance === null || distance > MATCH_RADIUS_M)) continue;

    // With nothing to place it, a name must *be* the spot's name, not merely
    // contain it: containment scores "York House School, Rickmansworth" 0.95
    // against "The House" in Sheffield. And a name that carries a town
    // ("Woodside Skate Park, Watford") cannot be checked against a spot that
    // records none, so it waits for coordinates (normalise.mjs geocodes it).
    if (distance === null) {
      if (!sameNameNoPlace(name, spot.name)) continue;
      nameOnlyCandidates++;
    }

    const rank = score + (distance !== null && distance <= MATCH_RADIUS_M ? 0.5 : 0);
    if (!best || rank > best.rank) best = { spot, score, distance, rank };
  }

  // Two spots with the very same name and nothing to tell them apart: neither.
  if (best && best.distance === null && nameOnlyCandidates > 1) return null;
  return best ? { spot: best.spot, score: best.score, distanceM: best.distance } : null;
}

/**
 * Whether a venue name with no coordinates is exactly a spot's name: the same
 * distinctive tokens both ways, and nothing after a comma (a town, an
 * address) that the spot record has no way to confirm.
 */
export function sameNameNoPlace(venueName, spotName) {
  const text = String(venueName ?? '');
  if (text.includes(',')) return false;
  const venue = new Set(nameTokens(text));
  const spot = new Set(nameTokens(spotName));
  if (venue.size === 0 || venue.size !== spot.size) return false;
  for (const token of venue) if (!spot.has(token)) return false;
  return true;
}

/**
 * The cache key for a venue in `venues.json`: §18c says the geocode is cached
 * "keyed by normalised name+postcode", so two venues that share a name in
 * different towns do not share an answer.
 */
export function venueKey(name, address) {
  const postcode = ukPostcode(address) ?? ukPostcode(name) ?? '';
  return [normaliseName(name) ?? '', postcode].join('|');
}

const POSTCODE_RE = /\b([A-Z]{1,2}\d[A-Z\d]?)\s*(\d[A-Z]{2})\b/i;

/** A UK postcode found in free text, normalised to `AB12 3CD`. */
export function ukPostcode(text) {
  const m = POSTCODE_RE.exec(String(text ?? ''));
  return m ? `${m[1].toUpperCase()} ${m[2].toUpperCase()}` : null;
}

/**
 * The Nominatim query for a venue: the name, the address if the page gave
 * one, and `United Kingdom`, deduplicated so the postcode is not repeated.
 */
export function geocodeQuery(name, address) {
  const parts = [];
  if (name) parts.push(String(name).trim());
  if (address && (!name || !String(address).toLowerCase().includes(String(name).toLowerCase()))) {
    parts.push(String(address).trim());
  }
  return [...new Set(parts.filter(Boolean))].join(', ');
}

/**
 * Read a Nominatim `jsonv2` response into `{ lat, lon }`, or null.
 *
 * Anything outside Great Britain's bounding box is rejected: the query is
 * already `countrycodes=gb`, and a result outside it means the geocoder fell
 * back to something else entirely.
 */
export function parseNominatim(body) {
  const rows = Array.isArray(body) ? body : [];
  for (const row of rows) {
    const lat = Number(row?.lat);
    const lon = Number(row?.lon);
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) continue;
    if (lat < 49.5 || lat > 61.2 || lon < -8.8 || lon > 2.1) continue;
    return { lat, lon };
  }
  return null;
}
