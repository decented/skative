// Classification from the source's own words: decisions v0.2 §18c's small
// keyword table for `sport`, `type` and `audience`, and its standing rule
// that "anything uncertain is left absent rather than guessed".
//
// Every function here takes text and returns what it is sure of. No default
// is ever invented: `classifyType` returning null means the page did not say,
// and the event is published without a `type` tag rather than with a wrong
// one.

import { stripTags } from './text.mjs';

/** §18a's `sport` values, in the vocabulary's own order — exported so a per-source classification table (§18g) can be validated against the same list `classifySports` itself uses. */
export const SPORTS = ['skate', 'scooter', 'bmx'];

/** Word-boundary test that survives punctuation and hyphens. */
function has(text, word) {
  return new RegExp(`(^|[^a-z0-9])${word}([^a-z0-9]|$)`, 'i').test(text);
}

function hasAny(text, words) {
  return words.some((w) => has(text, w));
}

/**
 * `sport` values named by the text. Returns `[]` when the text names none —
 * normalise.mjs then falls back to the matched venue's own sports, and to
 * nothing at all if there is no venue.
 *
 * "All wheels", "open deck" and "everyone welcome" mean all three, which is
 * §18c's example: "a park that says 'all wheels' gets all three".
 */
export function classifySports(text) {
  const t = String(text ?? '').toLowerCase();
  if (!t) return [];
  if (/all[\s-]?wheels?/.test(t) || has(t, 'multisport') || /multi[\s-]sport/.test(t)) return [...SPORTS];

  const found = new Set();
  if (hasAny(t, ['skate', 'skates', 'skater', 'skaters', 'skateboard', 'skateboards', 'skateboarding', 'skatepark', 'sk8', 'board', 'boards'])) {
    found.add('skate');
  }
  if (hasAny(t, ['scoot', 'scoots', 'scooter', 'scooters', 'scootering', 'scootjam'])) found.add('scooter');
  if (hasAny(t, ['bmx', 'bike', 'bikes', 'biking'])) found.add('bmx');

  // "Open session" / "open jam" at a park that takes everything: §18c reads
  // that as all three, the same as "all wheels".
  if (found.size === 0 && /\bopen\b/.test(t) && /\b(session|sessions|jam|night|deck)\b/.test(t)) return [...SPORTS];

  return SPORTS.filter((s) => found.has(s));
}

const TYPE_KEYWORDS = [
  // No 'open' and no 'series' here: "open session" is a session and "summer
  // series" is a grouping, and both would otherwise be read as competitions.
  ['comp', ['competition', 'competitions', 'comp', 'comps', 'champs', 'championship', 'championships', 'finals', 'final', 'qualifier', 'qualifiers', 'contest', 'league', 'cup']],
  ['jam', ['jam', 'jams', 'scootjam', 'go skateboarding day', 'street jam', 'best trick']],
  // A pro's tour stop is a demo with travel attached: people come to watch
  // somebody ride and to get a board signed, which is exactly what §13's
  // `demo` means. "Spanner Big Summer Tour" was reading as a session purely
  // because its description mentioned hourly slots.
  ['demo', ['demo', 'demos', 'demonstration', 'signing', 'signings', 'tour', 'tours', 'meet and greet', 'meet n greet', 'tour stop', 'premiere', 'premieres', 'screening', 'screenings']],
  // decisions v0.2 §22's sixth type, and it sits *above* `lesson` because
  // the words overlap and the more specific reading has to win: "workshop"
  // and "masterclass" used to be lesson words, and a deck-painting afternoon
  // was published as riding tuition. Riding tuition stays `lesson` — the
  // difference is whether anybody gets on a board to learn the thing — so
  // 'course' and 'taster' are deliberately *not* here: ABC Skateboarding's
  // "Beginners Skateboarding Course" is a lesson, and §22's "course" and
  // "taster day when not riding" are caught by the topic override in
  // [classifyType] instead.
  ['workshop', ['workshop', 'workshops', 'masterclass', 'masterclasses', 'how to become a coach', 'coach education', 'coaching award', 'coaching qualification', 'deck painting', 'board building', 'design workshop', 'consultation event']],
  // "school" on its own is not a lesson — "school holiday" is when a park is
  // busiest, not what it is teaching. The phrases below catch the real ones.
  // 'course'/'courses': a coaching company's own word for a multi-week
  // programme (ABC Skateboarding's "Beginners Skateboarding Course") —
  // added for the same reason 'intro' was above, not invented for it alone.
  ['lesson', ['lesson', 'lessons', 'coaching', 'coached', 'class', 'classes', 'course', 'courses', 'tuition', 'academy', 'learn to ride', 'learn to skate', 'skate school', 'skateboard school', 'scooter school', 'bmx school', 'holiday camp', 'summer camp']],
  ['session', ['session', 'sessions', 'night', 'nights', 'club', 'clubs', 'meet', 'meet-up', 'meetup', 'jamboree', 'takeover', 'all nighter', 'lock in', 'lock-in']]
];

