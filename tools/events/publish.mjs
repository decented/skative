#!/usr/bin/env node
// Sign and publish the calendar — decisions v0.2 §18c's `publish.mjs`:
// "diff against `state/published.json`, sign, send, delete".
//
//   node publish.mjs [--dry-run] [--publish] [--relay wss://…] [--in <file>]
//                     [--pace <ms>] [--resend-missing] [--resend-withdrawals]
//                     [--allow-mass-withdraw]
//   node publish.mjs --create-key      (key rotation only; signs and sends nothing)
//   node publish.mjs --withdraw <d|source url> … [--reason "…"] --publish
//
// Nothing leaves this machine without `--publish`. §18c: "A run is idempotent,
// writes a diff to stdout for the owner to eyeball, and publishes only with
// `--publish`; `--dry-run` prints the signed events."
//
// `--resend-withdrawals` is the same idea for the kind 5s: every withdrawn
// entry, re-sent to whichever relays never took the deletion. A relay that
// refuses a withdrawal still has the listing up, and until this existed there
// was no way back to it — a withdrawn entry is deliberately not live, so
// `--resend-missing` skips it.
//
// `--pace <ms>` (default 350) is the gap left between one event and the next
// on each relay — see `nostr.mjs`'s `DEFAULT_PACE_MS`. `--resend-missing`
// skips the create/update/withdraw diff entirely and instead re-sends every
// live entry to whichever relays never confirmed it, re-signed from the
// current `state/normalised.json` — the tool for the morning after a burst
// got itself rate-limited on some relays and not others.
//
// `--withdraw` is §18i.1: "the owner pulls one event in a minute when a venue
// asks. Sends the kind 5 deletion and records it so a rerun does not
// republish it (a per-event denylist entry)." It takes one or more `d`s, and
// a source URL stands for every live event read off that page. It is a run of
// its own — nothing is crawled, normalised, created or updated — so that the
// minute it is meant to take is a minute rather than a fifteen-minute crawl.
//
// Every run signs with `~/.skative-calendar/calendar-key.hex` and refuses it
// unless it is the pinned calendar key (`CALENDAR_PUBKEY_HEX`, as in
// `SkativeCalendar.kt`). A missing file stops the run. `--create-key` makes a
// new key and does nothing else, for a rotation: the ceremony should not
// require sending anything, and no run sends anything under a key nobody
// pinned.

import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { hasLink } from './lib/canonical.mjs';
import { buildUnsignedEvent, diffAgainstPublished, massWithdrawals } from './lib/tags.mjs';
import { todayIn, UK_TZ } from './lib/dates.mjs';
import { writeJsonAtomic } from './lib/io.mjs';
import {
  formatRelaySummary,
  recordRelayResult,
  recordWithdrawalResult,
  selectResend,
  selectWithdrawalResend
} from './lib/relays.mjs';
import {
  addWithdrawnEvents,
  describeWithdrawal,
  isSourceTarget,
  markWithdrawn,
  recordAutoWithdrawal,
  resolveWithdrawals
} from './lib/withdraw.mjs';
import { makeDenyPredicate } from './normalise.mjs';
import {
  addressOf,
  buildDeletion,
  CALENDAR_RELAYS,
  DEFAULT_KEY_FILE,
  DEFAULT_PACE_MS,
  createCalendarKey,
  loadCalendarKey,
  publishAll,
  publishResend,
  sign
} from './nostr.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const STATE_DIR = join(HERE, 'state');
const PUBLISHED_FILE = join(STATE_DIR, 'published.json');
const DENYLIST_FILE = join(HERE, 'denylist.json');

const KEY_FILE = process.env.SKATIVE_CALENDAR_KEY_FILE ?? DEFAULT_KEY_FILE;

