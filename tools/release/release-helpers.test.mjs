import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  RELEASE_CERT_SHA256,
  RELEASE_CHANNEL,
  RELEASE_PUBKEY_HEX,
  SOFTWARE_RELEASE_KIND,
  apkMismatches,
  buildBlossomAuth,
  buildReleaseEvent,
  isAnsweringFrameType,
  isCanonicalBlossomUrl,
  isReleaseAnnouncement,
  newerRelease,
  parseBadging,
  summarizeReleaseEvent
} from './release-helpers.mjs';

const SHA = 'a'.repeat(64);
const CERT = 'b'.repeat(64);
const ok = {
  channel: RELEASE_CHANNEL,
  versionName: '0.1.0',
  versionCode: 1,
  sha256: SHA,
  sizeBytes: 27693181,
  urls: [`https://blossom.primal.net/${SHA}.apk`],
  certSha256: CERT,
  notes: 'notes',
  createdAt: 1757000000
};

test('buildReleaseEvent emits the tags in the agreed order', () => {
  const ev = buildReleaseEvent(ok);
  assert.equal(ev.kind, SOFTWARE_RELEASE_KIND);
  assert.deepEqual(ev.tags, [
    ['d', 'skative-android-apk'],
    ['version', '0.1.0'],
    ['version_code', '1'],
    ['x', SHA],
    ['size', '27693181'],
    ['cert', CERT],
    ['url', `https://blossom.primal.net/${SHA}.apk`]
  ]);
  assert.equal(ev.content, 'notes');
});

test('buildReleaseEvent refuses anything malformed', () => {
  for (const bad of [
    { channel: 'some-other-apk' },
    { versionName: '' },
    { versionCode: 0 },
    { versionCode: 1.5 },
    { sha256: 'short' },
    { sizeBytes: 0 },
    { urls: [] },
    { urls: [`http://h/${SHA}`] },
    { urls: [`https://h/uploads/${SHA}`] },
    { certSha256: 'nope' },
    { createdAt: 0 }
  ]) {
    assert.throws(() => buildReleaseEvent({ ...ok, ...bad }), /.*/, JSON.stringify(bad));
  }
});

test('isCanonicalBlossomUrl accepts only the blob root address', () => {
  assert.equal(isCanonicalBlossomUrl(`https://h/${SHA}`, SHA), true);
  assert.equal(isCanonicalBlossomUrl(`https://h/${SHA}.apk`, SHA), true);
  assert.equal(isCanonicalBlossomUrl(`https://h/${SHA}?x=1`, SHA), false);
  assert.equal(isCanonicalBlossomUrl(`https://h/a/b/${SHA}`, SHA), false);
  assert.equal(isCanonicalBlossomUrl(`http://h/${SHA}`, SHA), false);
});

test('CLOSED is a refusal, not an answer', () => {
  assert.equal(isAnsweringFrameType('EVENT'), true);
  assert.equal(isAnsweringFrameType('EOSE'), true);
  assert.equal(isAnsweringFrameType('CLOSED'), false);
  assert.equal(isAnsweringFrameType('NOTICE'), false);
});

test('buildBlossomAuth is a BUD-02 upload template that expires', () => {
  const a = buildBlossomAuth({ sha256: SHA, createdAt: 1757000000 });
  assert.equal(a.kind, 24242);
  assert.deepEqual(a.tags, [
    ['t', 'upload'],
    ['x', SHA],
    ['expiration', String(1757000000 + 600)]
  ]);
  assert.throws(() => buildBlossomAuth({ sha256: 'short', createdAt: 1 }));
});

test('summarizeReleaseEvent extracts the fields check-release.mjs prints', () => {
  const ev = { ...buildReleaseEvent(ok), id: 'deadbeef', pubkey: 'f'.repeat(64) };
  const summary = summarizeReleaseEvent(ev);
  assert.equal(summary.version, '0.1.0');
  assert.equal(summary.versionCode, 1);
  assert.equal(summary.sha256, SHA);
  assert.equal(summary.certSha256, CERT);
  assert.deepEqual(summary.urls, [`https://blossom.primal.net/${SHA}.apk`]);
});

test('summarizeReleaseEvent rejects a wrong channel or missing version_code', () => {
  const wrongChannel = { ...buildReleaseEvent(ok) };
  wrongChannel.tags = wrongChannel.tags.map((t) => (t[0] === 'd' ? ['d', 'other-apk'] : t));
  assert.equal(summarizeReleaseEvent(wrongChannel), null);
  assert.equal(summarizeReleaseEvent({ tags: [] }), null);
  assert.equal(summarizeReleaseEvent(null), null);
});

// Replaces the value of the first `name` tag on a freshly-built `ok` event —
// used to probe summarizeReleaseEvent with exactly one malformed field at a
// time, the same way ReleaseEvent.kt's `adapt()` rejects one bad tag.
function withTag(name, value) {
  const ev = buildReleaseEvent(ok);
  ev.tags = ev.tags.map((t) => (t[0] === name ? [name, value] : t));
  return ev;
}

