#!/usr/bin/env node
// Fetch every enabled source into `state/raw/<id>.json` — decisions v0.2
// §18c's `crawl.mjs`.
//
//   node crawl.mjs [--source <id>] [--include-disabled] [--out <dir>]
//
// One source failing never costs the run the rest: each is wrapped, its error
// printed and recorded in its own raw file, and the run continues. The
// alternative — a throw on the first venue whose certificate expired — would
// mean a cron job that quietly stops publishing the whole calendar.

import { existsSync, mkdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { dirname } from 'node:path';

import { Fetcher, USER_AGENT } from './fetch.mjs';
import { SOURCES, selectSources, validateSources } from './sources/index.mjs';
import { todayIn, UK_TZ } from './lib/dates.mjs';
import { writeJsonAtomic } from './lib/io.mjs';

import * as jsonld from './adapters/jsonld.mjs';
import * as ical from './adapters/ical.mjs';
import * as tribe from './adapters/tribe.mjs';
import * as rss from './adapters/rss.mjs';
import * as html from './adapters/html.mjs';
import * as llm from './adapters/llm.mjs';
import * as pdf from './adapters/pdf.mjs';
import * as sitemap from './adapters/sitemap.mjs';
import * as browser from './adapters/browser.mjs';

export const ADAPTERS = { jsonld, ical, tribe, rss, html, llm, pdf, sitemap, browser };

const HERE = dirname(fileURLToPath(import.meta.url));
export const STATE_DIR = join(HERE, 'state');
export const INBOX_FILE = join(HERE, 'inbox.json');

export function parseArgs(argv) {
  const args = { includeDisabled: false, outDir: join(STATE_DIR, 'raw') };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--source') args.source = argv[++i];
    else if (a === '--include-disabled') args.includeDisabled = true;
    else if (a === '--out') args.outDir = argv[++i];
    else throw new Error(`unknown argument: ${a}`);
  }
  return args;
}

/**
 * Run one source. Never throws: the error becomes part of the result, so the
 * raw file records that this source was visited and what went wrong.
 *
 * §18g: `source.consent`, when present, is a record of who said yes and
 * when — it is printed on every run (below) but it no longer changes how a
 * fetch is evaluated, so it is not threaded into `fetch.mjs` any more.
 */
export async function crawlSource(source, ctx) {
  const adapter = ADAPTERS[source.adapter];
  const started = Date.now();
  if (!adapter) {
    return { id: source.id, adapter: source.adapter, events: [], rejected: [], notes: [], error: `no such adapter: ${source.adapter}` };
  }
  // Every page this source asked for and got no body back for — an HTTP
  // error, robots, a spent budget, a 304 with nothing cached. Adapters treat
  // those as "nothing on this page" and return an empty list with a note,
  // which downstream used to read as "the venue now lists nothing" and
  // withdraw its whole calendar. Counted here so the rule is one rule.
  const unread = [];
  try {
    const result = await adapter.crawl(source, {
      ...ctx,
      fetch: async (url, options) => {
        const page = await ctx.fetcher.fetch(url, { ...options, sourceId: source.id });
        if (page?.body === null || page?.body === undefined) unread.push(`${url}: ${page?.note ?? 'no body'}`);
        return page;
      }
    });
    const events = result.events ?? [];
    // Reads an adapter makes without `ctx.fetch` (a browser, the model, a
    // PDF converter) are counted by the adapter itself as `result.unread`.
    const unreadCount = unread.length + (result.unread ?? 0);
    const error =
      result.error ??
      (events.length === 0 && unreadCount > 0
        ? `read nothing: ${unreadCount} page(s) could not be read${unread.length ? ` (${unread.slice(0, 3).join('; ')})` : ''}`
        : null);
    return {
      id: source.id,
      name: source.name,
      adapter: source.adapter,
      homepage: source.homepage,
      events,
      rejected: result.rejected ?? [],
      notes: result.notes ?? [],
      // §18g: Asylum's own rework (`adapters/browser.mjs`'s
      // `crawlAsylumTimetable`) reads general-entry "opening hours" rows
      // alongside its events — §12's `sessions` shape, not §18's calendar —
      // for `main` below to write out on its own. Every other adapter simply
      // has none.
      openingHours: result.openingHours ?? [],
      error,
      elapsedMs: Date.now() - started
    };
  } catch (err) {
    return {
      id: source.id,
      name: source.name,
      adapter: source.adapter,
      homepage: source.homepage,
      events: [],
      rejected: [],
      notes: [],
      openingHours: [],
      error: err.message,
      elapsedMs: Date.now() - started
    };
  }
}

