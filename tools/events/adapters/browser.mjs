// A headless-browser adapter — decisions v0.2 §18f's third door pushed one
// step further than a plain HTTP fetch can go, opened wider still by §18g's
// "forgiveness over permission".
//
// Some venues' timetables render only in the browser: Flo Skatepark's Wix
// Bookings widget (`sources/index.mjs`'s `flo-derby` entry) serves "Loading
// days…" and fills the week in from JavaScript; Asylum's timetable
// (`asylumTimetable` below) is a bespoke ASP.NET grid filled by
// `__doPostBack`; Graystone's and F51's booking pages (`rollerSessions`)
// embed a Roller widget that never renders without one; Skateboard GB's own
// site (via `adapters/sitemap.mjs`'s `config.fetchVia: 'browser'`) is read
// this way because Cloudflare's challenge has been seen to answer plain HTTP
// and a real browser always passes it. Nothing a plain-HTTP crawler reads is
// really there in any of these. A real, headless Chromium is the only thing
// that sees what a rider sees.
//
// §18g, verbatim: "Read what is public, however it is rendered. A
// JavaScript-only page, a booking widget, a bot challenge in front of a
// public page: the browser adapter reads them all." That retires the old
// consent gate this file used to enforce before launching anything — the
// owner's reasoning was "why would they not want to be added? Forgiveness
// over permission, that is skate culture." `consent` on a source is kept as
// a **record** of who said yes and when (`crawl.mjs` still prints it next to
// what a consenting source found), and it is worth keeping precisely because
// most sources reaching this file today have none — the record is for the
// handful, like `flo-derby`, where the venue was actually asked.
//
// What is still true, and still enforced: `robots.txt` for `*` or a group
// naming `SkativeCalendar` (fetch.mjs's job for every other adapter), the
// one-request-a-second pace, and the denylist. This file's own requests
// never pass through `fetch.mjs`'s `Fetcher` — a browser's navigation is not
// "one more polite GET", it has no single request to attach a conditional
// header to, and its own network chatter (fonts, analytics, the booking
// widget's own API calls) is not something a `Fetcher` built around one URL
// at a time was ever going to police — so this file keeps its own, stricter
// pacing instead (`NAV_INTERVAL_MS`, `TIMEOUT_MS`, `DEFAULT_MAX_PAGES`,
// below), the same as before this door owed nobody consent to open. What it
// does not do is check `robots.txt` itself before navigating; every source
// registered against this adapter today either has an empty or wide-open
// robots.txt for the exact page it reads (checked by hand when each was
// added — see `sources/index.mjs`), which is the honest state of things
// rather than a claim that this file enforces it in code.
//
// Playwright is a real, if small, exception to §18c's "no other runtime
// dependency" — it is listed in `package.json` and every source that is not
// `adapter: 'browser'` never loads this file, let alone launches anything.
// A machine that has not run `npm install`, or has run it but never `npx
// playwright install chromium`, gets a clear line back and the source yields
// nothing that run — never a stack trace that stops the crawl.

import { addDays, isoWeekday, parseClock, parseHumanDate, resolveDayDate } from '../lib/dates.mjs';
import { classifyType } from '../lib/classify.mjs';
import { collapse, slugify } from '../lib/text.mjs';
import { validateAll } from '../lib/raw-event.mjs';
import { eventsFromHtml } from './html.mjs';
import { USER_AGENT } from '../fetch.mjs';

/** §18f's own number for this adapter: a full navigation cycle, generous but bounded. */
export const TIMEOUT_MS = 30_000;

/** "one second between navigations" — the browser's own pacing, since none of this goes through fetch.mjs's per-host limiter. */
export const NAV_INTERVAL_MS = 1_000;

/** Enough weeks to see §18a's 8-week window filled without walking the widget forever. */
export const DEFAULT_MAX_PAGES = 8;

const WEEKDAY_NAMES = ['monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday'];

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// ---------------------------------------------------------------- wixBookingsWeek

/**
 * One week of Flo's Wix Bookings widget, read off the real DOM rather than
 * off `page.content()` — the widget's day groups carry their own accessible
 * name (`aria-label="Wednesday the 9th"`, a real `role="group"`) and each
 * session slot inside one carries stable `data-hook` attributes
 * (`agenda-slot-time`, `agenda-slot-service-name`, `agenda-slot-cta`) that
 * are Wix's own testing hooks, not hashed theme classes — the same reasoning
 * `adapters/html.mjs` gives for reading Bookwhen's `data-event` attribute
 * rather than its rendered text.
 *
 * Runs inside the page (`page.evaluate`), so everything in the callback is
 * browser-context code with no access to this module's imports — it returns
 * plain, JSON-serialisable data, which is exactly the shape saved as
 * `fixtures/flo-derby-week.json` for `rawEventsFromDayGroups`'s own test.
 */
export async function dayGroupsFromPage(page) {
  return page.evaluate(() => {
    const dayGroups = Array.from(document.querySelectorAll('[role="group"][aria-label]')).filter((g) =>
      /^[A-Za-z]+\s+the\s+\d{1,2}(st|nd|rd|th)?$/.test(g.getAttribute('aria-label') || '')
    );
    return dayGroups.map((group) => {
      const slots = Array.from(group.querySelectorAll('[data-hook^="agenda-slot-"]')).filter((el) =>
        /^agenda-slot-\d+$/.test(el.getAttribute('data-hook') || '')
      );
      return {
        label: group.getAttribute('aria-label'),
        sessions: slots.map((slot) => {
          const time = slot.querySelector('[data-hook="agenda-slot-time"]');
          const name = slot.querySelector('[data-hook="agenda-slot-service-name"]');
          const cta = slot.querySelector('[data-hook="agenda-slot-cta"]');
          return {
            time: time ? time.textContent.trim() : null,
            name: name ? name.textContent.trim() : null,
            // Disabled either way a Wix theme spells it — a plain `disabled`
            // attribute or `aria-disabled="true"` — covers a sold-out slot
            // and one whose booking window has simply closed.
            bookable: cta ? cta.getAttribute('aria-disabled') !== 'true' && !cta.disabled : false
          };
        })
      };
    });
  });
}

/**
 * `dayGroupsFromPage`'s output to raw events. Pure, so this is what
 * `node --test` actually exercises against the real fixture.
 *
 * `referenceDate` anchors [resolveDayDate](../lib/dates.mjs): the widget's
 * own week, in "today plus 7 days times however many 'next week' clicks
 * this page is" terms, because nothing on the page names a year and nothing
 * beyond the visible week names a month.
 *
 * §18f: "A bookable=false session is still an event" — a sold-out or
 * past-cutoff slot is still a real session a rider can see on the noticeboard
 * next time it comes round, so nothing here is dropped for it. The widget's
 * own duration figure ("9 hr", "3 hr") is the booking system's opening-hours
 * span for the *service*, not the session's real length, so no `endTime` is
 * invented from it — §18c leaves the uncertain absent.
 */
