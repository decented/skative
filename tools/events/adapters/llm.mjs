// The last-resort extraction adapter — decisions v0.2 §18c: "an LLM
// extraction adapter that hands a page's text to Claude (Haiku, strict JSON
// schema, validated, temperature 0) and is used only where nothing structured
// exists. The extraction adapter is a fallback, not the default, and its
// output goes through the same validation as every other adapter."
//
// Three consequences, all enforced below:
//
//  - it runs only when ANTHROPIC_API_KEY is set. No key, no calls, no failure:
//    the source simply yields nothing that run;
//  - what comes back goes through `validateAll` from lib/raw-event.mjs — the
//    same function the JSON-LD adapter's output goes through. The model is a
//    parser of last resort, never a source of authority;
//  - every page logs what it cost, because §18c has this tool running on the
//    owner's laptop by cron and a silent bill is not a thing to hand someone.
//
// This calls the Messages API over plain HTTPS rather than through
// `@anthropic-ai/sdk`: §18c allows `nostr-tools` at runtime and nothing else,
// so the SDK cannot be a dependency here. The request shape is the documented
// one — `x-api-key` + `anthropic-version`, `output_config.format` with a JSON
// schema for structured output.

import { collapseLines, stripTags } from '../lib/text.mjs';
import { pageTitle } from '../lib/html.mjs';
import { validateAll } from '../lib/raw-event.mjs';

export const API_URL = 'https://api.anthropic.com/v1/messages';
export const API_VERSION = '2023-06-01';

/** §18c names Haiku; this is the current Haiku. */
export const MODEL = 'claude-haiku-4-5';

/** USD per million tokens for MODEL, for the cost line each page logs. */
export const PRICING = { inputPerMTok: 1.0, outputPerMTok: 5.0 };

/** Page text handed to the model, capped so one huge page cannot run away. */
export const MAX_PAGE_CHARS = 24_000;

const SYSTEM = [
  'You extract skateboarding, scooter and BMX events from a UK venue web page.',
  'Return only events that page states are happening on a specific calendar date.',
  'Copy facts; do not invent them. If the page does not give a time, leave the time null.',
  'If a date has no year, use the year given in the prompt only when the resulting date is in the future.',
  'Ignore opening hours, prices lists, past events, and anything that is not a dated event.',
  'Return an empty list rather than guessing.'
].join(' ');

/** The strict schema the model's output is constrained to. */
export const OUTPUT_SCHEMA = {
  type: 'object',
  properties: {
    events: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          title: { type: 'string' },
          start_date: { type: 'string', description: 'YYYY-MM-DD' },
          end_date: { type: ['string', 'null'], description: 'YYYY-MM-DD or null' },
          start_time: { type: ['string', 'null'], description: 'HH:MM 24-hour, or null' },
          end_time: { type: ['string', 'null'], description: 'HH:MM 24-hour, or null' },
          location: { type: ['string', 'null'] },
          price: { type: ['string', 'null'], description: 'as written, e.g. "£10" or "Free"' },
          description: { type: ['string', 'null'] }
        },
        required: ['title', 'start_date', 'end_date', 'start_time', 'end_time', 'location', 'price', 'description'],
        additionalProperties: false
      }
    }
  },
  required: ['events'],
  additionalProperties: false
};

/** The page text the model sees: tags gone, blank lines kept, length capped. */
export function pageText(html) {
  return collapseLines(stripTags(html)).slice(0, MAX_PAGE_CHARS);
}

/** The full request body. Pure, so a test can assert temperature 0 and the schema. */
export function buildRequest({ html, url, today, maxTokens = 4096 }) {
  const title = pageTitle(html);
  return {
    model: MODEL,
    max_tokens: maxTokens,
    temperature: 0,
    system: SYSTEM,
    output_config: { format: { type: 'json_schema', schema: OUTPUT_SCHEMA } },
    messages: [
      {
        role: 'user',
        content: [
          `Page: ${url}`,
          title ? `Title: ${title}` : null,
          `Today is ${today}. Only return events on or after that date.`,
          '',
          '--- page text ---',
          pageText(html)
        ]
          .filter((line) => line !== null)
          .join('\n')
      }
    ]
  };
}

/** USD cost of one call, from the response's own usage block. */
export function costOf(usage) {
  const input = Number(usage?.input_tokens ?? 0) + Number(usage?.cache_read_input_tokens ?? 0);
  const output = Number(usage?.output_tokens ?? 0);
  return (input / 1e6) * PRICING.inputPerMTok + (output / 1e6) * PRICING.outputPerMTok;
}

