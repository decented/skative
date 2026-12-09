// Raw events to the canonical form publish.mjs signs — decisions v0.2 §18a
// and §18c's classification and series rules, with no network and no disk so
// `node --test` covers them from fixtures.

import { addDays, daysBetween, isDate, UK_TZ, unixFromDateTime } from './dates.mjs';
import { expandRecurrence, parseRRule } from './ical.mjs';
import { classificationText, classifyAudiences, classifyFundedBy, classifySports, classifyTopic, classifyType, classifyWeather, isOutdoorSpot } from './classify.mjs';
import { collapse, hostOf, slugify, stripContactDetails, truncateSummary } from './text.mjs';

/** §18a: "8 weeks ahead, never behind". */
export const WINDOW_DAYS = 56;

/** A generous cap on how many occurrences one raw event may expand to. */
const MAX_PERIODIC_OCCURRENCES = 400;

/** NIP-52's two calendar kinds, from protocol/Kinds.kt. */
export const KIND_DATE = 31922;
export const KIND_TIME = 31923;

/**
 * The dates one raw event contributes.
 *
 * A raw event either names a single day, or carries an RRULE that has not been
 * expanded yet (schema.org `eventSchedule`; an iCal feed is expanded in its
 * own adapter, where the RFC 5545 context still exists). Either way the answer
 * is a list of `YYYY-MM-DD` inside the window, and the window never opens
 * before today: §18a says never behind, and a calendar full of last month is
 * worse than an empty one.
 */
export function occurrenceDates(raw, { today, windowDays = WINDOW_DAYS }) {
  const windowEnd = addDays(today, windowDays);
  if (!isDate(raw.startDate)) return [];

  if (raw.rrule) {
    const rule = parseRRule(raw.rrule);
    if (rule) {
      return expandRecurrence(
        { start: raw.startDate, rule, exdates: raw.exdates ?? [] },
        today > raw.startDate ? today : raw.startDate,
        windowEnd
      );
    }
  }

  // §18f: a `period` (days) recurs from `startDate` with no RRULE at all —
  // the shape a per-source parser config hands the pdf/html/llm adapters for
  // a rotation, rather than composing an RRULE string for something that is
  // not really a calendar rule, just "every N days from here".
  if (raw.period) {
    return expandPeriodic(raw.startDate, raw.period, today > raw.startDate ? today : raw.startDate, windowEnd);
  }

  // A multi-day event that has already started is still on.
  const lastDay = raw.endDate && raw.endDate > raw.startDate ? raw.endDate : raw.startDate;
  if (lastDay < today) return [];
  if (raw.startDate > windowEnd) return [];
  return [raw.startDate];
}

/**
 * §18f's periodic expansion: `startDate`, then every `periodDays` after it,
 * kept where it falls inside `[windowStart, windowEnd]`.
 *
 * The rotation is anchored on `startDate`, however far in the past —
 * an anchor date exists only to fix which day of the week (and which turn of
 * a rotation) a row falls on, so a source's own history is not the window's
 * business. What *is* the window's business is never emitting an occurrence
 * before `windowStart`, which the caller sets to "not before today".
 */
export function expandPeriodic(startDate, periodDays, windowStart, windowEnd) {
  if (!isDate(startDate) || !Number.isSafeInteger(periodDays) || periodDays < 1) return [];
  if (startDate > windowEnd) return [];
  const out = [];
  const first = Math.max(0, Math.ceil(daysBetween(startDate, windowStart) / periodDays));
  const last = Math.floor(daysBetween(startDate, windowEnd) / periodDays);
  for (let i = first; i <= last && out.length < MAX_PERIODIC_OCCURRENCES; i++) {
    out.push(addDays(startDate, i * periodDays));
  }
  return out;
}

/**
 * §18a's `series` id: `<source id>:<venue>:<slug>`.
 *
 * An adapter that already knows the venue's own series id (Bookwhen's
 * `ev-sld4`) passes it through as `seriesKey` and it is used verbatim, because
 * a venue's own identifier is stabler than anything derived from a title the
 * venue may reword.
 */
