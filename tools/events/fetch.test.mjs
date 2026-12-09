import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  buildUserAgent,
  cacheKey,
  Fetcher,
  isAllowed,
  parseRobots,
  robotsGroupFor,
  UA_TOKEN,
  USER_AGENT
} from './fetch.mjs';

test('the User-Agent names the tool and how it behaves, and not the repo', () => {
  // §18c asks for a User-Agent naming the tool and a contact. The repository
  // is private, so its URL would be a 404 to every sysadmin who followed it
  // and a leak to every one who did not — what belongs in a server log is
  // what the thing is and whether it is behaving.
  assert.equal(
    USER_AGENT,
    'SkativeCalendar/0.1 (UK skate, scooter and BMX events calendar; polite: robots honoured, 1 request/s)'
  );
  assert.equal(USER_AGENT.includes('github'), false);
  assert.match(USER_AGENT, /^SkativeCalendar\/[\d.]+ \(/);
});

test('a contact is appended when the operator sets one', () => {
  assert.equal(
    buildUserAgent('events@example.invalid'),
    'SkativeCalendar/0.1 (UK skate, scooter and BMX events calendar; polite: robots honoured, 1 request/s; contact events@example.invalid)'
  );
  assert.equal(buildUserAgent(''), USER_AGENT);
  assert.equal(buildUserAgent(undefined), USER_AGENT);
  // Parentheses and newlines would break the comment field, so they go.
  assert.equal(buildUserAgent('a (b)\nc').endsWith('; contact a  b  c)'), true);
});

test('the robots token still matches the User-Agent', () => {
  // A site that wants to address this crawler by name writes `SkativeCalendar`
  // in its robots.txt; changing the comment must never break that.
  assert.ok(USER_AGENT.toLowerCase().includes(UA_TOKEN));
});

test('parseRobots groups consecutive user-agent lines together', () => {
  const robots = parseRobots(`
    User-agent: alpha
    User-agent: beta
    Disallow: /private

    User-agent: *
    Disallow: /admin
    Allow: /admin/public
    Crawl-delay: 5
  `);
  assert.deepEqual(robots.groups.get('alpha').disallow, ['/private']);
  assert.deepEqual(robots.groups.get('beta').disallow, ['/private']);
  assert.deepEqual(robots.groups.get('*').allow, ['/admin/public']);
  assert.equal(robots.groups.get('*').crawlDelayMs, 5000);
});

test('an empty Disallow allows everything, as the standard says', () => {
  const robots = parseRobots('User-agent: *\nDisallow:');
  assert.equal(isAllowed(robots, '/events/'), true);
});

test('Disallow is a prefix and the longest rule wins', () => {
  const robots = parseRobots('User-agent: *\nDisallow: /wp-admin/\nAllow: /wp-admin/admin-ajax.php');
  assert.equal(isAllowed(robots, '/wp-admin/options.php'), false);
  assert.equal(isAllowed(robots, '/wp-admin/admin-ajax.php'), true);
  assert.equal(isAllowed(robots, '/events/'), true);
});

test('the * and $ wildcards are honoured', () => {
  const robots = parseRobots('User-agent: *\nDisallow: /*?format=ical\nDisallow: /tmp$');
  assert.equal(isAllowed(robots, '/blog?format=ical'), false);
  assert.equal(isAllowed(robots, '/blog?format=rss'), true);
  assert.equal(isAllowed(robots, '/tmp'), false);
  assert.equal(isAllowed(robots, '/tmpfile'), true);
});

test('a UA-specific block beats the wildcard one', () => {
  const robots = parseRobots('User-agent: *\nAllow: /\n\nUser-agent: SkativeCalendar\nDisallow: /events');
  assert.equal(isAllowed(robots, '/events/a'), false);
  assert.equal(isAllowed(robots, '/other'), true);
});

test('§18g: a robots.txt naming only ClaudeBot no longer blocks us — * decides', () => {
  // The old reading treated a rule naming ClaudeBot, anthropic-ai or a
  // sibling as a refusal of this whole class of agent. §18g's "forgiveness
  // over permission" retires that: a rule about AI-training crawlers is not
  // a rule about an events index with a link back, and is not treated as
  // ours any more. Our own token is not in these files either, so once the
  // kindred check is gone the only group left that could apply is `*`.
  for (const agent of ['ClaudeBot', 'anthropic-ai', 'GPTBot', 'CCBot']) {
    const robots = parseRobots(`User-agent: *\nAllow: /\n\nUser-agent: ${agent}\nDisallow: /`);
    assert.equal(isAllowed(robots, '/events/'), true, agent);
  }
});

test('§18g: * still disallows when it disallows, whatever else the file names', () => {
  const robots = parseRobots('User-agent: *\nDisallow: /events\n\nUser-agent: ClaudeBot\nDisallow: /');
  assert.equal(isAllowed(robots, '/events/a'), false);
  assert.equal(isAllowed(robots, '/other'), true);
});

test('a robots.txt with no rules for anyone allows everything', () => {
  const robots = parseRobots('# just a sitemap\nSitemap: https://x.invalid/sitemap.xml');
  assert.equal(isAllowed(robots, '/anything'), true);
  assert.deepEqual(robotsGroupFor(robots).disallow, []);
});

test('comments and blank lines are ignored', () => {
  const robots = parseRobots('User-agent: * # everyone\nDisallow: /a # not this\n');
  assert.equal(isAllowed(robots, '/a'), false);
});

test('cacheKey is stable, hex and cannot escape the cache directory', () => {
  const key = cacheKey('https://x.invalid/a?b=c');
  assert.equal(key, cacheKey('https://x.invalid/a?b=c'));
  assert.notEqual(key, cacheKey('https://x.invalid/a?b=d'));
  assert.match(key, /^[0-9a-f]{32}$/);
});

// ---------------------------------------------------------------- §18g consent is a record, not a gate

test('a ClaudeBot-only disallow no longer blocks Fetcher; a real * disallow still does', async () => {
  const pages = {
    'https://venue.invalid/robots.txt': { status: 200, text: 'User-agent: ClaudeBot\nDisallow: /\n\nUser-agent: *\nDisallow: /admin' }
  };
  const fetchImpl = async (url) => {
    const path = new URL(url).pathname;
    if (path === '/robots.txt') return { status: 200, headers: { get: () => null }, text: async () => pages['https://venue.invalid/robots.txt'].text, url };
    return { status: 200, ok: true, headers: { get: () => null }, text: async () => 'hello', url };
  };

  // No consent on file at all, and the fetch still goes through: the
  // ClaudeBot-only rule was never about us.
  const fetcher = new Fetcher({ cacheDir: null, fetchImpl, intervalMs: 0 });
  const allowed = await fetcher.fetch('https://venue.invalid/events/', { sourceId: 'x' });
  assert.equal(allowed.body, 'hello');

  // * 's own Disallow still applies, exactly as it would for any visitor.
  const stillBlocked = await fetcher.fetch('https://venue.invalid/admin/secrets', { sourceId: 'x' });
  assert.equal(stillBlocked.body, null);
  assert.match(stillBlocked.note, /robots.txt disallows this path/);
});

test('a robots.txt group that actually names SkativeCalendar is still honoured, consent or not', async () => {
  const fetchImpl = async (url) => {
    const path = new URL(url).pathname;
    if (path === '/robots.txt') {
      return { status: 200, headers: { get: () => null }, text: async () => 'User-agent: SkativeCalendar\nDisallow: /events', url };
    }
    return { status: 200, ok: true, headers: { get: () => null }, text: async () => 'hello', url };
  };
  const fetcher = new Fetcher({ cacheDir: null, fetchImpl, intervalMs: 0 });
  const blocked = await fetcher.fetch('https://venue.invalid/events/', { sourceId: 'x' });
  assert.equal(blocked.body, null);
  assert.match(blocked.note, /robots.txt disallows this path/);
});

test('Fetcher can read a binary body and cache it losslessly across a 304', async () => {
  const pdfBytes = Buffer.from('%PDF-1.4 not a real pdf but bytes are bytes', 'utf8');
  let served = false;
  const fetchImpl = async (url) => {
    if (new URL(url).pathname === '/robots.txt') {
      return { status: 404, headers: { get: () => null }, text: async () => '', url };
    }
    if (!served) {
      served = true;
      return {
        status: 200,
        ok: true,
        headers: { get: (h) => (h === 'etag' ? '"v1"' : null) },
        arrayBuffer: async () => pdfBytes.buffer.slice(pdfBytes.byteOffset, pdfBytes.byteOffset + pdfBytes.byteLength),
        url
      };
    }
    return { status: 304, headers: { get: () => null }, url };
  };

  const cacheDir = new URL('./fixtures/.tmp-fetch-cache/', import.meta.url).pathname;
  const fetcher = new Fetcher({ cacheDir, fetchImpl, intervalMs: 0 });
  const first = await fetcher.fetch('https://venue.invalid/timetable.pdf', { sourceId: 'x', binary: true });
  assert.ok(Buffer.isBuffer(first.body));
  assert.equal(first.body.equals(pdfBytes), true);

  const second = await fetcher.fetch('https://venue.invalid/timetable.pdf', { sourceId: 'y', binary: true });
  assert.equal(second.status, 304);
  assert.ok(Buffer.isBuffer(second.body));
  assert.equal(second.body.equals(pdfBytes), true);

  const { rmSync } = await import('node:fs');
  rmSync(cacheDir, { recursive: true, force: true });
});
