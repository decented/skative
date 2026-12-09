// The one door out of this tool, and the place decisions v0.2 §18c's
// etiquette lives:
//
//   "honours robots.txt; one request per second per host; a User-Agent naming
//    the tool, the repo and a contact; conditional requests where the server
//    supports them"
//
// plus the run cap the brief adds: no more than three pages per source per
// run, unless the adapter paginates by design and says so.
//
// §18g, "forgiveness over permission", replaces the old named-AI-agent
// refusal. A robots.txt that names ClaudeBot, anthropic-ai or a sibling used
// to be read as a refusal of this whole class of agent, even though our own
// token was never in the file; the owner's decision is that a rule aimed at
// training crawlers is not a rule about an events index with a link back, and
// is no longer treated as ours. What is still honoured is a robots.txt rule
// that actually names **us** — `User-agent: SkativeCalendar` — and the `*`
// group everyone gets. Both of those are exactly what `isAllowed` already
// evaluates by finding the most specific group whose token is a substring of
// our own User-Agent (which is always true of a literal `SkativeCalendar`
// group) and falling back to `*`, so the fix here is mostly deletion: the
// extra kindred-agent check that used to sit in front of it is gone.
//
// `consent` (§18f) is kept on a source purely as a record of who said yes and
// when — §18g: "`consent` on a source stays as a record; it no longer gates
// anything" — so it plays no part in any function below any more.
//
// The robots parsing and the rate limiter's book-keeping are pure functions,
// exported for `node --test`; only `Fetcher` touches the network or the disk.

import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

import { writeJsonAtomic } from './lib/io.mjs';

/**
 * What every venue's server log will show.
 *
 * Deliberately **not** the repository URL: the repo is private, so the link
 * would be a 404 to everyone who followed it and a leak of the project's
 * existence to everyone who did not. What a sysadmin actually needs from a
 * User-Agent is what the thing is and whether it is behaving, so the string
 * says both.
 *
 * `SKATIVE_CALENDAR_CONTACT` appends a contact — an email or a page — for an
 * operator who wants to be reachable. Nominatim's usage policy asks for one,
 * so setting it is worth doing before a run that geocodes much.
 */
export function buildUserAgent(contact = process.env.SKATIVE_CALENDAR_CONTACT) {
  const base = 'SkativeCalendar/0.1 (UK skate, scooter and BMX events calendar; polite: robots honoured, 1 request/s';
  const trimmed = typeof contact === 'string' ? contact.trim().replace(/[()\r\n]/g, ' ').trim() : '';
  return `${base}${trimmed ? `; contact ${trimmed}` : ''})`;
}

export const USER_AGENT = buildUserAgent();

/** The token in a robots.txt `User-agent:` line that means us. */
export const UA_TOKEN = 'skativecalendar';

export const REQUEST_TIMEOUT_MS = 20_000;
export const HOST_INTERVAL_MS = 1_000;
export const MAX_PAGES_PER_SOURCE = 3;

/**
 * Parse robots.txt into `{ groups }`, one group per user-agent token, each
 * `{ allow: [], disallow: [], crawlDelayMs }`.
 *
 * Follows the usual reading of the standard: consecutive `User-agent` lines
 * share the rules that follow them; a blank `Disallow:` allows everything;
 * paths are prefixes.
 */