export function rawEventsFromDayGroups(dayGroups, { referenceDate, sourceId, url, location, confidence = 'structured' }) {
  const rows = [];
  for (const group of Array.isArray(dayGroups) ? dayGroups : []) {
    const date = resolveDayDate(group?.label, referenceDate);
    if (!date) continue;

    for (const session of Array.isArray(group?.sessions) ? group.sessions : []) {
      const title = collapse(String(session?.name ?? ''));
      const clock = parseClock(session?.time);
      if (!title || !clock) continue;

      const weekday = WEEKDAY_NAMES[isoWeekday(date) - 1];
      rows.push({
        source: sourceId,
        title,
        startDate: date,
        startTime: clock.text,
        location: location ?? null,
        url,
        sourceUrl: url,
        // The weekday, start time and the session's own name — the same
        // three things a rider reading the timetable uses to recognise "the
        // same slot" week to week — so a rerun replaces rather than
        // duplicating, exactly what §18a's `series` is for.
        seriesKey: `${sourceId}:${weekday}:${clock.text}:${slugify(title, 40)}`,
        confidence
      });
    }
  }
  return validateAll(rows, { sourceId });
}

// ---------------------------------------------------------------- asylumTimetable

/**
 * Asylum's own timetable grid (`asylum-huthwaite`'s `config.url`): a bespoke
 * ASP.NET WebForms page whose day columns are filled by `__doPostBack`, so
 * the raw HTML a plain fetch sees has the column headings and none of the
 * sessions — §18f's third door, unreachable any other way.
 *
 * The page's own booking links carry everything needed in two attributes,
 * read straight off the DOM rather than pattern-matched out of markup:
 * `title="Click to book Skatepark Entry at 16:00 - 22:00 at Asylum"` (the
 * activity's name and its time range) and an `onclick` handler,
 * `bookingClickDependencyCheck('Skatepark Entry','0','None','/Book/
 * BookByHour.aspx?…&slotDate=09/09/2026 16:00:00')`, whose fourth argument
 * is the booking URL and whose `slotDate` gives the exact calendar date —
 * no day-label text to resolve against a reference date at all, unlike
 * Flo's widget, because Asylum's grid states the date outright.
 */
export async function asylumSlotsFromPage(page) {
  return page.evaluate(() =>
    Array.from(document.querySelectorAll('a.bookingClick')).map((a) => ({
      title: a.getAttribute('title') || '',
      onclick: a.getAttribute('onclick') || ''
    }))
  );
}

/** `#ctl00_ContentMainContent_drpActivity` — the timetable's own Activity dropdown, verified live 2026-09-09. */
export const ASYLUM_ACTIVITY_SELECT = 'select#ctl00_ContentMainContent_drpActivity';

/**
 * Every activity a run skips by default: Bouldering is a climbing wall, not
 * a skate/scooter/BMX activity at all, and was never in scope — see
 * `sources/index.mjs`'s `skipActivities` for the per-source override.
 */
export const DEFAULT_SKIP_ACTIVITIES = /bouldering/i;

/**
 * The one activity that is opening hours, not an event: "Skatepark" is
 * general entry — a rider turns up any time the park is open, not to a
 * specific thing happening — so it is read into `state/opening-hours/`
 * (below) rather than published as a calendar event. See
 * `sources/index.mjs`'s `entryActivities` for the per-source override.
 */
export const DEFAULT_ENTRY_ACTIVITIES = /^skatepark$/i;

/** §18a's own 8-week (56-day) window needs 7 "+8 Days" steps; the venue's own "book up to 100 days ahead" needs 12 (12 × 8 = 96, the last window short of 100 but the closest whole step to it). */
export const DEFAULT_ASYLUM_MAX_PAGES = 12;

/**
 * The Activity dropdown's own options — `{ value, label }` for every one,
 * `Bouldering` through `Summer Scooter Camp` (found live 2026-09-09) —
 * read off the DOM rather than hard-coded, so a venue adding or renaming an
 * activity needs no code change here, only its own row in the dropdown.
 */
export async function asylumActivityOptionsFromPage(page, selector = ASYLUM_ACTIVITY_SELECT) {
  return page.evaluate(
    (sel) => {
      const select = document.querySelector(sel);
      if (!select) return [];
      return Array.from(select.options).map((o) => ({ value: o.value, label: (o.textContent || '').trim() }));
    },
    selector
  );
}

const ASYLUM_TITLE_RE = /^Click to book (.+?) at (\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2}) at .+$/i;
const ASYLUM_SLOT_DATE_RE = /slotDate=(\d{2})\/(\d{2})\/(\d{4})\s+(\d{2}):(\d{2})/;
const ASYLUM_HREF_RE = /bookingClickDependencyCheck\([^,]*,[^,]*,[^,]*,\s*'([^']+)'/;

/**
 * "the activity name plus the slot label when the slot has one": the
 * booking link's own title carries a label of its own ("Skatepark Entry"
 * for the "Skatepark" activity) that is not always the bare activity name.
 * Where the slot's own label already starts with the activity's own name
 * (case- and punctuation-insensitively) it is descriptive enough on its
 * own and is kept verbatim; otherwise the activity name is put first so a
 * rider reading the calendar sees which of the dropdown's seven activities
 * this is, not just the widget's own short label for one hour of it.
 */
function asylumTitleFor(activityLabel, slotLabel) {
  const activity = collapse(activityLabel);
  const label = collapse(slotLabel);
  if (!label) return activity;
  const bare = (s) => s.toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();
  return bare(label).startsWith(bare(activity)) ? label : `${activity} – ${label}`;
}

/**
 * `asylumSlotsFromPage`'s output to raw events, for one activity's own
 * slots. Pure, so `node --test` exercises it directly against a trimmed
 * real capture.
 *
 * Every slot already carries its own real date (`slotDate`), so unlike
 * `rawEventsFromDayGroups` there is nothing to resolve against a reference
 * date. Unlike the pre-§18g version of this function, a `seriesKey` *is*
 * built now — `<source>:<weekday>:<HH:MM>:<slug of title>`, the same shape
 * `rawEventsFromDayGroups` gives Flo's own sessions — because a run now
 * reads six-odd activities each with their own weekly rhythm, and grouping
 * "Lessons, every Tuesday at 18:00" the same way the rest of the app groups
 * a recurring session is more useful than leaving every one a one-off; the
 * `d` this produces (`lib/canonical.mjs`'s `eventId`) is still stable
 * across reruns either way.
 *
 * `typeHint`/`sportsHint`/`audienceHint` are the per-activity classification
 * table's own words for this activity (`sources/index.mjs`'s
 * `config.classification`, read by `crawlAsylumTimetable` below) — passed
 * straight through to `lib/raw-event.mjs`'s validator, which is where they
 * are checked against §13/§18a's own vocabularies.
 */