export function parseArgs(argv) {
  const args = {
    dryRun: false,
    publish: false,
    relays: [],
    inFile: join(STATE_DIR, 'normalised.json'),
    publishedFile: PUBLISHED_FILE,
    pace: DEFAULT_PACE_MS,
    resendMissing: false,
    resendWithdrawals: false,
    withdraw: [],
    reason: '',
    allowMassWithdraw: false
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--dry-run') args.dryRun = true;
    else if (a === '--publish') args.publish = true;
    else if (a === '--relay') args.relays.push(argv[++i]);
    else if (a === '--in') args.inFile = argv[++i];
    else if (a === '--published') args.publishedFile = argv[++i];
    else if (a === '--pace') args.pace = Number(argv[++i]);
    else if (a === '--resend-missing') args.resendMissing = true;
    else if (a === '--resend-withdrawals') args.resendWithdrawals = true;
    else if (a === '--reason') args.reason = argv[++i] ?? '';
    else if (a === '--allow-mass-withdraw') args.allowMassWithdraw = true;
    else if (a === '--create-key') args.createKey = true;
    else if (a === '--withdraw') {
      // Greedy, and repeatable: a venue that asks for three of Saturday's
      // sessions to go says all three in one breath, and making the owner
      // type `--withdraw` before each of them is the kind of friction that
      // ends with two of the three still on the relays.
      const before = args.withdraw.length;
      while (i + 1 < argv.length && !argv[i + 1].startsWith('--')) args.withdraw.push(argv[++i]);
      // A `--withdraw` that swallowed nothing — `--withdraw --publish`, or a
      // shell that ate the argument — used to leave `withdraw` empty, and an
      // empty `withdraw` is indistinguishable from a run that never asked for
      // one: publish.mjs fell through to a full create/update publish. The
      // owner typed the word "withdraw" and 300 events went out.
      if (args.withdraw.length === before) {
        throw new Error('--withdraw wants at least one `d` or source URL after it; it withdrew nothing');
      }
    } else throw new Error(`unknown argument: ${a}`);
  }
  if (!Number.isFinite(args.pace) || args.pace < 0) throw new Error('--pace wants a non-negative number of milliseconds');
  // `--dry-run --publish` used to publish: everything below asks `publish`,
  // never `dryRun`. Same rule as `tools/verify/args.mjs`.
  if (args.dryRun && args.publish) throw new Error('pass only one of --dry-run or --publish');
  if (args.createKey && argv.length > 1) throw new Error('--create-key is a run of its own; it signs and sends nothing');
  if (args.withdraw.length > 0 && (args.resendMissing || args.resendWithdrawals)) {
    throw new Error('--withdraw and a resend are two different runs; do one, then the other');
  }
  if (args.resendMissing && args.resendWithdrawals) {
    throw new Error('--resend-missing and --resend-withdrawals are two different runs; do one, then the other');
  }
  return args;
}

/**
 * `fallback` for a file that is not there; a file that is there but does not
 * parse throws. Reading a corrupt `published.json` as `{}` would republish
 * every live event as new, and a corrupt `denylist.json` as empty would put a
 * withdrawn listing back up.
 */
export function readJson(path, fallback) {
  let text;
  try {
    text = readFileSync(path, 'utf8');
  } catch (err) {
    if (err.code === 'ENOENT') return fallback;
    throw err;
  }
  try {
    return JSON.parse(text);
  } catch (err) {
    throw new Error(`${path} is not valid JSON (${err.message}); fix or restore it before publishing`);
  }
}

/** A one-line summary of one event, for the diff the owner eyeballs. */
export function describe(canonical) {
  const bits = [
    canonical.date,
    canonical.kind === 31923 ? '(timed)' : '(all day)',
    canonical.title
  ];
  const facets = [
    canonical.sports?.length ? canonical.sports.join('/') : null,
    canonical.type,
    canonical.audiences?.length ? canonical.audiences.join('+') : null,
    canonical.spotId ? `spot ${canonical.spotId}` : canonical.geohash ? `g ${canonical.geohash}` : 'no location',
    canonical.series ? 'series' : null
  ].filter(Boolean);
  return `${bits.join(' ')}  [${facets.join(', ')}]`;
}

/**
 * One line for a row that carries `published[d]`'s own record rather than a
 * fresh canonical — a withdrawal, or a withdrawal suppressed for one reason
 * or another. Review round 6, P3: `title`/`date` are already stored on every
 * entry `publish.mjs` writes (see `main`, below); an entry from before that
 * carries neither, so this falls back to the bare `d` for it, the same
 * `describeWithdrawal` already does for `--withdraw`'s own summary.
 */
function describePublishedRow(row) {
  return `${describeWithdrawal(row)} (kind ${row.kind ?? '?'})`;
}

