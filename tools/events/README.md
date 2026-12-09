# `tools/events` — the Skative events calendar

Crawls UK skate, scooter and BMX events from venues' own public pages, turns
them into NIP-52 calendar events, and publishes them to the relays signed by a
dedicated **calendar key**. It runs on the owner's laptop, by hand once a week, until there
is a server.

This is decisions v0.2 **§18** — read §18a (the three tags added to §13's
events), §18b (the calendar key and ranking), §18c (this tool) and §18g
("forgiveness over permission", 2026-09-09, the current etiquette) before
changing anything here. §13 has the event model and §12 the spot model the
venue matcher works against.

Node 22. One runtime dependency, `nostr-tools`, as in `tools/release` — plus
`playwright`, a second exception: see **The `browser` adapter** below. An
`ANTHROPIC_API_KEY` in the environment enables one extra adapter and is
optional.

---

## Why it exists

The Events tab in §13 starts empty and fills only from riders and owners.
Nobody aggregates UK skate, scooter and BMX events in one place: Skateboard GB
lists comps, parks and shops each list their own, and beginners' nights and
women's nights live on a park's timetable page and nowhere else. A populated
calendar is the first thing in the app that is useful to a rider with no
friends on it yet.

**Nothing this tool publishes is a claim about a venue.** It is a listing with
a link back to the page it came from. A venue may claim its spot (§12) and
publish its own events, which then rank above these; or ask for its listings
to be withdrawn, which is what `denylist.json` is for.

---

## Etiquette (§18c, revised §18g) — the rules this tool will not break

These are enforced in code, not in a policy document. If you change any of
them, you are changing §18c or §18g.

§18g, "forgiveness over permission", is the owner's decision (2026-09-09)
that replaced the consent gate this section used to describe: "why would
they not want to be added? Forgiveness over permission, that is skate
culture." Two things follow from it, and everything below is written to
match:

- **Read what is public, however it is rendered.** A JavaScript-only page, a
  booking widget, a bot challenge in front of a public page: the browser
  adapter (below) reads them all. `consent` on a source (§18f) stays as a
  **record** of who said yes and when — it no longer gates anything, and
  `crawl.mjs` still prints it beside a consenting source on every run.
- **`robots.txt` is still honoured**, including a `Crawl-delay`, but only two
  groups matter any more: `*`, and one that actually names
  `SkativeCalendar`. A robots.txt naming `ClaudeBot`, `anthropic-ai`, `GPTBot`
  or a sibling used to be read as a refusal of this whole class of agent even
  though our own token was never in the file; that reading is retired. A
  rule about AI-training crawlers is not a rule about an events index with a
  link back, and `fetch.mjs`'s `isAllowed` no longer treats it as ours —
  `robotsGroupFor` looks only for a group whose token our own User-Agent
  actually contains (which a literal `SkativeCalendar` group always is) and
  falls back to `*`. A plain `*` `Disallow` still applies to everyone,
  us included.
- **One request per second per host**, across the whole run.
- **A User-Agent that names the tool and how it behaves**:

  ```
  SkativeCalendar/0.1 (UK skate, scooter and BMX events calendar; polite: robots honoured, 1 request/s)
  ```

  Deliberately **not** the repository URL. The repo is private, so a link to it
  would be a 404 to every sysadmin who followed it and a leak of the project's
  existence to every one who did not. What is useful in a server log is what
  the thing is and whether it is behaving.

  Set `SKATIVE_CALENDAR_CONTACT` to append `; contact <value>` — an email or a
  page. Nominatim's usage policy asks for a contact, so set it before a run
  that geocodes much:

  ```sh
  SKATIVE_CALENDAR_CONTACT=you@example.com npm run crawl
  ```
- **Conditional requests**: `ETag` / `If-Modified-Since`, cached under
  `state/http/`. A 304 costs the server nothing and reuses the last body.
- **At most three pages per source per run**, unless the adapter paginates by
  design (the Events Calendar REST route does, and says so).
- **A ticket is not an event.** A venue that sells a rider pass and a
  spectator pass for the same evening has one event and two products. They are
  folded into one, keeping the rider-facing title, carrying every product URL
  in `r` and every price in a repeatable `price` tag.
- **Facts are copied; prose is not.** Titles, dates, places, prices and the
  link are facts. Descriptions are truncated to a summary of at most 300
  characters — link included.
