// A per-source HTML extractor driven entirely by config — decisions v0.2
// §18c's "per-site HTML adapters where the page is regular".
//
// The config lives in `sources/index.mjs` next to the source it belongs to, so
// adding a venue whose listing is a repeated card is a data change, not a code
// change. The two live shapes it was written against:
//
//   Adrenaline Alley  a `card2` div per event, with `.title a`, `.date`,
//                     `.time` and `.excerpt-link p`;
//   Pioneer/Bookwhen  a `<tr data-hook="agenda_list_item" data-event="ev-<series>-<YYYYMMDDHHMMSS>">`
//                     per occurrence, which carries the whole timestamp and a
//                     stable series id in one attribute.
//
// `item: { whole: true }` (§18f, for a source whose page is one event, not a
// listing of them — Skateboard GB's own event pages, one per URL from its
// sitemap, via `adapters/sitemap.mjs`) treats the whole page as the block.
//
// `config.period` (§18f, days): a row this adapter reads still names one
// date, but that date recurs on a cycle the page itself does not spell out
// as a listing of every occurrence — see lib/canonical.mjs's `occurrenceDates`.
//
// Field spec, per field:
//   { class }      the text of the first descendant with that class
//   { pattern }    a regex source string; `group` picks the capture (default 1)
//   { anchor }     the first `<a href>` in the block, made absolute
//   { img }        the first `<img src>` in the block, made absolute
//   { template }   a string with `{field}` placeholders filled from the others
//   { as }         how to read the captured text — see READERS below

import { blocksByClass, firstImage, firstLink, textByClass, textOf } from '../lib/html.mjs';
import { parseHumanDate, parseTimeRange, parseTimestamp, toLocalTimestamp } from '../lib/dates.mjs';
import { normalisePrice, validateAll } from '../lib/raw-event.mjs';
import { absoluteUrl, collapse, decodeEntities, stripTags } from '../lib/text.mjs';

/** Blocks the listing is made of: by class, by an explicit regex, or — a page with one event on it, not a listing — the whole page. */
export function itemBlocks(html, item, limit = 200) {
  if (!item) return [];
  if (item.whole) return [String(html ?? '')];
  if (item.class) return blocksByClass(html, item.class, limit);
  if (item.pattern) {
    const re = new RegExp(item.pattern, 'gi');
    return (String(html ?? '').match(re) ?? []).slice(0, limit);
  }
  return [];
}

function rawField(block, spec, base) {
  if (!spec) return null;
  if (spec.anchor) return firstLink(block, base);
  if (spec.img) return firstImage(block, base);
  if (spec.class) return textByClass(block, spec.class);
  if (spec.pattern) {
    const m = new RegExp(spec.pattern, spec.flags ?? 'i').exec(block);
    if (!m) return null;
    const value = m[spec.group ?? 1];
    return value === undefined ? null : collapse(decodeEntities(stripTags(value)));
  }
  if (spec.text) return textOf(block);
  return null;
}

/**
 * `as` readers. Each takes the captured text and returns the fields it knows
 * how to fill, so one capture can supply both a date and a time.
 */
const READERS = {
  text: (value) => ({ value }),
  date: (value, { year }) => ({ startDate: parseHumanDate(value, year) }),
  endDate: (value, { year }) => ({ endDate: parseHumanDate(value, year) }),
  timeRange: (value) => {
    const range = parseTimeRange(value);
    return range ? { startTime: range.start, endTime: range.end } : {};
  },
  /** `YYYYMMDDHHMMSS`, as Bookwhen puts a whole occurrence in one attribute. */
  stamp: (value) => {
    const m = /(\d{8})(\d{4})/.exec(String(value ?? '').replace(/\D/g, ''));
    if (!m) return {};
    const parsed = parseTimestamp(`${m[1]}T${m[2]}00`);
    return parsed ? { startDate: parsed.date, startTime: parsed.time } : {};
  },
  timestamp: (value) => {
    const parsed = toLocalTimestamp(parseTimestamp(value));
    if (!parsed) return {};
    return { startDate: parsed.date, startTime: parsed.hasTime ? parsed.time : null };
  },
  price: (value) => ({ price: normalisePrice(value) }),
  /**
   * A venue's own category label, read into both the description (so
   * `classificationText` sees it too) and a `typeHint` — Skateboard GB's
   * own taxonomy ("Community Event", "Junior Event", "Skateboard Event")
   * names none of `classifyType`'s (lib/classify.mjs) keywords, but the
   * venue is a governing body whose own listings are comp-shaped things
   * unless the label itself says otherwise: `comp` unless the text says
   * `jam`, which is exactly the rule the source's own survey note gives.
   */
  categoryDefaultComp: (value) => ({ value, typeHint: /\bjam\b/i.test(value) ? 'jam' : 'comp' }),
  /**
   * §21's ABC Skateboarding: one agenda lists sessions across every venue it
   * roams between, each row's own title naming which ("XC Skatepark
   * Beginners…", "Pioneer Skatepark Monday…") rather than one venue pinned
   * to the whole source (`config.location`, every other `html` source
   * here). `config.venues` is a small ordered table, `[{ match, location }]`
   * — the first whose `match` regex tests true against the same text a
   * `location` field is reading (typically the row's own title, via the
   * same `pattern` the `title` field itself uses) wins; a row matching none
   * of them is left with no `location` at all rather than a guessed one,
   * §18c's usual rule. `normalise.mjs`'s ordinary venue matching
   * (`matchVenue`, by name similarity) does the rest — this reader's own
   * job is only to turn a row's free text into the venue *name* that
   * matching needs, not to resolve a catalogue spot itself.
   */
  venue: (value, { config }) => {
    for (const entry of config?.venues ?? []) {
      if (new RegExp(entry.match, 'i').test(value)) return { value: entry.location };
    }
    return {};
  }
};

