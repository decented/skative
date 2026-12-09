#!/usr/bin/env node
// `state/raw/*.json` to `state/normalised.json` — decisions v0.2 §18c's
// `normalise.mjs`: "raw → canonical events, venue matching, series expansion".
//
//   node normalise.mjs [--in <dir>] [--out <file>] [--no-geocode] [--today YYYY-MM-DD]
//
// Everything that decides anything lives in `lib/`; this file loads the
// catalogue, walks the raw files, asks Nominatim once per unknown venue at one
// request a second, and writes the result. `--no-geocode` makes the run
// entirely offline, which is what the tests and a rerun on a train want.

import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { encodeGeohash } from '../spots/geohash.mjs';
import { normaliseName } from '../spots/osm-common.mjs';
import { foldCrossSourceDuplicates, hasLink, makeCoachingPredicate, makeExcluder, normaliseAll, WINDOW_DAYS } from './lib/canonical.mjs';
import { geocodeQuery, matchVenue, parseNominatim, ukPostcode, venueKey } from './lib/venues.mjs';
import { todayIn, UK_TZ } from './lib/dates.mjs';
import { slugify } from './lib/text.mjs';
import { writeJsonAtomic } from './lib/io.mjs';
import { USER_AGENT } from './fetch.mjs';
import { SOURCES } from './sources/index.mjs';
import { eventsFromJsonLd } from './adapters/jsonld.mjs';
import { extractEventsFromHtml } from './adapters/llm.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const STATE_DIR = join(HERE, 'state');
const CATALOGUE_DIR = join(HERE, '..', '..', 'catalogue', 'spots');
const VENUES_FILE = join(HERE, 'venues.json');
const DENYLIST_FILE = join(HERE, 'denylist.json');
const INBOX_FILE = join(HERE, 'inbox.json');
const PUBLISHED_FILE = join(STATE_DIR, 'published.json');

export const NOMINATIM_URL = 'https://nominatim.openstreetmap.org/search';
const NOMINATIM_INTERVAL_MS = 1_000;

export function parseArgs(argv) {
  const args = { inDir: join(STATE_DIR, 'raw'), outFile: join(STATE_DIR, 'normalised.json'), geocode: true };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--in') args.inDir = argv[++i];
    else if (a === '--out') args.outFile = argv[++i];
    else if (a === '--no-geocode') args.geocode = false;
    else if (a === '--today') args.today = argv[++i];
    else throw new Error(`unknown argument: ${a}`);
  }
  return args;
}

/** Every seeded spot with a usable name, from `catalogue/spots/*.json`. */
export function loadCatalogue(dir = CATALOGUE_DIR) {
  const spots = [];
  if (!existsSync(dir)) return spots;
  for (const file of readdirSync(dir).filter((f) => f.endsWith('.json') && f !== 'validate.mjs')) {
    let parsed;
    try {
      parsed = JSON.parse(readFileSync(join(dir, file), 'utf8'));
    } catch {
      continue;
    }
    for (const spot of parsed.spots ?? []) {
      if (!spot?.id || !spot?.name) continue;
      spots.push({
        id: spot.id,
        name: spot.name,
        geohash: spot.geohash ?? null,
        lat: typeof spot.lat === 'number' ? spot.lat : null,
        lon: typeof spot.lon === 'number' ? spot.lon : null,
        sports: Array.isArray(spot.sports) ? spot.sports : [],
        // §21b: `lib/classify.mjs`'s `isOutdoorSpot` reads both of these —
        // `kind` (park/street/diy/pump-track/bowl vs indoor/shop/…) and the
        // catalogue's own separate `indoor` boolean, for an outdoor-shaped
        // `kind` that is nonetheless an indoor facility.
        kind: typeof spot.kind === 'string' ? spot.kind : null,
        indoor: typeof spot.indoor === 'boolean' ? spot.indoor : null,
        // §18b/§13: `a` is only publishable when the seeded record has an
        // author to address it to. The seeds carry no pubkey, so this is
        // null for every seeded spot today and the code below omits `a`
        // rather than inventing a coordinate nothing can resolve.
        pubkey: typeof spot.pubkey === 'string' ? spot.pubkey : null
      });
    }
  }
  return spots;
}

function readJson(path, fallback) {
  try {
    return JSON.parse(readFileSync(path, 'utf8'));
  } catch {
    return fallback;
  }
}

