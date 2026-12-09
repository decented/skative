// `--withdraw`: pulling a listing in a minute, decisions v0.2 §18i.1.
//
// §18i's first piece: "the owner pulls one event in a minute when a venue
// asks. Sends the kind 5 deletion and records it so a rerun does not
// republish it (a per-event denylist entry)."
//
// Everything here is pure — which entries to pull, what the published map
// looks like afterwards, what goes into the denylist — because the part that
// needs a socket is `nostr.mjs`'s and the part that needs a clock is
// `publish.mjs`'s. The whole point of the feature is that it runs correctly
// on the first try at the moment somebody is on the phone asking, so its
// decisions are testable without either.

import { isLive, recordWithdrawalResult } from './relays.mjs';

/**
 * Whether a `--withdraw` argument names a page rather than one event.
 *
 * A `d` is `<source>:<venue>:<slug>:<date>` and never carries a scheme, so
 * the two cannot be confused: anything that starts http(s):// is a source URL
 * and means "everything read off this page".
 */
export function isSourceTarget(target) {
  return /^https?:\/\//i.test(String(target ?? '').trim());
}

/**
 * Two URLs compared the way a person means them.
 *
 * A venue reads their own events page URL off their browser bar and it comes
 * with or without a trailing slash and with or without the case they typed;
 * the host is case-insensitive by the standard and the path is not, so only
 * the host is folded. The query and fragment are kept: `?category=jams` is a
 * different page's worth of events from the bare one.
 */
export function sameSource(a, b) {
  const norm = (value) => {
    const raw = String(value ?? '').trim();
    if (!raw) return '';
    try {
      const url = new URL(raw);
      const path = url.pathname.replace(/\/+$/, '');
      return `${url.protocol}//${url.host.toLowerCase()}${path}${url.search}${url.hash}`;
    } catch {
      return raw.replace(/\/+$/, '');
    }
  };
  const left = norm(a);
  return left !== '' && left === norm(b);
}

/**
 * Which published entries a list of `--withdraw` arguments names.
 *
 * A `d` names one entry. A source URL names every **live** entry whose
 * canonical event carries that `source` — read from `state/normalised.json`,
 * because `published.json` records the source *adapter's* id and not the page
 * the event was read off, and the page is what a venue asks about.
 *
 * Already-withdrawn entries are left out of both: a second kind 5 for
 * something already pulled is noise on three relays and tells the owner
 * nothing. Anything that matches nothing comes back in `unmatched` rather
 * than being silently dropped, because "we withdrew it" and "we could not
 * find it" are the two answers the venue is waiting on and they are not the
 * same.
 */
export function resolveWithdrawals(targets, { published = {}, canonicals = [] } = {}) {
  const found = new Map();
  const unmatched = [];
  const bySource = new Map();
  for (const canonical of canonicals) {
    if (!canonical?.source || !canonical?.d) continue;
    bySource.set(canonical.d, canonical.source);
  }

  for (const target of targets) {
    const wanted = String(target ?? '').trim();
    if (!wanted) continue;
    let matched = 0;
    for (const [d, entry] of Object.entries(published)) {
      if (!isLive(entry)) continue;
      const hit = isSourceTarget(wanted) ? sameSource(wanted, bySource.get(d)) : d === wanted;
      if (!hit) continue;
      found.set(d, { d, ...entry, matchedBy: wanted });
      matched++;
    }
    if (matched === 0) unmatched.push(wanted);
  }

  return { found: [...found.values()], unmatched };
}

/**
 * The published map with these `d`s recorded as withdrawn.
 *
 * Kept rather than deleted, which is the difference between this and the
 * withdrawal a normal run does. A normal run withdraws what the source
 * stopped listing, and if the source lists it again next week it should come
 * back. A venue asking for a listing to be pulled is the opposite: the record
 * that it was pulled, when, and why is what stops a rerun quietly putting it
 * back, and is what the owner reads when the venue asks again in a month.
 *
 * [isLive] reads `withdrawn` and says no, so `--resend-missing` skips these
 * too — a resend is for a relay that never took a live event, and this one is
 * not live any more.
 */
export function markWithdrawn(published, ds, { reason = '', at }) {
  const next = { ...published };
  for (const d of ds) {
    const entry = next[d];
    if (!entry) continue;
    next[d] = { ...entry, withdrawn: { at, reason } };
  }
  return next;
}

/**
 * The published map after an ordinary run's own kind 5 (the source stopped
 * listing these `d`s) reached the relays in `perRelay`.
 *
 * Every relay took it: the entries go, as they always did. Any relay refused
 * it: the entries stay, marked `withdrawn.auto` with the per-relay results, so
 * `--resend-withdrawals` goes back to the relays that still have the listing
 * up. Deleting them on the first acceptance (the old rule) forgot the refusing
 * relays for good. `auto` keeps the venue in charge: `diffAgainstPublished`
 * republishes such an entry if the venue lists it again, where a hand
 * withdrawal holds.
 */
export function recordAutoWithdrawal(published, ds, perRelay, at) {
  const next = { ...published };
  const allTook = perRelay.length > 0 && perRelay.every((r) => r.ok);
  for (const d of ds) {
    if (!next[d]) continue;
    if (allTook) {
      delete next[d];
      continue;
    }
    let entry = { ...next[d], withdrawn: { at, reason: '', auto: true } };
    for (const r of perRelay) entry = recordWithdrawalResult(entry, r.url, r.ok, r.reason, at);
    next[d] = entry;
  }
  return next;
}

/**
 * The denylist with these `d`s in its per-event section (§18i.1).
 *
 * A section of its own rather than a venue name or a source id, because this
 * is the smallest thing a venue ever asks for: one Saturday's jam is off, not
 * the venue's whole listing. Sorted and deduplicated so a file two withdrawals
 * apart has a readable diff.
 */
export function addWithdrawnEvents(denylist, ds) {
  const existing = Array.isArray(denylist?.events) ? denylist.events : [];
  const events = [...new Set([...existing, ...ds].map((d) => String(d).trim()).filter(Boolean))].sort();
  return { ...denylist, events };
}

/** One line per pulled event, for the summary the owner reads back down the phone. */
export function describeWithdrawal(entry) {
  const bits = [entry.d];
  if (entry.title) bits.push(`— ${entry.title}`);
  if (entry.date) bits.push(`(${entry.date})`);
  return bits.join(' ');
}