export function seriesId(raw, venueSlug) {
  if (!raw.seriesKey) return null;
  if (raw.seriesKey.startsWith(`${raw.source}:`)) {
    const rest = raw.seriesKey.slice(raw.source.length + 1);
    return [raw.source, venueSlug, slugify(rest)].filter(Boolean).join(':');
  }
  return [raw.source, venueSlug, slugify(raw.seriesKey)].filter(Boolean).join(':');
}

/**
 * The `d` tag.
 *
 * A one-off is `<source id>:<slug of title and date>`; an occurrence of a
 * series is §18a's `<series>:<YYYY-MM-DD>`, "so a rerun replaces rather than
 * duplicates". The date is in the one-off's slug for the same reason: an
 * annual jam with the same title two years running is two events, not one
 * event that moved.
 */
export function eventId(raw, { series, date }) {
  if (series) return `${series}:${date}`;
  return `${raw.source}:${slugify(`${raw.title}-${date}`, 80)}`;
}

/**
 * Words that name a *ticket*, not an event.
 *
 * A venue with a shop sells the same evening twice: once to the people riding
 * and once to the people watching. Those are two products and one event, and
 * publishing both puts the same jam on the calendar twice with the spectator
 * copy sitting under the real one.
 */
const TICKET_WORDS = new Set([
  'rider', 'riders', 'spectator', 'spectators', 'viewer', 'viewers', 'guest', 'guests',
  'non', 'nonrider', 'non-rider', 'participant', 'participants', 'competitor', 'competitors',
  'pass', 'passes', 'ticket', 'tickets', 'entry', 'admission', 'only', 'option'
]);

/** The half of a ticket pair that is watching rather than riding. */
const SPECTATOR_WORDS = /\b(spectator|spectators|viewer|viewers|guest|guests|non[-\s]?rider)\b/i;

/**
 * A title split on the separators a venue uses to bolt a ticket type on:
 * an en or em dash, a spaced hyphen, a colon or a pipe. A bare hyphen is not
 * one — "ALL-NIGHTER" is one word.
 */
function titleSegments(title) {
  return String(title ?? '')
    .split(/\s+[\u2013\u2014|:]\s*|\s+-\s+|\s*[\u2013\u2014]\s+/)
    .map((part) => collapse(part))
    .filter(Boolean);
}

function isTicketSegment(segment) {
  const words = segment.toLowerCase().replace(/[^a-z0-9\s-]/g, ' ').split(/\s+/).filter(Boolean);
  return words.length > 0 && words.length <= 3 && words.every((w) => TICKET_WORDS.has(w));
}

/**
 * The event's title with any ticket-type segment removed, and the segment that
 * was removed.
 *
 * "24TH ANNIVERSARY EVENT – RIDER PASS" and "SPECTATOR – HALLOWEEN ALL-NIGHTER
 * 2026" both reduce to the event; "HALLOWEEN ALL-NIGHTER 2026" and "Skate
 * Party - 1 hr 45 mins" are left exactly as they are, because neither carries
 * a segment made only of ticket words.
 */
export function stripTicketType(title) {
  const segments = titleSegments(title);
  if (segments.length < 2) return { title: collapse(title), ticket: null };
  const kept = segments.filter((s) => !isTicketSegment(s));
  const removed = segments.filter((s) => isTicketSegment(s));
  if (kept.length === 0 || removed.length === 0) return { title: collapse(title), ticket: null };
  return { title: kept.join(' – '), ticket: removed.join(' ') };
}

/** The price label a merged ticket keeps: "Rider pass", "Spectator", "Entry". */
export function ticketLabel(ticket) {
  if (!ticket) return 'Entry';
  const text = collapse(ticket).toLowerCase();
  return text.charAt(0).toUpperCase() + text.slice(1);
}

/**
 * Fold a source's ticket variants of one event into one raw event.
 *
 * The rider-facing variant wins the title, times and description, because that
 * is the one a rider is looking for; every variant contributes its own product
 * URL and its own price, so the app can show "Rider pass £x, Spectator £y" and
 * link to both. The merged title is what the `d` is derived from, so a rerun
 * replaces rather than duplicating even if the venue renames a product.
 *
 * Series occurrences are never merged: a weekly session has no ticket
 * variants, and the risk of folding two genuinely different sessions together
 * is not worth a case that does not arise.
 */
