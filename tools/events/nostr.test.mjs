// `publishToRelay` itself is a near-verbatim port and untouched by this
// change, but the backoff and pacing wrapped around it are new, so these
// tests drive them through a fake relay rather than the real WebSocket —
// same shape `publishToRelay` talks to (`onopen`/`onmessage`/`onerror`/
// `onclose`, `.send()`, `.close()`), scripted to answer OK frames (or not
// answer at all, for the timeout and closed-before-ok cases) without a
// socket or a real wait.

import { test } from 'node:test';
import assert from 'node:assert/strict';

import { mkdtempSync, rmSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import {
  CALENDAR_PUBKEY_HEX,
  createCalendarKey,
  loadCalendarKey,
  publishAll,
  publishToRelay,
  publishToRelayWithBackoff
} from './nostr.mjs';

// M1: a missing key file used to be generated and used in the same run.
test('loadCalendarKey refuses a missing key, and any key but the pinned one', () => {
  const dir = mkdtempSync(join(tmpdir(), 'skative-calendar-key-'));
  try {
    const path = join(dir, 'k', 'calendar-key.hex');
    assert.equal(CALENDAR_PUBKEY_HEX, '0daaf67de4d094623de651b7abbb795144cb41857978014269a7065a6ee8a35c');
    assert.throws(() => loadCalendarKey(path), /no calendar key/);
    assert.throws(() => statSync(path), /ENOENT/, 'nothing was created');

    const pubkey = createCalendarKey(path, () => {});
    assert.equal(statSync(path).mode & 0o777, 0o600);
    assert.throws(() => loadCalendarKey(path), /not the pinned calendar key/);
    assert.equal(loadCalendarKey(path, pubkey).pubkey, pubkey);
    assert.throws(() => createCalendarKey(path, () => {}), /already exists/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

/**
 * A fake relay: `scripts[url]` is a queue of steps, one consumed per `send`.
 * A step is `{ ok, reason }` (answered on the next microtask), `'no-reply'`
 * (never answers — `publishToRelay`'s timeout path), `'close'` (closes
 * before answering) or `'error'`. A one-step queue is reused for every call,
 * for a relay that behaves the same way every time it's asked.
 */
class FakeRelay {
  constructor(url) {
    this.url = url;
    queueMicrotask(() => this.onopen?.());
  }
  send(raw) {
    const [type, event] = JSON.parse(raw);
    if (type !== 'EVENT') return;
    const script = FakeRelay.scripts[this.url];
    if (!script || script.length === 0) throw new Error(`no script left for ${this.url}`);
    const step = script.length > 1 ? script.shift() : script[0];
    if (step === 'no-reply') return;
    if (step === 'close') {
      queueMicrotask(() => this.onclose?.());
      return;
    }
    if (step === 'error') {
      queueMicrotask(() => this.onerror?.());
      return;
    }
    const frame = JSON.stringify(['OK', event.id, step.ok, step.reason ?? '']);
    queueMicrotask(() => this.onmessage?.({ data: frame }));
  }
  close() {}
}
FakeRelay.scripts = {};

async function withFakeRelays(scripts, fn) {
  const original = globalThis.WebSocket;
  FakeRelay.scripts = scripts;
  globalThis.WebSocket = FakeRelay;
  try {
    return await fn();
  } finally {
    globalThis.WebSocket = original;
  }
}

const EVENT = { id: 'e'.repeat(64), kind: 31923, tags: [['d', 'example:1']] };

test('publishToRelay resolves ok:true on an accepting OK frame', async () => {
  const result = await withFakeRelays({ 'wss://a': [{ ok: true }] }, () => publishToRelay('wss://a', EVENT));
  assert.deepEqual(result, { url: 'wss://a', ok: true, reason: '' });
});

test('publishToRelay carries the reason on a refusal', async () => {
  const result = await withFakeRelays({ 'wss://a': [{ ok: false, reason: 'rate-limited: slow down' }] }, () =>
    publishToRelay('wss://a', EVENT)
  );
  assert.deepEqual(result, { url: 'wss://a', ok: false, reason: 'rate-limited: slow down' });
});

test('publishToRelay times out when nothing answers', async () => {
  const result = await withFakeRelays({ 'wss://a': ['no-reply'] }, () => publishToRelay('wss://a', EVENT, 20));
  assert.equal(result.ok, false);
  assert.equal(result.reason, 'timeout');
});

test('publishToRelay treats a close before OK as a refusal', async () => {
  const result = await withFakeRelays({ 'wss://a': ['close'] }, () => publishToRelay('wss://a', EVENT, 1000));
  assert.equal(result.ok, false);
  assert.equal(result.reason, 'closed-before-ok');
});

test('publishToRelayWithBackoff retries a rate-limited relay on the 5s/20s schedule and returns the eventual accept', async () => {
  const delays = [];
  const sleep = async (ms) => {
    delays.push(ms);
  };
  const result = await withFakeRelays(
    {
      'wss://a': [
        { ok: false, reason: 'rate-limited: slow down' },
        { ok: false, reason: 'rate-limited: slow down' },
        { ok: true }
      ]
    },
    () => publishToRelayWithBackoff('wss://a', EVENT, { sleep })
  );
  assert.deepEqual(result, { url: 'wss://a', ok: true, reason: '' });
  assert.deepEqual(delays, [5_000, 20_000]);
});

test('publishToRelayWithBackoff gives up after the schedule is exhausted, without retrying a third time', async () => {
  const delays = [];
  const sleep = async (ms) => {
    delays.push(ms);
  };
  const result = await withFakeRelays({ 'wss://a': [{ ok: false, reason: 'rate-limited: slow down' }] }, () =>
    publishToRelayWithBackoff('wss://a', EVENT, { sleep })
  );
  assert.equal(result.ok, false);
  assert.equal(result.reason, 'rate-limited: slow down');
  assert.deepEqual(delays, [5_000, 20_000]);
});

test('publishToRelayWithBackoff does not retry a refusal that is not a rate limit', async () => {
  const delays = [];
  const sleep = async (ms) => {
    delays.push(ms);
  };
  const result = await withFakeRelays({ 'wss://a': [{ ok: false, reason: 'invalid: bad signature' }] }, () =>
    publishToRelayWithBackoff('wss://a', EVENT, { sleep })
  );
  assert.equal(result.ok, false);
  assert.equal(result.reason, 'invalid: bad signature');
  assert.deepEqual(delays, []);
});

test('publishAll paces events apart, and its relayStats match what each relay actually said', async () => {
  const events = [
    { id: '1'.repeat(64), kind: 31923, tags: [['d', 'a']] },
    { id: '2'.repeat(64), kind: 31923, tags: [['d', 'b']] }
  ];
  const paceDelays = [];
  const sleep = async (ms) => {
    paceDelays.push(ms);
  };
  const lines = [];
  const { results, relayStats } = await withFakeRelays(
    {
      'wss://a': [{ ok: true }, { ok: true }],
      'wss://b': [{ ok: false, reason: 'invalid: bad signature' }, { ok: true }]
    },
    () =>
      publishAll(events, ['wss://a', 'wss://b'], {
        log: (line) => lines.push(line),
        pace: 42,
        sleep
      })
  );

  assert.equal(results.length, 2);
  assert.equal(results[0].accepted, 1); // wss://b refused the first event
  assert.equal(results[1].accepted, 2); // both relays took the second

  assert.equal(relayStats['wss://a'].accepted, 2);
  assert.equal(relayStats['wss://b'].accepted, 1);
  assert.deepEqual(relayStats['wss://b'].refused, { 'invalid: bad signature': 1 });

  // one event paced (there were two events, one gap between them)
  assert.deepEqual(paceDelays, [42]);

  // the refused relay shows up by short name in the per-event line
  assert.match(lines[0], /— 1\/2: b invalid: bad signature/);
  assert.match(lines[1], /— 2\/2/);
});