/**
 * A venue resolver.
 *
 * Order, from §18c: the catalogue first (by name similarity and distance),
 * then the `venues.json` cache, then Nominatim once, then nothing. "Nothing"
 * is a real answer — such an event still gets its `location` and is listed
 * under "Elsewhere" rather than dropped.
 */
export function makeResolver({ spots, cache, geocode, sourcesById = new Map(), log = () => {} }) {
  return async function resolve(raw) {
    const configured = sourcesById.get(raw.source)?.config ?? {};
    const name = raw.location ?? configured.venue ?? configured.location ?? null;
    // §18a's `series` id contains the venue slug, and a `d` tag that changes
    // republishes every occurrence as a new event. A source may therefore pin
    // its own slug, so tidying an address in the config costs nothing.
    const pinnedSlug = configured.venueSlug ?? null;
    const coords = raw.lat !== null && raw.lon !== null ? { lat: raw.lat, lon: raw.lon } : null;

    const fromSpot = (matched, via) => {
      const spot = matched.spot;
      return {
        name: name ?? spot.name,
        slug: pinnedSlug ?? slugify(spot.name, 40),
        spotId: spot.id,
        // §18b: `a` needs the spot record's author. A seeded spot has none, so
        // the event carries `spot` alone.
        spotAddress: spot.pubkey ? `30581:${spot.pubkey}:${spot.id}` : null,
        geohash: spot.geohash ?? (spot.lat !== null ? encodeGeohash(spot.lat, spot.lon, 8) : null),
        sports: spot.sports,
        // §21b: read by `lib/classify.mjs`'s `isOutdoorSpot`, for a
        // coaching source's own event at a genuinely outdoor spot.
        kind: spot.kind,
        indoor: spot.indoor,
        matchedBy: matched.distanceM === null ? 'name' : via,
        distanceM: matched.distanceM,
        score: matched.score
      };
    };

    const matched = matchVenue(name, coords, spots);
    if (matched) return fromSpot(matched, 'name+distance');

    if (!name && !coords) return null;

    if (coords) {
      return {
        name,
        slug: pinnedSlug ?? slugify(name ?? 'venue', 40),
        geohash: encodeGeohash(coords.lat, coords.lon, 8),
        sports: [],
        matchedBy: 'page coordinates'
      };
    }

    // A name `matchVenue` would not take on its own (it names a town, or more
    // than one spot shares it) gets a second chance once it has coordinates:
    // the geocode puts "Woodside Skate Park, Watford" in Watford, which is
    // then not the Woodside in Hampshire.
    const key = venueKey(name, raw.description ?? '');
    if (cache[key] !== undefined) {
      const hit = cache[key];
      const confirmed = hit ? matchVenue(name, hit, spots) : null;
      if (confirmed) return fromSpot(confirmed, 'name+cached geocode');
      return {
        name,
        slug: pinnedSlug ?? slugify(name, 40),
        geohash: hit ? encodeGeohash(hit.lat, hit.lon, 8) : null,
        sports: [],
        matchedBy: hit ? 'cached geocode' : 'cached miss'
      };
    }

    if (!geocode) {
      return { name, slug: pinnedSlug ?? slugify(name, 40), geohash: null, sports: [], matchedBy: 'not geocoded' };
    }

    const found = await geocode(geocodeQuery(name, raw.description ?? ''));
    cache[key] = found;
    log(`geocode ${found ? 'hit ' : 'miss'} ${name}`);
    const confirmed = found ? matchVenue(name, found, spots) : null;
    if (confirmed) return fromSpot(confirmed, 'name+geocode');
    return {
      name,
      slug: pinnedSlug ?? slugify(name, 40),
      geohash: found ? encodeGeohash(found.lat, found.lon, 8) : null,
      sports: [],
      matchedBy: found ? 'geocode' : 'ungeocodable'
    };
  };
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * §18c: Nominatim, one request a second, UA set, GB only.
 *
 * Two attempts at most. A venue's *name* is often not in OSM at all — "The
 * Pioneer Club" is the oldest indoor skatepark in the country and Nominatim
 * has never heard of it — while its postcode always is. So a miss on the full
 * query falls back to the postcode alone, which puts the event within a
 * hundred metres or so of the door. That is precision 8 either way, and a
 * geohash of the right street is worth far more to a rider than none.
 */
export function makeGeocoder({ fetchImpl = fetch, log = () => {} } = {}) {
  let lastAt = 0;

  async function ask(query) {
    const wait = lastAt + NOMINATIM_INTERVAL_MS - Date.now();
    if (wait > 0) await sleep(wait);
    lastAt = Date.now();
    const url = new URL(NOMINATIM_URL);
    url.searchParams.set('format', 'jsonv2');
    url.searchParams.set('countrycodes', 'gb');
    url.searchParams.set('limit', '1');
    url.searchParams.set('q', query);
    try {
      const response = await fetchImpl(url.toString(), {
        headers: { 'user-agent': USER_AGENT, accept: 'application/json' }
      });
      if (!response.ok) {
        log(`nominatim HTTP ${response.status} for ${query}`);
        return null;
      }
      return parseNominatim(await response.json());
    } catch (err) {
      log(`nominatim failed for ${query}: ${err.message}`);
      return null;
    }
  }

  return async function geocode(query) {
    if (!query) return null;
    const found = await ask(query);
    if (found) return found;
    const postcode = ukPostcode(query);
    return postcode && postcode !== query ? ask(postcode) : null;
  };
}

/**
 * Raw events out of the crawl's per-source files, with the errors reported
 * separately. `inbox.json` is deliberately excluded — it is not a source's
 * adapter output but §18f's raw fetched pages, `{ entries: [...] }`, and
 * `processInbox` below reads it on its own, through JSON-LD then the LLM
 * adapter rather than a registered one.
 */
export function loadRaw(dir) {
  const events = [];
  const perSource = [];
  // A missing or empty raw directory (a mistyped `--in`, a crawl that never
  // ran) is not "every venue now lists nothing": written out, it would have
  // `publish.mjs` withdraw the whole calendar. Refuse instead.
  if (!existsSync(dir)) throw new Error(`no raw crawl output at ${dir}: run \`npm run crawl\` first, or check --in`);
  const files = readdirSync(dir).filter((f) => f.endsWith('.json') && f !== 'inbox.json').sort();
  if (files.length === 0) throw new Error(`no source files in ${dir}: run \`npm run crawl\` first, or check --in`);
  for (const file of files) {
    const parsed = readJson(join(dir, file), null);
    if (!parsed) {
      // An unreadable raw file is that source erroring, not that source
      // listing nothing, so it joins `erroredSources` like any other error.
      perSource.push({ id: file.slice(0, -'.json'.length), adapter: null, raw: 0, error: `unreadable raw file ${file}` });
      continue;
    }
    events.push(...(parsed.events ?? []));
    perSource.push({
      id: parsed.id,
      adapter: parsed.adapter,
      raw: (parsed.events ?? []).length,
      error: parsed.error ?? null
    });
  }
  return { events, perSource };
}

/** §18f: the crawled inbox pages — `state/raw/inbox.json`'s `{ entries }`. */
export function loadInboxRaw(dir) {
  const path = join(dir, 'inbox.json');
  if (!existsSync(path)) return [];
  const parsed = readJson(path, null);
  return Array.isArray(parsed?.entries) ? parsed.entries : [];
}

/**
 * One inbox entry's fetched page to raw events — §18f: "JSON-LD adapter
 * first, then the LLM adapter when ANTHROPIC_API_KEY is set, else logs
 * 'needs ANTHROPIC_API_KEY' and skips". `source: 'inbox'`, `sourceUrl` the
 * organiser's own link — canonical.mjs already turns that into "Listed from
 * <url>" for any source, so nothing downstream needs to know these came in
 * by hand rather than off a registered page.
 */
export async function eventsForInboxEntry(entry, { today, apiKey, fetchImpl = fetch, log = () => {} } = {}) {
  if (!entry?.url) return { events: [], rejected: [], note: 'no url' };
  if (!entry.body) return { events: [], rejected: [], note: entry.note ?? 'no page body' };

  const structured = eventsFromJsonLd(entry.body, { url: entry.url, sourceId: 'inbox' });
  if (structured.events.length > 0) return { events: structured.events, rejected: structured.rejected, note: null };

  if (!apiKey) return { events: [], rejected: [], note: 'needs ANTHROPIC_API_KEY' };

  const extracted = await extractEventsFromHtml(entry.body, { url: entry.url, sourceId: 'inbox', today, apiKey, fetchImpl, log });
  return { events: extracted.events, rejected: extracted.rejected, note: extracted.note };
}

/**
 * `true` when every event a page yielded is already over — the entry's job
 * in `inbox.json` is done and it is pruned. An entry that yielded *nothing*
 * (no key set, the page did not parse, a `note` was logged) is left alone:
 * absence of an event is not evidence the event has passed, only that this
 * run could not tell.
 */
export function inboxEntryIsPast(events, today) {
  if (!events || events.length === 0) return false;
  return events.every((e) => (e.endDate ?? e.startDate) < today);
}

/** `inbox.json` with `prunedUrls` removed — §18f: "pruned…on normalise". */
export function pruneInboxList(inbox, prunedUrls) {
  const pruned = new Set(prunedUrls);
  return { ...inbox, urls: (inbox?.urls ?? []).filter((entry) => !pruned.has(entry.url)) };
}

/**
 * Every inbox entry, through JSON-LD then the LLM adapter, plus which of
 * `inbox.json`'s urls are now past and should be pruned. Isolated from
 * `main()` so a test can drive it without touching disk.
 */
export async function processInbox(entries, { today, apiKey, fetchImpl = fetch, log = () => {} } = {}) {
  const events = [];
  const notes = [];
  const pastUrls = [];
  for (const entry of entries) {
    const result = await eventsForInboxEntry(entry, { today, apiKey, fetchImpl, log });
    events.push(...result.events);
    if (result.note) notes.push(`${entry.url}: ${result.note}`);
    if (inboxEntryIsPast(result.events, today)) pastUrls.push(entry.url);
  }
  return { events, notes, pastUrls };
}

/**
 * §18b's denylist, as a predicate.
 *
 * A denied venue is matched by spot id, by source id, or by normalised name,
 * so a venue that asks to be removed is removed however the aggregator
 * happened to identify it.
 *
 * `events` is §18i.1's fourth section and the narrowest of the four: one
 * `d`, written by `publish.mjs --withdraw` when a venue asks for one listing
 * to go. It is what makes that withdrawal stick — without it the next run
 * would read the venue's page, find the session still on it, and publish it
 * again the same evening.
 */
export function makeDenyPredicate(denylist) {
  const spots = new Set(denylist?.spotIds ?? []);
  const sources = new Set(denylist?.sourceIds ?? []);
  const events = new Set((denylist?.events ?? []).map((d) => String(d).trim()).filter(Boolean));
  const names = new Set((denylist?.venues ?? []).map((n) => normaliseName(n)).filter(Boolean));
  return (canonical) =>
    events.has(canonical.d) ||
    (canonical.spotId && spots.has(canonical.spotId)) ||
    sources.has(canonical.sourceId) ||
    (canonical.location && names.has(normaliseName(canonical.location)));
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const today = args.today ?? todayIn(Date.now(), UK_TZ);

  const spots = loadCatalogue();
  const cache = readJson(VENUES_FILE, {});
  const denylist = readJson(DENYLIST_FILE, { venues: [], spotIds: [], sourceIds: [], events: [] });
  const sourcesById = new Map(SOURCES.map((s) => [s.id, s]));

  const { events: raw, perSource } = loadRaw(args.inDir);
  console.log(`${raw.length} raw event(s) from ${perSource.length} source file(s)`);

  // §18f: "someone sent a link" — state/raw/inbox.json is what crawl.mjs
  // fetched for each url in inbox.json; here they go through JSON-LD then
  // the LLM adapter and join the same pipeline every other source's raw
  // events go through below.
  const inboxRaw = loadInboxRaw(args.inDir);
  if (inboxRaw.length) {
    const { events: inboxEvents, notes: inboxNotes, pastUrls } = await processInbox(inboxRaw, {
      today,
      apiKey: process.env.ANTHROPIC_API_KEY,
      log: (l) => console.error(`  ${l}`)
    });
    raw.push(...inboxEvents);
    console.log(`inbox: ${inboxEvents.length} event(s) from ${inboxRaw.length} link(s) sent in`);
    for (const note of inboxNotes) console.log(`  inbox ${note}`);
    if (pastUrls.length) {
      const inboxList = readJson(INBOX_FILE, { urls: [] });
      writeJsonAtomic(INBOX_FILE, pruneInboxList(inboxList, pastUrls), { trailingNewline: true });
      for (const url of pastUrls) console.log(`  pruned from inbox.json, event has passed: ${url}`);
    }
  }

  const resolve = makeResolver({
    spots,
    cache,
    geocode: args.geocode ? makeGeocoder({ log: (l) => console.error(`  ${l}`) }) : null,
    sourcesById,
    log: (l) => console.error(`  ${l}`)
  });

  // The resolver is async (Nominatim), so venues are resolved up front and the
  // pure normaliser is handed a plain lookup.
  const resolved = new Map();
  for (const event of raw) {
    const key = `${event.source}|${event.location ?? ''}|${event.lat ?? ''}`;
    if (!resolved.has(key)) resolved.set(key, await resolve(event));
  }

  const isExcluded = makeExcluder(sourcesById);
  const excluded = raw.filter(isExcluded).length;
  const isCoachingSource = makeCoachingPredicate(sourcesById);

  const normalised = normaliseAll(raw, {
    today,
    windowDays: WINDOW_DAYS,
    isExcluded,
    isCoachingSource,
    resolveVenue: (event) => resolved.get(`${event.source}|${event.location ?? ''}|${event.lat ?? ''}`)
  });

  // P2 (review round 6): `normaliseAll`'s own dedup is keyed by `d`, which
  // embeds the source id, so two different sources' copies of the same
  // physical event never collide there. This second pass folds them on a
  // content key that does not — see `foldCrossSourceDuplicates`. Anything
  // already live on the relays wins its fold regardless of confidence, so a
  // second source turning up never withdraws something real.
  const published = readJson(PUBLISHED_FILE, {});
  const { kept: canonicals, folds } = foldCrossSourceDuplicates(normalised, {
    publishedIds: new Set(Object.keys(published))
  });
  if (folds.length) console.log(`${folds.length} cross-source duplicate(s) folded`);
  for (const fold of folds) console.log(`  ${fold.loser}: duplicate of ${fold.winner} from ${fold.winnerSource}`);

  const isDenied = makeDenyPredicate(denylist);
  const survivedDenylist = canonicals.filter((c) => !isDenied(c));
  const denied = canonicals.length - survivedDenylist.length;

  // The owner's rule: an event with no link back is not a fact this crawler
  // publishes, whatever else it knows about it.
  const kept = survivedDenylist.filter(hasLink);
  const noLink = survivedDenylist.length - kept.length;

  // The owner's other rule: a phone number or email in the source text never
  // reaches what gets published. `toCanonical` already stripped it (into
  // `_piiStripped`, an accounting-only field); sum it here for the run's own
  // report, then drop it before anything is written to disk.
  const piiStripped = kept.reduce((n, c) => n + (c._piiStripped ?? 0), 0);
  for (const c of kept) delete c._piiStripped;

  // Review round 6, P1: which sources errored this run, threaded through so
  // `diffAgainstPublished` (`lib/tags.mjs`) never reads one source's crawl
  // failure as "this venue now lists nothing" and withdraws its calendar.
  const erroredSources = perSource.filter((s) => s.error).map((s) => s.id);

  writeJsonAtomic(args.outFile, {
    normalisedAt: new Date().toISOString(),
    today,
    windowDays: WINDOW_DAYS,
    events: kept,
    erroredSources
  });
  writeJsonAtomic(VENUES_FILE, cache, { trailingNewline: true });

  const matched = kept.filter((c) => c.spotId).length;
  const located = kept.filter((c) => c.geohash).length;
  console.log(`${kept.length} canonical event(s): ${matched} matched a catalogue spot, ${located} have a geohash`);
  // §21b: how many carry the new `weather` tag — the source's own words, or
  // a coaching company's own session at a genuinely outdoor spot.
  const weatherDependent = kept.filter((c) => c.weather === 'dependent').length;
  if (weatherDependent) console.log(`${weatherDependent} event(s) tagged weather: dependent`);
  if (excluded) console.log(`${excluded} raw row(s) dropped by a source's \`exclude\` pattern`);
  if (denied) console.log(`${denied} suppressed by denylist.json`);
  if (noLink) console.log(`${noLink} dropped for carrying no link back at all (no source, no r url)`);
  if (piiStripped) console.log(`${piiStripped} phone number/email match(es) stripped before publishing`);
  for (const source of perSource) {
    const mine = kept.filter((c) => c.sourceId === source.id).length;
    console.log(`  ${String(source.id).padEnd(24)} ${String(source.raw).padStart(3)} raw → ${String(mine).padStart(3)} canonical  (${source.adapter})${source.error ? `  ERROR: ${source.error}` : ''}`);
  }
  console.log(`written to ${args.outFile}`);
}

if (process.argv[1] && import.meta.url === `file://${process.argv[1]}`) {
  main().catch((err) => {
    console.error(err.stack ?? err.message);
    process.exit(1);
  });
}