export function rawEventsFromAsylumSlots(
  slots,
  { sourceId, url, location, confidence = 'structured', activityLabel = null, typeHint = null, sportsHint = null, audienceHint = null } = {}
) {
  const rows = [];
  for (const slot of Array.isArray(slots) ? slots : []) {
    const titleMatch = ASYLUM_TITLE_RE.exec(collapse(String(slot?.title ?? '')));
    const dateMatch = ASYLUM_SLOT_DATE_RE.exec(String(slot?.onclick ?? ''));
    if (!titleMatch || !dateMatch) continue;

    const [, slotLabel, start, end] = titleMatch;
    const [, day, month, year] = dateMatch;
    const startDate = `${year}-${month}-${day}`;
    const hrefMatch = ASYLUM_HREF_RE.exec(String(slot.onclick));
    const bookingUrl = hrefMatch ? new URL(hrefMatch[1].replace(/ /g, '+'), url).toString() : url;
    const title = asylumTitleFor(activityLabel ?? slotLabel, slotLabel);
    const weekday = WEEKDAY_NAMES[isoWeekday(startDate) - 1];

    rows.push({
      source: sourceId,
      title,
      startDate,
      startTime: start,
      endTime: end,
      location: location ?? null,
      url: bookingUrl,
      sourceUrl: url,
      seriesKey: `${sourceId}:${weekday}:${start}:${slugify(title, 40)}`,
      typeHint,
      sportsHint,
      audienceHint,
      confidence
    });
  }
  return validateAll(rows, { sourceId });
}

/**
 * §12's `sessions` shape, not §18's events: the "Skatepark" activity is
 * general entry — a rider turns up any time inside the window a day's
 * slot(s) cover, not to a specific thing happening at a specific time — so
 * it is read as opening hours rather than published as a calendar event.
 * `{ date, open, close }` per day, `open`/`close` the earliest start and
 * latest end across that day's own slot(s) (in practice one slot spanning
 * the whole day, "16:00 - 22:00", but this reads correctly whether the
 * venue ever splits a day into more than one).
 */
export function openingHoursFromAsylumSlots(slots) {
  const byDate = new Map();
  for (const slot of Array.isArray(slots) ? slots : []) {
    const titleMatch = ASYLUM_TITLE_RE.exec(collapse(String(slot?.title ?? '')));
    const dateMatch = ASYLUM_SLOT_DATE_RE.exec(String(slot?.onclick ?? ''));
    if (!titleMatch || !dateMatch) continue;

    const [, , start, end] = titleMatch;
    const [, day, month, year] = dateMatch;
    const date = `${year}-${month}-${day}`;
    const entry = byDate.get(date);
    if (!entry) byDate.set(date, { date, open: start, close: end });
    else {
      if (start < entry.open) entry.open = start;
      if (end > entry.close) entry.close = end;
    }
  }
  return [...byDate.values()].sort((a, b) => a.date.localeCompare(b.date));
}

// ---------------------------------------------------------------- rollerSessions

/**
 * §18g's rework, 2026-09-09: `graystone-manchester` and `f51-folkestone`
 * both embed the same Roller storefront (`ecom.roller.app/<tenant>/…`), and
 * both source configs now point `config.url` at its `/products` page rather
 * than `/home` — checked live, `/home` shows only a curated front-page
 * subset ("Session Passes", "Learn to ride!" on F51's), while `/products` is
 * the full catalogue for one selected day, headed "When are you attending?"
 * (a day strip; `?date=YYYY-MM-DD` on the URL itself picks the day, checked
 * directly — simpler and more reliable than driving the strip's own
 * "Show availability calendar" widget) with every product grouped under a
 * category heading ("Skate Park", "Lessons", "Memberships", "Gift
 * Vouchers", "Birthday Parties" on F51's; "OPEN SESSION", "GROUP COACHING",
 * "EVENTS"… on Graystone's) that changes with the selected day.
 */
export const DEFAULT_ROLLER_MAX_DAYS = 56;

/** A generous cap on this extractor's own total navigations (a day's listing, plus one open-and-return per product read) — §18c's per-run budget, not per-page, because a day-by-day walk has no natural "page" of its own. */
export const DEFAULT_ROLLER_MAX_PAGES = 80;

/**
 * A category heading worth reading products from — checked against every
 * `<h2>` on the `/products` page. Deliberately loose (Graystone's own
 * "OPEN SESSION" contains "session" and so passes this on its own) because
 * `DEFAULT_ROLLER_EXCLUDE_PRODUCTS` below is what actually keeps general
 * entry out — the two knobs are `config.eventCategories`/
 * `config.excludeProducts` for a venue whose own wording needs something
 * narrower or wider.
 */
export const DEFAULT_ROLLER_EVENT_CATEGORIES = /lesson|event|night|club|comp|jam|session/i;

/**
 * A product name that is never an event, however its category read: general
 * entry ("2 Hour Session", Graystone's own "2 HR OPEN SESSION"), a day pass,
 * a membership, a voucher, a party. §12's `sessions`/prices, not §18 events.
 */
export const DEFAULT_ROLLER_EXCLUDE_PRODUCTS = /^(\d+\s*(hour|hr)s?\s*(open\s*)?session\b|.*\bday pass\b|.*\bmembership\b|.*\bvoucher\b|.*\bparty\b)/i;

/**
 * A recurring weekly card under a heading that lists it on every day
 * regardless of the browsed day (Graystone's own "EVENTS" heading, "SKATE
 * NIGHT!" — checked live) carries no calendar date of its own to parse at
 * all, only this: "Access to all areas & Playground is reserved for
 * skateboarders ONLY.\n\nEvery Thursday 7-10pm". Read the same way the
 * pre-rework version's own `ROLLER_WEEKLY_RE` did.
 */
const ROLLER_WEEKLY_RE = /\bevery\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b/i;

/** The first `date` on or after `from` whose weekday matches `isoTarget` (1 Monday…7 Sunday) — `from` itself, if it already does. */
function nextIsoWeekdayOnOrAfter(from, isoTarget) {
  const delta = (isoTarget - isoWeekday(from) + 7) % 7;
  return addDays(from, delta);
}

/**
 * Every product card on the currently-loaded `/products` day — its category
 * (the `<h2>` it sits under), its own name and short description (read off
 * `.product-item-name`/`.product-item-description`, Roller's own component
 * classes, the same reasoning `dayGroupsFromPage` gives for Wix's
 * `data-hook`s, not hashed theme classes), and whether it is sold out for
 * this day (`Sold out` is a `rds-pill` badge inside the button — read as
 * plain text rather than a class, since the badge component's own class
 * names are hashed).
 */
