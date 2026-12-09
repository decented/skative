// Just enough HTML to read a venue's events page without a parser
// dependency: find the JSON-LD blocks, and cut a page into the repeated
// blocks a listing is made of. Pure, so the fixtures under `fixtures/` test
// it exactly.

import { absoluteUrl, collapse, decodeEntities, stripTags } from './text.mjs';

const VOID_ELEMENTS = new Set([
  'area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input',
  'link', 'meta', 'param', 'source', 'track', 'wbr'
]);

/**
 * Every `application/ld+json` payload in a page, parsed and flattened:
 * `@graph` members, arrays and `itemListElement`/`mainEntity` nestings all
 * come back as separate objects, so a caller can simply filter on `@type`.
 *
 * A block that will not parse is skipped rather than fatal — Shopify themes
 * routinely emit one malformed block beside four good ones.
 */
export function extractJsonLd(html) {
  const out = [];
  const re = /<script\b[^>]*type\s*=\s*["']application\/ld\+json["'][^>]*>([\s\S]*?)<\/script\s*>/gi;
  let m;
  while ((m = re.exec(String(html ?? ''))) !== null) {
    let parsed;
    try {
      parsed = JSON.parse(m[1].trim().replace(/^﻿/, ''));
    } catch {
      continue;
    }
    flatten(parsed, out);
  }
  return out;
}

function flatten(node, out, depth = 0) {
  if (depth > 8 || node === null || typeof node !== 'object') return;
  if (Array.isArray(node)) {
    for (const child of node) flatten(child, out, depth + 1);
    return;
  }
  out.push(node);
  for (const key of ['@graph', 'itemListElement', 'item', 'mainEntity', 'subEvent', 'event', 'events']) {
    if (node[key] !== undefined) flatten(node[key], out, depth + 1);
  }
}

/**
 * The outer HTML of every element carrying `className`, in document order.
 *
 * Walks tags counting depth rather than matching a closing tag by regex, so a
 * card containing nested `<div>`s comes back whole. Void elements never open a
 * level. Returns at most `limit` blocks.
 */
export function blocksByClass(html, className, limit = 200) {
  const source = String(html ?? '');
  const out = [];
  const opener = new RegExp(
    `<([a-zA-Z][a-zA-Z0-9-]*)\\b[^>]*\\bclass\\s*=\\s*("[^"]*"|'[^']*')`,
    'g'
  );
  let m;
  while ((m = opener.exec(source)) !== null && out.length < limit) {
    const classes = m[2].slice(1, -1).split(/\s+/);
    if (!classes.includes(className)) continue;
    const tag = m[1].toLowerCase();
    if (VOID_ELEMENTS.has(tag)) {
      const end = source.indexOf('>', m.index);
      out.push(source.slice(m.index, end + 1));
      continue;
    }
    const block = sliceElement(source, m.index, tag);
    if (block) {
      out.push(block);
      opener.lastIndex = m.index + block.length;
    }
  }
  return out;
}

function sliceElement(source, start, tag) {
  const re = new RegExp(`<(/?)${tag}\\b([^>]*)>`, 'gi');
  re.lastIndex = start;
  let depth = 0;
  let m;
  while ((m = re.exec(source)) !== null) {
    if (m[1] === '/') {
      depth--;
      if (depth === 0) return source.slice(start, m.index + m[0].length);
    } else if (!/\/\s*$/.test(m[2])) {
      depth++;
    }
    if (depth < 0) return null;
  }
  return null;
}

/** The first capture of `pattern` in `html`, decoded and collapsed. */
export function firstGroup(html, pattern) {
  const m = new RegExp(pattern.source, pattern.flags.replace('g', '')).exec(String(html ?? ''));
  return m && m[1] !== undefined ? collapse(decodeEntities(m[1])) : null;
}

/** The `href` of the first anchor in a block, made absolute against `base`. */
export function firstLink(html, base) {
  const m = /<a\b[^>]*\bhref\s*=\s*("[^"]*"|'[^']*')/i.exec(String(html ?? ''));
  return m ? absoluteUrl(m[1].slice(1, -1), base) : null;
}

/** The `src` of the first image in a block, made absolute against `base`. */
export function firstImage(html, base) {
  const source = String(html ?? '');
  const m =
    /<img\b[^>]*\bsrc\s*=\s*("[^"]*"|'[^']*')/i.exec(source) ??
    /<img\b[^>]*\bdata-src\s*=\s*("[^"]*"|'[^']*')/i.exec(source);
  return m ? absoluteUrl(m[1].slice(1, -1), base) : null;
}

/** The readable text of one block. */
export function textOf(html) {
  return collapse(stripTags(html));
}

/** The text of the first element with `className` inside a block. */
export function textByClass(html, className) {
  const [block] = blocksByClass(html, className, 1);
  return block ? textOf(block) : null;
}

/** The `<title>` of a page, for logging and for LLM context. */
export function pageTitle(html) {
  return firstGroup(html, /<title[^>]*>([\s\S]*?)<\/title>/i);
}