function readJson(path, fallback) {
  if (!existsSync(path)) return fallback;
  try {
    return JSON.parse(readFileSync(path, 'utf8'));
  } catch {
    return fallback;
  }
}

/**
 * What actually lands in `state/raw/<id>.json` for one source's result —
 * decisions v0.2 review round 6, P1.
 *
 * A crawl that errored must never be read downstream as "this venue now
 * lists nothing": `normalise.mjs`'s `loadRaw` sums whatever is in `events`
 * with no gate on `error`, and an empty list there is exactly what tells
 * `diffAgainstPublished` that every one of this source's previously-published
 * entries is no longer wanted — withdrawing all of them with a kind 5 the
 * next `--publish`, even though nothing at the venue changed.
 *
 * So when this run's result carries an `error`, the previous run's `events`
 * (and `rejected`/`notes`/`openingHours` alongside them) are kept rather than
 * clobbered, as long as that previous run did not itself error — an error
 * chain never resurrects events from before the streak started, since there
 * is no reason to believe they are still real. `normalise.mjs` still reports
 * the new error and threads it into the diff (`erroredSources`) regardless,
 * so a stretch of bad crawls is never silently invisible either way — this
 * is belt, that is braces.
 *
 * Keeping the file (rather than, say, writing the error to a sibling file and
 * leaving `state/raw/<id>.json` untouched) was picked because it is the
 * smaller change to the existing shape: `loadRaw` already reads one file per
 * source and already reads `.error` off it, so this needed no second file and
 * no second read path.
 */
export function rawResultToWrite(result, previous) {
  if (!result.error) return result;
  if (previous && !previous.error && (previous.events?.length ?? 0) > 0) {
    return {
      ...result,
      events: previous.events,
      rejected: previous.rejected ?? [],
      notes: previous.notes ?? [],
      openingHours: previous.openingHours ?? [],
      // Not printed as a tag anywhere on the wire — purely so `crawl.mjs`'s
      // own run log and a human reading the raw file can tell these events
      // are held over from an earlier, successful run rather than fresh.
      staleSince: previous.crawledAt ?? null
    };
  }
  return result;
}

/**
 * §18f's second door read as a third: `inbox.json`'s one-off URLs, sent in by
 * an organiser rather than found by the registry. Reads the committed list —
 * an object so a human can leave a `_comment` beside it, the way
 * `denylist.json` does — and tolerates it being absent or empty.
 */
export function loadInbox(path = INBOX_FILE) {
  if (!existsSync(path)) return [];
  try {
    const parsed = JSON.parse(readFileSync(path, 'utf8'));
    return Array.isArray(parsed?.urls) ? parsed.urls : [];
  } catch {
    return [];
  }
}

/**
 * Fetch every inbox URL, robots and the rate limit exactly as any other
 * fetch. Each entry gets its own page-budget bucket (`inbox:<n>`) rather than
 * sharing source `inbox`'s three-page cap, because these are unrelated pages
 * an organiser sent in, not pagination of one listing.
 */