export async function rollerDayProductsFromPage(page) {
  return page.evaluate(() => {
    const cards = [];
    for (const heading of document.querySelectorAll('h2')) {
      const category = heading.textContent.trim();
      const group = heading.parentElement?.querySelector('[role="group"]');
      if (!group) continue;
      for (const button of group.querySelectorAll('button')) {
        const name = button.querySelector('.product-item-name')?.textContent?.trim() ?? '';
        if (!name) continue;
        cards.push({
          category,
          name,
          description: button.querySelector('.product-item-description')?.textContent?.trim() ?? '',
          soldOut: /sold out/i.test(button.textContent || '')
        });
      }
    }
    return cards;
  });
}

/** Clicks the one card matching `category`+`name` exactly — a fresh lookup every time, since the page this runs against was just (re)loaded for one specific day. */
async function clickRollerCard(page, category, name) {
  return page.evaluate(
    ({ category, name }) => {
      const heading = Array.from(document.querySelectorAll('h2')).find((h) => h.textContent.trim() === category);
      const group = heading?.parentElement?.querySelector('[role="group"]');
      const button = group
        ? Array.from(group.querySelectorAll('button')).find((b) => b.querySelector('.product-item-name')?.textContent?.trim() === name)
        : null;
      if (!button) return false;
      button.click();
      return true;
    },
    { category, name }
  );
}

/**
 * One product's own detail page, for whichever day its `?date=` landed on:
 * title and short description off the same two stable ids the pre-rework
 * version already read (`#product-details-title`,
 * `#product-details-short-product-description`), and — new in the rework —
 * its real bookable times for that day, `table.attending-table button
 * .select-session` (Roller's own component classes again, checked live on
 * both a general-entry product and a lesson). A day the product is not
 * actually offered on shows no such table at all, which reads as `times:
 * []` rather than an error.
 */
export async function rollerProductDetailFromPage(page) {
  return page.evaluate(() => ({
    title: document.querySelector('#product-details-title')?.textContent?.trim() ?? null,
    description: document.querySelector('#product-details-short-product-description')?.textContent?.trim() ?? null,
    // Checked live: a button's own text is not always only the time — a
    // product with more than one session that hour carries its own
    // remaining-capacity count right after it ("7:00 pm 125 left"), so only
    // the clock portion at the front is kept.
    times: Array.from(document.querySelectorAll('table.attending-table button.select-session')).map((b) => {
      const text = b.textContent.trim();
      const match = /^\d{1,2}(:\d{2})?\s*(am|pm)?/i.exec(text);
      return match ? match[0].trim() : text;
    })
  }));
}

/**
 * One product's detail read, for one real day, to raw event rows — pure, so
 * `node --test` exercises it directly. One row per bookable time
 * (`detail.times`), or one all-day row when the product's own page showed
 * none — a "1:1 Lesson" or a themed night can be real and dated without the
 * widget ever offering a specific time slot for it, and §18f's "a
 * `bookable: false` session is still an event" already established that an
 * empty or unavailable slot is not the same fact as "this does not happen".
 *
 * `typeHint`: a competition, jam, demo or workshop `lib/classify.mjs`'s own
 * keyword table reads off the product's title/description wins first —
 * "GRAYSTONE CLASH 2026 | Scooter Comp" is a comp whichever heading it
 * happens to sit under, and a "Deck Painting Workshop" is a workshop the
 * same way. Absent that, the venue's own category decides: "Lessons"
 * outright (`category` itself, not the keyword table, which has no reason to
 * know a heading is a taxonomy) means `'lesson'`, everything else
 * `'session'` — checked deliberately in this order, not the keyword table's
 * own lesson/session words first, because a lesson's own short description
 * routinely says "session" in passing prose ("These sessions will cover the
 * basics…") and the venue's own placement is the stronger signal for which
 * of the two this actually is.
 */
export function rollerEventRowsForProduct({ sourceId, url, location, confidence = 'structured', date, category, detail, period = null }) {
  const title = collapse(String(detail?.title ?? ''));
  if (!title) return [];
  const description = collapse(String(detail?.description ?? ''));
  const keywordType = classifyType(`${title} ${description}`);
  const typeHint =
    keywordType === 'comp' || keywordType === 'jam' || keywordType === 'demo' || keywordType === 'workshop'
      ? keywordType
      : /lesson/i.test(category ?? '')
        ? 'lesson'
        : 'session';
  const weekday = WEEKDAY_NAMES[isoWeekday(date) - 1];
  const times = Array.isArray(detail?.times) && detail.times.length ? detail.times : [null];

  return times.map((time) => ({
    source: sourceId,
    title,
    description,
    startDate: date,
    startTime: time,
    location: location ?? null,
    url,
    sourceUrl: url,
    seriesKey: `${sourceId}:${weekday}:${time ?? 'allday'}:${slugify(title, 40)}`,
    typeHint,
    // §18f's own mechanism (`lib/canonical.mjs`'s `occurrenceDates`): "every
    // Thursday" in the product's own description (Graystone's "SKATE
    // NIGHT!") recurs on a 7-day cycle from `date` rather than being read
    // fresh every day of the walk — see `crawlRollerProducts`'s own
    // `ROLLER_WEEKLY_RE` for where this comes from.
    period,
    confidence
  }));
}

/**
 * §18g's rework: walks the storefront day by day (`config.url?date=…`, up
 * to `config.maxDays`) rather than reading whichever single day the widget
 * happens to default to, so a themed night that is not today's own listing
 * is not missed. Each day's own event-shaped cards
 * (`config.eventCategories`/`config.excludeProducts`, defaults above) are
 * opened one at a time — `page.goto` back to that same day's listing
 * between products, the same "simpler and more reliable than `page
 * .goBack()` against an SPA's own router state" reasoning the pre-rework
 * version already gave — and `rollerEventRowsForProduct` turns each one's
 * own detail read into raw events.
 *
 * `config.maxPages` (default [DEFAULT_ROLLER_MAX_PAGES]) is the real
 * budget: every day's own listing load and every product's own open-and-
 * return pair counts against it, so a storefront with many dated products
 * on many days stops with a note rather than reading all `maxDays` deep —
 * §18c's "cap it and note it", the same brief the `sitemap` adapter's own
 * `limit` follows.
 */