export function mergeTicketVariants(rawEvents) {
  const groups = new Map();
  const out = [];

  for (const raw of rawEvents) {
    const { title, ticket } = stripTicketType(raw.title);
    const candidate = { ...raw, title, prices: pricesOf(raw, ticket) };

    // A series occurrence is never merged: a weekly session has no ticket
    // variants, and folding two genuinely different sessions together is a
    // worse mistake than leaving a pair unmerged.
    if (raw.seriesKey || raw.rrule) {
      out.push(candidate);
      continue;
    }

    // Grouping is by the *stripped* title, and every non-series row joins a
    // group whether or not it carried a ticket segment. Adrenaline Alley's
    // Halloween pair is "HALLOWEEN ALL-NIGHTER 2026" and "SPECTATOR –
    // HALLOWEEN ALL-NIGHTER 2026": only one of the two names a ticket type,
    // and gating membership on that left them unmerged.
    //
    // Two rows that both name a start time, and not the same one, are two
    // sessions (a 10:00 and a 14:00 "Beginners"), never ticket variants.
    const key = `${raw.source}|${slugify(title, 80)}|${raw.startDate}`;
    const sameSession = (best) => !raw.startTime || !best.startTime || best.startTime === raw.startTime;
    const bucket = groups.get(key) ?? [];
    const entry = bucket.find((e) => sameSession(e.best));
    if (!entry) {
      bucket.push({ index: out.length, best: candidate });
      groups.set(key, bucket);
      out.push(candidate);
      continue;
    }

    const winner = SPECTATOR_WORDS.test(raw.title) ? entry.best : candidate;
    const loser = winner === candidate ? entry.best : candidate;
    const merged = {
      ...winner,
      urls: [...new Set([...urlsOf(winner), ...urlsOf(loser)])],
      prices: dedupePrices([...(winner.prices ?? []), ...(loser.prices ?? [])])
    };
    entry.best = merged;
    out[entry.index] = merged;
  }

  return out;
}

function urlsOf(raw) {
  return raw.urls?.length ? raw.urls : raw.url ? [raw.url] : [];
}

function pricesOf(raw, ticket) {
  if (Array.isArray(raw.prices)) return raw.prices;
  if (!raw.price) return [];
  return [{ ...raw.price, label: raw.price.label === 'Entry' ? ticketLabel(ticket) : raw.price.label }];
}

function dedupePrices(prices) {
  const seen = new Map();
  for (const price of prices) {
    const key = `${price.label}|${price.amount}|${price.currency}`;
    if (!seen.has(key)) seen.set(key, price);
  }
  return [...seen.values()];
}

/**
 * §18c's per-source `exclude`: a regex naming what a listing carries that is
 * not an event at all.
 *
 * The Pioneer Club's Bookwhen agenda sells birthday parties beside its
 * sessions ("Skate Party - 1 hr 45 mins"). A party is a room booking with a
 * price, not something a rider can turn up to, and a calendar full of other
 * people's birthdays is worse than one without them.
 */
export function makeExcluder(sourcesById) {
  const patterns = new Map();
  for (const [id, source] of sourcesById) {
    if (source?.config?.exclude) patterns.set(id, new RegExp(source.config.exclude, 'i'));
  }
  return (raw) => {
    const pattern = patterns.get(raw.source);
    return pattern ? pattern.test(raw.title ?? '') : false;
  };
}

/**
 * decisions §21b: "Outdoor spots default it on for anything a coach
 * publishes there" — a source is a coaching company by `config
 * .coachingCompany: true` on its own registry row (ABC Skateboarding, Trick
 * Tech), not a guess from its name; every other source answers `false`.
 */
export function makeCoachingPredicate(sourcesById) {
  const coaching = new Set();
  for (const [id, source] of sourcesById) {
    if (source?.config?.coachingCompany) coaching.add(id);
  }
  return (raw) => coaching.has(raw.source);
}

/**
 * One canonical event.
 *
 * `venue` is what normalise.mjs resolved: `{ name, geohash, spotId,
 * spotAddress, sports, slug }`, any field of which may be absent. §18c: a
 * venue that cannot be matched or geocoded "is published with `location` only
 * and no `g`".
 */
