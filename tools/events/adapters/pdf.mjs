// A PDF timetable, read with `pdftotext -layout` — decisions v0.2 §18f's
// third door stretched to a shape none of the other adapters can read: The
// XC's skatepark timetable exists only as a PDF.
//
// A PDF laid out as prose or a table can be read the way html.mjs reads a
// listing: extract the text, run a config's patterns over it. The XC's
// timetable is not that — it is a *graphic*, a wheel with one spoke per day
// — so `pdftotext -layout` reconstructs column positions, not reading order,
// and a day's two sessions can interleave with its neighbour's on the page.
// Trying to un-jumble that with a cleverer regex is exactly the invention
// §18c warns against: a per-source `rows` config states each session
// directly — day, time, title, and (for a rotation) which week of it — the
// way a human reading the timetable once would write it down, and the
// extracted text is used only to check each row is still really on the page,
// the same spirit as html.mjs's "the item selector matched nothing" note.
//
// §18f's `period`/`phase`, in the decision's own names: a row's `period`
// (days) is the whole cycle it recurs on — a plain weekly row is `period: 7`,
// the default — and `phase` (0-based weeks) is how many weeks into that
// cycle its *first* occurrence falls: `row.day` on or after
// `config.effectiveFrom`, then `phase` weeks further on. The phase is baked
// into the row's own `startDate` once, here, rather than travelling
// downstream as a number nothing else needs; occurrenceDates
// (lib/canonical.mjs) does the rest with `period` alone.
//
// Split the way every other adapter is: `eventsFromPdfText` is pure — takes
// the text `pdftotext` produced and a config, same shape `eventsFromHtml`
// takes a page — and `crawl` is the thin, impure wrapper that fetches the
// PDF and shells out for its text.

import { execFile } from 'node:child_process';
import { addDays, onOrAfterWeekday, WEEKDAYS } from '../lib/dates.mjs';
import { validateAll } from '../lib/raw-event.mjs';

export const PDFTOTEXT_BIN = 'pdftotext';

/**
 * `pdftotext -layout - -`, PDF bytes in over stdin, text out over stdout —
 * §18f: "shell out via child_process.execFile", no temp file, no shell.
 *
 * Rejects with `err.code === 'ENOENT'` when the binary itself is missing, so
 * a caller can tell "not installed" from "this PDF would not parse" and give
 * the owner a line they can actually act on.
 */
export function pdfToText(buffer, { bin = PDFTOTEXT_BIN } = {}) {
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = execFile(bin, ['-layout', '-', '-'], { encoding: 'utf8', maxBuffer: 20 * 1024 * 1024 }, (err, stdout) => {
        if (err) reject(err);
        else resolve(stdout);
      });
    } catch (err) {
      reject(err);
      return;
    }
    child.on('error', reject);
    // pdftotext exiting early on a malformed PDF closes its stdin from its
    // end; without this the write below would crash the run with an
    // unhandled EPIPE rather than surfacing through the callback above.
    child.stdin.on('error', () => {});
    child.stdin.end(buffer);
  });
}

/** One config row's first occurrence and, for a rotation, its `period`. */
export function rowToRaw(row, { sourceId, url, sourceUrl, location, effectiveFrom, confidence }) {
  const weekday = WEEKDAYS[String(row.day ?? '').toLowerCase()];
  if (!weekday || !row.title || !row.start) return null;

  const firstOfWeekday = onOrAfterWeekday(effectiveFrom, weekday);
  // §18f, in the shape the decision itself names them: `period` (days, the
  // whole cycle a row recurs on — a plain weekly row is `period: 7`, the
  // default) and `phase` (0-based, how many weeks into the cycle this row's
  // *first* occurrence falls — The XC's Girls Night is week 1 of 4, i.e.
  // `phase: 0`; General Session is weeks 2 and 4, two rows, `phase: 1` and
  // `phase: 3`).
  const period = Number.isInteger(row.period) && row.period > 0 ? row.period : 7;
  const phase = Number.isInteger(row.phase) && row.phase >= 0 ? row.phase : 0;
  const startDate = addDays(firstOfWeekday, phase * 7);

  return {
    source: sourceId,
    title: row.title,
    startDate,
    startTime: row.start,
    endTime: row.end ?? null,
    location: location ?? null,
    url,
    sourceUrl: sourceUrl ?? url,
    period,
    // The rotation's two "General Session" rows (weeks 2 and 4) share this
    // key on purpose: same day, same time, same title, so they are one
    // series the app groups together, not two.
    seriesKey: `${sourceId}:${row.day}-${row.start}-${row.title}`,
    confidence: confidence ?? 'html'
  };
}

/** Whitespace-collapsed, case-folded, so a match string need not care about the layout's line breaks. */
function flatten(text) {
  return String(text ?? '').replace(/\s+/g, ' ').toLowerCase();
}

/**
 * `pdftotext -layout` output, plus a source's `rows` config, to raw events.
 *
 * Each row is checked against the text before it is emitted: `row.match`
 * (or, absent that, `row.title`) must appear in the flattened text, or the
 * row is skipped with a note rather than published on faith that the PDF
 * still says what it said when the row was written.
 */
export function eventsFromPdfText(text, { sourceId, url, sourceUrl, config }) {
  const { rows = [], effectiveFrom, location, confidence } = config;
  const flat = flatten(text);
  const rawRows = [];
  const notes = [];

  for (const row of rows) {
    const needle = row.match ?? row.title;
    if (needle && !flat.includes(flatten(needle))) {
      notes.push(`"${needle}" not found in the PDF text — has the timetable changed?`);
      continue;
    }
    const raw = rowToRaw(row, { sourceId, url, sourceUrl, location, effectiveFrom, confidence });
    if (raw) rawRows.push(raw);
    else notes.push(`row for ${row.day ?? '?'} ${row.title ?? '?'} is missing a day, title or start time`);
  }

  return { ...validateAll(rawRows, { sourceId }), notes };
}

export async function crawl(source, ctx) {
  const { url } = source.config;
  const page = await ctx.fetch(url, { binary: true, accept: 'application/pdf' });
  if (!page.body) return { events: [], rejected: [], notes: [page.note ?? 'not modified'] };

  let text;
  try {
    text = await pdfToText(page.body, { bin: ctx.env?.SKATIVE_PDFTOTEXT ?? PDFTOTEXT_BIN });
  } catch (err) {
    if (err.code === 'ENOENT') {
      return { events: [], rejected: [], notes: [`pdftotext not found — install poppler-utils to read ${source.id}'s timetable`], unread: 1 };
    }
    return { events: [], rejected: [], notes: [`pdftotext failed: ${err.message}`], unread: 1 };
  }

  return eventsFromPdfText(text, { sourceId: source.id, url, config: source.config });
}