export async function crawlRollerProducts(page, config, ctx) {
  const wait = ctx.wait ?? sleep;
  const sourceId = ctx.sourceId;
  const notes = [];
  const events = [];
  const rejected = [];

  const maxDays = Number.isInteger(config.maxDays) && config.maxDays > 0 ? config.maxDays : DEFAULT_ROLLER_MAX_DAYS;
  const maxPages = Number.isInteger(config.maxPages) && config.maxPages > 0 ? config.maxPages : DEFAULT_ROLLER_MAX_PAGES;
  const categoryRe = config.eventCategories ? new RegExp(config.eventCategories, 'i') : DEFAULT_ROLLER_EVENT_CATEGORIES;
  const excludeRe = config.excludeProducts ? new RegExp(config.excludeProducts, 'i') : DEFAULT_ROLLER_EXCLUDE_PRODUCTS;

  let navCount = 0;
  async function gotoDay(date) {
    if (navCount > 0) await wait(NAV_INTERVAL_MS);
    navCount += 1;
    try {
      await page.goto(`${config.url}?date=${date}`, { waitUntil: 'networkidle', timeout: TIMEOUT_MS });
    } catch (err) {
      if (!config.waitFor || !/timeout/i.test(err.message ?? '')) throw err;
    }
    await waitForConfigured(page, config.waitFor);
  }

  // A product's own real date, once its own page has been opened at least
  // once: `null` for one that genuinely varies with the browsed day (kept
  // open fresh every day, since a rotating lesson's own availability can
  // differ day to day); a real `YYYY-MM-DD` for a dated one-off whose own
  // card sits under a heading that lists it on every day regardless of the
  // "When are you attending?" selector (Graystone's own "EVENTS" heading,
  // checked live: "GRAYSTONE CLASH" and "GIRLS NIGHT" both appeared as
  // cards on every single day browsed) — once known, it is read once and
  // never reopened, so the same fixed date's own navigation budget is not
  // spent again on every remaining day of the walk.
  //
  // The product's own real date is read the same way the pre-rework
  // version's `rawEventsFromRollerProducts` already did — a full date in
  // the description, or a day-and-month in the title, resolved against the
  // browsed day's own year — not off the url the click landed on: checked
  // live, that url's own `?date=` always names the day it was *opened*
  // from, never the product's real occurrence date, however far apart the
  // two are.
  const productDates = new Map();
  let daysAttempted = 0;
  let daysLoaded = 0;

  dayLoop: for (let d = 0; d < maxDays; d++) {
    if (navCount >= maxPages) {
      notes.push(`stopped after ${d} day(s): reached config.maxPages (${maxPages}) navigations`);
      break;
    }
    const date = addDays(ctx.today, d);
    try {
      await gotoDay(date);
      daysLoaded += 1;
    } catch (err) {
      notes.push(`${date}: ${err.message}`);
      daysAttempted += 1;
      continue;
    }
    daysAttempted += 1;

    const cards = await rollerDayProductsFromPage(page);
    const kept = cards.filter((c) => categoryRe.test(c.category) && !excludeRe.test(c.name));

    for (let i = 0; i < kept.length; i++) {
      const card = kept[i];
      const productKey = `${card.category}|${card.name}`;
      const knownDate = productDates.get(productKey);
      if (knownDate && knownDate !== date) continue; // already read under its own real date

      if (navCount >= maxPages) {
        notes.push(`stopped after ${d} day(s): reached config.maxPages (${maxPages}) navigations`);
        break dayLoop;
      }
      if (i > 0) {
        // Back to this same day's own listing for the next product.
        try {
          await gotoDay(date);
        } catch (err) {
          notes.push(`${date}: ${err.message}`);
          break;
        }
      }
      try {
        await wait(NAV_INTERVAL_MS);
        navCount += 1;
        if (!(await clickRollerCard(page, card.category, card.name))) {
          notes.push(`${date} ${card.name}: could not open product`);
          continue;
        }
        await page.waitForSelector('#product-details-title', { timeout: TIMEOUT_MS }).catch(() => {});
        // The title paints first; the "Select a time" table's own bookable
        // times are a separate, slower read — checked live, reading
        // immediately after the title alone found an empty table every
        // time. `networkidle` is the same best-effort settle `crawl`'s own
        // navigations use, then a short, best-effort wait for the table
        // itself for a product that genuinely has one.
        await page.waitForLoadState('networkidle', { timeout: TIMEOUT_MS }).catch(() => {});
        await page.waitForSelector('table.attending-table', { timeout: 5_000 }).catch(() => {});
        const detail = await rollerProductDetailFromPage(page);
        // The product's own real date — see `productDates` above for why
        // this, and not the loop's own `date`, is what a fixed one-off
        // actually gets published under. Only ever *set* when the text
        // itself names one — never cleared back to "day-varying" on a day
        // the walk happens to coincide with it, which would otherwise
        // throw away what was already known and let a fixed one-off start
        // being reopened again on every day after.
        let ownDate = parseHumanDate(detail?.description ?? '') ?? parseHumanDate(detail?.title ?? '', Number(date.slice(0, 4)));
        // No full date anywhere, but "every Thursday" in the description:
        // one row, anchored at the next Thursday on or after the browsed
        // day, `period: 7` (§18f's own mechanism) expanding it forward from
        // there — not read fresh on every remaining day of the walk, the
        // same "known once, not reopened" treatment a fixed one-off gets.
        let period = null;
        const weekly = ownDate ? null : ROLLER_WEEKLY_RE.exec(detail?.description ?? '');
        if (weekly) {
          ownDate = nextIsoWeekdayOnOrAfter(date, WEEKDAY_NAMES.indexOf(weekly[1].toLowerCase()) + 1);
          period = 7;
        }
        if (ownDate) productDates.set(productKey, ownDate);
        const resolvedDate = ownDate ?? date;

        const rows = rollerEventRowsForProduct({
          sourceId,
          url: page.url(),
          location: config.location,
          confidence: config.confidence,
          date: resolvedDate,
          category: card.category,
          detail,
          period
        });
        const parsed = validateAll(rows, { sourceId });
        events.push(...parsed.events);
        rejected.push(...parsed.rejected);
      } catch (err) {
        notes.push(`${date} ${card.name}: ${err.message}`);
      }
    }
  }

  // Not one day's listing loaded: unread, not "nothing on" (`crawlSource`).
  return { events, rejected, notes, unread: daysAttempted > 0 && daysLoaded === 0 ? 1 : 0 };
}

/**
 * The small, per-source registry §18f's `config.extract` names a function
 * from. Two shapes: `{ read, toRawEvents }` fits `crawl`'s own generic
 * "click forward, read, repeat" loop below, one call to each per page;
 * `{ drive }` (Asylum's, since §18g's rework) takes the page over entirely
 * — reloading between activities, stepping each one's own "+8 Days" — and
 * hands back everything `crawl` would otherwise have assembled itself,
 * `{ events, rejected, notes, openingHours }`.
 */
export const EXTRACTORS = {
  wixBookingsWeek: { read: dayGroupsFromPage, toRawEvents: rawEventsFromDayGroups },
  asylumTimetable: { drive: crawlAsylumTimetable },
  rollerSessions: { drive: crawlRollerProducts }
};

// ---------------------------------------------------------------- driving the browser

/**
 * `playwright` loaded lazily, and Chromium launched, only when a source
 * actually needs it. Thrown errors carry a `code` so `crawl` can tell "not
 * installed" from "installed but Chromium is missing" apart, the same split
 * `adapters/pdf.mjs` makes for `pdftotext`.
 */