- **No link, no publish.** Every aggregated event carries a link back — that
  is the whole basis for "facts only with a link back" above — so
  `normalise.mjs` and, again, `publish.mjs` (defence in depth: the second
  file's input is a JSON file on disk, not something to trust blindly) both
  drop an event with neither a `source` nor any `r` url, counted and printed
  rather than silently vanishing. `source` is the page the event was read
  from (a venue's own events page, when the event has no page of its own);
  the first `r` is meant to be the most specific page or booking link.
  `lib/canonical.mjs`'s `hasLink` is the one predicate both files call.
- **The wire `content` says to double-check it.** The same 300-character
  summary, plus a final line: `Double-check <host> for confirmation and
  details: <source url>`. It is in `content`, not only a tag, so any Nostr
  calendar client showing the event's own description shows the reminder
  too — this crawler is an index with a link back, never the source of
  truth, and the wire says so on every event.
- **No phone numbers or email addresses, ever.** A venue's own contact
  block is not a fact this crawler carries onward. `lib/text.mjs`'s
  `stripContactDetails` runs over the title, summary and description of
  every event before anything is published; an organiser's *name* is left
  alone, and survives when it is part of the event's own title. `normalise`
  prints how many matches a run stripped.
- **Eventbrite and Facebook: official APIs or not at all.** Eventbrite
  withdrew its public cross-organizer search endpoint in 2019; what is left
  reads one organizer at a time with that organizer's token. There is no
  adapter, and adding one means an arrangement, not a scraper.
- **Login-walled sites and LiveHeats stay out** (§18g). Facebook and
  Instagram events are behind a login and are not read; LiveHeats' terms
  forbid bulk reads.
- **Nominatim**: one request per second, the same User-Agent, `countrycodes=gb`,
  and every answer cached in `venues.json` so a venue is looked up once ever.

---

## Consent (§18f, downgraded to a record by §18g)

§18f's second door: "a machine-readable pointer in the venue's own
`/.well-known/skative.json`… or, until claiming is common, a URL the venue
tells the owner once. Either is consent, recorded on the source entry
(`consent: { by, on, how }`)…"

```js
consent: {
  by: 'the manager, by email',      // who said yes
  on: '2026-09-15',                 // when
  how: 'email',                     // 'email' | 'in person' | 'well-known' | 'robots allow'
  note: 'optional — anything worth remembering about the ask'
}
```

§18f went on to say consent "resolves both the etiquette question and the
database-right question, because the right is the venue's to license" —
§18g changes the first half of that. It used to skip the **named-agent
refusal** for that host: a robots.txt naming `ClaudeBot`, `anthropic-ai` or a
sibling no longer blocked a consenting source. Now that that refusal itself
is retired for everyone — §18g reads it as a rule about AI-training
crawlers, not about this tool — there is nothing left for `consent` to skip,
and it is not threaded into `fetch.mjs`'s calls at all any more.

What `consent` still does:

- It is a **record**, printed by `crawl.mjs` beside a consenting source on
  every run (`consent: <how> <on>`) — worth keeping, because a handful of
  sources (`flo-derby`, most notably) really were asked, and that is worth
  remembering even though nothing in the code checks it before running.
- `validateSources` still checks its shape when present: `by`, `on`
  (`YYYY-MM-DD`) and `how` (one of the four words above) are all required.
- A venue's own robots.txt `Allow: SkativeCalendar` is still `how: 'robots
  allow'` in spirit and is still honoured on its own terms — a group that
  actually names `SkativeCalendar` beats `*`, consent record or not.

---

## How to run it

```sh
cd tools/events
npm install

npm test                       # every pure function, from fixtures; no network

npm run crawl                  # every enabled source → state/raw/<id>.json
npm run crawl -- --source unit23
npm run normalise              # state/raw/*.json → state/normalised.json
npm run normalise -- --no-geocode      # offline: no Nominatim look-ups

node publish.mjs --dry-run     # prints the diff and the signed events; sends nothing
npm run publish -- --publish   # signs and sends

# a venue rings: pull one listing now (§18i)
node publish.mjs --withdraw <d|source url> … --reason "…" --publish
```

`publish.mjs` refuses to run with neither `--dry-run` nor `--publish`: doing
nothing quietly is the one behaviour a publishing tool must not have. It also
refuses both at once, and a `published.json` or `denylist.json` that is there
but does not parse (it used to be read as empty).

Useful extras: `--relay wss://…` (repeatable) overrides the relay set;
`--today YYYY-MM-DD` on `normalise` pins the window for a reproducible run;
`--include-disabled` on `crawl` visits the off sources too, which is how you
check whether a blocked site has changed its mind.

### Pacing, backoff and `--resend-missing`

Observed 2026-09-09: a 312-event `--publish` sent everything to
`relay.trotters.cc`, our own relay, but the two public relays rate-limited the
burst — nos.lol took 210, relay.damus.io took 5 — and `publish.mjs` printed
"1/3 relay(s)" on every line without saying why, because `state/published.json`
only ever recorded "some relay took it". A rerun then saw every one of those
312 as already live and never went back for the relays that had refused them.

Two things fixed that:

- **Pacing.** `--pace <ms>` (default 350) is the gap `publishAll` and
  `publishResend` leave between one event and the next. And when an OK frame
  refuses with a rate-limit reason (NIP-01's `rate-limited:` prefix, or a
  plain-English "slow down"/"too fast"/"rate limit"), `nostr.mjs` backs off
  and retries in place — 5s then once more, 20s then once more — before
  giving up on that relay for that event and moving on. A run prints a
  one-line summary per relay when it finishes: accepted, refused (broken
  down by reason) and timed out.
- **Per-relay bookkeeping.** Every entry in `state/published.json` now
  carries `relays: { "<url>": { ok, at } | { ok: false, reason, at } }`
  alongside the fingerprint — which relays actually confirmed it, not just
  whether *a* relay did. An entry from before this change has no `relays`
  map at all; it counts as live (that was always true — its presence in the
  file meant some relay took it) but every relay on it counts as unknown
  until it is touched again, either by a normal republish or by:

  ```sh
  node publish.mjs --resend-missing --publish
  ```

  For every live entry, this re-signs its event from the current
  `state/normalised.json` (same `d`, a fresh `created_at` — NIP-52 events
  are addressable, so a relay that already has a copy replaces it) and sends
  it only to the relays whose record is absent or `ok: false`, at the same
  pace and backoff as a normal publish. `--relay` still narrows which relays
  are considered. An entry whose event has since dropped out of
  `normalised.json` — its window passed, the source stopped listing it — is
  skipped and counted; there is nothing left to sign, and a normal
  `--publish` run will withdraw it in the usual way. `--dry-run` lists what
  it would resend, and where, without sending anything.

### State

Everything under `state/` is derived and is not committed:

| path | what |
|---|---|
| `state/http/` | the conditional-request cache, one JSON file per URL |
| `state/raw/<id>.json` | what each source said this run, plus its errors |
| `state/normalised.json` | canonical events, after matching and expansion |
| `state/published.json` | `d` → fingerprint of what is live, for the diff, plus which relays confirmed it |

`venues.json` and `denylist.json` *are* committed: the first is a geocode
cache worth keeping, the second is a promise to venues that survives reruns.

---

## The key ceremony (§18b)

The calendar key is separate from the release key (§8) and the project key
(§13a), because it lives on a laptop that runs a crawler and must be rotatable
without a release.

The ceremony ran on 2026-09-08; the key is pinned as `CALENDAR_PUBKEY_HEX` in
`SkativeCalendar.kt` and in `nostr.mjs`, and every `publish.mjs` run refuses
any other key. A missing `~/.skative-calendar/calendar-key.hex` stops the run
(restore it from backup) instead of quietly making a new one.

1. Run `node publish.mjs --create-key`. It generates a key — directory `0700`,
   file `0600`, never over an existing one — prints the pubkey in hex and as
   an npub, and signs and sends nothing. **The secret is never printed.**
2. Paste the hex pubkey into `CALENDAR_PUBKEY_HEX` in
   `protocol/src/main/kotlin/dev/forgesworn/skative/protocol/SkativeCalendar.kt`
   and in `tools/events/nostr.mjs`.
3. Commit both and ship. The app then names this author "Skative
   calendar" and ranks it per §18b: verified owner of the spot first, then
   friends, then the calendar key, then anyone.

To rotate: withdraw what matters with the old key first, move the old file
aside, then run the steps above. The old events stay on the relays under the
old key until they age out.

`SKATIVE_CALENDAR_KEY_FILE` overrides the path, which is how the tests and a
second machine avoid touching the real key.

---

## Running it (weekly, by hand)

The owner runs it by hand, once a week, Sunday evening: parks have posted the
coming week's sessions by then and weekend comps have been announced. The
window is eight weeks ahead, so a weekly run always overlaps seven weeks with
the last one and nothing falls off the end. A run takes ten to fifteen minutes,
most of it the browser sources stepping through their calendars at one page a
second.

```sh
cd <repo>/tools/events
npm run crawl
npm run normalise          # read the diff it prints before the next step
npm run publish -- --publish
```

A run is idempotent: the diff is a sha256 over each event's tags and content,
so a week where no venue changed anything sends nothing at all, and a session
a venue removed is withdrawn. Skip a week if you are away; the worst case is a
stale session, and every listing already says to double-check the venue's
site. To see what would go out without sending it:

```sh
node publish.mjs --dry-run
```

### Pulling a listing at the last minute (§18i)

A venue rings on the Saturday morning: the jam is off, the coach is ill, the
park has flooded. The weekly run would not notice until the next Sunday, and
the double-check line on every listing is the only thing covering the gap. So:

```sh
node publish.mjs --withdraw unit23:unit23:womens:2026-09-13 --reason "coach off sick" --publish
```

That sends one kind 5 deletion naming the event's address, records the `d` in
`state/published.json` as `withdrawn` (with the reason and the time, kept
rather than deleted so there is a record of what was pulled and why), and adds
the `d` to `denylist.json`'s `events` list so next Sunday's run does not read
the venue's page, find the session still on it, and publish it all over again.
Commit `denylist.json` afterwards; that is the part that survives.

It takes as many events as you like, and a **source URL** stands for every
live event read off that page — which is what a venue means when they say
"take our listings down":

```sh
# three occurrences by name
node publish.mjs --withdraw a:b:c:2026-09-13 a:b:d:2026-09-13 a:b:e:2026-09-13 --publish

# everything read off one page
node publish.mjs --withdraw https://unit23.co.uk/whats-on --publish
```

A URL is told from a `d` by its scheme: a `d` is
`<source>:<venue>:<slug>:<date>` and never carries one. Resolving a URL reads
`state/normalised.json`, because `published.json` records the source
*adapter's* id and not the page an event was read off; a `d` needs neither.
Anything that matches nothing is named rather than silently ignored — "we
withdrew it" and "we could not find it" are the two answers the venue is
waiting on and they are not the same.

`--dry-run` prints the signed deletion and what would be denylisted without
sending anything. If a relay refuses the deletion the denylist entry is still
written, on purpose: a refusal means one relay still holds a copy, not that
the venue changed their mind, and republishing on top of a failed withdrawal
would be the worst of the three outcomes. Run it again when that relay
answers.

Withdrawn entries stop counting as live, so `--resend-missing` will not put
one back and the weekly diff does not send a second deletion for it every
week for ever.

**A source whose crawl fails keeps last run's events, rather than losing them
(review round 6, P1).** A timeout, a TLS blip or any other thrown error used
to come back as an empty event list, which the diff read as "this venue now
lists nothing" and withdrew every one of its live events — a kind 5 for real
sessions nobody cancelled. `crawl.mjs` now keeps the previous run's events
(with the new error recorded beside them) instead of overwriting them, and
`publish.mjs`'s diff prints that source's previously-published entries under
their own heading, `withdrawals suppressed — the source's crawl failed this
run`, rather than withdrawing them.

**A crawl that read nothing is an error too.** An HTTP error, robots, a spent
page budget or a browser that would not load used to come back from the
adapter as an empty list with a note, not a thrown error. `crawlSource` now
counts every page that came back without a body (and adapters count their own
non-fetch reads as `unread`): an empty result with any unread page is
recorded as the source's error. `normalise.mjs` refuses a missing or empty
`--in` directory rather than writing an empty calendar. Last, a `--publish`
that would withdraw most of a source's upcoming listings (at least three and
more than half) stops and names the source; rerun with
`--allow-mass-withdraw` if the venue really did pull them.

**A run's own withdrawal is kept until every relay has it.** One relay
accepting the kind 5 used to drop the entries from `published.json`, so the
relays that refused it were never told. Now they stay, marked
`withdrawn.auto`, for `--resend-withdrawals`; a venue listing one again gets
it republished as usual.

**A withdrawn `d` that reappears on the venue's own page is reported, not
recreated (review round 6, P1).** `--withdraw`'s `withdrawn` flag on
`published.json` is now authoritative on its own, regardless of what a run's
crawl saw, so a venue that never actually took a session down (a phoned-in
cancellation the site was not edited for) does not get it silently
republished. The diff prints it under `withdrawn, still listed by the
venue` instead. `denylist.json` — the file that actually stops the
recreation — is also written before `published.json` now, and every state
write in this pipeline goes through the atomic temp-file-and-rename pattern
`tools/verify/ledger.mjs` already used, so a crash mid-write can no longer
leave one of these files truncated.

The other two parts of §18i are in the app, not here: a **verified owner of
the spot** (§12) can publish a kind 31000 attestation, `type` =
`dev.skative:cancelled`, `a` = the event's address, and the app shows the
aggregated listing struck through with "Cancelled by the venue" without
touching the crawler's signature. Riders never cancel anything.

---

## The denylist

`denylist.json`:

```json
{
  "venues": ["Some Skatepark"],
  "spotIds": ["osm:way:123"],
  "sourceIds": ["slamcity"],
  "events": ["unit23:unit23:womens:2026-09-13"]
}
```

A venue named here is never published, and anything already published under it
is **withdrawn with a kind 5 deletion** on the next run. Names are compared
case- and punctuation-insensitively, so "Some Skatepark" catches "Some
Skatepark!" and "some  skatepark". Add the venue the same day they ask; the
file survives reruns and is committed.

`events` is §18i's narrowest section: one occurrence's `d`, written by
`--withdraw` above. Use it when a venue pulls one Saturday rather than
everything they run — the other three sections would take the whole venue
down with it.

To stop a whole source instead, set `enabled: false` on it in
`sources/index.mjs` and write the reason next to it.

---

## Someone sent a link (§18f)

§18f's third door, read as a door of its own rather than a full registry
entry: an organiser emails, DMs or hands the owner a URL for one event —
their own page, an Eventbrite listing, whatever they have — and it goes in
`inbox.json` rather than through the ceremony a proper source gets.

```json
{ "url": "https://example.co.uk/events/winter-jam", "addedOn": "2026-09-15", "from": "the organiser, by email", "note": "optional" }
```

Add one by hand to the `urls` array. From there it runs itself:

1. **`crawl.mjs`** fetches every url in `inbox.json` — robots.txt and the
   rate limit exactly as any registered source — and stores what it got,
   fetched or not, under `state/raw/inbox.json`. It is not run through an
   adapter here: there is no listing shape to extract, only one page.
2. **`normalise.mjs`** reads each entry's page back through the **JSON-LD**
   adapter first (an organiser's own page is still a structured page when it
   has one), then the **LLM** adapter when `ANTHROPIC_API_KEY` is set, else
   it logs `needs ANTHROPIC_API_KEY` and leaves that entry for the next run
   that has a key. Whatever comes out joins the same pipeline every other
   source's raw events go through — venue matching, classification, the
   window — with `source: 'inbox'` and `sourceUrl` the organiser's own link,
   so the app shows it as "Listed from example.co.uk" like anything else.
3. **Pruning.** Once `normalise.mjs` can see an entry's own event has
   passed, the entry is removed from `inbox.json` with a printed line — an
   entry that yielded nothing this run (no key, an unparseable page) is left
   alone, because finding nothing is not evidence the event is over.

`inbox.json` is committed, the same as `denylist.json` and `venues.json`: it
is a short-lived to-do list, not derived state.

---

## How it fits together

```
sources/index.mjs   the registry: one row per venue or feed
   ↓
crawl.mjs           runs each source's adapter through fetch.mjs
   ↓  state/raw/<id>.json          raw events: what the page said
normalise.mjs       venue matching, series expansion, classification
   ↓  state/normalised.json        canonical events: what we will publish
publish.mjs         diff, sign with the calendar key, send, withdraw
   ↓  state/published.json
```

Every rule lives in a pure function under `lib/`, and every one of them has a
test. `fetch.mjs`, `crawl.mjs`, `normalise.mjs` and `publish.mjs` are the only
files that touch the network or the disk.

- `lib/text.mjs` — entities, tag stripping, slugs, the 300-character summary,
  and `stripContactDetails` (a phone number or email never reaches title,
  summary or content)
- `lib/dates.mjs` — UK dates and times, and Europe/London without a tz library
- `lib/ical.mjs` — RFC 5545 reading and RRULE expansion
- `lib/html.mjs` — JSON-LD extraction and block-by-class slicing
- `lib/raw-event.mjs` — **the** validator, which every adapter's output passes
- `lib/classify.mjs` — §18c's keyword tables for sport, type and audience,
  and the age rule: a cap ("5 & Under", "U13") means kids, a floor means adults
  only once it is high enough to ("16+"), and "Ages 5+" means neither
- `lib/venues.mjs` — name similarity, distance, postcodes, Nominatim reading
- `lib/canonical.mjs` — raw → canonical, the window, the `d` and `series` ids,
  the wire `content`'s "Double-check…" line, and `hasLink` (no link, no publish)
- `lib/tags.mjs` — NIP-52 tags, the fingerprint, the diff
- `lib/relays.mjs` — the rate-limit backoff decision, the `--resend-missing`
  selection, the per-relay summary, and `published.json`'s per-relay bookkeeping
- `nostr.mjs` — the calendar key, signing, relay publishing, kind 5 deletions

`nostr.mjs` is a near-verbatim port of the key bootstrap and `publishToRelay`
from `tools/release/publish-release.mjs`; those are not exported there and
`tools/release` was not this change's to edit.

---

## The adapters, in §18c's order of preference

| adapter | when |
|---|---|
| `jsonld` | the page carries schema.org `Event` — the venue publishing its own facts |
| `ical` | an iCal feed, RRULE expanded over the window |
| `tribe` | WordPress **The Events Calendar** at `/wp-json/tribe/events/v1/events` |
| `rss` | a blog feed. Only items whose own words name a future date; always low confidence |
| `html` | a per-source CSS/regex extractor, driven entirely by config |
| `sitemap` | a sitemap of individual event pages, each read as `html` with `item: { whole: true }` |
| `pdf` | `pdftotext -layout`, then a per-source `rows` config — see below |
| `llm` | last resort, where nothing structured exists at all |
| `browser` | a real, headless Chromium, for a page rendered client-side or one that answers plain HTTP with a bot challenge — see below |

Confidence — `structured`, `html`, `inferred` — is carried through to
normalisation, where two adapters that saw the same event are deduplicated in
favour of the better-evidenced one.

**Cross-source duplicates are folded too (review round 6, P2).** The dedup
above was for one source producing the same event twice; two *different*
enabled sources for the same venue (a booking widget and its own blog, say)
used to publish the same comp or closure under two unrelated `d`s, because
`d` embeds the source id and so can never collide across sources. A second
pass, `foldCrossSourceDuplicates` in `lib/canonical.mjs`, now keys on place
(the spot id, or the geohash to 6 characters) and a slugified title, folding
to the higher-confidence copy and printing each fold as it happens. A pair
with no place to anchor on is always left alone — folding two same-titled
events at an unresolved venue risks merging genuinely different ones — and
a `d` already live on the relays always wins regardless of confidence, so a
better-evidenced source turning up later never withdraws something real.

### The `pdf` adapter (§18f)

The XC's skatepark timetable exists only as a PDF, and it is not a PDF of
prose or a table — it is a *graphic*, a wheel with one spoke per day —
so `pdftotext -layout` reconstructs column positions, not reading order, and
a day's two sessions can interleave with its neighbour's on the page. Rather
than un-jumble that with a cleverer regex, `sources/index.mjs`'s config
states each session directly, the way a human reading the timetable once
would write it down:

```js
config: {
  url: 'https://thexc.co.uk/wp-content/uploads/2026/06/Skatepark-Timetable.pdf',
  effectiveFrom: '2026-06-01',   // printed on the timetable itself
  rows: [
    { day: 'TU', start: '18:00', end: '22:00', title: 'Skateboard Only Night', match: 'Only Night' },
    // a rotation: one slot, four titles, each its own week of the cycle
    { day: 'FR', start: '18:00', end: '22:00', title: 'Girls Night', match: 'Girls Night', period: 28, phase: 0 },
    { day: 'FR', start: '18:00', end: '22:00', title: 'General Session', match: 'General', period: 28, phase: 1 }
    // …
  ]
}
```

- **`match`** (default: the row's own `title`) is checked against the
  extracted text before the row is published — a row whose text has left the
  PDF is skipped with a note, the same spirit as `html`'s "the item selector
  matched nothing".
- **`period` and `phase`, in §18f's own names.** `period` (days, default 7)
  is the whole cycle a row recurs on — a plain weekly row needs neither field
  at all. `phase` (0-based weeks, default 0) is which week of that cycle the
  row's *first* occurrence falls in: a plain row's first occurrence is the
  first `day` on or after `effectiveFrom`; a rotation row's is that plus
  `phase` weeks. `period` is the field `lib/canonical.mjs`'s
  `occurrenceDates` actually expands, and it is a general mechanism — `html`
  and `llm` configs can carry it too — while `phase` only ever decides one
  row's own `startDate`, once, here. Two rows sharing a day, time and title
  (The XC's "General Session", weeks 2 and 4) share a series on purpose: the
  app sees one session running a fortnight apart, not two.
- **Shells out via `child_process.execFile`** (`pdftotext -layout - -`, PDF
  bytes over stdin, no temp file), and skips the source with a clear line —
  `pdftotext not found — install poppler-utils to read…` — if the binary
  is not on the machine running the crawl. Debian/Ubuntu: `apt install
  poppler-utils`; the tool does not install it for you.

### The `sitemap` adapter (§18f, §18g)

Skateboard GB's event pages carry no `schema.org/Event` and the WordPress
REST route now 404s, but `event-sitemap.xml` lists every event page's URL.
This adapter reads the sitemap (`config.sitemapUrl`, optionally filtered by
`config.urlPattern` and capped by `config.limit`), then fetches each URL and
reads it exactly the way `html` reads a listing card — `config.item` is
forced to `{ whole: true }`, so the whole page is the one block a listing
adapter would otherwise slice into many. Each page fetch is `paginated:
true`: §18c's three-page-per-run budget is "unless the adapter paginates by
design, and says so", and a sitemap of many events is exactly that.

`config.sitemapOrder: 'lastmod-desc'` sorts by each `<url>` entry's own
`<lastmod>` before `limit` is applied, newest first, rather than the
sitemap's own document order — the nearest thing to "newest/soonest first"
(§18f) available without fetching every page just to read its date.

`config.fetchVia: 'browser'` (§18g) is Skateboard GB's own setting: a
Cloudflare challenge has been seen to answer plain HTTP to this host, and a
real browser always passes it, so both the sitemap and every event page are
read through `adapters/browser.mjs`'s `fetchPagesViaBrowser` instead of
`fetch.mjs`'s `Fetcher`. That has a real cost — browser requests bypass
`state/http/`'s conditional-request cache, so a rerun cannot yet ask "only
what changed", the way a plain-HTTP source can via `ETag`/`If-Modified-Since`
— and §18f's own brief names the fallback for exactly this case: "otherwise
cap at 40 and note it." `limit: 40` is that cap, not the ~60 a rerun with a
working cache would have earned; teaching the browser path to read and write
`state/http/` itself is future work, not done here.

### The `browser` adapter (§18f, opened wider by §18g)

Some venues' timetables render only in the browser: Wix Bookings (Flo
Skatepark, Derby), a Roller widget (Graystone, F51), a bespoke ASP.NET
postback grid (Asylum), or a page that answers plain HTTP with a Cloudflare
challenge (Skateboard GB, British Cycling). Plain HTTP sees a shell — or a
block page — and never what a rider's own browser would, so where none of
the adapters above have anything to read, a real, headless Chromium does.

**§18g retired the consent gate this section used to describe.** The old
rule was "only where the venue has already said yes"; the owner's decision
was "why would they not want to be added? Forgiveness over permission, that
is skate culture." `adapters/browser.mjs`'s `crawl` used to throw before
launching anything for a source with no `consent` record — it no longer
does, and every source below runs on `enabled: true` alone. `consent`, where
a source carries one (`flo-derby` still does, over the same in-person
conversation it always had), is logged next to what the run found and
changes nothing about whether it runs.

**Installing Chromium.** `playwright` is a `package.json` dependency, so
`npm install` fetches the library; the browser binary itself is a separate,
one-off step:

```sh
cd tools/events
npx playwright install chromium
```

A machine that has not run either — no `playwright` package, or no Chromium
binary for it — gets a clear line back (`playwright is not installed…` or
`Chromium is not available for Playwright…`) and the source yields nothing
that run, the same "one source failing never costs the run the rest"
contract every other adapter gives. Nothing installs Chromium for you.

**The cost.** One Chromium process, one page, one source at a time — never
concurrent with anything else the run is doing. §18c's rules that matter for
a browser (`robots.txt` for `*` or a group naming `SkativeCalendar`, one
request a second) are enforced by `fetch.mjs`'s `Fetcher` for every other
adapter; a browser's own requests never pass through it, so this file keeps
its own, stricter etiquette instead: `waitUntil: 'networkidle'` per
navigation, a 30-second timeout, one second between navigations, and no more
than `config.maxPages` (default 8) navigations in a run — the first page
load plus a forward control (`config.nextControlName`, default "next week")
clicked at most `maxPages - 1` times. Flo's default eight is what "8 weeks
ahead" (§18a) costs a page-at-a-time booking widget to read; Asylum's own
forward control steps eight days rather than a week and its own extractor
walks that "+8 Days" control once per activity rather than once for the
whole source, so its `maxPages: 12` (12 × 8 = 96 days) reaches for the
venue's own "book up to 100 days ahead" instead of §18a's 8-week window —
see `asylumTimetable` below; Graystone, F51 and British Cycling read
everything in one navigation and set `maxPages: 1`.

**Extraction is per-source config.** Either `config.extract` names a
function from the small registry `EXTRACTORS` exports (below), or, absent
that, `config.html` is handed straight to `adapters/html.mjs`'s own
`eventsFromHtml` against `page.content()`, for a page whose rendered HTML is
otherwise regular enough to read the ordinary way once JavaScript has run
(or once Cloudflare has been got past — British Cycling's own listing needs
no client-side JavaScript at all, only a real browser to answer its
challenge). `config.waitFor` (a CSS selector, or plain visible text if that
string is not a valid one) is awaited after every navigation, for a widget
slower to paint its own DOM than the network is to go idle. **It never
takes a screenshot** — there is nothing here `state/raw/` needs a picture of.

**`wixBookingsWeek`**, Flo's own shape: the widget shows one week, each day a
`role="group"` whose accessible name is "Wednesday the 9th" — no month, no
year — carrying a session per `data-hook="agenda-slot-N"` (Wix's own testing
hooks, read in preference to its hashed theme classes, the same reasoning
`html.mjs` gives for reading Bookwhen's `data-event` attribute over its
rendered text): a time, a service name, and a "Book" button disabled when a
slot is sold out or past its cutoff. [`resolveDayDate`](lib/dates.mjs) turns
"Wednesday the 9th" into a real date by walking the calendar near a reference
date (today, then today plus a week per "next week" click) for the first day
whose weekday and day-of-month both match — crossing a month or a year where
the widget's own week does, without ever needing either named on the page.
Each session becomes one time-based raw event with no `endTime` (the
widget's own duration is the *service's* opening-hours span, not the
session's real length, so §18c leaves it absent), `series` =
`<source id>:<weekday>:<HH:MM>:<slug of the session name>` so a rerun
replaces rather than duplicates, and sport/audience read off the session's
own name exactly the way every other adapter's title is classified — "5 to
17 Skateboarding Only" reads as `kids` through a small addition to
`lib/classify.mjs`'s age rule (a stated range with an upper end under 18 is
unambiguous, even where a bare cap or floor alone would not be), and
"Skateboarding Taster- All Ages 5 & Up" already read as `beginners` — the
keyword table already had `taster` in it. **A `bookable: false` session is
still published**: sold out, or past this run's booking cutoff, is not the
same fact as "this session does not happen", and next week's occurrence of
the same slot is what a rerun's own series id is for.

**`asylumTimetable`**, Asylum's own shape, reworked 2026-09-09 (§18g): the
timetable grid is a bespoke ASP.NET WebForms page whose day columns are
filled by `__doPostBack`, so plain HTTP sees the columns and none of the
sessions. Each booking link's own `title` attribute states the activity and
its time range outright ("Click to book Skatepark Entry at 16:00 - 22:00 at
Asylum") and its `onclick` handler carries a `slotDate` — the exact calendar
date, no day-label text to resolve against a reference date at all, unlike
Flo's widget.

This is a `{ drive }` extractor, not the `{ read, toRawEvents }` shape the
other two are — `adapters/browser.mjs`'s `crawlAsylumTimetable` takes the
whole page over rather than fitting `crawl`'s own generic per-page loop,
because a real run reads every activity the timetable's own Activity
dropdown offers (`#ctl00_ContentMainContent_drpActivity` — Bouldering,
Lessons, Scoot GB, Skatepark, Spanner Shutdown, Spanner Tour, Summer Scooter
Camp, found live), not only the dropdown's own default: `config.skipActivities`
(default `/bouldering/i` — a climbing wall, never in scope) drops one before
any of this runs, and each activity read gets its own reload of `config.url`
(the "simpler and honest" reset to today, checked live to actually clear the
grid) then its own walk of `config.maxPages` (default 12; 12 × 8 days = 96,
close to the venue's own "book up to 100 days ahead") "+8 Days" pages.

**"Skatepark" is opening hours, not an event.** General entry — a rider
turns up any time the park is open — so `config.entryActivities` (default
`/^skatepark$/i`) reads its slots into `{ date, open, close }` rows instead
of raw events; the extractor returns them as `openingHours` (never touching
disk itself — see the file's own top comment) and `crawl.mjs` is what
writes them to `state/opening-hours/<source id>.json` and prints the count,
for later use as the spot record's own `sessions` (§12).

**`config.classification`** is a label→`{type, sports, audiences}` table,
read case-insensitively against each activity's own name, so Asylum's seven
activities' shapes live in `sources/index.mjs`'s data rather than hard-coded
into the extractor: `asylum-huthwaite`'s own table gives Lessons `type:
'lesson'`, Scoot GB `comp`/`scooter` (the sport's national governing body's
own competition series), Spanner Tour `demo`/`scooter` and Spanner Shutdown
`comp`/`scooter` (Spanner is a scooter brand), Summer Scooter Camp
`lesson`/`scooter`/`kids`. A field an activity's own entry leaves out, or an
activity with no entry at all, falls through to `lib/classify.mjs`'s generic
keyword table exactly the way an absent `typeHint` (`lib/raw-event.mjs`)
always has — `sportsHint`/`audienceHint` are the two siblings added
alongside it for this. An activity with no bookable slot anywhere in the
horizon (Scoot GB, Spanner Shutdown and others, checked live 2026-09-09) is
noted and the run moves on to the next one — §18f's "an empty result is the
truth about the venue, not a broken adapter" applies per activity now, not
only per source.

`rawEventsFromAsylumSlots` also now builds a `series` —
`<source id>:<weekday>:<HH:MM>:<slug of title>`, the same shape
`rawEventsFromDayGroups` gives Flo's own sessions — and a title that is "the
activity name plus the slot label when the slot has one": where the slot's
own label (the booking link's own words, e.g. "Skatepark Entry") already
starts with the activity's name it is kept verbatim; otherwise the activity
name is put first, so a rider reading the calendar can tell which of the
seven activities an occurrence belongs to.

Its own postback is a case worth spelling out, because `networkidle` and a
whole-page content diff both give a *false* "it has advanced" here — true
of both the "+8 Days" step and `crawlAsylumTimetable`'s own activity-select
postback, which is why `snapshotForAdvance`/`waitOutPostback`
(`adapters/browser.mjs`) are shared by both rather than written twice.
`networkidle` settles in well under 100ms — the postback's XHR is small —
while the client-side update that actually swaps in the new eight days (or
the newly selected activity's own grid) lands the better part of a second
later; a plain `waitFor` selector like the activity dropdown cannot catch
the gap either, since it is on the page before the click too and so never
goes absent to wait for. Nor does a diff of the whole page help: something
else on it (an analytics pixel, checked directly) keeps changing regardless
of the click, so a diff against `document.documentElement` reports "changed"
immediately whether or not the timetable itself moved on. `config.advanceSelector`
(`a.bookingClick` here) narrows that diff to the element that actually only
changes once the new window has loaded — the snapshot is taken before the
click or select and waited, up to `TIMEOUT_MS`, for it to differ after;
absent, the default is the old whole-page behaviour, which is fine for a
widget with no unrelated churn of its own. `config.postClickDelayMs` (2.5s
here) is a second, cheaper settle on top, applied only when a source sets it.

**`rollerSessions`**, shared verbatim by Graystone and F51, reworked
2026-09-09 (§18g): both embed the same Roller storefront
(`ecom.roller.app/<tenant>/…`, found in each venue's own page, not on the
venue's own domain). `config.url` now points at the storefront's own
`/products` page rather than `/home` — checked live, `/home` is a curated
front-page subset with no day-by-day view of its own, while `/products`
shows one selected day's full catalogue (a "When are you attending?" day
strip; `?date=YYYY-MM-DD` on the url itself picks the day — simpler and more
reliable than driving the strip's own "Show availability calendar" widget)
under category headings that change with the day.

This is a `{ drive }` extractor (`crawlRollerProducts`), not `{ read,
toRawEvents }`, for the same reason `asylumTimetable` is: reading every
dated product needs the whole page driven — `config.url?date=…` for
`config.maxDays` (default 56) days, each day's own cards read
(`rollerDayProductsFromPage`, off `.product-item-name`/
`.product-item-description`, Roller's own component classes, the same
reasoning as Wix's `data-hook`s), filtered to the ones worth opening
(`config.eventCategories`, default `/lesson|event|night|club|comp|jam
|session/i` against the category heading; `config.excludeProducts`, default
a pattern for general entry, a day pass, a membership, a voucher, a party,
tested against the product's own name — general entry and passes are never
events, however loosely a category's own name reads), then each kept card
opened (`#product-details-title`/`#product-details-short-product-description`,
the same two stable ids the pre-rework version already read) for its own
real bookable times (`table.attending-table button.select-session`, new in
the rework — the widget's own time picker, not prose parsed out of a
description) before `page.goto` back to that same day's listing for the
next card. `config.maxPages` (default 80) caps the whole run's own
navigations — a day's listing plus one open per product — since a
storefront with many dated products on many days would otherwise cost far
more than §18c's usual per-source budget; a run that hits it stops with a
note rather than reading every one of `maxDays` deep.

Every bookable time becomes its own raw event (a product Roller shows three
times for is three occurrences, not one guessed span); a product with no
time shown at all — a "1:1 Lesson" or a themed night the widget never gives
a slot picker for — is still one all-day event, the same "still an event"
reasoning §18f already gives a sold-out Wix slot. `type` is a comp, jam or
demo `lib/classify.mjs`'s own keyword table reads off the product's own
words first (a comp is a comp under any heading); absent that, the category
itself decides `lesson`/`session` — checked in that order deliberately,
because a lesson's own description routinely says "session" in passing
prose ("These sessions will cover the basics…") and the venue's own
placement is the stronger signal. `sport`/`audience` need no extra hint:
F51's own "2 hour mixed access… whether you skateboard, scooter, BMX, quad
or inline" already reads as all three sports through the ordinary keyword
table, and its "Intro To Skateboarding – Ages 12-17" already reads as
`kids`/`beginners` through the ordinary age rule and a small addition to
`lib/classify.mjs`'s own beginners words (`intro`/`introduction` — a
coaching company's own word for the same tier "beginner" names) — a
`women`/`non-binary` night reads as `women`, the vocabulary's closer of
its two audience values (another small addition, `non-binary`/`nonbinary`).

**`config.fetchVia: 'browser'` on the `sitemap` adapter** (§18g) is the
fourth way this file gets used, and is not an `EXTRACTORS` entry at all:
`adapters/sitemap.mjs` calls `fetchPagesViaBrowser` (exported from this
file) to read Skateboard GB's own sitemap and every event page through a
real Chromium instead of `fetch.mjs`'s `Fetcher`, because a Cloudflare
challenge has been seen to answer plain HTTP here even though the pages
themselves need no client-side JavaScript once past it. See "The `sitemap`
adapter" below for what that costs and how the page budget is set.

### The `llm` adapter

§18c: "an LLM extraction adapter that hands a page's text to Claude (Haiku,
strict JSON schema, validated, temperature 0) and is used only where nothing
structured exists. The extraction adapter is a fallback, not the default, and
its output goes through the same validation as every other adapter."

- It runs **only** when `ANTHROPIC_API_KEY` is set. No key means no calls, no
  cost and no failure — the source simply yields nothing that run.
- Its output goes through `lib/raw-event.mjs`, the same function the JSON-LD
  adapter's output goes through. The model is a parser of last resort, never a
  source of authority.
- Every page logs its token cost. A tool that runs weekly on someone's laptop
  does not get to spend their money quietly.
- It calls the Messages API over plain HTTPS rather than through
  `@anthropic-ai/sdk`, because §18c allows `nostr-tools` at runtime and
  nothing else.
- `extractEventsFromHtml` (one page's html to raw events, in one call) is the
  shared core `crawl` here and `normalise.mjs`'s **inbox** door both call —
  see "Someone sent a link" above — so "hand a page's text to Claude,
  validate what comes back" exists exactly once.

---

## Adding a source

1. **Look at the site first**, in this order, and stop at the first that works:

   ```sh
   UA='SkativeCalendar/0.1 (+https://github.com/decented/skative)'
   curl -sA "$UA" https://example.co.uk/robots.txt
   curl -sA "$UA" https://example.co.uk/events/ | grep -o 'application/ld+json'
   curl -sA "$UA" 'https://example.co.uk/wp-json/tribe/events/v1/events?per_page=5'
   curl -sA "$UA" https://example.co.uk/events/ | grep -oE 'href="[^"]*\.ics"'
   curl -sA "$UA" https://example.co.uk/feed
   ```

   If robots.txt refuses us, stop there and register the source disabled with
   that as its reason.

2. **Add a row to `sources/index.mjs`.** Give it an `id` that will not change,
   the `homepage` a person would visit, and a `config` with the URL. An
   `html` source's `config` also carries its extractor:

   ```js
   config: {
     url: 'https://example.co.uk/events/',
     location: 'Example Skatepark, Somewhere',   // when the listing omits it
     item: { class: 'event-card' },              // or { pattern: '<tr …</tr>' }
     fields: {
       title: { pattern: '<h3[^>]*>([\\s\\S]*?)</h3>' },
       url:   { anchor: true },
       date:  { class: 'event-date', as: 'date' },
       time:  { class: 'event-time', as: 'timeRange' },
       image: { img: true }
     }
   }
   ```

   Field readers: `text` (default), `date`, `endDate`, `timeRange`, `stamp`
   (a `YYYYMMDDHHMMSS` in an attribute), `timestamp`, `price`,
   `categoryDefaultComp` (§18g — a venue's own category word becomes a
   `typeHint`: `comp` unless it says `jam`, Skateboard GB's own rule),
   `venue` (§21 — a per-source `config.venues` table, `[{ match, location }]`
   checked in order against the same text a field reads; the first `match`
   regex that tests true wins that row's `location`, for a source whose
   listing spans more than one venue — ABC Skateboarding's own agenda, one
   Bookwhen page for every Hertfordshire park it coaches at, reads its
   `location` field off the *same* pattern its `title` field already reads,
   through `as: 'venue'` instead of the default `text`). A field with a
   `template` is built from the others — `{ template: 'https://x/e/{eventId}' }`.
   `item: { whole: true }` treats the whole page as the one block, for a
   source that is one event per page rather than a listing (`sitemap`'s use);
   `config.period` (§18f, days) makes every row this adapter reads recur on
   that cycle rather than being the one date it names — see the `pdf`
   adapter above for the fuller `period`/`phase` picture. `config.typeHint`
   (§21) is a source-wide default `type` — ABC Skateboarding's own agenda is
   nothing but coaching, so it says `lesson` once rather than leaving a title
   like "…Skateboarding Session" (no "lesson" or "course" word in it) to read
   as a generic session on the word "Session" alone; a field-level `typeHint`
   (`categoryDefaultComp`'s own) still wins when a row has one.

3. **Drop what is not an event.** Booking systems list products beside
   sessions — birthday parties, room hire, gift vouchers. A source may carry an
   `exclude` regex, tested against each row's title in `normalise.mjs`:

   ```js
   config: {
     url: 'https://bookwhen.com/…',
     exclude: 'skate party|birthday'      // a party is a room booking
   }
   ```

   Keep it narrow and say in a comment what it is for. `normalise` prints how
   many rows each run dropped this way, so a pattern that grew teeth shows up.
   Note that `exclude` is about *what a listing is*; a venue asking to be left
   out entirely belongs in `denylist.json`, and a whole source that cannot be
   read belongs in `enabled: false` with its reason.

4. **Add a fixture and a test.** Save a trimmed copy of the real page under
   `fixtures/`, and assert on what it should produce in
   `adapters/adapters.test.mjs`. A source without a fixture is a source nobody
   will notice has broken.

5. **Check the venue matches.** Run `npm run normalise` and look at the
   `matched a catalogue spot` count. If it does not match, either the spot is
   not in `catalogue/spots/*.json` (fine — it gets a geohash from Nominatim
   and no `spot` tag) or the names are too far apart to pair.

6. A source that is off must say why. `validateSources` fails the run on a
   disabled source with no `note`, so the registry can never quietly rot into
   a list of things somebody once tried.

---

## What the wire looks like

One occurrence of a weekly session, as `publish.mjs --dry-run` prints it —
exactly the tags `protocol/.../Nip52Event.kt` reads:

```
kind 31923
d           pioneer-stalbans:the-pioneer-club:ev-sld4:2026-09-09
title       Shrednesday (Skateboard Only 16+)
summary     https://bookwhen.com/thepioneerclub-skatepark/e/ev-sld4-20260909190000
start       1788976800
start_tzid  Europe/London
D           20705
location    The Pioneer Club, Heathlands Drive, Harpenden Road, St Albans AL3 5AY
g           gcpy2rq1  /  gcpy2r  /  gcpy
sport       skate
audience    adults
r           https://bookwhen.com/thepioneerclub-skatepark/e/ev-sld4-20260909190000
source      https://bookwhen.com/thepioneerclub-skatepark
series      pioneer-stalbans:the-pioneer-club:ev-sld4
t           skative
client      skative

content     https://bookwhen.com/thepioneerclub-skatepark/e/ev-sld4-20260909190000

            Double-check bookwhen.com for confirmation and details: https://bookwhen.com/thepioneerclub-skatepark
```

`content` is not a tag — it is the event's own body, printed here below the
tags because that is where `publish.mjs --dry-run`'s JSON carries it too.
Its first part is `summary` again (the owner's rule keeps §18c's 300-character
cap for that part unchanged); the final line is the owner's other rule, added
after §18f — every published event says, in its own words, to double-check
the link, so any Nostr calendar client showing an event's own description
shows the reminder too, not only clients that render this `summary` tag.

There is no `type` on that one: "Shrednesday" is a made-up word and the venue
never says what shape of thing it is, so §18c leaves the tag off rather than
guessing. `summary` is the bare link because Bookwhen's agenda carries no
description to summarise.

`series` groups the occurrences; the app never reads it as a rule, only as a
grouping (§18e). Next week's Shrednesday is a second event with `…:2026-09-16`,
and a week the venue removes is withdrawn with a kind 5.

`a` is absent above because the seeded spot records carry no author pubkey to
address. When a venue claims its spot (§12) and publishes a 30581, the resolver
picks the author up and the `a` tag appears beside `spot`.
