// A sitemap of individual event pages, each read as a single-event page —
// decisions v0.2 §18f's replacement for Skateboard GB: the Tribe REST route
// now 404s and its event pages carry no schema.org `Event`, so the working
// path is "sitemap + HTML" the survey note names.
//
// This reuses html.mjs's field extraction rather than reinventing it: each
// page is one `eventsFromHtml` call with `config.item = { whole: true }`, so
// a source's config is the same shape whether the page is a listing or a
// single event — only where the URLs come from differs.
//
// §18g's `config.fetchVia: 'browser'`: Skateboard GB's own Cloudflare has
// been seen to answer plain HTTP with a challenge, even though a real
// browser always passes it and the pages themselves need no client-side
// JavaScript once past that — `adapters/browser.mjs`'s `fetchPagesViaBrowser`
// does the actual navigating, and this file's own parsing is identical
// either way. `config.sitemapOrder: 'lastmod-desc'` reads events soonest
// (most recently touched) first rather than in the sitemap's own document
// order, so a capped run sees the newest listings rather than whichever
// happened to sort first in the feed.

import { decodeEntities } from '../lib/text.mjs';
import { eventsFromHtml } from './html.mjs';
import { fetchPagesViaBrowser } from './browser.mjs';

/**
 * Every `<url>` entry in a sitemap XML: its `<loc>`, decoded, and its
 * `<lastmod>` where the feed carries one. `order: 'lastmod-desc'` sorts by
 * that before the limit is applied; document order (the sitemap's own) is
 * the default, unchanged from before `lastmod` was read at all. A feed with
 * bare `<loc>`s outside any `<url>` wrapper (the fixture used to be written
 * this way) is read the same way, just without a `lastmod` to sort by.
 */
export function sitemapUrls(xml, { limit = 25, filter = null, order = null } = {}) {
  const source = String(xml ?? '');
  const wrapped = [...source.matchAll(/<url\b[^>]*>([\s\S]*?)<\/url\s*>/gi)];
  const entries = (wrapped.length ? wrapped.map((m) => m[1]) : [source]).flatMap((block) => {
    const locs = [...block.matchAll(/<loc>\s*([^<\s]+)\s*<\/loc>/gi)];
    if (locs.length === 0) return [];
    const lastmod = /<lastmod>\s*([^<\s]+)\s*<\/lastmod>/i.exec(block)?.[1] ?? null;
    return locs.map((m) => ({ url: decodeEntities(m[1]), lastmod }));
  });

  const matching = filter ? entries.filter((e) => filter.test(e.url)) : entries;
  const ordered =
    order === 'lastmod-desc' ? [...matching].sort((a, b) => (b.lastmod ?? '').localeCompare(a.lastmod ?? '')) : matching;
  return ordered.slice(0, Math.max(0, limit)).map((e) => e.url);
}

export async function crawl(source, ctx) {
  const { sitemapUrl, urlPattern, limit = 25, sitemapOrder = null, fetchVia = null } = source.config;
  const viaBrowser = fetchVia === 'browser';

  let sitemapBody;
  if (viaBrowser) {
    const [page] = await fetchPagesViaBrowser([sitemapUrl], ctx);
    if (!page.html) return { events: [], rejected: [], notes: [page.error ?? 'no body'], unread: 1 };
    sitemapBody = page.html;
  } else {
    const sitemapPage = await ctx.fetch(sitemapUrl, { accept: 'application/xml' });
    if (!sitemapPage.body) return { events: [], rejected: [], notes: [sitemapPage.note ?? 'not modified'] };
    sitemapBody = sitemapPage.body;
  }

  const filter = urlPattern ? new RegExp(urlPattern) : null;
  const urls = sitemapUrls(sitemapBody, { limit, filter, order: sitemapOrder });
  const notes = [`${urls.length} event page(s) taken from the sitemap`];
  if (urls.length === 0) notes.push('the sitemap matched no urls — has it changed shape?');

  const events = [];
  const rejected = [];
  const config = { ...source.config, item: { whole: true } };

  if (viaBrowser) {
    // One browser, every page — cheaper than launching Chromium once per
    // URL, and the same "one at a time, paced" cost `fetchPagesViaBrowser`
    // already gives a plain list.
    const pages = await fetchPagesViaBrowser(urls, ctx);
    let unread = 0;
    for (const page of pages) {
      if (!page.html) {
        notes.push(`${page.url}: ${page.error ?? 'no body'}`);
        unread += 1;
        continue;
      }
      const parsed = eventsFromHtml(page.html, { url: page.url, sourceId: source.id, config, year: Number(ctx.today.slice(0, 4)) });
      events.push(...parsed.events);
      rejected.push(...parsed.rejected);
    }
    return { events, rejected, notes, unread };
  }

  for (const url of urls) {
    // §18c's page budget is "unless the adapter paginates by design, and
    // says so" — a sitemap of many events is exactly that.
    const page = await ctx.fetch(url, { paginated: true });
    if (!page.body) {
      notes.push(`${url}: ${page.note ?? 'not modified'}`);
      continue;
    }
    const parsed = eventsFromHtml(page.body, { url, sourceId: source.id, config, year: Number(ctx.today.slice(0, 4)) });
    events.push(...parsed.events);
    rejected.push(...parsed.rejected);
  }

  return { events, rejected, notes };
}