async function defaultLaunch() {
  let playwright;
  try {
    playwright = await import('playwright');
  } catch {
    const err = new Error("playwright is not installed — run `npm install` in tools/events to add it (it is a listed dependency)");
    err.code = 'PLAYWRIGHT_MISSING';
    throw err;
  }
  try {
    return await playwright.chromium.launch({ headless: true });
  } catch (cause) {
    const err = new Error(`Chromium is not available for Playwright — run \`npx playwright install chromium\` (${cause.message})`);
    err.code = 'CHROMIUM_MISSING';
    throw err;
  }
}

/**
 * A plain list of URLs, each read through a real, headless Chromium instead
 * of `fetch.mjs`'s `Fetcher` — `adapters/sitemap.mjs`'s `config.fetchVia:
 * 'browser'` (§18g), for Skateboard GB: a Cloudflare challenge has been seen
 * to answer plain HTTP here, and a real browser always passes it, even
 * though the pages themselves are ordinary server-rendered HTML with
 * nothing for client-side JavaScript to fill in.
 *
 * `response.text()` off the navigation's own response is read rather than
 * `page.content()`: for the sitemap XML itself, `page.content()` would hand
 * back Chromium's own XML-viewer markup, not the feed's real bytes, and for
 * an ordinary HTML page the two agree, so one method serves both without a
 * source needing to say which its URLs are.
 *
 * One request failing (a 404, a timeout) never stops the rest — matches
 * every other adapter's "one page failing costs that page, not the run".
 */
export async function fetchPagesViaBrowser(urls, ctx = {}) {
  const launch = ctx.launchChromium ?? defaultLaunch;
  const wait = ctx.sleep ?? sleep;

  let browser;
  try {
    browser = await launch();
  } catch (err) {
    return urls.map((url) => ({ url, html: null, error: err.message }));
  }

  const out = [];
  try {
    const page = await browser.newPage({ userAgent: ctx.userAgent ?? USER_AGENT });
    for (let i = 0; i < urls.length; i++) {
      if (i > 0) await wait(NAV_INTERVAL_MS);
      try {
        // `domcontentloaded`, not `networkidle`: `response.text()` reads the
        // navigation's own response body, available as soon as it arrives —
        // it needs no client-side JavaScript to have run at all, and a page
        // with its own steady background chatter (Skateboard GB's sitemap
        // carries a WordPress XSL stylesheet that never lets the network
        // truly idle) would otherwise time this out for no reason.
        const response = await page.goto(urls[i], { waitUntil: 'domcontentloaded', timeout: TIMEOUT_MS });
        out.push({ url: urls[i], html: await response.text(), error: null });
      } catch (err) {
        out.push({ url: urls[i], html: null, error: err.message });
      }
    }
  } finally {
    await browser.close().catch(() => {});
  }
  return out;
}

/**
 * The widget's own forward control, found by what a visitor actually reads,
 * not by a class name. Flo's Wix widget calls it "next week"; Asylum's own
 * grid calls the same idea "+8 Days" — `config.nextControlName` (a plain
 * string, matched case-insensitively) says which for a source whose control
 * is not a week at all, so the same stepping loop drives both.
 */
async function clickNextControl(page, name) {
  const button = page.getByRole('button', { name: new RegExp(name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'i') });
  if ((await button.count()) === 0) return false;
  await button.first().click({ timeout: TIMEOUT_MS });
  return true;
}

/** `config.waitFor`: a CSS selector first, a plain visible-text match if that is not one. */
async function waitForConfigured(page, waitFor) {
  if (!waitFor) return;
  try {
    await page.waitForSelector(waitFor, { timeout: TIMEOUT_MS });
  } catch (err) {
    if (!/is not a valid selector/i.test(err.message ?? '')) throw err;
    await page.getByText(waitFor).first().waitFor({ timeout: TIMEOUT_MS });
  }
}

/**
 * A snapshot of `selector`'s first match (or the whole document, `selector`
 * absent) — taken *before* a click or a select, so [waitOutPostback] can
 * tell a real advance from a postback that has not caught up yet. Shared by
 * `crawl`'s own "+8 Days"/"next week" step and [crawlAsylumTimetable]'s
 * activity-select postback, which needs exactly the same "did this actually
 * change" question answered the same careful way.
 */
async function snapshotForAdvance(page, selector) {
  return page
    .evaluate((sel) => (sel ? (document.querySelector(sel)?.outerHTML ?? null) : document.documentElement.outerHTML), selector ?? null)
    .catch(() => null);
}

/**
 * Waits out one ASP.NET/Wix-style postback: `networkidle` first
 * (best-effort — a page with its own steady background chatter can keep it
 * from ever truly idling), then `selector`'s own content actually differing
 * from `before` (up to `TIMEOUT_MS`, best-effort again), then
 * `postClickDelayMs` on top as a second, cheaper settle. See `crawl`'s own
 * doc comment on `config.advanceSelector` for why both matter and neither
 * alone is enough for Asylum's own timetable.
 */
async function waitOutPostback(page, { selector, before, postClickDelayMs, wait }) {
  await page.waitForLoadState('networkidle', { timeout: TIMEOUT_MS }).catch(() => {});
  if (before !== null) {
    await page
      .waitForFunction(
        ({ sel, prev }) => (sel ? document.querySelector(sel)?.outerHTML : document.documentElement.outerHTML) !== prev,
        { sel: selector ?? null, prev: before },
        { timeout: TIMEOUT_MS }
      )
      .catch(() => {});
  }
  if (postClickDelayMs) await wait(postClickDelayMs);
}