/** Print the diff §18c asks for. */
export function printDiff(diff, log = console.log) {
  const sections = [
    ['new', diff.create],
    ['changed', diff.update],
    ['withdrawn', diff.withdraw],
    // Review round 6, P1 #2a: a withdrawn `d` the venue is still listing is
    // neither created nor updated (`diffAgainstPublished`) — surfaced here so
    // the owner sees it rather than the withdrawal quietly holding with no
    // visible sign anything was noticed.
    ['withdrawn, still listed by the venue', diff.stillListed],
    ['suppressed by denylist', diff.suppressed],
    // Review round 6, P1 #1: a withdrawal that was only ever "this source's
    // crawl failed, so it looked empty" — never sent, so the owner can tell
    // a crawl error from fourteen genuine cancellations.
    ['withdrawals suppressed — the source’s crawl failed this run', diff.suppressedErrors]
  ];
  for (const [label, rows] of sections) {
    if (rows.length === 0) continue;
    log(`\n${label} (${rows.length}):`);
    for (const row of rows) {
      log(`  ${row.canonical ? describe(row.canonical) : describePublishedRow(row)}`);
    }
  }
  log(
    `\n${diff.create.length} new, ${diff.update.length} changed, ${diff.unchanged.length} unchanged, ` +
      `${diff.withdraw.length} to withdraw, ${diff.suppressed.length} suppressed` +
      (diff.suppressedErrors.length ? `, ${diff.suppressedErrors.length} withdrawal(s) suppressed by a crawl error` : '') +
      (diff.stillListed.length ? `, ${diff.stillListed.length} withdrawn but still listed by the venue` : '')
  );
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.createKey) {
    createCalendarKey(KEY_FILE);
    return;
  }
  if (!args.dryRun && !args.publish) {
    console.error('refusing to do nothing: pass --dry-run to see the diff, or --publish to send it');
    process.exit(2);
  }

  // `--withdraw` names events by their `d`, which is already in
  // `published.json`; it only reads `normalised.json` to resolve a source URL
  // to the `d`s read off that page, and an absent file simply means no URL
  // can be resolved. `--resend-withdrawals` rebuilds its kind 5s from
  // `published.json` alone. Every other run has nothing to send without it.
  const normalised = readJson(args.inFile, null);
  if (!normalised && args.withdraw.length === 0 && !args.resendWithdrawals) {
    console.error(`no normalised events at ${args.inFile} — run \`npm run normalise\` first`);
    process.exit(2);
  }

  const { sk, pubkey } = loadCalendarKey(KEY_FILE);
  console.log(`calendar key: ${pubkey}`);

  const published = readJson(args.publishedFile, {});
  const denylist = readJson(DENYLIST_FILE, { venues: [], spotIds: [], sourceIds: [], events: [] });
  const isDenied = makeDenyPredicate(denylist);

  // Defence in depth for the owner's link-back rule: normalise.mjs already
  // drops a linkless event, but `state/normalised.json` is a file on disk —
  // hand-edited, or written by an older run — so publish.mjs checks again
  // right before anything is signed, rather than trusting its input blindly.
  const events = normalised?.events ?? [];
  const linked = events.filter(hasLink);
  const noLink = events.length - linked.length;
  if (noLink) console.log(`${noLink} event(s) with no link back refused at the door, never signed`);

  const relays = args.relays.length ? args.relays : CALENDAR_RELAYS;

  if (args.withdraw.length > 0) {
    await withdrawByHand(args, { published, denylist, sk, pubkey, relays, canonicals: events });
    return;
  }

  if (args.resendMissing) {
    await resendMissing(args, { linked, published, sk, relays });
    return;
  }

  if (args.resendWithdrawals) {
    await resendWithdrawals(args, { published, sk, pubkey, relays });
    return;
  }

  // Review round 6, P1: which sources' crawls errored this run —
  // `normalise.mjs` writes this alongside `events`, and a missing/old
  // `normalised.json` with no such field is read as "none", not as "every
  // source errored".
  const erroredSources = new Set(normalised?.erroredSources ?? []);
  const diff = diffAgainstPublished(linked, published, { isDenied, erroredSources });
  printDiff(diff);

  // H9: a reader that broke without erroring (a page that changed shape) looks
  // exactly like a venue cancelling everything. Most of a source's upcoming
  // calendar going at once needs the owner to say so.
  const massive = massWithdrawals(diff.withdraw, published, { today: normalised?.today ?? todayIn(Date.now(), UK_TZ) });
  if (massive.length > 0) {
    console.log('\nthis run would withdraw most of the upcoming calendar of:');
    for (const row of massive) {
      console.log(`  ${row.sourceId === '*' ? 'the whole calendar' : row.sourceId}: ${row.withdrawing} of ${row.live} upcoming`);
    }
    if (args.publish && !args.allowMassWithdraw) {
      console.error(
        'refusing to publish: check those sources still read correctly (`npm run crawl -- --source <id>`); ' +
          'if the venue really did pull them, rerun with --allow-mass-withdraw'
      );
      process.exit(2);
    }
  }

  const createdAt = Math.floor(Date.now() / 1000);
  const toSend = [...diff.create, ...diff.update].map((row) => ({
    row,
    event: sign(buildUnsignedEvent(row.canonical, createdAt), sk)
  }));

  // §18b: a venue on the denylist gets its listings withdrawn, not merely
  // stopped — anything already on the relays is deleted too.
  const suppressedIds = new Set(diff.suppressed.map((c) => c.d));
  const withdrawals = [
    ...diff.withdraw,
    ...Object.entries(published)
      .filter(([d]) => suppressedIds.has(d))
      .map(([d, entry]) => ({ d, ...entry }))
    ];
  const uniqueWithdrawals = [...new Map(withdrawals.map((w) => [w.d, w])).values()];

  const deletion =
    uniqueWithdrawals.length > 0
      ? sign(
          buildDeletion({
            addresses: uniqueWithdrawals.map((w) => addressOf(w.kind ?? 31923, pubkey, w.d)),
            kinds: uniqueWithdrawals.map((w) => w.kind ?? 31923),
            reason: 'withdrawn: no longer listed by the source, or the venue asked',
            createdAt
          }),
          sk
        )
      : null;

  if (!args.publish) {
    console.log(`\n--dry-run: ${toSend.length} signed event(s) follow; nothing sent`);
    for (const { event } of toSend) console.log(JSON.stringify(event));
    if (deletion) {
      console.log(`--dry-run: one kind ${deletion.kind} withdrawing ${uniqueWithdrawals.length} event(s)`);
      console.log(JSON.stringify(deletion));
    }
    console.log(`--dry-run: relays would have been ${relays.join(', ')}, paced ${args.pace}ms apart`);
    return;
  }

  const relayStats = {};
  const { results } = await publishAll(
    toSend.map((s) => s.event),
    relays,
    { log: (line) => console.log(line), pace: args.pace, relayStats }
  );

  let next = { ...published };
  for (const [i, { row }] of toSend.entries()) {
    const result = results[i];
    if ((result?.accepted ?? 0) === 0) continue;
    let entry = {
      fingerprint: row.fingerprint,
      kind: row.canonical.kind,
      title: row.canonical.title,
      date: row.canonical.date,
      sourceId: row.canonical.sourceId,
      publishedAt: createdAt
    };
    for (const r of result.perRelay) entry = recordRelayResult(entry, r.url, r.ok, r.reason, createdAt);
    next[row.canonical.d] = entry;
  }

  if (deletion) {
    const { results: [result] } = await publishAll([deletion], relays, { log: (line) => console.log(line), pace: args.pace, relayStats });
    // Gone only once every relay took the kind 5; otherwise kept as an
    // `auto` withdrawal for `--resend-withdrawals` (see recordAutoWithdrawal).
    if ((result?.accepted ?? 0) > 0) {
      const ds = uniqueWithdrawals.map((w) => w.d);
      next = recordAutoWithdrawal(next, ds, result.perRelay ?? [], createdAt);
      if (ds.some((d) => next[d])) {
        console.log('some relay(s) refused the withdrawal; run `--resend-withdrawals --publish` when they answer');
      }
    }
  }

  writeJsonAtomic(args.publishedFile, next, { trailingNewline: true });
  const sent = results.filter((r) => r.accepted > 0).length;
  console.log(`\npublished ${sent}/${toSend.length} event(s); ${Object.keys(next).length} live in ${args.publishedFile}`);
  if (Object.keys(relayStats).length > 0) {
    console.log('\nrelay summary:');
    for (const line of formatRelaySummary(relayStats, relays)) console.log(`  ${line}`);
  }
  if (sent < toSend.length) process.exitCode = 1;
}