export function parseRobots(text) {
  const groups = new Map();
  let current = [];
  let expectingAgents = false;

  for (const rawLine of String(text ?? '').split(/\r?\n/)) {
    const line = rawLine.replace(/#.*$/, '').trim();
    if (!line) continue;
    const colon = line.indexOf(':');
    if (colon === -1) continue;
    const field = line.slice(0, colon).trim().toLowerCase();
    const value = line.slice(colon + 1).trim();

    if (field === 'user-agent') {
      const agent = value.toLowerCase();
      if (!expectingAgents) current = [];
      current.push(agent);
      if (!groups.has(agent)) groups.set(agent, { allow: [], disallow: [], crawlDelayMs: null });
      expectingAgents = true;
      continue;
    }
    expectingAgents = false;
    if (current.length === 0) continue;
    for (const agent of current) {
      const group = groups.get(agent);
      if (field === 'disallow' && value !== '') group.disallow.push(value);
      else if (field === 'allow' && value !== '') group.allow.push(value);
      else if (field === 'crawl-delay') {
        const seconds = Number(value);
        if (Number.isFinite(seconds) && seconds > 0) group.crawlDelayMs = seconds * 1000;
      }
    }
  }
  return { groups };
}

/**
 * The group that applies to us: the most specific `User-agent` line whose
 * token our own User-Agent contains, falling back to `*`.
 *
 * §18g: only two things are honoured any more — a group that actually names
 * `SkativeCalendar` (which is always a substring match against our own
 * User-Agent, since that is literally what it says) and the `*` group
 * everyone gets. There is no more list of kindred agents to check a robots.txt
 * against: a rule naming ClaudeBot, anthropic-ai or a sibling is a rule about
 * AI-training crawlers, not about this tool, and is no longer treated as ours.
 */
export function robotsGroupFor(robots, userAgent = USER_AGENT) {
  const ua = userAgent.toLowerCase();
  let best = null;
  for (const [agent, group] of robots.groups) {
    if (agent === '*') continue;
    if (!ua.includes(agent)) continue;
    if (!best || agent.length > best.agent.length) best = { agent, group };
  }
  if (best) return best.group;
  return robots.groups.get('*') ?? { allow: [], disallow: [], crawlDelayMs: null };
}

/** Longest-prefix wins, `Allow` beating `Disallow` at equal length. */
export function isAllowed(robots, path, userAgent = USER_AGENT) {
  const group = robotsGroupFor(robots, userAgent);
  let verdict = true;
  let best = -1;
  for (const rule of group.disallow) {
    if (matchesRule(path, rule) && rule.length > best) {
      best = rule.length;
      verdict = false;
    }
  }
  for (const rule of group.allow) {
    if (matchesRule(path, rule) && rule.length >= best) {
      best = rule.length;
      verdict = true;
    }
  }
  return verdict;
}

/** Prefix match, with the `*` and `$` wildcards every major crawler honours. */
function matchesRule(path, rule) {
  if (!rule.includes('*') && !rule.endsWith('$')) return path.startsWith(rule);
  const anchored = rule.endsWith('$');
  const body = anchored ? rule.slice(0, -1) : rule;
  const pattern = body
    .split('*')
    .map((part) => part.replace(/[.+?^${}()|[\]\\]/g, '\\$&'))
    .join('.*');
  return new RegExp(`^${pattern}${anchored ? '$' : ''}`).test(path);
}

/** The cache filename for a URL: a hash, so no URL can escape the directory. */
export function cacheKey(url) {
  return createHash('sha256').update(url).digest('hex').slice(0, 32);
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * A polite HTTP client.
 *
 * One instance per run. It remembers, per host, when it last spoke and what
 * robots.txt said; and per source, how many pages it has already taken.
 */
export class Fetcher {
  constructor({
    cacheDir,
    userAgent = USER_AGENT,
    timeoutMs = REQUEST_TIMEOUT_MS,
    intervalMs = HOST_INTERVAL_MS,
    maxPagesPerSource = MAX_PAGES_PER_SOURCE,
    log = () => {},
    fetchImpl = fetch
  } = {}) {
    this.cacheDir = cacheDir;
    this.userAgent = userAgent;
    this.timeoutMs = timeoutMs;
    this.intervalMs = intervalMs;
    this.maxPagesPerSource = maxPagesPerSource;
    this.log = log;
    this.fetchImpl = fetchImpl;
    this.lastRequestAt = new Map();
    this.robotsByHost = new Map();
    this.pagesBySource = new Map();
    if (cacheDir) mkdirSync(cacheDir, { recursive: true });
  }

  /** Wait out the remainder of this host's second. */
  async #pace(host, minimumMs) {
    const wait = (this.lastRequestAt.get(host) ?? 0) + Math.max(this.intervalMs, minimumMs ?? 0) - Date.now();
    if (wait > 0) await sleep(wait);
    this.lastRequestAt.set(host, Date.now());
  }

  async #robotsFor(url) {
    const { origin, host } = new URL(url);
    if (this.robotsByHost.has(host)) return this.robotsByHost.get(host);
    let robots = { groups: new Map() };
    try {
      await this.#pace(host);
      const response = await this.#raw(`${origin}/robots.txt`, { accept: 'text/plain' });
      // A 404 (or anything but a 2xx body) conventionally means no rules.
      if (response.status === 200 && typeof response.text === 'string') robots = parseRobots(response.text);
    } catch (err) {
      this.log(`robots.txt for ${host}: ${err.message} — treating as unrestricted`);
    }
    this.robotsByHost.set(host, robots);
    return robots;
  }

  async #raw(url, { accept } = {}) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    try {
      const response = await this.fetchImpl(url, {
        redirect: 'follow',
        signal: controller.signal,
        headers: {
          'user-agent': this.userAgent,
          accept: accept ?? 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
          'accept-language': 'en-GB,en;q=0.9'
        }
      });
      const text = response.status === 304 ? null : await response.text();
      return { status: response.status, headers: response.headers, text, url: response.url ?? url };
    } finally {
      clearTimeout(timer);
    }
  }

  #cachePath(url) {
    return this.cacheDir ? join(this.cacheDir, `${cacheKey(url)}.json`) : null;
  }

  #readCache(url) {
    const path = this.#cachePath(url);
    if (!path) return null;
    try {
      return JSON.parse(readFileSync(path, 'utf8'));
    } catch {
      return null;
    }
  }

  #writeCache(url, entry) {
    const path = this.#cachePath(url);
    if (!path) return;
    try {
      writeJsonAtomic(path, { url, ...entry });
    } catch (err) {
      this.log(`cache write failed for ${url}: ${err.message}`);
    }
  }

  /**
   * Fetch one page for a source.
   *
   * Returns `{ body, status, note }`. `body` is null when nothing new came
   * back — a 304, a refusal, or the run's page budget being spent — and every
   * one of those cases carries a `note` saying which, because a source that
   * silently yields nothing is indistinguishable from a source that is broken.
   *
   * §18g: robots.txt is evaluated once, plainly — a group naming us
   * (`SkativeCalendar`) if there is one, else `*`. There is no separate
   * named-AI-agent refusal any more, so `consent` has nothing left to skip
   * here; it is still accepted for callers that pass it (`crawl.mjs` no
   * longer bothers), but it does not change the answer.
   *
   * `binary` (the PDF adapter's use) reads the body as a `Buffer` instead of
   * decoding it as text, and caches it base64-encoded.
   */
  async fetch(url, { sourceId = 'unknown', accept, paginated = false, binary = false } = {}) {
    const parsed = new URL(url);
    const used = this.pagesBySource.get(sourceId) ?? 0;
    if (!paginated && used >= this.maxPagesPerSource) {
      return { body: null, status: 0, note: `page budget spent (${this.maxPagesPerSource} per run)` };
    }

    const robots = await this.#robotsFor(url);
    const path = parsed.pathname + parsed.search;
    if (!isAllowed(robots, path, this.userAgent)) {
      return { body: null, status: 0, note: 'robots.txt disallows this path' };
    }
    const crawlDelay = robotsGroupFor(robots, this.userAgent).crawlDelayMs;

    const cached = this.#readCache(url);
    await this.#pace(parsed.host, crawlDelay);
    this.pagesBySource.set(sourceId, used + 1);

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    let response;
    try {
      response = await this.fetchImpl(url, {
        redirect: 'follow',
        signal: controller.signal,
        headers: {
          'user-agent': this.userAgent,
          accept: accept ?? 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
          'accept-language': 'en-GB,en;q=0.9',
          ...(cached?.etag ? { 'if-none-match': cached.etag } : {}),
          ...(cached?.lastModified ? { 'if-modified-since': cached.lastModified } : {})
        }
      });
    } finally {
      clearTimeout(timer);
    }

    if (response.status === 304) {
      const body = binary ? (cached?.body ? Buffer.from(cached.body, 'base64') : null) : (cached?.body ?? null);
      return { body, status: 304, note: 'not modified since last run' };
    }
    if (!response.ok) {
      return { body: null, status: response.status, note: `HTTP ${response.status}` };
    }

    const body = binary ? Buffer.from(await response.arrayBuffer()) : await response.text();
    this.#writeCache(url, {
      etag: response.headers.get('etag'),
      lastModified: response.headers.get('last-modified'),
      fetchedAt: new Date().toISOString(),
      body: binary ? body.toString('base64') : body
    });
    return { body, status: response.status, note: null };
  }
}