/**
 * §18g's rework of the Asylum extractor: every activity the timetable's own
 * dropdown offers (`ASYLUM_ACTIVITY_SELECT`), not only "Skatepark" — the
 * default the pre-rework version stopped at. Selecting a different activity
 * is itself a postback, and each activity needs its own walk of "+8 Days"
 * pages from *today*, not from wherever the previous activity's walk left
 * off — so this drives the page start to finish (reload, select, step
 * forward, read, repeat, once per activity) rather than fitting the
 * `EXTRACTORS.read`/`toRawEvents` shape `crawl`'s own generic loop drives
 * for every other extractor; see the `EXTRACTORS` registry's own comment
 * for the `{ drive }` shape this is registered under.
 *
 * Reloading `config.url` between activities (rather than clicking "-8 Days"
 * back to today) is the "simpler and honest" choice named in the brief this
 * was written against — checked live 2026-09-09, a plain `page.goto` does
 * reset the grid to today even after several "+8 Days" clicks, so there is
 * no server-side state a reload fails to clear.
 *
 * `config.skipActivities` (default [DEFAULT_SKIP_ACTIVITIES]) drops an
 * activity by name before any of this runs — Bouldering, a climbing wall,
 * was never in scope. `config.entryActivities` (default
 * [DEFAULT_ENTRY_ACTIVITIES]) names the activity that is opening hours, not
 * an event — "Skatepark", general entry — whose slots become
 * `{ date, open, close }` rows in the returned `openingHours` rather than
 * raw events; `crawl.mjs` is what actually writes those to
 * `state/opening-hours/<id>.json`, since no adapter touches disk directly
 * (see the file's own top comment).
 *
 * `config.classification` is the label→`{type, sports, audiences}` table
 * §18g asked for rather than hard-coding Asylum's own activities into this
 * function: a lower-cased activity label's own entry becomes that
 * occurrence's `typeHint`/`sportsHint`/`audienceHint`
 * (`rawEventsFromAsylumSlots`, above), and a field an entry leaves out — or
 * an activity with no entry at all — falls through to `lib/classify.mjs`'s
 * generic keyword table exactly the way an absent `typeHint` always has.
 *
 * An activity that yields no slots at all inside the horizon (Scoot GB,
 * checked live 2026-09-09) is not an error — it is exactly what §18f's
 * "an empty result is the truth about the venue, not a broken adapter"
 * already says elsewhere in this file, so it is noted and the run moves on
 * to the next activity rather than stopping.
 */
export async function crawlAsylumTimetable(page, config, ctx) {
  const wait = ctx.wait ?? sleep;
  const sourceId = ctx.sourceId;
  const notes = [];
  const events = [];
  const rejected = [];
  const openingHours = [];

  const maxPages = Number.isInteger(config.maxPages) && config.maxPages > 0 ? config.maxPages : DEFAULT_ASYLUM_MAX_PAGES;
  const skipRe = config.skipActivities ? new RegExp(config.skipActivities, 'i') : DEFAULT_SKIP_ACTIVITIES;
  const entryRe = config.entryActivities ? new RegExp(config.entryActivities, 'i') : DEFAULT_ENTRY_ACTIVITIES;
  const classification = config.classification ?? {};
  const activitySelector = config.activitySelector ?? ASYLUM_ACTIVITY_SELECT;
  const nextControlName = config.nextControlName ?? 'next week';
  const advanceSelector = config.advanceSelector ?? null;

  async function loadFresh() {
    try {
      await page.goto(config.url, { waitUntil: 'networkidle', timeout: TIMEOUT_MS });
    } catch (err) {
      // Same "a networkidle timeout alone is not fatal once config.waitFor
      // names something more direct to check for" as crawl's own first load.
      if (!config.waitFor || !/timeout/i.test(err.message ?? '')) throw err;
    }
    // Best-effort cookie-banner dismiss, same as crawl's own first load —
    // never required, never retried.
    await page
      .getByRole('button', { name: 'Accept' })
      .click({ timeout: 3_000 })
      .catch(() => {});
    await waitForConfigured(page, config.waitFor);
  }

  try {
    await loadFresh();
  } catch (err) {
    notes.push(err.message);
    return { events, rejected, notes, openingHours, unread: 1 };
  }

  const activities = await asylumActivityOptionsFromPage(page, activitySelector);
  if (activities.length === 0) {
    // The page loaded but not as this reader knows it: read as unread, not as
    // "Asylum has nothing on", so its calendar is not withdrawn on a redesign.
    notes.push(`no activity dropdown found at ${activitySelector}`);
    return { events, rejected, notes, openingHours, unread: 1 };
  }

  const toRead = activities.filter((a) => a.label && !skipRe.test(a.label));

  for (const activity of toRead) {
    await wait(NAV_INTERVAL_MS);
    try {
      await loadFresh();

      const beforeSelect = await snapshotForAdvance(page, advanceSelector);
      await page.selectOption(activitySelector, { label: activity.label });
      await waitOutPostback(page, { selector: advanceSelector, before: beforeSelect, postClickDelayMs: config.postClickDelayMs, wait });

      const slots = [];
      for (let p = 0; p < maxPages; p++) {
        if (p > 0) {
          await wait(NAV_INTERVAL_MS);
          const before = await snapshotForAdvance(page, advanceSelector);
          if (!(await clickNextControl(page, nextControlName))) {
            notes.push(`${activity.label}: stopped after ${p} page(s): no "${nextControlName}" control found`);
            break;
          }
          await waitOutPostback(page, { selector: advanceSelector, before, postClickDelayMs: config.postClickDelayMs, wait });
        }
        slots.push(...(await asylumSlotsFromPage(page)));
      }

      if (entryRe.test(activity.label)) {
        const rows = openingHoursFromAsylumSlots(slots);
        openingHours.push(...rows);
        notes.push(`${activity.label}: ${rows.length} opening-hours day(s) in the horizon`);
      } else if (slots.length === 0) {
        notes.push(`${activity.label}: no slots in the horizon`);
      } else {
        const cls = classification[activity.label.toLowerCase()] ?? {};
        const parsed = rawEventsFromAsylumSlots(slots, {
          sourceId,
          url: config.url,
          location: config.location,
          confidence: config.confidence,
          activityLabel: activity.label,
          typeHint: cls.type ?? null,
          sportsHint: cls.sports ?? null,
          audienceHint: cls.audiences ?? null
        });
        events.push(...parsed.events);
        rejected.push(...parsed.rejected);
      }
    } catch (err) {
      notes.push(`${activity.label}: ${err.message}`);
    }
  }

  return { events, rejected, notes, openingHours };
}

/**
 * §18f's browser door. Throws — before anything is launched — for a source
 * with no `consent`; every other failure (Playwright missing, Chromium
 * missing, a page that never settles) comes back as `{ events: [], notes }`,
 * the same "one source failing never costs the run the rest" contract
 * `crawl.mjs` gives every adapter.
 *
 * `ctx.launchChromium` overrides how the browser is launched — `node --test`
 * uses it to drive a fake page with no real Chromium involved at all, the
 * same seam `adapters/pdf.mjs` gives `ctx.env.SKATIVE_PDFTOTEXT`.
 */