/**
 * `--withdraw`: pull named listings now, and make it stick (§18i.1).
 *
 * Three things happen, in this order, and the order matters. The kind 5 goes
 * out first, because that is the part the venue asked for and the part that
 * can fail. `denylist.json` is written next (review round 6, P1 #2b — this
 * used to be written last): it is what actually stops next Sunday's run
 * reading the venue's page, finding the session still listed on it, and
 * publishing the whole thing again, and `diffAgainstPublished` itself now
 * also treats `published[d].withdrawn` as authoritative on its own (P1 #2a),
 * so the two together mean a process killed between these two writes still
 * leaves the withdrawal holding either way, rather than depending on the
 * *second* file landing before anything can go wrong. `published.json` is
 * written last, marking the entry so it stops counting as live and
 * `--resend-missing` cannot put it back.
 *
 * The denylist entry is written even when a relay refused the deletion. A
 * refusal means one relay still has a copy; it does not mean the venue
 * changed their mind, and republishing on top of a failed withdrawal would be
 * the worst of the three outcomes.
 */
async function withdrawByHand(args, { published, denylist, sk, pubkey, relays, canonicals }) {
  const { found, unmatched } = resolveWithdrawals(args.withdraw, { published, canonicals });

  for (const target of unmatched) {
    console.log(
      isSourceTarget(target)
        ? `nothing live was read off ${target} — nothing to withdraw`
        : `no live entry with d ${target} — already withdrawn, or never published`
    );
  }
  if (found.length === 0) {
    console.log('withdraw: nothing to do');
    return;
  }

  console.log(`\nwithdrawing ${found.length} event(s):`);
  for (const entry of found) console.log(`  ${describeWithdrawal(entry)}`);

  const createdAt = Math.floor(Date.now() / 1000);
  // §18i's own words for it, plus whatever the owner was told on the phone.
  // The reason travels in the deletion's content, so any relay operator or
  // client reading the kind 5 sees why rather than guessing.
  const reason = args.reason?.trim()
    ? `withdrawn at the venue's request: ${args.reason.trim()}`
    : "withdrawn at the venue's request";
  const deletion = sign(
    buildDeletion({
      addresses: found.map((w) => addressOf(w.kind ?? 31923, pubkey, w.d)),
      kinds: found.map((w) => w.kind ?? 31923),
      reason,
      createdAt
    }),
    sk
  );

  if (!args.publish) {
    console.log(`\n--dry-run: one kind ${deletion.kind} would withdraw ${found.length} event(s); nothing sent`);
    console.log(JSON.stringify(deletion));
    console.log(`--dry-run: relays would have been ${relays.join(', ')}`);
    console.log(`--dry-run: ${found.length} d(s) would be added to denylist.json's "events"`);
    return;
  }

  const relayStats = {};
  const {
    results: [result]
  } = await publishAll([deletion], relays, { log: (line) => console.log(line), pace: args.pace, relayStats });

  const ds = found.map((w) => w.d);
  let next = markWithdrawn(published, ds, { reason: args.reason?.trim() ?? '', at: createdAt });
  // Which relays actually took the *deletion*, recorded under `withdrawn` and
  // not over the entry's own relay map: that one says where the listing is,
  // this one says who has been told to drop it, and `--resend-withdrawals`
  // reads the difference. A relay that refused still has the event up.
  for (const r of result?.perRelay ?? []) {
    for (const d of ds) next[d] = recordWithdrawalResult(next[d], r.url, r.ok, r.reason, createdAt);
  }
  // Denylist first — see the function comment above (P1 #2b): this is the
  // file that actually stops a rerun republishing what was just pulled.
  writeJsonAtomic(DENYLIST_FILE, addWithdrawnEvents(denylist, ds), { indent: 2, trailingNewline: true });
  writeJsonAtomic(args.publishedFile, next, { trailingNewline: true });

  console.log('\nrelay summary:');
  for (const line of formatRelaySummary(relayStats, relays)) console.log(`  ${line}`);
  console.log(
    `\n${ds.length} event(s) withdrawn and added to denylist.json — a rerun will not republish them. ` +
      'Commit denylist.json.'
  );
  const refused = (result?.perRelay ?? []).filter((r) => !r.ok);
  if (refused.length > 0) {
    console.log(
      `${refused.length} relay(s) did not take the deletion and still have the listing up; ` +
        'the denylist entry stands, so run `--resend-withdrawals --publish` when they answer'
    );
  }
  if ((result?.accepted ?? 0) === 0) process.exitCode = 1;
}

