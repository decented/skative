// The source registry — decisions v0.2 §18c's `sources/*.mjs`.
//
// One entry per venue or feed: `{ id, name, homepage, enabled, adapter,
// config }`. The adapter names are the generic ones in `adapters/`; a source
// is data, not code, so adding a venue whose listing is regular means adding a
// row here.
//
// `enabled: false` is never a shrug. Every disabled source below carries the
// reason it is off, and — after §18g — the reasons fall into two kinds
// rather than the four this comment used to list:
//
//  1. the timetable exists only inside a JavaScript booking widget with
//     nothing behind it even a browser can reach (Prevail's weekly prose,
//     say) — see `note`;
//  2. the venue publishes a weekly timetable but no dated events. That is
//     §12's `sessions` field, not §18's calendar, and guessing dates from it
//     would be exactly the invention §18c forbids.
//
// What used to be a third and a fourth reason are gone. §18g, "forgiveness
// over permission": a robots.txt naming ClaudeBot, anthropic-ai or a sibling
// is a rule about AI-training crawlers, not about this tool, and is no
// longer read as a refusal of us — `fetch.mjs`'s `isAllowed` now honours
// only a group that actually names `SkativeCalendar` or the `*` group
// everyone gets. And "the timetable is inside a JavaScript widget" stopped
// being a reason to sit a source out: `adapters/browser.mjs` reads a
// booking widget, a bot challenge, anything rendered — the owner's own
// words were "why would they not want to be added?" Skateboard GB itself is
// the clearest case: §18c's old rule ("crawled only after the owner has
// emailed them") is retired by §18g too — "the email still goes, as an
// introduction rather than a request" — so the source below is enabled.
//
// Findings are from a survey of these sites on 2026-09-08, rechecked
// 2026-09-09 for §18g; each entry says what was actually seen rather than
// what the platform usually does.
//
// §18f's `consent` is kept as a fifth thing an entry may carry, but §18g
// changes what it does: it used to override a blanket "AI agents not
// welcome" a robots.txt might otherwise carry (fetch.mjs's named-agent
// refusal); now that that refusal itself is gone, `consent` is purely a
// **record** of who said yes and when — printed on every run next to what a
// consenting source found, never a reason a source may be crawled that it
// would not be crawled without one.

/**
 * @typedef {{by: string, on: string, how: 'email'|'in person'|'well-known'|'robots allow', note?: string}} Consent
 * @typedef {{id: string, name: string, homepage: string, enabled: boolean, adapter: string, config: object, note?: string, consent?: Consent}} Source
 */