test('summarizeReleaseEvent rejects everything the app gate (ReleaseEvent.kt adapt) rejects', () => {
  // sha256 (`x` tag): must be 64 lowercase hex chars, same as buildReleaseEvent's own check.
  assert.equal(summarizeReleaseEvent(withTag('x', 'short')), null);
  assert.equal(summarizeReleaseEvent(withTag('x', 'A'.repeat(64))), null, 'uppercase hex is not lowercase hex');

  // cert: must be 64 lowercase hex chars.
  assert.equal(summarizeReleaseEvent(withTag('cert', 'nope')), null);
  assert.equal(summarizeReleaseEvent(withTag('cert', 'C'.repeat(64))), null, 'uppercase hex is not lowercase hex');

  // size: must be a positive integer, encoded as a plain decimal tag string.
  assert.equal(summarizeReleaseEvent(withTag('size', '0')), null);
  assert.equal(summarizeReleaseEvent(withTag('size', '-1')), null);
  assert.equal(summarizeReleaseEvent(withTag('size', '1.5')), null);
  assert.equal(summarizeReleaseEvent(withTag('size', 'abc')), null);

  // version_code: same shape requirement as size.
  assert.equal(summarizeReleaseEvent(withTag('version_code', '0')), null);
  assert.equal(summarizeReleaseEvent(withTag('version_code', '1.5')), null);

  // version: must be present and non-empty, same as `adapt()`'s isNullOrEmpty() check.
  assert.equal(summarizeReleaseEvent(withTag('version', '')), null);

  // url: every url tag must pass isCanonicalBlossomUrl against the event's own sha256 —
  // a CDN path, not the blob's canonical root address, is rejected.
  const nonCanonical = buildReleaseEvent(ok);
  nonCanonical.tags = nonCanonical.tags.map((t) => (t[0] === 'url' ? ['url', `https://h/uploads/${SHA}`] : t));
  assert.equal(summarizeReleaseEvent(nonCanonical), null);

  const noUrls = buildReleaseEvent(ok);
  noUrls.tags = noUrls.tags.filter((t) => t[0] !== 'url');
  assert.equal(summarizeReleaseEvent(noUrls), null);
});

// ---------------------------------------------------------------- M2: the APK is what the flags say

test('parseBadging reads versionCode and versionName off aapt2 dump badging', () => {
  const out =
    "package: name='dev.forgesworn.skative' versionCode='17' versionName='0.5.2' platformBuildVersionName='15'\n" +
    "sdkVersion:'26'\n";
  assert.deepEqual(parseBadging(out), { versionCode: 17, versionName: '0.5.2' });
  assert.equal(parseBadging('ERROR: dump failed'), null);
});

test('apkMismatches names every way the APK differs from the flags and the release cert', () => {
  const badging = { versionCode: 17, versionName: '0.5.2' };
  const flags = { version: '0.5.2', versionCode: 17 };
  assert.deepEqual(apkMismatches({ badging, certSha256: RELEASE_CERT_SHA256 }, flags), []);

  const debug = apkMismatches({ badging, certSha256: CERT }, flags);
  assert.equal(debug.length, 1);
  assert.match(debug[0], /not the release certificate/);

  const stale = apkMismatches({ badging: { versionCode: 16, versionName: '0.5.1' }, certSha256: RELEASE_CERT_SHA256 }, flags);
  assert.equal(stale.length, 2);
  assert.match(apkMismatches({ badging: null, certSha256: RELEASE_CERT_SHA256 }, flags)[0], /could not read/);
});

// ---------------------------------------------------------------- LOW: reoffer-release's choice

test('isReleaseAnnouncement takes only the release kind, from the pinned key, on the channel', () => {
  const ev = { ...buildReleaseEvent(ok), pubkey: RELEASE_PUBKEY_HEX };
  assert.equal(isReleaseAnnouncement(ev), true);
  assert.equal(isReleaseAnnouncement({ ...ev, kind: 1 }), false);
  assert.equal(isReleaseAnnouncement({ ...ev, pubkey: 'c'.repeat(64) }), false);
  assert.equal(isReleaseAnnouncement({ ...ev, tags: ev.tags.map((t) => (t[0] === 'd' ? ['d', 'other'] : t)) }), false);
});

test('newerRelease ranks by version_code first, then created_at', () => {
  const at = (code, created) => ({ ...buildReleaseEvent({ ...ok, versionCode: code }), created_at: created });
  const resignedOld = at(16, 2_000);
  const current = at(17, 1_000);
  assert.equal(newerRelease(resignedOld, current), current);
  assert.equal(newerRelease(current, resignedOld), current);
  const later = at(17, 1_500);
  assert.equal(newerRelease(current, later), later);
  assert.equal(newerRelease(null, current), current);
});