/** §13's five `type` values plus §22's `workshop`, in the table's own order — what a `typeHint` (lib/raw-event.mjs) is checked against too. */
export const TYPES = TYPE_KEYWORDS.map(([type]) => type);

/** The words that make a "course" or a "day" a taught thing rather than a place to turn up to. */
const TAUGHT_WORDS = ['course', 'courses', 'taster', 'day', 'training', 'programme', 'program', 'session', 'sessions', 'club'];

/**
 * Phrases that could only describe *coach* education — training someone to
 * run a session, not to ride a board — never ordinary riding tuition. This is
 * deliberately a narrower list than §22's `coaching` topic: "coaching course"
 * on its own is also what a beginners' riding course calls itself ("ABC
 * Skateboarding" and Roller's coaching companies both use it that way), so it
 * is left out here even though `classifyTopic` reads it as the `coaching`
 * topic. "Get Rolling" is Skateboard GB's own name for its coach-award
 * course, not a phrase any riding lesson would use.
 */
const COACH_EDUCATION_PHRASES = ['become a coach', 'coach education', 'coaching award', 'coaching qualification', 'get rolling', 'level 1 coach', 'level 2 coach', 'further coaching skills'];

/**
 * §13's five `type` values plus §22's `workshop`, or null.
 *
 * Order matters and is the order of §18c's table read most-specific first: a
 * "competition night" is a comp, not a session, because the word that names
 * the shape of the event beats the word that names when it runs.
 *
 * One override sits in front of the table, and it is §22's "course" and
 * "taster day when not riding": a thing that is taught **and** carries a
 * non-riding topic is a workshop whatever else it is called. That is how
 * "Skatepark design taster day" comes out right without moving 'course' into
 * the workshop list, which would have turned every beginners' riding course
 * into one. Riding tuition stays `lesson` no matter how it is taught, so the
 * override has two further guards:
 *
 *  - `inclusion` is excluded from it entirely. TAUGHT_WORDS contains
 *    "session" and "club", and an inclusion topic ("adaptive", "SEND") names
 *    *who* a session is for, not a non-riding thing being taught — "Adaptive
 *    skateboarding session" is still riding, just riding with the disabled
 *    community, and reading it as a workshop was the bug.
 *  - the `coaching` topic only wins the override when the text also carries
 *    an explicit [COACH_EDUCATION_PHRASES] phrase. Without that guard, a
 *    beginners' "coaching course" (topic `coaching` via that exact phrase,
 *    taught word "course") was coming out as a workshop, the same as
 *    Skateboard GB's genuine "Get Rolling coaching course" coach-award
 *    programme — one teaches someone to ride, the other to coach, and only
 *    the second is a workshop.
 */
export function classifyType(text) {
  const t = String(text ?? '').toLowerCase();
  if (!t) return null;
  const topic = classifyTopic(t);
  const taughtOverride =
    topic &&
    topic !== 'inclusion' &&
    hasAny(t, TAUGHT_WORDS) &&
    (topic !== 'coaching' || COACH_EDUCATION_PHRASES.some((phrase) => t.includes(phrase)));
  if (taughtOverride) return 'workshop';
  for (const [type, words] of TYPE_KEYWORDS) {
    if (hasAny(t, words.filter((w) => !w.includes(' ')))) return type;
    if (words.filter((w) => w.includes(' ')).some((w) => t.includes(w))) return type;
  }
  return null;
}

/**
 * decisions v0.2 §22's `topic` table, in the vocabulary's own order.
 *
 * Deliberately made of the phrases a listing actually uses rather than of the
 * tag words themselves: nobody advertises an "engineering" event, they
 * advertise a STEM day or a 3D-printing session, and "build" on its own is a
 * word about concrete on a page that is also about skatepark design.
 */
