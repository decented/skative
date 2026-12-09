// RSS and Atom — decisions v0.2 §18c's fourth choice, and the only one that
// is a *guess*.
//
// A shop's blog is not an events feed. What it carries is a post that happens
// to be about an event: "Corsham Ramp Antics 2026 … Sat 19 Aug, 12–6pm". So
// this adapter reads an item only when the item's own text names a date, and
// marks everything it produces `inferred`, which is what stops a blog post
// outranking a venue's own listing.
//
// A post whose date is only in the body, or whose date is ambiguous, is left
// out rather than guessed — §18c again.

import { parseHumanDate, parseTimeRange, todayIn, UK_TZ } from '../lib/dates.mjs';
import { validateAll } from '../lib/raw-event.mjs';
import { absoluteUrl, collapse, decodeEntities, stripTags } from '../lib/text.mjs';

/**
 * Feed items as `{ title, link, description, published }`, from RSS 2.0 or
 * Atom. Deliberately regex-based: a feed is machine-written XML with a flat
 * shape, and pulling in a parser would break §18c's one-dependency rule.
 */
export function parseFeed(xml) {
  const text = String(xml ?? '');
  const items = [];
  const blocks = text.match(/<(item|entry)\b[\s\S]*?<\/\1>/gi) ?? [];
  for (const block of blocks) {
    items.push({
      title: tagText(block, 'title'),
      link: linkOf(block),
      description: collapse(
        stripTags(
          rawTag(block, 'content:encoded') ??
            rawTag(block, 'content') ??
            rawTag(block, 'description') ??
            rawTag(block, 'summary') ??
            ''
        )
      ),
      published: tagText(block, 'pubDate') ?? tagText(block, 'published') ?? tagText(block, 'updated')
    });
  }
  return items;
}

function rawTag(block, name) {
  const m = new RegExp(`<${name}\\b[^>]*>([\\s\\S]*?)</${name}>`, 'i').exec(block);
  if (!m) return null;
  return m[1].replace(/^\s*<!\[CDATA\[([\s\S]*?)\]\]>\s*$/, '$1');
}

function tagText(block, name) {
  const raw = rawTag(block, name);
  return raw === null ? null : collapse(decodeEntities(stripTags(raw)));
}

function linkOf(block) {
  const rss = rawTag(block, 'link');
  if (rss && rss.trim() && !rss.includes('<')) return collapse(decodeEntities(rss));
  const atom = /<link\b[^>]*\brel\s*=\s*["']?alternate["']?[^>]*\bhref\s*=\s*("[^"]*"|'[^']*')/i.exec(block)
    ?? /<link\b[^>]*\bhref\s*=\s*("[^"]*"|'[^']*')/i.exec(block);
  return atom ? decodeEntities(atom[1].slice(1, -1)) : null;
}

/** Words that make a post about a future happening rather than a review of one. */
const EVENT_WORDS = /\b(jam|comp|competition|contest|championship|champs|session|demo|premiere|screening|meet|tour|opening|go skateboarding day|gsd|lesson|coaching|workshop|takeover|all[- ]nighter)\b/i;

/** Past-tense giveaways: a recap is not an event. */
const RECAP_WORDS = /\b(recap|report|gallery|photos from|highlights|was amazing|thanks to everyone|results|winners|went down|last (weekend|night|month|year))\b/i;

/**
 * A date named in an item's own text, or null.
 *
 * The year is only defaulted from the item's publication date, so "Sat 19 Aug"
 * in a post published in September 2026 reads as 19 August 2026 — and, being
 * in the past, is then dropped by the window filter rather than rolled
 * forward into a year the post never mentioned.
 */
export function dateFromItem(item, defaultYear) {
  const haystack = [item.title, item.description].filter(Boolean).join(' — ');
  return parseHumanDate(haystack, defaultYear);
}

export function eventsFromFeed(xml, { url, sourceId, now = Date.now(), homepage } = {}) {
  const today = todayIn(now, UK_TZ);
  const defaultYear = Number(today.slice(0, 4));
  const rows = [];
  const items = parseFeed(xml);

  for (const item of items) {
    if (!item.title) continue;
    const haystack = `${item.title} ${item.description ?? ''}`;
    if (!EVENT_WORDS.test(haystack)) continue;
    if (RECAP_WORDS.test(haystack)) continue;

    const publishedYear = yearOf(item.published) ?? defaultYear;
    const date = dateFromItem(item, publishedYear);
    if (!date) continue;
    if (date < today) continue;

    const times = parseTimeRange(item.description ?? '') ?? parseTimeRange(item.title);
    rows.push({
      source: sourceId,
      title: item.title,
      startDate: date,
      startTime: times?.start ?? null,
      endTime: times?.end ?? null,
      description: item.description,
      url: absoluteUrl(item.link, url) ?? homepage ?? url,
      sourceUrl: url,
      confidence: 'inferred'
    });
  }

  return { ...validateAll(rows, { sourceId }), itemCount: items.length };
}

function yearOf(published) {
  if (!published) return null;
  const t = Date.parse(published);
  return Number.isFinite(t) ? new Date(t).getUTCFullYear() : null;
}

export async function crawl(source, ctx) {
  const url = source.config.url;
  const page = await ctx.fetch(url, { accept: 'application/rss+xml, application/atom+xml, application/xml;q=0.9, */*;q=0.8' });
  if (!page.body) return { events: [], rejected: [], notes: [page.note ?? 'not modified'] };
  const { events, rejected, itemCount } = eventsFromFeed(page.body, {
    url,
    sourceId: source.id,
    now: ctx.now,
    homepage: source.homepage
  });
  // A feed that parsed to nothing and a feed that was never fetched look the
  // same from the outside, so say which this was.
  const notes = events.length === 0 ? [`${itemCount} item(s) in the feed, none naming a future event`] : [];
  return { events, rejected, notes };
}