export function toCanonical(raw, { date, venue = {}, timeZone = UK_TZ, isCoachingSource = false }) {
  // The owner's rule (added after §18f): a page's own phone number or email
  // is not a fact this crawler carries onward. Stripped once, here, before
  // the title or description reach anything that is actually published —
  // the `t`/slug/eventId machinery below still works from `raw.title`
  // unstripped, which is fine, because a slug is an opaque identifier and
  // never prose a reader sees.
  const titleClean = stripContactDetails(raw.title);
  const descriptionClean = stripContactDetails(raw.description ?? '');
  const piiStripped = titleClean.stripped + descriptionClean.stripped;

  // The event's own words, and not the venue's name: a park called "Flo
  // Skatepark" would otherwise make every event there a skate event, and a
  // park called "Night Owl" would make every event a session. The venue
  // contributes its sports below, from the catalogue, where they are a fact
  // rather than a word in a name.
  const text = classificationText({ title: titleClean.text, description: descriptionClean.text });

  // §18c: sport "from the source's own words"; absent, the venue's own sports
  // from the catalogue. Never all three by default — an unmatched venue with a
  // silent title gets no `sport` tag at all. §18g: a source's own per-activity
  // classification table (`raw.sportsHint` — Asylum's, e.g.) wins over the
  // generic keyword table when it names something, the same "an adapter that
  // already knows may say so directly" reasoning `typeHint` already gives;
  // where the table leaves an activity's sports blank, `classifySports`'s
  // reading of the slot's own words still decides.
  const sports = raw.sportsHint?.length ? raw.sportsHint : classifySports(text);
  const resolvedSports = sports.length ? sports : (venue.sports ?? []);

  // decisions §21b: "A cancellation is the existing withdrawal" — but first,
  // whether a session is at the weather's mercy at all: the source's own
  // words ("weather permitting", "outdoor") win first; absent that, a
  // coaching company's own session at a genuinely outdoor spot (never
  // stated, but true of the venue itself) defaults it on — "outdoor spots
  // default it on for anything a coach publishes there".
  const weather = classifyWeather(text) ?? (isCoachingSource && isOutdoorSpot(venue) ? 'dependent' : null);

  // decisions v0.2 §22. The type comes out of the same table as every other,
  // and only then is a topic looked for -- a `topic` on a jam would be a word
  // about something the event is not, and §22 puts the topic on the workshop.
  const type = raw.typeHint ?? classifyType(text);
  const topic = type === 'workshop' ? classifyTopic(text) : null;
  // Funding is not a topic, so it is read regardless of type: a council-funded
  // jam is as free as a council-funded workshop, and "Free · funded by <name>"
  // is the line either way.
  const fundedBy = classifyFundedBy(descriptionClean.text) ?? classifyFundedBy(titleClean.text);

  const timed = raw.startTime !== null && raw.startTime !== undefined;
  const endDate = raw.endDate && raw.endDate > raw.startDate ? addDays(date, daysSpan(raw)) : null;

  const series = raw.series ?? null;
  const url = raw.url;
  const source = raw.sourceUrl ?? url;

  // The owner's rule: every aggregated event carries a link and says, in its
  // own words, to double-check it. `summary` keeps §18c's 300-character cap
  // exactly as before — the disclaimer line is not part of that count, it is
  // the wire `content`'s own final line, so a client that shows `content`
  // shows the reminder too.
  const summary = truncateSummary(descriptionClean.text, url);
  const host = hostOf(source);
  const disclaimer = source ? `Double-check ${host ?? source} for confirmation and details: ${source}` : null;

  return {
    d: eventId(raw, { series, date }),
    kind: timed ? KIND_TIME : KIND_DATE,
    /** The occurrence's calendar date, for sorting and for the diff report. */
    date,
    title: titleClean.text,
    // 31922 is dates; 31923 is instants. NIP-52's `end` is exclusive on the
    // date form, which is why a one-day event carries no `end` at all.
    start: timed ? unixFromDateTime(date, raw.startTime, timeZone) : date,
    end: timed
      ? endUnix(raw, date, endDate, timeZone)
      : endDate
        ? addDays(endDate, 1)
        : null,
    tzid: timed ? timeZone : null,
    sports: resolvedSports,
    // A source that has read the venue's own category words (Skateboard GB's
    // "Community Event", "Junior Event"…) may pass a `typeHint` rather than
    // leaving `classifyType`'s generic keyword table to find nothing in them.
    type,
    // §22's `topic`: one per event, and absent when uncertain -- never
    // guessed, because a workshop filed under the wrong one is harder for the
    // rider looking for it than one filed under none.
    topic,
    // §22's `funded_by`: who is paying, which is what makes it free.
    fundedBy,
    // The title decides the audience; the description is read only for what
    // it declares exclusively. See classify.mjs for why. §18g: the same
    // per-activity hint `sportsHint` gets above, for `audienceHint` — Asylum's
    // "Summer Scooter Camp" is `kids` from the table, not from any word in
    // its own title.
    audiences: raw.audienceHint?.length ? raw.audienceHint : classifyAudiences(titleClean.text, descriptionClean.text),
    // §21b's `weather` tag: `'dependent'`, or absent — never a third value,
    // the same "leave the uncertain absent" rule as `type`.
    weather,
    location: raw.location ?? venue.name ?? null,
    geohash: venue.geohash ?? null,
    spotId: venue.spotId ?? null,
    spotAddress: venue.spotAddress ?? null,
    image: raw.image ?? null,
    urls: raw.urls?.length ? raw.urls : url ? [url] : [],
    // Repeatable, because one event can be two products: NIP-52's `price`
    // tag is repeatable and SkativeEvent.kt parses `all("price")`.
    prices: raw.prices?.length ? raw.prices : raw.price ? [raw.price] : [],
    summary,
    // The wire `content`: the same 300-character summary, plus a final line
    // naming the host and repeating the link — "so other Nostr calendar
    // clients show it too", the owner's phrase for why this belongs in
    // `content` and not only in a tag most other clients never read.
    description: disclaimer ? `${summary}\n\n${disclaimer}` : summary,
    source,
    series,
    sourceId: raw.source,
    confidence: raw.confidence,
    // Not published — normalise.mjs sums this across a run and reports it,
    // then strips it before writing `state/normalised.json`.
    _piiStripped: piiStripped
  };
}

