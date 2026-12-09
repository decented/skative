import { test } from 'node:test';
import assert from 'node:assert/strict';

import { SOURCES, selectSources, validateSources } from './index.mjs';
import { ADAPTERS } from '../crawl.mjs';

test('the registry is well formed', () => {
  assert.deepEqual(validateSources(SOURCES), []);
});

test('every source names an adapter that exists', () => {
  for (const source of SOURCES) {
    assert.ok(ADAPTERS[source.adapter], `${source.id}: no adapter named ${source.adapter}`);
  }
});

test('every disabled source says why, so nobody has to guess later', () => {
  for (const source of SOURCES.filter((s) => !s.enabled)) {
    assert.ok(source.note && source.note.length > 10, `${source.id} is off without a reason`);
  }
});

test('§18g: Skateboard GB is enabled — the old email-first rule is retired', () => {
  const sbgb = SOURCES.find((s) => s.id === 'skateboard-gb');
  assert.equal(sbgb.enabled, true);
  assert.equal(sbgb.adapter, 'sitemap');
  assert.equal(sbgb.config.fetchVia, 'browser');
});

test('validateSources catches the mistakes that would break a 06:00 cron run', () => {
  assert.deepEqual(validateSources([{ id: 'a', enabled: true, adapter: 'rss', config: { url: 'https://x.invalid/f' } }]), []);
  assert.match(validateSources([{ id: 'a', enabled: true, adapter: 'rss', config: {} }])[0], /no url/);
  assert.match(
    validateSources([{ id: 'a', enabled: true, adapter: 'rss', config: { url: 'http://x.invalid/f' } }])[0],
    /not https/
  );
  assert.match(validateSources([{ id: 'a', enabled: false, adapter: 'rss', config: { url: 'https://x.invalid/f' } }])[0], /without a reason/);
  const dupes = validateSources([
    { id: 'a', enabled: true, adapter: 'rss', config: { url: 'https://x.invalid/f' } },
    { id: 'a', enabled: true, adapter: 'rss', config: { url: 'https://x.invalid/g' } }
  ]);
  assert.match(dupes[0], /duplicate/);
});

test('validateSources checks a consent record’s shape (§18f)', () => {
  const base = { id: 'a', enabled: true, adapter: 'html', config: { url: 'https://x.invalid/f' } };
  assert.deepEqual(validateSources([{ ...base, consent: { by: 'the manager', on: '2026-09-01', how: 'email' } }]), []);
  assert.match(validateSources([{ ...base, consent: { on: '2026-09-01', how: 'email' } }])[0], /consent needs a by/);
  assert.match(validateSources([{ ...base, consent: { by: 'x', on: '1st Sept', how: 'email' } }])[0], /consent.on must be YYYY-MM-DD/);
  assert.match(validateSources([{ ...base, consent: { by: 'x', on: '2026-09-01', how: 'a phone call' } }])[0], /consent.how must be one of/);
});

test('selectSources takes the enabled ones, or exactly the one named', () => {
  const enabled = selectSources(SOURCES);
  assert.ok(enabled.length > 0);
  assert.equal(enabled.every((s) => s.enabled), true);
  assert.deepEqual(selectSources(SOURCES, { id: 'unit23' }).map((s) => s.id), ['unit23']);
  assert.equal(selectSources(SOURCES, { includeDisabled: true }).length, SOURCES.length);
});