const TOPIC_KEYWORDS = [
  ['engineering', ['stem', 'engineering', 'physics', 'cad', '3d printing', '3d-printing', '3d printed', 'robotics', 'science of skateboarding', 'skateboards to starships']],
  ['build', ['board building', 'board-building', 'deck building', 'build your own board', 'make your own board', 'shaping', 'veneer', 'board press', 'pressing']],
  ['art', ['deck painting', 'deck art', 'grip art', 'graphics', 'screen printing', 'screenprinting', 'zine', 'zines', 'photography', 'film making', 'filmmaking', 'illustration', 'spray paint', 'mural']],
  ['design', ['skatepark design', 'park design', 'consultation', 'co-design', 'advocacy', 'placemaking', 'planning workshop']],
  ['coaching', ['coach education', 'how to become a coach', 'become a coach', 'get rolling', 'further coaching skills', 'coaching award', 'coaching qualification', 'coaching course', 'level 1 coach', 'level 2 coach']],
  ['officiating', ['judging', 'judges', 'judge training', 'officiating', 'officials', 'head judge', 'scoring']],
  ['inclusion', ['inclusion', 'inclusive', 'disability', 'disabled', 'adaptive', 'additional needs', 'send', 'access programme', 'access program', 'accessible skateboarding']]
];

/** §22's `topic` values, in the vocabulary's own order — exported for the same reason `SPORTS` is. */
export const TOPICS = TOPIC_KEYWORDS.map(([topic]) => topic);

/**
 * §22's `topic`, or null.
 *
 * One per event, and **absent when uncertain**: §22 is explicit that a topic
 * is never guessed, and a workshop filed under the wrong one is harder for
 * the rider looking for it than one filed under none. Read most-specific
 * first, like [classifyType].
 */
export function classifyTopic(text) {
  const t = String(text ?? '').toLowerCase();
  if (!t) return null;
  for (const [topic, words] of TOPIC_KEYWORDS) {
    if (hasAny(t, words.filter((w) => !w.includes(' ')))) return topic;
    if (words.filter((w) => w.includes(' ')).some((w) => t.includes(w))) return topic;
  }
  return null;
}

/** How much of a funder's name a listing could plausibly be carrying. Past this it is a sentence, not a name. */
const MAX_FUNDER = 60;

/** Connector words a real body's name can carry without breaking the "name-shaped" reading — "London Borough of Hackney", "Skateboard GB and Sport England" — so they do not count against the 1-5 content-word cap below. */
const FUNDER_CONNECTOR_WORDS = new Set(['of', 'and', 'the', 'for', '&']);

/** Funders sometimes written without their own capitals ("funded by ukspf") — recognised by name rather than by shape. */
const KNOWN_FUNDERS = new Set([
  'sport england', 'sportscotland', 'sport wales', 'sport northern ireland',
  'ukspf', 'uk shared prosperity fund',
  'national lottery', 'the national lottery',
  'arts council', 'arts council england', 'big lottery fund', 'comic relief'
]);

/**
 * Whether a cleaned candidate reads as a body's name rather than a sentence
 * about one: §22's `funded_by` is a name on a card, "Free · funded by
 * <name>", and a name is short and capitalised. 1-5 content words (a
 * connector like "of" or "and" is free), each either capitalised
 * ("Hertfordshire") or a short all-caps initialism ("UKSPF") — or, failing
 * that, one of the well-known funders whose own materials do not always
 * bother to capitalise their name.
 */