/** @type {Source[]} */
export const SOURCES = [
  // ---------------------------------------------------------------- structured

  {
    id: 'unit23',
    name: 'Unit 23 Skatepark, Dumbarton',
    homepage: 'https://unit23skatepark.co.uk',
    enabled: true,
    adapter: 'jsonld',
    // The cleanest source found in the whole survey: a Shopify page with one
    // schema.org Event block per event, carrying name, description, startDate
    // and offers.price.
    config: {
      url: 'https://unit23skatepark.co.uk/pages/events',
      venue: 'Unit 23 Skatepark, Dumbarton',
      venueSlug: 'unit-23'
    }
  },

  {
    id: 'pioneer-stalbans',
    name: 'The Pioneer Club skatepark, St Albans',
    homepage: 'https://www.pioneerclub.co.uk/skate',
    enabled: true,
    adapter: 'html',
    // Bookwhen renders its agenda server-side, and — better than any RRULE —
    // pre-expands each recurring session into its own dated row whose
    // `data-event` attribute is `ev-<series>-<YYYYMMDDHHMMSS>`. That single
    // attribute gives the date, the time and a stable series id, which is
    // exactly what §18a's `series` tag wants.
    config: {
      url: 'https://bookwhen.com/thepioneerclub-skatepark',
      // The address is from the club's own contact block on pioneerclub.co.uk;
      // the agenda page itself never says where it is, and Nominatim cannot
      // find "The Pioneer Club" by name.
      location: 'The Pioneer Club, Heathlands Drive, Harpenden Road, St Albans AL3 5AY',
      // Pinned so that tidying the address above never rewrites every series
      // id and republishes the whole timetable as new events.
      venueSlug: 'the-pioneer-club',
      confidence: 'structured',
      // The agenda sells birthday parties beside its sessions. A party is a
      // room booking, not something a rider can turn up to.
      exclude: 'skate party|birthday',
      item: { pattern: '<tr\\b[^>]*data-hook="agenda_list_item"[\\s\\S]*?</tr>' },
      fields: {
        start: { pattern: 'data-event="ev-[a-z0-9]+-(\\d{14})"', as: 'stamp' },
        series: { pattern: 'data-event="(ev-[a-z0-9]+)-\\d{14}"' },
        eventId: { pattern: 'data-event="(ev-[a-z0-9]+-\\d{14})"' },
        title: { pattern: '<td class="summary">[\\s\\S]*?<button[^>]*>([\\s\\S]*?)</button>' },
        url: { template: 'https://bookwhen.com/thepioneerclub-skatepark/e/{eventId}' }
      }
    }
  },

  {
    id: 'abc-skateboarding',
    name: 'ABC Skateboarding',
    homepage: 'http://www.abcskateboarding.co.uk/',
    enabled: true,
    adapter: 'html',
    // §21: a roaming coaching company across Hertfordshire — checked live
    // 2026-09-09, the same Bookwhen shape `pioneer-stalbans` already reads
    // (a `<tr data-hook="agenda_list_item" data-event="ev-<series>-
    // <YYYYMMDDHHMMSS>">` per occurrence), one agenda for every venue it
    // coaches at rather than one page per venue. The agenda's own filter
    // page names seven: St Albans, Hemel Hempstead, Watford (Oxhey and
    // Woodside), Ware, plus a per-venue `?tags=` query the site itself
    // supports (`?tags=Watford`, e.g.) that this source does not need —
    // reading the one unfiltered agenda sees every venue's rows in one page,
    // and the venue-lookup table below (`config.venues`) sorts them out
    // itself, the same "cap it and note it" honesty every other source here
    // gives a limit it cannot promise more than.
    //
    // Every row's own title names its own venue (there is no separate
    // location column) — "XC Skatepark Beginners Skateboarding Course Ages
    // 5+", "Ware Skatepark - Beginner Skateboard Lessons…", "St Albans -
    // Mondays- Home Education…" — so `location` reads the *same* title
    // text a second time, through `as: 'venue'` rather than `as: 'text'`:
    // `config.venues` is an ordered `{ match, location }` table (adapters
    // /html.mjs's own `venue` reader), the first regex match against a
    // row's own title winning. The `location` string it produces is not
    // itself a catalogue spot — `normalise.mjs`'s ordinary name-matching
    // (`matchVenue`) does that part, exactly as it would for any other
    // source's own `location` — so a row naming a venue outside the table
    // (or one this table's own guess does not match closely enough) is
    // simply published with `location` text and no catalogue spot, §18c's
    // usual honest outcome, not a dropped row.
    //
    // Two entries reuse another registered source's own exact `location`
    // string on purpose ("The XC…", "The Pioneer Club…") so a session ABC
    // runs at a park this crawler already lists elsewhere resolves to the
    // *same* catalogue spot rather than a near-miss the name-matcher scores
    // just under its own threshold. The rest are the venue's own plausible
    // name and town — Ware's park is named "Priory Skatepark" on ABC's own
    // site, but is not in `catalogue/spots/*.json` under any name this was
    // checked against, so it is expected to publish with `location` only
    // until a spot is seeded for it; Croxley's own row names no specific
    // park at all, so its own table entry is the town alone.
    //
    // `typeHint: 'lesson'` because every row here is coaching — the
    // generic keyword table alone would still find most of them (`course`
    // was added to `lib/classify.mjs`'s own lesson words for this), but a
    // handful of titles ("Croxley-Home Education Skateboarding Session")
    // read as `session` on the word "Session" alone; the venue's own
    // business is coaching, not open sessions, so this source says so
    // once rather than leaving a handful misclassified.
    config: {
      url: 'https://bookwhen.com/abcskateboarding',
      typeHint: 'lesson',
      // §21b: a coaching company, not the park's own listing — an outdoor
      // spot's own default weather dependency (`lib/classify.mjs`'s
      // `isOutdoorSpot`, read by `makeCoachingPredicate`) applies to what
      // ABC publishes at it, the same as it would for Trick Tech's.
      coachingCompany: true,
      confidence: 'structured',
      item: { pattern: '<tr\\b[^>]*data-hook="agenda_list_item"[\\s\\S]*?</tr>' },
      fields: {
        start: { pattern: 'data-event="ev-[a-z0-9]+-(\\d{14})"', as: 'stamp' },
        series: { pattern: 'data-event="(ev-[a-z0-9]+)-\\d{14}"' },
        eventId: { pattern: 'data-event="(ev-[a-z0-9]+-\\d{14})"' },
        title: { pattern: '<td class="summary">[\\s\\S]*?<button[^>]*>([\\s\\S]*?)</button>' },
        location: { pattern: '<td class="summary">[\\s\\S]*?<button[^>]*>([\\s\\S]*?)</button>', as: 'venue' },
        url: { template: 'https://bookwhen.com/abcskateboarding/e/{eventId}' }
      },
      venues: [
        { match: 'XC Skatepark|XC Hemel', location: 'The XC, Hemel Hempstead' },
        { match: 'Pioneer Skatepark|Pioneer Club', location: 'The Pioneer Club, Heathlands Drive, Harpenden Road, St Albans AL3 5AY' },
        { match: 'Ware Skatepark|Ware Priory|Priory Skatepark', location: 'Priory Skatepark, Ware, Hertfordshire' },
        { match: 'York House School', location: 'York House School, Rickmansworth' },
        { match: 'Woodside', location: 'Woodside Skate Park, Watford' },
        { match: 'Oxhey', location: 'Oxhey Activity Park, Wiggenhall Road, Watford WD18 0HZ' },
        { match: 'Croxley', location: 'Croxley Green, Hertfordshire' },
        // ABC's own St Albans base, for a row naming the town but no
        // specific park ("St Albans - Mondays- Home Education…") — kept
        // last so a row that also names Pioneer by name matches that
        // entry above first.
        { match: '^St Albans\\b', location: 'The Pioneer Club, Heathlands Drive, Harpenden Road, St Albans AL3 5AY' }
      ]
    }
  },

  {
    id: 'adrenaline-alley',
    name: 'Adrenaline Alley, Corby',
    homepage: 'https://www.adrenalinealley.co.uk',
    enabled: true,
    adapter: 'html',
    // WordPress with custom post types. The REST routes (/wp-json/wp/v2/events
    // and /sessions) are live but keep the date, time and price in free-text
    // HTML bodies, while the rendered listing has already parsed them into
    // `.date` and `.time`. The listing is therefore the *more* structured of
    // the two, which is why the HTML adapter is used and not a REST one.
    config: {
      url: 'https://www.adrenalinealley.co.uk/events/',
      location: 'Adrenaline Alley, Corby',
      venueSlug: 'adrenaline-alley',
      item: { class: 'card2' },
      fields: {
        title: { pattern: '<h3 class="title">\\s*<a[^>]*>([\\s\\S]*?)</a>' },
        url: { anchor: true },
        date: { class: 'date', as: 'date' },
        time: { class: 'time', as: 'timeRange' },
        summary: { pattern: '<div class="excerpt-link">\\s*<p>([\\s\\S]*?)</p>' },
        image: { img: true }
      }
    }
  },

  {
    id: 'rampworx',
    name: 'Rampworx Skatepark, Liverpool',
    homepage: 'https://rampworx.com',
    enabled: true,
    adapter: 'rss',
    // WP Event Manager, whose feed is the only machine-readable path it
    // offers: the listing itself is drawn by AJAX and `wp-json/wp/v2/
    // event_listing` answers `[]`. The feed was empty on 2026-09-08 — the
    // park had no events posted — so an empty result here is the truth about
    // the park, not a broken adapter.
    config: { url: 'https://rampworx.com/?feed=event_feed' }
  },

  // ---------------------------------------------------------------- blog feeds
  // Dates live in the prose, so everything from these is `inferred` and ranks
  // below a venue's own listing.

  {
    id: 'routeone',
    name: 'Route One news',
    homepage: 'https://www.routeone.co.uk/blogs/news',
    enabled: true,
    adapter: 'rss',
    // Shopify Atom feed. Carries the Ramp Antics tour and Go Skateboarding Day
    // jams; no Event schema anywhere on the site, so the date comes out of the
    // post's own words or not at all.
    config: { url: 'https://www.routeone.co.uk/blogs/news.atom' }
  },

  {
    id: 'rollersnakes',
    name: 'Rollersnakes, Derby',
    homepage: 'https://rollersnakes.co.uk',
    enabled: true,
    adapter: 'rss',
    // A shop with three indoor parks (The Crypt, The Vault, The Tracks). The
    // park pages are prose opening hours with no dated events, so the shop's
    // news feed is the only place a jam would show up. Note for the venue
    // matcher: Rollersnakes does not allow scooters.
    config: { url: 'https://rollersnakes.co.uk/blogs/news.atom' }
  },

  {
    id: 'slamcity',
    name: 'Slam City Skates blog',
    homepage: 'https://blog.slamcity.com',
    enabled: true,
    adapter: 'rss',
    config: { url: 'https://blog.slamcity.com/feed' }
  },

  {
    id: 'wheelscape',
    name: 'Wheelscape Skateparks',
    homepage: 'https://www.wheelscape.co.uk',
    enabled: true,
    adapter: 'rss',
    // A builder, but its blog carries opening jams for the parks it finishes,
    // which nobody else lists. Squarespace's robots.txt blocks a long list of
    // AI agents; the fetcher honours that, so this may simply report
    // "robots.txt disallows this path" and take nothing.
    config: { url: 'https://www.wheelscape.co.uk/blog?format=rss' }
  },

  // ---------------------------------------------------------------- prose only

  {
    id: 'skateboard-scotland',
    name: 'Skateboard Scotland',
    homepage: 'https://skateboardscotland.com',
    enabled: true,
    adapter: 'llm',
    // Plain WordPress with no events plugin and a hand-maintained "Upcoming
    // Events" block that on 2026-09-08 read "Sorry, there are currently no
    // upcoming Events in our calendar." There is no markup to write a config
    // against, so this is the case §18c keeps the extraction adapter for. It
    // costs nothing when ANTHROPIC_API_KEY is unset.
    config: { url: 'https://skateboardscotland.com/events-list/' }
  },

  // ---------------------------------------------------------------- PDF

  {
    id: 'thexc-hemel',
    name: 'The XC, Hemel Hempstead',
    homepage: 'https://thexc.co.uk/skate/',
    enabled: true,
    adapter: 'pdf',
    // §18f: the park's sessions are real and exactly what §18 wants — a
    // Skateboard Only Night on Tuesdays, ABC lessons on Wednesdays, a Girls
    // Night that runs in week 1 of a four-week Friday rotation — but they
    // exist only in the PDF timetable linked from `thexc.co.uk/skate/`
    // (verified live 2026-09-08; the URL below is what that page links
    // today). `pdftotext -layout` reads it cleanly and `rows` below is a
    // transcription of what it says, verified against
    // `fixtures/thexc-timetable.txt` (a real `pdftotext -layout` capture) —
    // see `adapters/pdf.mjs` for why the rows are stated rather than parsed
    // out of the page's own jumbled column layout.
    config: {
      url: 'https://thexc.co.uk/wp-content/uploads/2026/06/Skatepark-Timetable.pdf',
      location: 'The XC, Hemel Hempstead',
      venueSlug: 'the-xc',
      // Printed on the timetable itself, "From 1st June 2026": the date each
      // weekday's own first occurrence — and rotation week 1's Friday — is
      // measured on or after.
      effectiveFrom: '2026-06-01',
      confidence: 'html',
      rows: [
        { day: 'MO', start: '14:00', end: '22:00', title: 'Standard Skate Session' },
        { day: 'TU', start: '14:00', end: '18:00', title: 'Standard Skate Session' },
        { day: 'TU', start: '18:00', end: '22:00', title: 'Skateboard Only Night', match: 'Only Night' },
        { day: 'WE', start: '14:00', end: '16:00', title: 'Standard Skate Session' },
        { day: 'WE', start: '16:00', end: '22:00', title: 'Skateboard ABC Lessons', match: 'ABC Lessons' },
        { day: 'TH', start: '14:00', end: '21:00', title: 'Standard Skate Session' },
        { day: 'FR', start: '14:00', end: '18:00', title: 'Standard Skate Session' },
        // The rotation: one slot, four titles, §18f's `period` (the whole
        // 4-week cycle, 28 days) and `phase` (0-based: which week of it this
        // row's first occurrence falls in). Weeks 2 and 4 are both "General
        // Session" and share a series (see pdf.mjs's seriesKey), so the app
        // sees one session that runs a fortnight apart, not two.
        { day: 'FR', start: '18:00', end: '22:00', title: 'Girls Night', match: 'Girls Night', period: 28, phase: 0 },
        { day: 'FR', start: '18:00', end: '22:00', title: 'General Session', match: 'General', period: 28, phase: 1 },
        { day: 'FR', start: '18:00', end: '22:00', title: 'BMX Only', match: 'BMX only', period: 28, phase: 2 },
        { day: 'FR', start: '18:00', end: '22:00', title: 'General Session', match: 'General', period: 28, phase: 3 },
        { day: 'SA', start: '09:00', end: '10:00', title: 'Mini Shredders', match: 'Mini' },
        { day: 'SA', start: '10:00', end: '18:00', title: 'Standard Skate Session' },
        { day: 'SU', start: '09:00', end: '10:00', title: 'SEN Session', match: 'SEN' },
        { day: 'SU', start: '10:00', end: '18:00', title: 'Standard Skate Session' }
      ]
    }
  },

  {
    id: 'trick-tech',
    name: 'Trick Tech',
    homepage: 'https://www.tricktech.co.uk/',
    enabled: false,
    adapter: 'browser',
    // §21: found and checked live 2026-09-09. Trick Tech's own site has no
    // booking widget of its own — each venue's own lesson page (e.g.
    // `/skateboard-lessons-watford-oxhey-skatepark/`) embeds an Acuity
    // Scheduling iframe (`app.acuityscheduling.com/schedule/…`,
    // `?categories[]=<Area>` filtered), a different platform from every
    // Roller/Bookwhen source already registered — no adapter here reads it.
    //
    // What that page actually offers, once opened, is not a dated session
    // in §18's sense: "Midweek"/"Weekend Skateboard lessons" are 1:1 slots
    // bookable in any half-hour across a working day (Thursday 10 September
    // showed 10:00 through 14:30, every half hour, checked live) — §12
    // booking infrastructure, the same reasoning that moved Asylum's own
    // general "Skatepark Entry" out of events and into opening hours,
    // rather than a discrete happening a rider would look for on a
    // calendar. The one product that reads as a real session, "Weekend
    // Group Skateboard Lessons Watford Oxhey Skatepark" (a fixed weekly
    // class, not a pick-any-half-hour slot), had no bookable date at all
    // when checked — Acuity's own "book any time" view simply returned to
    // the service list rather than showing an empty calendar, so this could
    // not even be confirmed to have the shape §18 wants once it does.
    //
    // Left disabled rather than half-built against a shape not yet seen
    // working: revisit once a group class actually has a bookable date, or
    // once Acuity's own calendar view for one is read closely enough to
    // tell a fixed class's real times from a private slot picker's.
    note: 'Acuity Scheduling per venue offers 1:1 slot booking (§12), not dated sessions; its one group-class product had no bookable date to check the shape against. Checked live 2026-09-09.',
    config: { url: 'https://www.tricktech.co.uk/', coachingCompany: true }
  },

  // ---------------------------------------------------------------- off, with reasons

  {
    id: 'skateboard-gb',
    name: 'Skateboard GB',
    homepage: 'https://skateboardgb.org/events/',
    enabled: true,
    adapter: 'sitemap',
    // §18g: "Skateboard GB is read now. The email still goes, as an
    // introduction rather than a request." — the old rule this source was
    // registered `enabled: false` under (§18c: "crawled only after the
    // owner has emailed them") is retired, and this is the one source whose
    // enabling the decision names outright.
    //
    // The adapter is `sitemap`, not `tribe`: checked 2026-09-08 and again
    // 2026-09-09, `/wp-json/tribe/events/v1/events` 404s (the Events
    // Calendar plugin route is gone) and event pages carry Yoast's own
    // JSON-LD (WebPage/BreadcrumbList) and no `schema.org/Event` at all.
    // What is left, and works: `event-sitemap.xml` for the URLs, then each
    // page's own `<h1>` for the title and its `date`/`location` divs — the
    // pair sitting right beside the `<h1>`, present on every event page
    // including ones years gone (a "When"/"Where" block further down the
    // page carries a time too, but only for events still bookable, so it is
    // not used here) — see `fixtures/skateboardgb-event.html`, trimmed from
    // a real page. Their competitions also run on LiveHeats
    // (liveheats.com/skateboardgb/events); that is a separate service with
    // its own terms (§18f, §18g) and is not scraped here.
    //
    // `fetchVia: 'browser'`: a Cloudflare challenge has been seen answering
    // plain HTTP to this host before (the reason this source used to carry
    // the `tribe`/403 note); a real browser always passes it, and the pages
    // themselves need no client-side JavaScript once past that, so
    // `adapters/browser.mjs`'s `fetchPagesViaBrowser` is used for both the
    // sitemap and every event page rather than `fetch.mjs`'s `Fetcher`.
    // That has a real cost: browser requests bypass `state/http/`'s
    // conditional-request cache, so a rerun cannot yet ask "only what's
    // new" the way a plain-HTTP source can. §18f's brief allows exactly
    // this fallback — "otherwise cap at 40 and note it" — so `limit` is 40,
    // not the ~60 a caching rerun would have earned, and `sitemapOrder:
    // 'lastmod-desc'` reads the most recently touched event pages first
    // (the sitemap's own `<lastmod>`, the nearest thing to "soonest first"
    // available without fetching every page just to sort them), so a
    // capped run sees what changed most recently rather than whatever
    // happened to sort first in the feed.
    note: '§18g: enabled — the old §18c email-first rule is retired; the introduction email still goes.',
    config: {
      sitemapUrl: 'https://skateboardgb.org/event-sitemap.xml',
      urlPattern: '/event/',
      fetchVia: 'browser',
      sitemapOrder: 'lastmod-desc',
      limit: 40,
      confidence: 'html',
      fields: {
        title: { pattern: '<h1[^>]*>([\\s\\S]*?)</h1>' },
        date: { class: 'date', as: 'date' },
        location: { class: 'location' },
        // §18g: the page's own category word, beside the `<h1>` — "Community
        // Event", "Jam", "Junior Event", "Skateboard Event" have all been
        // seen. `categoryDefaultComp` (adapters/html.mjs) reads it as a
        // `typeHint`: comp unless it says jam, the rule the owner gave. The
        // same text also becomes the row's `summary`, so a category like
        // "Junior Event" reaches `classifyAudiences` too (`junior` is
        // already in `lib/classify.mjs`'s kids keyword list).
        category: { class: 'meta-list', as: 'categoryDefaultComp' },
        summary: { class: 'meta-list' }
      }
    }
  },

  {
    id: 'british-cycling-bmx',
    name: 'British Cycling — BMX freestyle events',
    homepage: 'https://www.britishcycling.org.uk/bmxfreestyle',
    enabled: true,
    adapter: 'browser',
    // §18g: britishcycling.org.uk/robots.txt names ClaudeBot with
    // `Disallow: /`, which used to read as a refusal of this class of agent
    // — it no longer does. What the `*` group actually says (checked
    // 2026-09-09) is `Allow: /`, so the site is open; the survey's own note
    // was right that `/events/details/*` is allowed.
    //
    // The events *finder*, though, answers plain HTTP with a Cloudflare
    // 403 (checked the same day — `curl` gets a challenge page, a real
    // browser does not), so this is `adapter: 'browser'` with `config.html`
    // rather than the plain `html` adapter: once past Cloudflare the page
    // needs no client-side JavaScript at all, the listing is server-
    // rendered HTML, `adapters/browser.mjs`'s `config.html` branch just
    // hands `page.content()` to `eventsFromHtml` the ordinary way.
    //
    // The URL bakes in the site's own "BMX" filter (`zuv_bc_event_filter_id
    // []=2`) and a `keywords=freestyle` search — British Cycling's BMX
    // category is mostly racing, and freestyle is the disjoint discipline
    // this app wants; the keyword search is the site's own full-text
    // search, which matches "BMX Freestyle" in the event's own `Type`
    // column as well as its title, so a differently-titled freestyle event
    // is not missed for want of the word "freestyle" in its name.
    // `resultsperpage=50` avoids the site's own pagination for a modest list.
    //
    // Each row is a `<tr class="events--desktop__row">` in the results
    // table; the header row shares the class but carries no
    // `data-event-id` anchor, so it is read and dropped for having no
    // title — see `fixtures/british-cycling-bmx-freestyle.html`, a real
    // captured row (2026-09-09), for the shape every field below reads.
    config: {
      url: 'https://www.britishcycling.org.uk/events?search_type=upcomingevents&zuv_bc_event_filter_id%5B%5D=2&keywords=freestyle&resultsperpage=50',
      maxPages: 1,
      waitFor: 'table.article--events__table',
      html: {
        item: { class: 'events--desktop__row' },
        confidence: 'html',
        fields: {
          title: { pattern: '<a href="[^"]*"[^>]*data-event-id="\\d+"[^>]*>([\\s\\S]*?)</a>' },
          url: { pattern: '<a href="([^"]*)"[^>]*data-event-id="\\d+"' },
          date: { class: 'event--date__column', as: 'date' },
          summary: { class: 'event--type__row' },
          // The location sits in the one class-less `<td>` right after the
          // type column — the table's own header names it "Location", and
          // there is nothing more specific to select on.
          location: { pattern: '<td class="event--type__row">[\\s\\S]*?</td>\\s*<td>([\\s\\S]*?)</td>' }
        }
      }
    }
  },

  {
    id: 'graystone-manchester',
    name: 'Graystone Action Sports, Salford',
    homepage: 'https://www.graystoneactionsports.co.uk',
    enabled: true,
    adapter: 'browser',
    // §18g: the two reasons this used to be off are both gone. Their
    // Squarespace robots.txt lists ClaudeBot and anthropic-ai among the
    // agents it refuses — no longer read as a refusal of us — and while it
    // is true the sessions live in a Roller booking widget that renders
    // client-side, that is exactly what `adapters/browser.mjs` is for.
    // (`graystone.co.uk`, the domain named in the original brief, is a
    // parked GoDaddy lander — the real site is the one above.)
    //
    // The widget itself is not on graystoneactionsports.co.uk at all: the
    // site's own "Book Now" links out to `ecom.roller.app/
    // graystoneactionsports/booknow/en/`, found in the page's own markup
    // 2026-09-09.
    //
    // §18g's rework, same day: `config.url` now points at the storefront's
    // own `/products` page rather than `/home` — `/home` is a curated
    // front-page subset, `/products` is the full day-by-day catalogue
    // `crawlRollerProducts` (adapters/browser.mjs) actually walks, headed
    // "OPEN SESSION", "GROUP COACHING", "MINI SHREDDERS", "PARTIES", "1-1
    // COACHING", "MEMBERSHIPS & BUNDLES", "GIFTS & VOUCHERS", "CAMPS",
    // "EVENTS" on the day this was checked live. `DEFAULT_ROLLER_EVENT
    // _CATEGORIES` alone would let "OPEN SESSION" through (it contains the
    // word "session"); `DEFAULT_ROLLER_EXCLUDE_PRODUCTS`
    // (adapters/browser.mjs) is what actually keeps Graystone's own
    // general-entry products out — checked directly, "2 HR OPEN SESSION",
    // "4 HR…" and "6 HR…" all match its `\d+\s*(hour|hr)s?\s*(open\s*)?
    // session\b` limb, the reason that limb reads a duration-and-unit
    // rather than only F51's literal "2 Hour Session" wording. "EVENTS" is
    // still the venue's own clearest line between a session/price (§12) and
    // a calendar event (§18) — Skate Night, Graystone Clash and Girls
    // Night, the same three real events `fixtures/roller-events.json` was
    // built from, were still live there when this was checked 2026-09-09.
    config: {
      url: 'https://ecom.roller.app/graystoneactionsports/booknow/en/products',
      extract: 'rollerSessions',
      location: 'Graystone Action Sports, Salford',
      venueSlug: 'graystone-manchester',
      // Confirms a product carousel has actually rendered before
      // `rollerDayProductsFromPage` goes looking for a category heading
      // among them — `networkidle` alone can settle before Angular has
      // finished painting the storefront's own DOM.
      waitFor: '[role="group"]'
    }
  },

  {
    id: 'asylum-huthwaite',
    name: 'Asylum Skatepark, Huthwaite',
    homepage: 'https://www.asylumskatepark.co.uk',
    enabled: true,
    adapter: 'browser',
    // §18g: robots.txt is open and `/book/` is not restricted — that was
    // never the blocker — but the timetable grid is a bespoke ASP.NET
    // WebForms page whose session cells arrive through `__doPostBack`, so
    // the raw HTML has the day columns and none of the sessions. That used
    // to be the end of it; `asylumTimetable` (adapters/browser.mjs) reads
    // the rendered grid instead.
    //
    // The grid's own booking links carry everything needed: a `title`
    // attribute ("Click to book Skatepark Entry at 16:00 - 22:00 at
    // Asylum") and an `onclick` handler whose `slotDate` gives the exact
    // calendar date — no day-label text to resolve, unlike Flo's widget.
    //
    // §18g's rework, 2026-09-09: every activity the timetable's own
    // dropdown offers is read now, not only "Skatepark" — Bouldering
    // (`skipActivities`'s default, a climbing wall, never in scope),
    // Lessons, Scoot GB, Skatepark, Spanner Shutdown, Spanner Tour, Summer
    // Scooter Camp, found live on the page. `adapters/browser.mjs`'s
    // `crawlAsylumTimetable` drives all of it — reload, select an activity,
    // walk its own "+8 Days" pages, repeat — and is registered under
    // `extract: 'asylumTimetable'` as a `{ drive }` extractor rather than
    // the `{ read, toRawEvents }` shape most sources here use, because
    // reading every activity needs the whole page driven start to finish,
    // not one call per page of one config.
    //
    // "Skatepark" is general entry, not an event — a rider turns up any
    // time the park is open — so `entryActivities` (default
    // `/^skatepark$/i`, not overridden here) reads it as opening hours
    // instead: `{ date, open, close }` rows written to
    // `state/opening-hours/asylum-huthwaite.json` by `crawl.mjs`, for later
    // use as the spot record's own `sessions` (§12).
    //
    // `classification`: the label→`{type, sports, audiences}` table §18g
    // asked for rather than hard-coding each activity's shape into the
    // extractor. Checked live 2026-09-09 (an "ADDITIONAL INFO" panel next
    // to the grid names a fuller description for some activities, nothing
    // beyond the plain dropdown text for others):
    //  - `lessons`: the page's own info panel says "Book a lesson at
    //    asylum… skateboard lessons… scooter lessons… BMX lessons" — every
    //    sport, so no `sports` override, only `type: 'lesson'`; a lesson's
    //    own slot label (read by `rawEventsFromAsylumSlots`) is left to
    //    `lib/classify.mjs`'s generic table for which.
    //  - `scoot gb`: Scoot GB is the sport's national governing body (the
    //    scooter equivalent of Skateboard GB elsewhere in this file) and
    //    this activity is its competition series; the page names no fuller
    //    title than "Scoot GB" itself, so that stays the title and `comp`,
    //    `scooter` are the table's own say.
    //  - `spanner tour`/`spanner shutdown`: Spanner is a scooter brand: a
    //    tour stop reads as `demo` (§13's meaning: a name draw, not a
    //    session), a shutdown — the park closed for one of Spanner's own
    //    events — as `comp`.
    //  - `summer scooter camp`: a holiday camp for young scooter riders,
    //    `lesson`/`scooter`/`kids` all from the table, since neither word
    //    ("summer", "camp") is in `lib/classify.mjs`'s own kids vocabulary.
    // An activity the table leaves out entirely (Skatepark, read as opening
    // hours instead) or leaves a field blank on falls through to the
    // generic classifier exactly the way an absent `typeHint` always has.
    //
    // The forward control reads "+8 Days", not "next week" — Asylum's own
    // grid steps by a fixed number of days rather than a calendar week — so
    // `config.nextControlName` names it; `maxPages: 12` (12 × 8 days = 96)
    // is as close as a whole number of 8-day steps gets to the venue's own
    // "book up to 100 days in the future".
    //
    // `advanceSelector`/`postClickDelayMs`: checked directly (2026-09-09) —
    // two "+8 Days" clicks issued back to back both come back showing the
    // *same* window, because `networkidle` settles in well under 100ms here
    // (the postback's own XHR is small) while the client-side update that
    // actually changes which window is showing lands the better part of a
    // second later; a whole-page content diff (crawl's own default) never
    // catches it either, because something elsewhere on the page (an
    // analytics pixel, similar) keeps changing anyway. `advanceSelector`
    // narrows the diff to the timetable's own booking links, which really
    // do not change until the new window has actually loaded; the 2.5s
    // `postClickDelayMs` is kept on top as a second, cheaper margin — the
    // same care `crawlAsylumTimetable` gives its own activity-select
    // postback, not only the "+8 Days" one.
    config: {
      url: 'https://www.asylumskatepark.co.uk/book/timetableactivity.aspx?parkid=1',
      extract: 'asylumTimetable',
      maxPages: 12,
      nextControlName: '+8 Days',
      advanceSelector: 'a.bookingClick',
      postClickDelayMs: 2_500,
      // Checked directly, 2026-09-09: with this crawler's own honest UA,
      // the "+8 Days" postback steps correctly once, then gets stuck
      // showing the same window forever, however long the wait between
      // clicks — Playwright's own real Chrome UA (what `null` here asks
      // adapters/browser.mjs for) steps every time. Robots.txt for this
      // host is a plain `Allow: /`; this is a documented workaround for
      // one page's own UA-sniffing bug, not a change of what this tool is.
      userAgent: null,
      location: 'Asylum Skatepark, Huthwaite',
      venueSlug: 'asylum-huthwaite',
      waitFor: 'select#ctl00_ContentMainContent_drpActivity',
      classification: {
        lessons: { type: 'lesson' },
        'scoot gb': { type: 'comp', sports: ['scooter'] },
        'spanner tour': { type: 'demo', sports: ['scooter'] },
        'spanner shutdown': { type: 'comp', sports: ['scooter'] },
        'summer scooter camp': { type: 'lesson', sports: ['scooter'], audiences: ['kids'] }
      }
    }
  },

  {
    id: 'flo-derby',
    name: 'Flo Skatepark, Derby',
    homepage: 'https://www.floskatepark.com',
    enabled: true,
    adapter: 'browser',
    // Wix Bookings. `/book-online` serves "Loading days…" and fills in from
    // JavaScript — a megabyte of client-rendered shell with no schema.org
    // Event and no dated text in the server's HTML, so neither the JSON-LD
    // adapter nor the extraction adapter ever had anything to read here.
    // §18f's browser door (`adapters/browser.mjs`) is what changed that: a
    // real, headless Chromium reads the widget the way a rider's browser
    // does, one week at a time, up to `maxPages` weeks ahead.
    //
    // It is Derby, not Nottingham — the site's own LocalBusiness JSON-LD
    // gives "East Street, Derby, DE1 2AU", which matches the catalogue's
    // seeded coordinate (osm:node:13247636653, gcqvn3zr) exactly; `flo-
    // nottingham` was the id and display name until this was checked
    // 2026-09-08 (§18f).
    //
    // §18f, door 2: consent given. The venue's owner told the app owner
    // "yes, go ahead" by text on 2026-09-08. §18g retired the gate this
    // record used to open (the browser adapter runs on every source below
    // regardless), but it is kept as a record precisely because this venue
    // really was asked — see `adapters/browser.mjs`'s own header. The
    // useful things beyond that are still (a) the venue claims its listing
    // (§12) and posts jams itself, which ranks above anything this crawler
    // would publish; (b) a link sent to `inbox.json` whenever there is a
    // comp, which the extraction adapter reads once ANTHROPIC_API_KEY is set.
    consent: { by: 'venue owner, by text to the app owner', on: '2026-09-08', how: 'in person' },
    note: 'bookings live in a Wix Bookings widget rendered client-side; read with the browser adapter.',
    config: {
      url: 'https://www.floskatepark.com/book-online',
      extract: 'wixBookingsWeek',
      maxPages: 8,
      // The agenda widget names no venue at all — Nominatim also cannot
      // find "Flo Skatepark" by name — so both are pinned exactly as
      // Pioneer's Bookwhen entry pins its own, and for the same reason: a
      // `d` tag that changes republishes every occurrence as a new event.
      location: 'Flo Skatepark, Derby',
      venueSlug: 'flo-derby',
      // Confirms the widget's day groups have actually rendered before the
      // extractor reads them — `networkidle` alone can settle before a
      // slow booking widget has finished painting its own DOM.
      waitFor: '[role="group"][aria-label]'
    }
  },

  {
    id: 'flo-derby-blog',
    name: 'Flo Skatepark, Derby — blog',
    homepage: 'https://www.floskatepark.com',
    enabled: true,
    adapter: 'rss',
    // The blog feed the venue used to be read through before the browser
    // door existed (see `flo-derby` above): dated posts, mostly recaps,
    // occasionally an announcement of something the booking widget itself
    // never carries — a comp, a closure. Kept as its own source, over the
    // same consent, rather than folded into `flo-derby`, because a blog
    // post and a booking-widget session are different shapes of fact read
    // by different adapters — the same reason a venue's structured listing
    // and its own blog would be two registry rows even where §18c's
    // ordinary adapters can read both.
    consent: { by: 'venue owner, by text to the app owner', on: '2026-09-08', how: 'in person' },
    config: { url: 'https://www.floskatepark.com/blog-feed.xml' }
  },

  {
    id: 'f51-folkestone',
    name: 'F51, Folkestone',
    homepage: 'https://www.f51.co.uk',
    enabled: true,
    adapter: 'browser',
    // §18g: the WAF answering plain HTTP with a 403 is exactly what
    // `adapters/browser.mjs` gets past; a real browser reads
    // `f51.co.uk/EVENTS` fine (checked 2026-09-09), but that page's own
    // "UPCOMING EVENTS" section is a static header with nothing rendered
    // beneath it today — no widget, no cards, nothing. The bookings —
    // including whatever dated one-offs F51 runs — live in the same Roller
    // storefront Graystone's does, found the same way: F51's own site links
    // out to `ecom.roller.app/f51/mainsitev1/en/`.
    //
    // §18g's rework, same day: `config.url` is the storefront's own
    // `/products` page, not `/home` — `/home` is a curated front-page
    // subset ("Session Passes", "Learn to ride!" here) with no per-day
    // walk of its own; `/products` is the full day-by-day catalogue
    // `crawlRollerProducts` (adapters/browser.mjs, shared verbatim with
    // `graystone-manchester` — the DOM is Roller's own, not F51's) actually
    // reads, headed "Skate Park", "Lessons", "Memberships", "Gift
    // Vouchers", "Birthday Parties" on the day this was checked live.
    // `DEFAULT_ROLLER_EVENT_CATEGORIES` matches only "Lessons" of those —
    // "Skate Park" (general entry) does not contain any of "lesson",
    // "event", "night", "club", "comp", "jam" or "session" as a heading, so
    // it and every other non-Lessons category here are never even read as
    // candidates, no `excludeProducts` override needed for this venue.
    // Checked live 2026-09-09: F51's real Lessons category is "Intro To
    // Skateboarding" in three age bands plus a "1:1 Lesson" — no dedicated
    // "EVENTS" heading exists on this storefront at all today, so its own
    // Vintage/Women/Non-Binary nights, if ever run as their own dated
    // product, would need to land under a category this default actually
    // matches to be found; that is the honest limit of what a per-source
    // regex can promise without a real one to check against, the same
    // "truth about the venue, not a broken adapter" `rampworx`'s empty feed
    // already establishes elsewhere in this file.
    config: {
      url: 'https://ecom.roller.app/f51/mainsitev1/en/products',
      extract: 'rollerSessions',
      location: 'F51, Folkestone',
      venueSlug: 'f51',
      waitFor: '[role="group"]'
    }
  },


  {
    id: 'prevail-poole',
    name: 'Prevail Skatehouse, Poole',
    homepage: 'https://prevailskatehouse.co.uk',
    enabled: false,
    adapter: 'llm',
    // A weekly timetable in prose tables: BMX-only Thursdays, Silver Surfers
    // on Sunday mornings, a Seedling Session on Saturdays. Those are §12's
    // `sessions` on the spot record, not dated events, and turning them into
    // dates would be inventing a calendar the venue never published.
    note: 'weekly timetable only — belongs in §12 `sessions`, not §18 events.',
    config: { url: 'https://prevailskatehouse.co.uk/index.php/opening-times/' }
  },

  {
    id: 'pioneer-stalbans-ics',
    name: 'The Pioneer Club skatepark — iCal export',
    homepage: 'https://bookwhen.com/thepioneerclub-skatepark',
    enabled: false,
    adapter: 'ical',
    // Kept registered because it is the shape §18c prefers over HTML, and
    // because it is the one live example of a feed this tool would rather be
    // reading. Bookwhen answers plain HTTP with 406 on `.ics` and `.json`;
    // the rendered agenda (see `pioneer-stalbans`) is the working path.
    note: 'Bookwhen answers 406 to a plain-HTTP .ics request; the agenda HTML is used instead.',
    config: { url: 'https://bookwhen.com/thepioneerclub-skatepark.ics' }
  }
];