function daysSpan(raw) {
  return Math.round((Date.parse(`${raw.endDate}T00:00:00Z`) - Date.parse(`${raw.startDate}T00:00:00Z`)) / 86_400_000);
}

function endUnix(raw, date, endDate, timeZone) {
  if (!raw.endTime && !endDate) return null;
  const day = endDate ?? date;
  const end = unixFromDateTime(day, raw.endTime ?? raw.startTime, timeZone);
  const start = unixFromDateTime(date, raw.startTime, timeZone);
  // A night that runs past midnight ("22:00 – 07:30") ends the next day.
  return end > start ? end : end + 86_400;
}

/**
 * The owner's rule: every aggregated event carries a link back, or it is not
 * published at all. `source` is the page the event was read from (or the
 * venue's events page, for a source whose config states one); `urls` is the
 * `r` tags, the first of which is meant to be the most specific page or
 * booking link. Either is enough — a source with only one of the two still
 * satisfies "facts only with a link back" — but an event with neither is not
 * an aggregated fact any more, it is a title and a date with nothing to
 * check them against, and `normalise.mjs`/`publish.mjs` both drop it rather
 * than ever sign or print one.
 */
export function hasLink(canonical) {
  return Boolean(canonical?.source) || Boolean(canonical?.urls?.length);
}

/**
 * Every canonical event a batch of raw events produces, deduplicated by `d`.
 *
 * Two adapters can legitimately see the same event — a venue's listing and a
 * shop's blog post about it. The higher-confidence one wins, which is §18c's
 * ordering of adapters expressed as data rather than as crawl order.
 */
export function normaliseAll(
  rawEvents,
  { today, resolveVenue, windowDays = WINDOW_DAYS, timeZone = UK_TZ, isExcluded = () => false, isCoachingSource = () => false }
) {
  const byId = new Map();
  const rank = { structured: 3, html: 2, inferred: 1 };
  const kept = mergeTicketVariants(rawEvents.filter((raw) => !isExcluded(raw)));

  for (const raw of kept) {
    const venue = resolveVenue(raw) ?? {};
    const series = seriesId(raw, venue.slug);
    const coaching = isCoachingSource(raw);
    for (const date of occurrenceDates(raw, { today, windowDays })) {
      let canonical = toCanonical({ ...raw, series }, { date, venue, timeZone, isCoachingSource: coaching });
      // A one-off's `d` is its title and date, so a second session of the
      // same title that day, at another time, would replace the first. The
      // first keeps the plain `d` (what is already live); the later one is
      // told apart by its start time.
      const clash = byId.get(canonical.d);
      if (clash && !series && canonical.kind === KIND_TIME && clash.kind === KIND_TIME && clash.start !== canonical.start) {
        canonical = { ...canonical, d: `${canonical.d}-${String(raw.startTime).replace(':', '')}` };
      }
      const existing = byId.get(canonical.d);
      if (!existing || (rank[canonical.confidence] ?? 0) > (rank[existing.confidence] ?? 0)) {
        byId.set(canonical.d, canonical);
      }
    }
  }

  return [...byId.values()].sort((a, b) => a.date.localeCompare(b.date) || a.d.localeCompare(b.d));
}