/**
 * `--resend-withdrawals`: re-send the kind 5 for every withdrawn entry to
 * whichever relays never took it (§18i.1).
 *
 * The deletion is rebuilt from `published.json` alone -- the `d`, the kind and
 * the reason the venue gave are all in the entry -- so this run needs no crawl
 * and no `normalised.json`, which is the point: it is the morning-after tool
 * for a withdrawal one relay refused while the others took it. Without it a
 * refused withdrawal was final in the wrong direction: the entry is not live,
 * so `--resend-missing` skips it, and the listing the venue asked to have
 * pulled stayed up on that relay for good.
 */
async function resendWithdrawals(args, { published, sk, pubkey, relays }) {
  const targets = selectWithdrawalResend(published, relays);
  if (targets.length === 0) {
    console.log('resend-withdrawals: nothing to do — every withdrawal has been taken by every relay in the list');
    return;
  }

  const createdAt = Math.floor(Date.now() / 1000);
  const items = targets.map(({ d, entry, relays: missing }) => ({
    d,
    relays: missing,
    event: sign(
      buildDeletion({
        addresses: [addressOf(entry.kind ?? 31923, pubkey, d)],
        kinds: [entry.kind ?? 31923],
        reason: entry.withdrawn?.auto
          ? 'withdrawn: no longer listed by the source, or the venue asked'
          : entry.withdrawn?.reason
            ? `withdrawn at the venue's request: ${entry.withdrawn.reason}`
            : "withdrawn at the venue's request",
        createdAt
      }),
      sk
    )
  }));

  console.log(`resend-withdrawals: ${items.length} deletion(s) to (re)send`);
  for (const { d, relays: missing } of items) console.log(`  ${d} → ${missing.join(', ')}`);

  if (!args.publish) {
    console.log(`--dry-run: would resend, paced ${args.pace}ms apart; nothing sent`);
    return;
  }

  const relayStats = {};
  const { results } = await publishResend(items, { log: (line) => console.log(line), pace: args.pace, relayStats });

  const next = { ...published };
  for (const { d, perRelay } of results) {
    for (const r of perRelay) next[d] = recordWithdrawalResult(next[d], r.url, r.ok, r.reason, createdAt);
  }
  writeJsonAtomic(args.publishedFile, next, { trailingNewline: true });

  console.log('\nrelay summary:');
  for (const line of formatRelaySummary(relayStats, relays)) console.log(`  ${line}`);
  const stillRefused = results.filter((r) => r.perRelay.some((x) => !x.ok)).length;
  if (stillRefused > 0) {
    console.log(`${stillRefused} withdrawal(s) still refused by at least one relay; run it again when they answer`);
    process.exitCode = 1;
  }
}