function fillTemplate(template, values) {
  return String(template).replace(/\{([a-zA-Z0-9_]+)\}/g, (whole, key) =>
    values[key] === undefined || values[key] === null ? whole : String(values[key])
  );
}

/**
 * Raw events from one listing page.
 *
 * `year` is the year a date written without one belongs to — the crawl's own
 * year, passed in so the parse is deterministic under test.
 */
export function eventsFromHtml(html, { url, sourceId, config, year }) {
  const blocks = itemBlocks(html, config.item, config.limit ?? 200);
  const rows = [];

  for (const block of blocks) {
    const captured = {};
    const fields = {};

    for (const [name, spec] of Object.entries(config.fields ?? {})) {
      if (spec.template) continue;
      const raw = rawField(block, spec, url);
      if (raw === null || raw === '') continue;
      captured[name] = raw;
      const reader = READERS[spec.as ?? 'text'] ?? READERS.text;
      const produced = reader(raw, { year, config });
      for (const [key, value] of Object.entries(produced)) {
        if (value === null || value === undefined) continue;
        fields[key === 'value' ? name : key] = value;
      }
    }

    for (const [name, spec] of Object.entries(config.fields ?? {})) {
      if (!spec.template) continue;
      const filled = fillTemplate(spec.template, { ...captured, ...fields });
      if (!/\{[a-zA-Z0-9_]+\}/.test(filled)) fields[name] = filled;
    }

    rows.push({
      source: sourceId,
      title: fields.title ?? null,
      startDate: fields.startDate ?? null,
      startTime: fields.startTime ?? null,
      endDate: fields.endDate ?? null,
      endTime: fields.endTime ?? null,
      description: fields.summary ?? null,
      location: fields.location ?? config.location ?? null,
      lat: config.lat ?? null,
      lon: config.lon ?? null,
      url: absoluteUrl(fields.url ?? null, url) ?? url,
      sourceUrl: url,
      image: fields.image ?? null,
      price: fields.price ?? null,
      seriesKey: fields.series ? `${sourceId}:${fields.series}` : null,
      // §18f: a source whose page states one dated row that then repeats on
      // a cycle — rather than listing every occurrence itself, the way
      // Bookwhen's agenda does — can say so once, in config, instead of every
      // row needing its own recurrence rule. Absent (the common case, every
      // registered html source today) means exactly what it always meant:
      // this row is the one date it names, no more.
      period: config.period ?? null,
      // §18g: a field read with `as: 'categoryDefaultComp'` sets this — see
      // the reader's own comment for why Skateboard GB needs it. §21: a
      // source whose every row is the same shape of thing (ABC
      // Skateboarding's own agenda is nothing but lessons) may say so once,
      // `config.typeHint`, rather than every row needing its own field to
      // read one from — `lib/classify.mjs`'s generic keyword table still
      // gets the first word if a field-level reader already found one.
      typeHint: fields.typeHint ?? config.typeHint ?? null,
      confidence: config.confidence ?? 'html'
    });
  }

  return { ...validateAll(rows, { sourceId }), blockCount: blocks.length };
}

export async function crawl(source, ctx) {
  const urls = source.config.urls ?? [source.config.url];
  const events = [];
  const rejected = [];
  const notes = [];

  for (const url of urls) {
    const page = await ctx.fetch(url);
    if (!page.body) {
      notes.push(`${url}: ${page.note ?? 'not modified'}`);
      continue;
    }
    const parsed = eventsFromHtml(page.body, {
      url,
      sourceId: source.id,
      config: source.config,
      year: Number(ctx.today.slice(0, 4))
    });
    events.push(...parsed.events);
    rejected.push(...parsed.rejected);
    // A selector that matched nothing means the page changed shape; that is a
    // different problem from a page with no events on it, and worth saying.
    if (parsed.blockCount === 0) notes.push(`${url}: the item selector matched nothing — has the page changed?`);
  }

  return { events, rejected, notes };
}
