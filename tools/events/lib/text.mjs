// Text helpers shared by every adapter. Pure, no network, no filesystem —
// `node --test` covers them exactly, the way tools/release/release-helpers.mjs
// keeps its builders pure.

const NAMED_ENTITIES = {
  amp: '&',
  lt: '<',
  gt: '>',
  quot: '"',
  apos: "'",
  nbsp: ' ',
  ndash: '–',
  mdash: '—',
  hellip: '…',
  lsquo: '‘',
  rsquo: '’',
  ldquo: '“',
  rdquo: '”',
  pound: '£',
  euro: '€',
  deg: '°',
  copy: '©',
  reg: '®',
  trade: '™',
  times: '×',
  middot: '·',
  bull: '•'
};

/**
 * Decode the HTML entities a venue's CMS actually emits. WordPress writes
 * `&#8211;` for the dash in "10:30 &#8211; 19:00", so a date parser that never
 * decodes sees a range it cannot split.
 */
export function decodeEntities(input) {
  if (typeof input !== 'string') return '';
  return input.replace(/&(#x?[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]*);/g, (whole, body) => {
    if (body[0] === '#') {
      const code = body[1] === 'x' || body[1] === 'X' ? parseInt(body.slice(2), 16) : parseInt(body.slice(1), 10);
      if (!Number.isFinite(code) || code < 0 || code > 0x10ffff) return whole;
      try {
        return String.fromCodePoint(code);
      } catch {
        return whole;
      }
    }
    const named = NAMED_ENTITIES[body.toLowerCase()];
    return named === undefined ? whole : named;
  });
}

/** Drop `<script>`/`<style>` bodies and every tag, leaving readable text. */
export function stripTags(html) {
  if (typeof html !== 'string') return '';
  return decodeEntities(
    html
      .replace(/<(script|style|noscript|template)\b[^>]*>[\s\S]*?<\/\1\s*>/gi, ' ')
      .replace(/<!--[\s\S]*?-->/g, ' ')
      .replace(/<br\s*\/?>/gi, '\n')
      .replace(/<\/(p|div|li|tr|h[1-6])\s*>/gi, '\n')
      .replace(/<[^>]*>/g, ' ')
  );
}

/** Squeeze runs of whitespace into single spaces and trim. */
export function collapse(text) {
  if (typeof text !== 'string') return '';
  return text.replace(/\s+/g, ' ').trim();
}

/** Same, but keeps paragraph breaks — what the LLM adapter feeds Claude. */
export function collapseLines(text) {
  if (typeof text !== 'string') return '';
  return text
    .split('\n')
    .map((line) => line.replace(/[^\S\n]+/g, ' ').trim())
    .filter((line, i, all) => line.length > 0 || (i > 0 && all[i - 1].length > 0))
    .join('\n')
    .trim();
}

/**
 * A stable, url-safe slug. Used for the `d` tag, so it must be deterministic:
 * the same title on the same date must produce the same identifier on every
 * run or a rerun publishes a duplicate instead of replacing.
 */
export function slugify(text, maxLength = 60) {
  const base = decodeEntities(String(text ?? ''))
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .replace(/&/g, ' and ')
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '');
  if (base.length <= maxLength) return base;
  const cut = base.slice(0, maxLength);
  const lastDash = cut.lastIndexOf('-');
  return (lastDash > maxLength / 2 ? cut.slice(0, lastDash) : cut).replace(/-+$/, '');
}

/**
 * decisions v0.2 §18c: "descriptions are truncated to a summary of at most 300
 * characters with the link, never copied whole".
 *
 * The 300 is the cap on the whole tag value, link included — a summary that
 * fits the letter of the rule but not its spirit, by putting 300 characters of
 * the venue's prose in front of the link, is still copying the description.
 */
export function truncateSummary(description, link, max = 300) {
  const text = collapse(stripTags(String(description ?? '')));
  const suffix = link ? ` … ${link}` : '';
  if (!text) return link ? String(link).slice(0, max) : '';
  if (text.length <= max && !link) return text;
  if (text.length + suffix.length <= max) return link ? `${text} ${link}` : text;

  const room = Math.max(0, max - suffix.length);
  if (room === 0) return String(link).slice(0, max);
  let cut = text.slice(0, room);
  const lastSpace = cut.lastIndexOf(' ');
  if (lastSpace > room * 0.6) cut = cut.slice(0, lastSpace);
  return `${cut.replace(/[\s.,;:–—-]+$/, '')}${suffix}`;
}

/** Absolute https URL, resolving a relative href against the page it came from. */
export function absoluteUrl(href, base) {
  if (typeof href !== 'string' || href.trim() === '') return null;
  try {
    const url = new URL(decodeEntities(href.trim()), base);
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
    url.hash = '';
    return url.toString();
  } catch {
    return null;
  }
}

/** The bare host of a URL, without `www.` — what §18a's "Listed from" shows. */
export function hostOf(url) {
  try {
    return new URL(url).host.replace(/^www\./, '');
  } catch {
    return null;
  }
}

/** An email address, the way a venue's contact block writes one. */
const EMAIL_RE = /[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/g;

/**
 * A UK (or `+44`) phone number, the way a venue's footer writes one:
 * `01623 559 494`, `0161 274 2000`, `+44 7911 123456`, `(01623) 559494`.
 * Deliberately narrow — it wants a leading `0` or `+44` and two more digit
 * groups — so it does not eat a date range ("26/09/26 - 27/09/26", which has
 * no run of eight-plus bare digits) or a price.
 */
const PHONE_RE = /(?:\+44\s?\(?0?\)?|\(?0\)?)\d{2,4}\)?[\s.-]?\d{3,4}[\s.-]?\d{3,4}\b/g;

/**
 * Strip contact details out of text before it is published — the owner's
 * rule: a page's own phone number and email address are not a fact this
 * crawler carries onward, only the event itself and the link back to it.
 * Returns the cleaned text (whitespace re-collapsed) and how many matches
 * were removed, so a caller can add it to a run's own count.
 *
 * Organiser *names* are left alone — they are never targeted here, and one
 * that is part of the event's own title survives untouched, because a regex
 * for "looks like a phone number" is a much safer thing to write than one for
 * "looks like a person's name" ever would be.
 */
export function stripContactDetails(text) {
  const source = String(text ?? '');
  let stripped = 0;
  let cleaned = source.replace(EMAIL_RE, () => {
    stripped++;
    return ' ';
  });
  cleaned = cleaned.replace(PHONE_RE, (match) => {
    // A plain 4-digit year or a short reference number reads as "digits with
    // spaces", but PHONE_RE's own minimum width (a leading group plus two
    // more of three-to-four digits) already keeps those out; the one thing
    // worth double-checking here is that this really is mostly digits, not a
    // date that slipped through some other separator.
    if (match.replace(/[^\d]/g, '').length < 9) return match;
    stripped++;
    return ' ';
  });
  return { text: collapse(cleaned), stripped };
}
