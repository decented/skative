import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  absoluteUrl,
  collapse,
  collapseLines,
  decodeEntities,
  hostOf,
  slugify,
  stripContactDetails,
  stripTags,
  truncateSummary
} from './text.mjs';

test('decodeEntities handles the numeric entities WordPress emits', () => {
  assert.equal(decodeEntities('10:30 &#8211; 19:00'), '10:30 – 19:00');
  assert.equal(decodeEntities('&#x2014;'), '—');
  assert.equal(decodeEntities('Fish &amp; chips &pound;5'), 'Fish & chips £5');
  assert.equal(decodeEntities('&notanentity;'), '&notanentity;');
  assert.equal(decodeEntities(null), '');
});

test('stripTags drops script and style bodies, not just tags', () => {
  const html = '<div>Hello <script>var x = "<b>no</b>";</script><style>p{}</style><b>world</b></div>';
  assert.equal(collapse(stripTags(html)), 'Hello world');
});

test('stripTags turns block ends into line breaks', () => {
  assert.equal(collapseLines(stripTags('<p>one</p><p>two</p>')), 'one\ntwo');
});

test('slugify is deterministic, ascii and bounded', () => {
  assert.equal(slugify('Café Jam & Co — 2026'), 'cafe-jam-and-co-2026');
  assert.equal(slugify('  ---  '), '');
  assert.equal(slugify('24TH ANNIVERSARY EVENT – RIDER PASS'), '24th-anniversary-event-rider-pass');
  const long = slugify('a'.repeat(200));
  assert.ok(long.length <= 60);
  assert.equal(slugify('one two three four five six seven eight nine ten', 20).length <= 20, true);
});

test('slugify never ends on a dash after truncation', () => {
  assert.ok(!slugify('beginners night at the very large indoor skatepark of somewhere', 30).endsWith('-'));
});

test('truncateSummary caps the whole value, link included', () => {
  const long = 'word '.repeat(200);
  const out = truncateSummary(long, 'https://example.invalid/a-fairly-long-event-url');
  assert.ok(out.length <= 300, `${out.length} > 300`);
  assert.ok(out.endsWith('https://example.invalid/a-fairly-long-event-url'));
  assert.ok(out.includes('…'));
});

test('truncateSummary keeps a short description whole and still appends the link', () => {
  assert.equal(truncateSummary('A jam.', 'https://x.invalid/a'), 'A jam. https://x.invalid/a');
});

test('truncateSummary with no description is just the link', () => {
  assert.equal(truncateSummary('', 'https://x.invalid/a'), 'https://x.invalid/a');
  assert.equal(truncateSummary(null, null), '');
});

test('absoluteUrl resolves and refuses non-http schemes', () => {
  assert.equal(absoluteUrl('/events/a', 'https://x.invalid/b/c'), 'https://x.invalid/events/a');
  assert.equal(absoluteUrl('//cdn.invalid/i.png', 'https://x.invalid/'), 'https://cdn.invalid/i.png');
  assert.equal(absoluteUrl('javascript:alert(1)', 'https://x.invalid/'), null);
  assert.equal(absoluteUrl('', 'https://x.invalid/'), null);
});

test('hostOf drops www, which is what the app shows as "Listed from"', () => {
  assert.equal(hostOf('https://www.rollersnakes.co.uk/blogs/news'), 'rollersnakes.co.uk');
  assert.equal(hostOf('not a url'), null);
});

test('stripContactDetails removes a phone number and an email, real venue footers', () => {
  // Real strings, trimmed from Asylum's and F51's own contact blocks.
  assert.deepEqual(stripContactDetails('Use our contact form, email, or ring on 01623 559 494.'), {
    text: 'Use our contact form, email, or ring on .',
    stripped: 1
  });
  assert.deepEqual(stripContactDetails('info@asylumskatepark.co.uk'), { text: '', stripped: 1 });
  assert.deepEqual(stripContactDetails('Call us on 01303 765151 or write to info@f51.co.uk today'), {
    text: 'Call us on or write to today',
    stripped: 2
  });
  assert.deepEqual(stripContactDetails('Tel 0161 274 2000'), { text: 'Tel', stripped: 1 });
  assert.deepEqual(stripContactDetails('Contact: +44 7911 123456'), { text: 'Contact:', stripped: 1 });
});

test('stripContactDetails leaves dates, prices and organiser names alone', () => {
  assert.deepEqual(stripContactDetails('Sat 26/09/26 - Sun 27/09/26 BMX Freestyle'), {
    text: 'Sat 26/09/26 - Sun 27/09/26 BMX Freestyle',
    stripped: 0
  });
  assert.equal(stripContactDetails('Beginners Night, hosted by John Smith').stripped, 0);
  assert.equal(stripContactDetails('Entry £8, doors 18:00 – 20:00').stripped, 0);
  assert.equal(stripContactDetails(null).text, '');
});
