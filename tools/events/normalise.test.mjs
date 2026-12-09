// §18f's "someone sent a link" — the inbox pipeline's pure(ish) functions.
// The network-touching parts (`extractEventsFromHtml`'s own HTTP call) are
// exercised through a fake `fetchImpl`, the same pattern adapters/llm.test.mjs
// uses, so nothing here touches the real API.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  eventsForInboxEntry,
  inboxEntryIsPast,
  loadInboxRaw,
  loadRaw,
  processInbox,
  pruneInboxList
} from './normalise.mjs';

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), 'fixtures');
const read = (name) => readFileSync(join(FIXTURES, name), 'utf8');

// ---------------------------------------------------------------- loadRaw / loadInboxRaw

test('loadRaw skips inbox.json — it is not a source’s adapter output', () => {
  const dir = mkdtempSync(join(tmpdir(), 'skative-raw-'));
  try {
    writeFileSync(join(dir, 'unit23.json'), JSON.stringify({ id: 'unit23', adapter: 'jsonld', events: [{ a: 1 }] }));
    writeFileSync(join(dir, 'inbox.json'), JSON.stringify({ id: 'inbox', entries: [{ url: 'https://x.invalid' }] }));
    const { events, perSource } = loadRaw(dir);
    assert.equal(events.length, 1);
    assert.equal(perSource.length, 1);
    assert.equal(perSource[0].id, 'unit23');
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('loadInboxRaw reads inbox.json’s entries, and nothing when it is absent', () => {
  const dir = mkdtempSync(join(tmpdir(), 'skative-raw-'));
  try {
    assert.deepEqual(loadInboxRaw(dir), []);
    writeFileSync(join(dir, 'inbox.json'), JSON.stringify({ id: 'inbox', entries: [{ url: 'https://x.invalid', body: '<p>x</p>' }] }));
    assert.equal(loadInboxRaw(dir).length, 1);
    assert.equal(loadInboxRaw(dir)[0].url, 'https://x.invalid');
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

// ---------------------------------------------------------------- eventsForInboxEntry

test('JSON-LD on the page is read first, no API key needed', async () => {
  const { events, rejected, note } = await eventsForInboxEntry(
    { url: 'https://example.invalid/winter-jam', body: read('inbox-jsonld.html') },
    { today: '2026-09-08' }
  );
  assert.equal(note, null);
  assert.equal(rejected.length, 0);
  assert.equal(events.length, 1);
  assert.equal(events[0].source, 'inbox');
  assert.equal(events[0].sourceUrl, 'https://example.invalid/winter-jam');
  assert.equal(events[0].title, 'Winter Jam');
  assert.equal(events[0].startDate, '2026-12-05');
});

test('no page body is a clean nothing, not a crash', async () => {
  const result = await eventsForInboxEntry({ url: 'https://example.invalid/x', body: null, note: 'HTTP 404' }, { today: '2026-09-08' });
  assert.deepEqual(result.events, []);
  assert.equal(result.note, 'HTTP 404');
});

test('no JSON-LD and no key: logged and skipped, exactly as §18f says', async () => {
  const result = await eventsForInboxEntry(
    { url: 'https://example.invalid/x', body: '<html><body>A jam next month, details to follow.</body></html>' },
    { today: '2026-09-08' }
  );
  assert.deepEqual(result.events, []);
  assert.equal(result.note, 'needs ANTHROPIC_API_KEY');
});

test('no JSON-LD, with a key: falls through to the LLM adapter', async () => {
  const fetchImpl = async () => ({
    ok: true,
    json: async () => ({
      content: [
        {
          type: 'text',
          text: JSON.stringify({
            events: [
              { title: 'A jam', start_date: '2026-10-01', end_date: null, start_time: null, end_time: null, location: null, price: null, description: null }
            ]
          })
        }
      ],
      usage: { input_tokens: 100, output_tokens: 10 }
    })
  });
  const result = await eventsForInboxEntry(
    { url: 'https://example.invalid/x', body: '<html><body>A jam next month.</body></html>' },
    { today: '2026-09-08', apiKey: 'sk-test', fetchImpl }
  );
  assert.equal(result.events.length, 1);
  assert.equal(result.events[0].source, 'inbox');
  assert.equal(result.events[0].confidence, 'inferred');
});

// ---------------------------------------------------------------- pruning

test('inboxEntryIsPast is true only when every event found is over, never on silence', () => {
  assert.equal(inboxEntryIsPast([], '2026-09-08'), false, 'no events found is not evidence of anything');
  assert.equal(inboxEntryIsPast([{ startDate: '2026-01-01', endDate: null }], '2026-09-08'), true);
  assert.equal(inboxEntryIsPast([{ startDate: '2026-01-01', endDate: '2026-12-31' }], '2026-09-08'), false, 'still running');
  assert.equal(
    inboxEntryIsPast(
      [{ startDate: '2026-01-01', endDate: null }, { startDate: '2026-12-01', endDate: null }],
      '2026-09-08'
    ),
    false,
    'one of the two is still upcoming'
  );
});

test('pruneInboxList removes only the named urls, keeping everything else', () => {
  const inbox = { _comment: 'x', urls: [{ url: 'a', addedOn: '2026-01-01' }, { url: 'b', addedOn: '2026-01-02' }] };
  const pruned = pruneInboxList(inbox, ['a']);
  assert.deepEqual(pruned.urls.map((e) => e.url), ['b']);
  assert.equal(pruned._comment, 'x');
});

// ---------------------------------------------------------------- processInbox

test('processInbox aggregates every entry’s events and says which urls are now past', async () => {
  const entries = [
    { url: 'https://example.invalid/winter-jam', addedOn: '2026-09-01', body: read('inbox-jsonld.html') },
    { url: 'https://example.invalid/gone', addedOn: '2026-01-01', body: null, note: 'HTTP 404' }
  ];
  const { events, notes, pastUrls } = await processInbox(entries, { today: '2026-09-08' });
  assert.equal(events.length, 1);
  assert.deepEqual(pastUrls, [], 'the December jam has not happened yet');
  assert.ok(notes.some((n) => n.includes('gone') && n.includes('HTTP 404')));
});

test('processInbox prunes an entry once its own event is over', async () => {
  const entries = [{ url: 'https://example.invalid/winter-jam', addedOn: '2026-09-01', body: read('inbox-jsonld.html') }];
  const { pastUrls } = await processInbox(entries, { today: '2027-01-08' });
  assert.deepEqual(pastUrls, ['https://example.invalid/winter-jam']);
});