/** The JSON object the model returned, or null if the response is not usable. */
export function parseResponse(response) {
  const blocks = Array.isArray(response?.content) ? response.content : [];
  const text = blocks.find((b) => b?.type === 'text')?.text;
  if (typeof text !== 'string') return null;
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

/**
 * Model output to raw events, through the shared validator.
 *
 * `today` bounds the result: §18a's window never runs backwards, and a model
 * that resolves "Saturday the 12th" to last year must not put a stale event on
 * the wire.
 */
export function eventsFromLlm(payload, { url, sourceId, today }) {
  const list = Array.isArray(payload?.events) ? payload.events : [];
  const rows = list
    .filter((row) => typeof row?.start_date === 'string' && row.start_date >= today)
    .map((row) => ({
      source: sourceId,
      title: row.title,
      startDate: row.start_date,
      endDate: row.end_date ?? null,
      startTime: row.start_time ?? null,
      endTime: row.end_time ?? null,
      location: row.location ?? null,
      price: row.price ?? null,
      description: row.description ?? null,
      url,
      sourceUrl: url,
      confidence: 'inferred'
    }));
  return validateAll(rows, { sourceId });
}

async function extract(html, { url, today, apiKey, fetchImpl = fetch, log }) {
  const body = buildRequest({ html, url, today });
  const response = await fetchImpl(API_URL, {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      'x-api-key': apiKey,
      'anthropic-version': API_VERSION
    },
    body: JSON.stringify(body)
  });
  if (!response.ok) {
    const detail = await response.text().catch(() => '');
    throw new Error(`Claude API HTTP ${response.status}${detail ? `: ${detail.slice(0, 200)}` : ''}`);
  }
  const json = await response.json();
  const cost = costOf(json.usage);
  log?.(
    `llm ${url}: in=${json.usage?.input_tokens ?? '?'} out=${json.usage?.output_tokens ?? '?'} ` +
      `cost=$${cost.toFixed(4)} (${MODEL})`
  );
  return { payload: parseResponse(json), cost };
}

/**
 * One page's html to raw events through the model, in one call — the shared
 * core of `crawl` below and normalise.mjs's §18f inbox path, so "hand a
 * page's text to Claude, validate what comes back" exists exactly once.
 *
 * Never throws: an API error or an unparseable response comes back as
 * `{ events: [], note: <what went wrong> }`, the same shape a `ctx.fetch`
 * that found nothing already uses, so a caller can log it the same way.
 */
export async function extractEventsFromHtml(html, { url, sourceId, today, apiKey, fetchImpl = fetch, log } = {}) {
  try {
    const { payload, cost } = await extract(html, { url, today, apiKey, fetchImpl, log });
    if (!payload) return { events: [], rejected: [], cost, note: 'model returned nothing parseable' };
    const parsed = eventsFromLlm(payload, { url, sourceId, today });
    return { events: parsed.events, rejected: parsed.rejected, cost, note: null };
  } catch (err) {
    return { events: [], rejected: [], cost: 0, note: err.message };
  }
}

export async function crawl(source, ctx) {
  const apiKey = ctx.env?.ANTHROPIC_API_KEY ?? process.env.ANTHROPIC_API_KEY;
  if (!apiKey) {
    return {
      events: [],
      rejected: [],
      notes: ['ANTHROPIC_API_KEY not set — the extraction adapter is a fallback and stays off without a key'],
      // Nothing was read, which is not the same as the venue listing nothing.
      unread: 1
    };
  }

  const urls = source.config.urls ?? [source.config.url];
  const events = [];
  const rejected = [];
  const notes = [];
  let spent = 0;
  let unread = 0;

  for (const url of urls) {
    const page = await ctx.fetch(url);
    if (!page.body) {
      notes.push(`${url}: ${page.note ?? 'not modified'}`);
      continue;
    }
    const result = await extractEventsFromHtml(page.body, {
      url,
      sourceId: source.id,
      today: ctx.today,
      apiKey,
      fetchImpl: ctx.fetchImpl,
      log: ctx.log
    });
    spent += result.cost ?? 0;
    if (result.note) notes.push(`${url}: ${result.note}`);
    // An API error or an unparseable answer read nothing off the page.
    if (result.note && result.events.length === 0) unread += 1;
    events.push(...result.events);
    rejected.push(...result.rejected);
  }

  if (spent > 0) notes.push(`extraction cost $${spent.toFixed(4)}`);
  return { events, rejected, notes, unread };
}