/**
 * §18c's cross-source dedup, actually implemented (review round 6, P2).
 *
 * `normaliseAll`'s own dedup above is keyed by `d`, which embeds the
 * *source* id (`eventId`/`seriesId`), so two different sources can never
 * collide there — which is right for `d` (changing how it is derived would
 * re-create every event on the relays under a new address) but leaves the
 * comment's own claim, "two adapters can legitimately see the same event…
 * the higher-confidence one wins", unimplemented for the one case it is
 * actually about. This is the second pass that implements it, on a content
 * key independent of source: `(spotId ?? geohash-to-6, date, the title with
 * punctuation/case/whitespace stripped)` — `slugify` already does exactly
 * that stripping for the `d` tag itself, so it is reused here rather than
 * writing a second normaliser.
 *
 * A canonical with neither a `spotId` nor a `geohash` has no place to anchor
 * the key on and is always kept as-is: folding two same-titled, same-dated
 * events at an unresolved venue risks merging two genuinely different ones,
 * which is a worse mistake than leaving a rare true duplicate unfolded.
 *
 * `publishedIds` is `state/published.json`'s own `d`s. If a fold would drop
 * a `d` that is already live on the relays, the already-published copy wins
 * its fold regardless of confidence — nothing on the relays is withdrawn
 * just because a second, nominally better-evidenced source turned up this
 * run; that would cost a kind 5 today and a kind 31923 again next week for
 * no real-world change at the venue.
 *
 * Returns the deduplicated list plus one row per fold, `{ loser, winner,
 * winnerSource }`, for the caller to print — `normalise.mjs`'s own diff
 * report, as "duplicate of <winner> from <winnerSource>".
 */
export function foldCrossSourceDuplicates(canonicals, { publishedIds = new Set() } = {}) {
  const rank = { structured: 3, html: 2, inferred: 1 };
  const groups = new Map();
  for (const c of canonicals) {
    const place = c.spotId ?? (c.geohash ? c.geohash.slice(0, 6) : null);
    if (!place) continue;
    const key = `${place}|${c.date}|${slugify(c.title, 200)}`;
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(c);
  }

  const dropped = new Set();
  const folds = [];
  for (const group of groups.values()) {
    // One candidate per source: two rows from the *same* source sharing this
    // key are not this pass's business (that is `normaliseAll`'s own `d`
    // dedup, or two genuinely distinct same-titled sessions this pass leaves
    // alone either way).
    const bySource = new Map();
    for (const c of group) {
      if (!bySource.has(c.sourceId)) bySource.set(c.sourceId, c);
    }
    if (bySource.size < 2) continue;

    const candidates = [...bySource.values()];
    const alreadyPublished = candidates.filter((c) => publishedIds.has(c.d));
    const pool = alreadyPublished.length ? alreadyPublished : candidates;
    const winner = pool.reduce((best, c) => {
      if (!best) return c;
      const byRank = (rank[c.confidence] ?? 0) - (rank[best.confidence] ?? 0);
      if (byRank !== 0) return byRank > 0 ? c : best;
      // Deterministic tie-break so a rerun with nothing changed folds the
      // same way twice, rather than depending on array order.
      return c.d < best.d ? c : best;
    }, null);

    for (const c of candidates) {
      if (c.d === winner.d) continue;
      dropped.add(c.d);
      folds.push({ loser: c.d, winner: winner.d, winnerSource: winner.sourceId });
    }
  }

  return { kept: canonicals.filter((c) => !dropped.has(c.d)), folds };
}