export async function crawlInbox(entries, ctx) {
  const results = [];
  for (let i = 0; i < entries.length; i++) {
    const entry = entries[i];
    try {
      const page = await ctx.fetcher.fetch(entry.url, { sourceId: `inbox:${i}` });
      results.push({ ...entry, status: page.status, body: page.body, note: page.note ?? null });
    } catch (err) {
      results.push({ ...entry, status: 0, body: null, note: err.message });
    }
  }
  return results;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));

  const problems = validateSources(SOURCES);
  if (problems.length) {
    for (const problem of problems) console.error(`registry: ${problem}`);
    process.exit(2);
  }

  const sources = selectSources(SOURCES, { id: args.source, includeDisabled: args.includeDisabled || Boolean(args.source) });
  if (sources.length === 0) {
    console.error(args.source ? `no source with id ${args.source}` : 'no enabled sources');
    process.exit(2);
  }

  mkdirSync(args.outDir, { recursive: true });
  const now = Date.now();
  const fetcher = new Fetcher({
    cacheDir: join(STATE_DIR, 'http'),
    log: (line) => console.error(`  ${line}`)
  });
  const ctx = { fetcher, now, today: todayIn(now, UK_TZ), log: (line) => console.error(`  ${line}`), env: process.env };

  console.log(`crawling ${sources.length} source(s) as ${USER_AGENT}`);
  let total = 0;
  for (const source of sources) {
    const result = await crawlSource(source, ctx);
    const outPath = join(args.outDir, `${source.id}.json`);
    // See `rawResultToWrite`: an errored run keeps the previous run's events
    // rather than overwriting them with an empty list, so a crawl blip never
    // reads downstream as "this venue now lists nothing".
    const toWrite = rawResultToWrite(result, readJson(outPath, null));
    total += toWrite.events.length;
    writeJsonAtomic(outPath, { crawledAt: new Date(now).toISOString(), ...toWrite });
    const bits = [`${String(toWrite.events.length).padStart(3)} event(s)`, `via ${toWrite.adapter}`];
    if (toWrite.rejected.length) bits.push(`${toWrite.rejected.length} dropped`);
    console.log(`${source.id.padEnd(24)} ${bits.join('  ')}`);
    // §18f: a consenting source says so on every run, next to what it found —
    // the record that this is not the plain-page door is worth seeing daily,
    // not just when the source was first registered.
    if (source.consent) console.log(`${''.padEnd(24)}   consent: ${source.consent.how} ${source.consent.on}`);
    for (const note of toWrite.notes) console.log(`${''.padEnd(24)}   note: ${note}`);
    if (toWrite.staleSince) {
      console.log(
        `${''.padEnd(24)}   kept ${toWrite.events.length} event(s) from the ${toWrite.staleSince} run — this run errored`
      );
    }
    if (toWrite.error) console.error(`${''.padEnd(24)}   ERROR: ${toWrite.error}`);

    // §12's `sessions`, not §18's calendar: Asylum's general-entry activity
    // (`adapters/browser.mjs`'s `crawlAsylumTimetable`) reads as opening
    // hours rather than events — no adapter writes to disk itself (this
    // file and `normalise.mjs`/`publish.mjs` are the only ones that touch
    // it), so this is where a source's own opening-hours rows, if it
    // produced any, are written out.
    if (toWrite.openingHours.length) {
      const openingHoursDir = join(STATE_DIR, 'opening-hours');
      writeJsonAtomic(join(openingHoursDir, `${source.id}.json`), toWrite.openingHours);
      console.log(`${''.padEnd(24)}   ${toWrite.openingHours.length} opening-hours row(s) written to state/opening-hours/${source.id}.json`);
    }
  }
  console.log(`${total} event(s) written to ${args.outDir}`);

  // §18f's "someone sent a link" door: fetched here and stored raw, exactly
  // like a registered source, but read by normalise.mjs rather than by an
  // adapter — there is no listing shape to extract, only individual pages.
  if (!args.source) {
    const inbox = loadInbox();
    if (inbox.length) {
      const entries = await crawlInbox(inbox, ctx);
      writeJsonAtomic(join(args.outDir, 'inbox.json'), { crawledAt: new Date(now).toISOString(), id: 'inbox', entries });
      const fetched = entries.filter((e) => e.body).length;
      console.log(`inbox${''.padEnd(19)} ${String(fetched).padStart(3)} page(s) fetched of ${inbox.length} link(s) sent in`);
      for (const entry of entries) {
        if (!entry.body) console.log(`${''.padEnd(24)}   note: ${entry.url}: ${entry.note ?? 'no body'}`);
      }
    }
  }
}

if (process.argv[1] && import.meta.url === `file://${process.argv[1]}`) {
  main().catch((err) => {
    console.error(err.stack ?? err.message);
    process.exit(1);
  });
}