function looksLikeFunderName(name) {
  const lower = name.toLowerCase();
  if (KNOWN_FUNDERS.has(lower)) return true;
  const words = name.split(/\s+/).filter(Boolean);
  if (!words.length) return false;
  const content = words.filter((w) => !FUNDER_CONNECTOR_WORDS.has(w.toLowerCase()));
  if (content.length < 1 || content.length > 5) return false;
  return content.every((w) => /^[A-Z][a-zA-Z'.-]*$/.test(w) || /^[A-Z]{2,}$/.test(w));
}

/**
 * §22's `funded_by`, or null.
 *
 * "Funded by Hertfordshire County Council", "supported by Sport England".
 * Funding is not a topic: it is the separate fact that somebody else is
 * paying, and the app turns it into "Free · funded by <name>".
 *
 * HTML markup and control characters are stripped before the clause is even
 * matched — a JSON-LD `description` routinely carries a venue's own markup
 * ("funded by <strong>Sport England</strong>"), and without this a stray
 * `<strong>…</strong>` was ending up on the card as if it were part of the
 * funder's name.
 *
 * Cut at the first punctuation that ends a clause, and refused unless what is
 * left is name-shaped ([looksLikeFunderName]): a page that says "funded by
 * the generosity of everyone who came last year", or "funded by donations
 * from people who skate here", is not naming a funder, and putting either
 * sentence on a card would be worse than leaving the tag off.
 */
export function classifyFundedBy(text) {
  const raw = stripTags(String(text ?? '')).replace(/[\x00-\x1f\x7f]/g, ' ');
  if (!raw.trim()) return null;
  const match = /\b(?:funded|supported|sponsored)\s+by\s+(.{2,120}?)(?:[.,;:!?|\n]|$)/i.exec(raw);
  if (!match) return null;
  const name = match[1]
    .replace(/^(?:the\s+)?generosity\s+of\s+/i, '')
    .replace(/\s+/g, ' ')
    .replace(/\s+(?:and|with|through)$/i, '')
    .trim();
  if (!name || name.length > MAX_FUNDER) return null;
  if (!looksLikeFunderName(name)) return null;
  return name;
}

const AUDIENCE_KEYWORDS = [
  // 'intro'/'introduction': a coaching company's own word for its beginner
  // tier ("Intro To Skateboarding", never the word "beginner" itself) —
  // added for Roller's own product names (F51, Graystone) rather than
  // invented, and general enough to keep.
  ['beginners', ['beginner', 'beginners', 'novice', 'novices', 'first timers', 'learn to', 'starter', 'taster', 'intro', 'introduction']],
  // 'non-binary': a themed night's own word alongside "girls"/"women" (a
  // Roller storefront's "Vintage / Women / Non-Binary" nights) — grouped
  // into the same `women` value rather than invented as a fifth, since
  // §18a's vocabulary has no separate one and a women-only night already
  // reads as the closer of the two existing values than `mixed`.
  ['women', ['girls', 'girl', 'women', 'womens', "women's", 'female', 'females', 'ladies', 'lasses', 'skirtboarders', 'non-binary', 'nonbinary', 'non binary']],
  ['adults', ['adult', 'adults', 'grown up', 'grown-ups', 'oldies']],
  ['kids', ['kid', 'kids', 'child', 'children', 'junior', 'juniors', 'mini', 'minis', 'tots', 'little wheels']]
];

/** §18a's `audience` values, in the vocabulary's own order — the same reason `SPORTS` above is exported. */
export const AUDIENCES = AUDIENCE_KEYWORDS.map(([audience]) => audience);

/** The oldest an age cap can be and still mean "this is for children". */
const KID_MAX_AGE = 13;

/** The youngest a floor can be and still mean "this is for grown-ups". */
const ADULT_MIN_AGE = 16;

/**
 * The audience an age restriction names, if any.
 *
 * The asymmetry is the whole point, and it is why "5 & Under" and "Ages 5+"
 * are different facts:
 *
 *  - a **cap** ("Under 12", "5 & Under", "U13") shuts adults out, so the event
 *    is for kids;
 *  - a **floor** ("16+", "over 18") shuts children out, so it is for adults —
 *    but only once the floor is high enough to mean that. "Ages 5+" is a floor
 *    of five, which excludes nobody who can stand on a board; it is a safety
 *    note, not an audience, and §18c leaves it absent.
 */
export function agesIn(text) {
  const t = String(text ?? '').toLowerCase();
  const out = new Set();
  if (!t) return out;

  const caps = [
    /\bunder[\s-]*(\d{1,2})s?\b/g,
    /\b(\d{1,2})\s*(?:&|and|\+)?\s*(?:&|and)\s*under\b/g,
    /\bu[\s-]?(\d{1,2})\b/g,
    /\b(\d{1,2})s?\s*(?:&|and)?\s*younger\b/g
  ];
  for (const re of caps) {
    for (const m of t.matchAll(re)) if (Number(m[1]) <= KID_MAX_AGE) out.add('kids');
  }

  const floors = [/\b(\d{1,2})\s*\+/g, /\bover[\s-]*(\d{1,2})s?\b/g, /\bages?[\s-]*(\d{1,2})\s*(?:and|or)\s*over\b/g];
  for (const re of floors) {
    for (const m of t.matchAll(re)) if (Number(m[1]) >= ADULT_MIN_AGE) out.add('adults');
  }

  // A stated *range* ("5 to 17", "6-16") names both ends in one breath, which
  // is a different fact from a bare cap or floor: it is not "at most this
  // old" or "at least this old", it is "only this old", and an upper bound
  // under 18 settles it without needing KID_MAX_AGE's own, stricter ceiling —
  // Flo Skatepark's "5 to 17 Skateboarding Only" is the case this exists for,
  // and the vocabulary has no separate word for a teenager, so it is `kids`.
  const range = /\b(\d{1,2})\s*(?:to|-)\s*(\d{1,2})\b/g;
  for (const m of t.matchAll(range)) {
    const lo = Number(m[1]);
    const hi = Number(m[2]);
    if (hi > lo && hi < 18) out.add('kids');
  }

  return out;
}

function audiencesNamedIn(text) {
  const t = String(text ?? '').toLowerCase();
  const out = new Set(agesIn(t));
  if (!t) return out;
  for (const [audience, words] of AUDIENCE_KEYWORDS) {
    const single = words.filter((w) => !w.includes(' '));
    const phrases = words.filter((w) => w.includes(' '));
    if (hasAny(t, single) || phrases.some((w) => t.includes(w))) out.add(audience);
  }
  return out;
}

/**
 * The audiences a body says the event is *only* for.
 *
 * A description mentions all sorts of people without being about them.
 * Adrenaline Alley's anniversary jam lists "U13, 13+, and PRO" — those are
 * heat categories, not the audience, and reading them as one put `kids` on an
 * event open to everybody. Its Halloween spectator listing says riders aged 12
 * and under should be accompanied by an adult, which is a supervision rule and
 * named *both* kids and adults.
 *
 * So a body only counts when it says the word "only": "women only", "only for
 * juniors", "girls-only night". Everything else in a body is context.
 */
export function exclusiveAudiencesIn(text) {
  const t = String(text ?? '').toLowerCase();
  if (!t.includes('only')) return new Set();
  const out = new Set();
  for (const [audience, words] of AUDIENCE_KEYWORDS) {
    for (const word of words) {
      const w = word.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      const exclusive = new RegExp(
        `(?:^|[^a-z0-9])${w}(?:'?s)?[\\s-]*only(?:[^a-z0-9]|$)|(?:^|[^a-z0-9])only[\\s-]+(?:for[\\s-]+)?${w}(?:[^a-z0-9]|$)`,
        'i'
      );
      if (exclusive.test(t)) {
        out.add(audience);
        break;
      }
    }
  }
  return out;
}

/**
 * §18a's `audience` values, repeatable, in the vocabulary's own order.
 *
 * **The title decides.** It is the one line the venue wrote to say what the
 * thing is, and it is short enough that every word in it is load-bearing. The
 * description is a paragraph of context and is read only for what it declares
 * exclusively (see [exclusiveAudiencesIn]).
 *
 * `mixed` is never inferred: §18a says absent already means unstated, which
 * the app treats as mixed, so publishing `mixed` would only make a guess look
 * like a fact.
 */
export function classifyAudiences(title, description = '') {
  const found = audiencesNamedIn(title);
  for (const audience of exclusiveAudiencesIn(description)) found.add(audience);
  return AUDIENCE_KEYWORDS.map(([audience]) => audience).filter((a) => found.has(a));
}

/**
 * Everything an event's classification should read: its title first, then the
 * venue's name, then the description. Joined with a separator that cannot
 * make a phrase span two fields.
 */
export function classificationText(event) {
  return [event?.title, event?.location, event?.description].filter(Boolean).join(' | ');
}

/** decisions §21b's own words for the phrase a source uses to say a session is at the weather's mercy. */
const WEATHER_KEYWORDS = ['weather permitting', 'weather dependent', 'weather-dependent', 'outdoor', 'outdoors', 'open-air', 'open air', 'al fresco'];

/**
 * §21b's `weather` tag: `'dependent'`, or `null` when the text says nothing
 * about it. The event's own words only — `lib/canonical.mjs`'s `toCanonical`
 * is where a coaching source's own outdoor spot (`isOutdoorSpot` below) adds
 * the second, venue-driven half of §21b's rule; this function is the first,
 * "the crawler sets it from the source's own words" half.
 */
export function classifyWeather(text) {
  const t = String(text ?? '').toLowerCase();
  if (!t) return null;
  const single = WEATHER_KEYWORDS.filter((w) => !w.includes(' '));
  const phrases = WEATHER_KEYWORDS.filter((w) => w.includes(' '));
  return hasAny(t, single) || phrases.some((w) => t.includes(w)) ? 'dependent' : null;
}

/** `catalogue/spots/*.json`'s own `kind` values that are a real, outdoor riding surface — never `indoor`, a shop, a builder, a brand or a supplier. */
const OUTDOOR_SPOT_KINDS = new Set(['park', 'street', 'diy', 'pump-track', 'bowl']);

/**
 * decisions §21b: "Outdoor spots default it on for anything a coach
 * publishes there." `spot.indoor` (a separate boolean the catalogue also
 * carries, since an indoor facility can still be catalogued under an
 * outdoor-shaped `kind` — an indoor bowl, say) is checked ahead of `kind`
 * for exactly that reason: `kind` alone is the coarser of the two signals.
 */
export function isOutdoorSpot(spot) {
  if (!spot) return false;
  if (spot.indoor === true) return false;
  return OUTDOOR_SPOT_KINDS.has(spot.kind);
}