/**
 * `--resend-missing`: for every live entry in `published`, re-send to each
 * relay whose record is absent or `ok: false` — re-signed from the current
 * `state/normalised.json` (same `d`, a fresh `created_at`; NIP-52 events are
 * addressable, so a relay that already has an old copy replaces it). An
 * entry whose event has since dropped out of `normalised.json` (its window
 * passed, the source stopped listing it) is skipped: there is nothing left
 * to sign, and it will be withdrawn by a normal `--publish` run instead.
 */
async function resendMissing(args, { linked, published, sk, relays }) {
  const byD = new Map(linked.map((c) => [c.d, c]));
  const targets = selectResend(published, relays);
  if (targets.length === 0) {
    console.log('resend-missing: nothing to do — every live entry already has every relay in the list');
    return;
  }

  const createdAt = Math.floor(Date.now() / 1000);
  const items = [];
  let skipped = 0;
  for (const { d, relays: missing } of targets) {
    const canonical = byD.get(d);
    if (!canonical) {
      skipped++;
      continue;
    }
    items.push({ d, relays: missing, event: sign(buildUnsignedEvent(canonical, createdAt), sk) });
  }
  const relayCount = new Set(items.flatMap((i) => i.relays)).size;
  console.log(
    `resend-missing: ${items.length} event(s) to (re)send across ${relayCount} relay(s)` +
      (skipped ? `; ${skipped} skipped — no longer in ${args.inFile}` : '')
  );

  if (!args.publish) {
    console.log(`--dry-run: would resend, paced ${args.pace}ms apart; nothing sent`);
    for (const { d, relays: missing } of items) console.log(`  ${d} → ${missing.join(', ')}`);
    return;
  }

  const relayStats = {};
  const { results } = await publishResend(items, { log: (line) => console.log(line), pace: args.pace, relayStats });

  const next = { ...published };
  for (const { d, perRelay } of results) {
    let entry = next[d];
    for (const r of perRelay) entry = recordRelayResult(entry, r.url, r.ok, r.reason, createdAt);
    next[d] = entry;
  }
  writeJsonAtomic(args.publishedFile, next, { trailingNewline: true });

  console.log('\nrelay summary:');
  for (const line of formatRelaySummary(relayStats, relays)) console.log(`  ${line}`);
}

if (process.argv[1] && import.meta.url === `file://${process.argv[1]}`) {
  main().catch((err) => {
    console.error(err.stack ?? err.message);
    process.exit(1);
  });
}