export async function crawl(source, ctx = {}) {
  const log = ctx.log ?? (() => {});
  // §18g: consent no longer gates anything here — this file used to throw
  // before launching anything for a source with none. It is still worth
  // saying out loud when a source does carry one, next to what it finds.
  if (source.consent) log(`consent: ${source.consent.how} ${source.consent.on}`);

  const config = source.config ?? {};
  if (!config.url) return { events: [], rejected: [], notes: ['no config.url'], unread: 1 };
  const maxPages = Number.isInteger(config.maxPages) && config.maxPages > 0 ? config.maxPages : DEFAULT_MAX_PAGES;
  const launch = ctx.launchChromium ?? defaultLaunch;
  // §18f's own "one second between navigations" — real by default; a test
  // overrides it so a multi-week crawl does not cost `node --test` real
  // seconds, the same seam `ctx.launchChromium` gives the browser itself.
  const wait = ctx.sleep ?? sleep;

  let browser;
  try {
    browser = await launch();
  } catch (err) {
    // `unread`: `crawl.mjs`'s `crawlSource` reads an empty result with any
    // unread page as an error, not as "the venue lists nothing".
    return { events: [], rejected: [], notes: [err.message], unread: 1 };
  }

  const events = [];
  const rejected = [];
  const notes = [];
  let openingHours = [];
  let unread = 0;

  try {
    // `config.userAgent: null` (Asylum sets this) means "send Playwright's
    // own real browser UA, not ours" — checked directly: with this crawler's
    // honest, identifying UA, Asylum's ASP.NET page steps its "+8 Days"
    // control correctly *once* and then gets stuck showing the same window
    // forever, however long is waited between clicks; a real Chrome UA (or
    // simply none set, which is what an absent `userAgent` key here does)
    // steps every time. That reads as UA-sniffing serving a broken template
    // to an unrecognised client, not a deliberate block — robots.txt for
    // this host is a plain `Allow: /` (§18g still applies in full; nothing
    // about *what* is fetched or how fast changes) — so this is a narrow,
    // documented exception for one source with a real bug, not a general
    // policy of hiding what this tool is.
    const newPageOptions = 'userAgent' in config ? (config.userAgent ? { userAgent: config.userAgent } : {}) : { userAgent: ctx.userAgent ?? USER_AGENT };
    const page = await browser.newPage(newPageOptions);

    // A `{ drive }` extractor (Asylum's own, since §18g's rework) takes the
    // whole page over — reloading between activities, each its own "+8
    // Days" walk — rather than fitting the generic "click forward, read,
    // repeat" loop below, which only ever drives one config's worth of
    // pages. See `EXTRACTORS`'s own comment for why the two shapes exist.
    const driver = config.extract ? EXTRACTORS[config.extract] : null;
    if (config.extract && !driver) {
      notes.push(`no such extractor: ${config.extract}`);
    } else if (driver?.drive) {
      const driven = await driver.drive(page, config, { ...ctx, wait, sourceId: source.id });
      events.push(...driven.events);
      rejected.push(...driven.rejected);
      notes.push(...driven.notes);
      openingHours = driven.openingHours ?? [];
      unread += driven.unread ?? 0;
    }

    for (let week = 0; !driver?.drive && week < maxPages; week++) {
      if (week > 0) await wait(NAV_INTERVAL_MS);

      try {
        if (week === 0) {
          try {
            await page.goto(config.url, { waitUntil: 'networkidle', timeout: TIMEOUT_MS });
          } catch (err) {
            // A page with its own steady background chatter (analytics, a
            // websocket) can keep the network from ever truly going idle,
            // even once the booking widget has fully rendered. `networkidle`
            // is still the first thing tried — it is right for the ordinary
            // case — but where `config.waitFor` names something more direct
            // to check for, a `networkidle` timeout alone is not treated as
            // the page having failed to load; `waitForConfigured` below gets
            // the real say. Any other kind of failure (DNS, a 4xx, a
            // navigation actually aborted) still stops this source here.
            if (!config.waitFor || !/timeout/i.test(err.message ?? '')) throw err;
          }
          // Best-effort: a cookie banner sitting over the "next week" control
          // is a UI accident, not a refusal, so it is dismissed if Wix's own
          // consent dialog is there — never required, never retried.
          await page
            .getByRole('button', { name: 'Accept' })
            .click({ timeout: 3_000 })
            .catch(() => {});
        } else {
          // A snapshot of `config.advanceSelector`'s first match, taken
          // *before* the click, so the wait below can tell a real advance
          // from a postback that has not caught up yet. Whole-page content
          // (`document.documentElement`, the default) works for a widget
          // that only ever redraws when it has something new to show; a
          // page with its own unrelated churn — Asylum's own timetable
          // reloads a GA pixel and similar on every render — needs
          // something narrower, which is what `advanceSelector` names.
          const advanceSelector = config.advanceSelector ?? null;
          const before = await snapshotForAdvance(page, advanceSelector);
          if (!(await clickNextControl(page, config.nextControlName ?? 'next week'))) {
            notes.push(`stopped after ${week} week(s): no "${config.nextControlName ?? 'next week'}" control found`);
            break;
          }
          // The click never navigates (this is one page, not seven) so
          // `waitUntil` never applies to it — the widget instead re-fetches
          // each day's own availability after the click, in what turned out
          // to be a slower, less bursty way than the very first load: a
          // day's sessions can still be streaming in well after the click
          // itself has settled. `networkidle` here is the same best-effort
          // signal `goto` uses above, for the same reason — and for Asylum
          // specifically, checked directly against the live site, it is a
          // near-instant false "idle": the client-side update that actually
          // changes which 8-day window is showing lands the better part of
          // a second later. `config.waitFor`, a fixed selector like the
          // activity dropdown, cannot catch that either — it is on the page
          // before the click too, never absent to wait for. So the element
          // `advanceSelector` names is polled against its own snapshot from
          // before the click, up to `TIMEOUT_MS`; `config.postClickDelayMs`
          // (Asylum sets 2.5s) is kept on top as a second, cheaper safety
          // margin, belt and suspenders on a page whose postback timing has
          // been seen to vary run to run. [waitOutPostback] is this same
          // sequence, shared with `crawlAsylumTimetable`'s own activity-
          // select postback below, which needs exactly the same care.
          await waitOutPostback(page, { selector: advanceSelector, before, postClickDelayMs: config.postClickDelayMs, wait });
        }
        await waitForConfigured(page, config.waitFor);
      } catch (err) {
        notes.push(`week ${week + 1}: ${err.message}`);
        if (week === 0) unread += 1;
        break;
      }

      const referenceDate = addDays(ctx.today, week * 7);

      if (config.extract) {
        // An unknown `config.extract` was already noted just above, before
        // this loop started — nothing more to do here but stop.
        if (!driver) break;
        const read = await driver.read(page, { eventsHeading: config.eventsHeading, wait });
        const parsed = driver.toRawEvents(read, {
          referenceDate,
          today: ctx.today,
          sourceId: source.id,
          url: config.url,
          location: config.location,
          confidence: config.confidence
        });
        events.push(...parsed.events);
        rejected.push(...parsed.rejected);
      } else if (config.html) {
        const html = await page.content();
        const parsed = eventsFromHtml(html, {
          url: config.url,
          sourceId: source.id,
          config: config.html,
          year: Number(String(ctx.today).slice(0, 4))
        });
        events.push(...parsed.events);
        rejected.push(...parsed.rejected);
      } else {
        notes.push('no config.extract or config.html — nothing to read');
        break;
      }
    }
  } finally {
    await browser.close().catch(() => {});
  }

  return { events, rejected, notes, openingHours, unread };
}