/** Sources that a run will actually visit, or the one `--source` names. */
export function selectSources(sources = SOURCES, { id = null, includeDisabled = false } = {}) {
  if (id) return sources.filter((s) => s.id === id);
  return sources.filter((s) => includeDisabled || s.enabled);
}

const CONSENT_HOW = new Set(['email', 'in person', 'well-known', 'robots allow']);
const CONSENT_ON_RE = /^\d{4}-\d{2}-\d{2}$/;

/** Fail loudly on a registry that cannot be crawled, rather than at 06:00. */
export function validateSources(sources = SOURCES) {
  const problems = [];
  const seen = new Set();
  for (const source of sources) {
    if (!source.id || seen.has(source.id)) problems.push(`duplicate or missing id: ${source.id}`);
    seen.add(source.id);
    if (typeof source.enabled !== 'boolean') problems.push(`${source.id}: enabled must be a boolean`);
    if (!source.adapter) problems.push(`${source.id}: no adapter`);
    // §18f's sitemap adapter starts from a sitemap, not a listing page, so
    // `config.sitemapUrl` counts as the source's url too.
    if (!source.config?.url && !source.config?.urls && !source.config?.sitemapUrl) problems.push(`${source.id}: no url`);
    if (!source.enabled && !source.note) problems.push(`${source.id}: disabled without a reason`);
    const urls = [
      ...(source.config?.urls ?? (source.config?.url ? [source.config.url] : [])),
      ...(source.config?.sitemapUrl ? [source.config.sitemapUrl] : [])
    ];
    for (const url of urls) {
      if (url && !/^https:\/\//.test(url)) problems.push(`${source.id}: url is not https: ${url}`);
    }
    if (source.consent !== undefined) {
      const { by, on, how } = source.consent ?? {};
      if (!by) problems.push(`${source.id}: consent needs a by`);
      if (!on || !CONSENT_ON_RE.test(on)) problems.push(`${source.id}: consent.on must be YYYY-MM-DD`);
      if (!CONSENT_HOW.has(how)) problems.push(`${source.id}: consent.how must be one of ${[...CONSENT_HOW].join(', ')}`);
    }
  }
  return problems;
}
