import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { blocksByClass, extractJsonLd, firstGroup, firstImage, firstLink, pageTitle, textByClass } from './html.mjs';

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), '..', 'fixtures');
const ALLEY = readFileSync(join(FIXTURES, 'alley-events.html'), 'utf8');
const UNIT23 = readFileSync(join(FIXTURES, 'unit23-events.html'), 'utf8');

test('extractJsonLd flattens @graph and arrays', () => {
  const html = `
    <script type="application/ld+json">{"@graph":[{"@type":"WebPage"},{"@type":"Event","name":"a"}]}</script>
    <script type="application/ld+json">[{"@type":"Event","name":"b"}]</script>
  `;
  // The container itself comes back too, typeless — a caller filters on
  // `@type`, so an untyped wrapper costs nothing and dropping it would mean
  // guessing which wrappers matter.
  const types = extractJsonLd(html)
    .map((n) => n['@type'])
    .filter(Boolean);
  assert.deepEqual(types.sort(), ['Event', 'Event', 'WebPage']);
});

test('extractJsonLd skips a block that will not parse and keeps the rest', () => {
  const html = `
    <script type="application/ld+json">{ this is not json }</script>
    <script type="application/ld+json">{"@type":"Event","name":"survivor"}</script>
  `;
  assert.deepEqual(extractJsonLd(html).map((n) => n.name), ['survivor']);
});

test('extractJsonLd reads the real Unit 23 page', () => {
  const events = extractJsonLd(UNIT23).filter((n) => n['@type'] === 'Event');
  assert.equal(events.length, 4);
  assert.ok(events.some((e) => e.name === 'BMX Coaching'));
});

test('blocksByClass returns whole elements, nesting and all', () => {
  const html = '<div class="card2">a<div class="inner">b</div>c</div><div class="other">x</div>';
  assert.deepEqual(blocksByClass(html, 'card2'), ['<div class="card2">a<div class="inner">b</div>c</div>']);
});

test('blocksByClass matches a class in a list, not a substring of one', () => {
  const html = '<div class="date small">yes</div><div class="dateline">no</div>';
  assert.deepEqual(blocksByClass(html, 'date'), ['<div class="date small">yes</div>']);
});

test('blocksByClass finds every card on the real Adrenaline Alley page', () => {
  const cards = blocksByClass(ALLEY, 'card2');
  assert.equal(cards.length, 3);
  for (const card of cards) assert.ok(card.startsWith('<div class="card2">') && card.endsWith('</div>'));
});

test('textByClass reads a nested field out of one card', () => {
  const [card] = blocksByClass(ALLEY, 'card2');
  assert.equal(textByClass(card, 'date'), '19TH SEP 2026');
  assert.equal(textByClass(card, 'time'), '10:30 – 19:00');
});

test('firstLink and firstImage come back absolute', () => {
  const block = '<div><a href="/events/x">t</a><img src="//cdn.invalid/i.png"></div>';
  assert.equal(firstLink(block, 'https://site.invalid/events/'), 'https://site.invalid/events/x');
  assert.equal(firstImage(block, 'https://site.invalid/events/'), 'https://cdn.invalid/i.png');
});

test('firstGroup decodes entities in what it captures', () => {
  assert.equal(firstGroup('<h3><a>10:30 &#8211; 19:00</a></h3>', /<a>([\s\S]*?)<\/a>/), '10:30 – 19:00');
  assert.equal(firstGroup('nope', /<a>(.*?)<\/a>/), null);
});

test('pageTitle reads the document title', () => {
  assert.equal(pageTitle(UNIT23), 'Events | Unit 23 Skatepark');
});
