#!/usr/bin/env node
// Imports UK skate/scooter/BMX shops from OpenStreetMap via Overpass and
// writes catalogue/spots/gb-shops-osm.json. Shares Overpass plumbing and a
// few tag-mapping helpers with tools/spots/import-osm.mjs via osm-common.mjs.
//
// Usage: node tools/spots/import-osm-shops.mjs
//
// Node 22+, no dependencies beyond built-in fetch.
//
// Queries Overpass twice for a superset of candidate shop elements (nodes,
// ways, relations) within Great Britain, then applies the exact matching
// rules from docs/decisions-v0.2.md §12 "Shops" in JavaScript. Both
// queries are supersets (broader than the final rules) so that all three
// matching clauses below can be evaluated precisely client-side, including
// the "any tag value" and exclusion checks Overpass regex alone can't
// express cleanly. `shop=*` and `disused:shop=*` are both queried so a
// shop that has since closed (status "closed") is still captured.
//
// The two queries are split by cost, not by meaning: FAST_QUERY matches
// shop/disused:shop by an exact value (sports, skateboard, skate,
// bicycle), which Overpass answers from its tag-value index in well under
// a minute GB-wide; SLOW_QUERY matches any shop=* by a name regex, which
// has to check every "shop"-tagged element in Great Britain one at a time
// (measured ~130s against the primary endpoint) and so gets its own
// request and its own full timeout budget, run second.
//
// Matching rules (each is a documented, independently droppable heuristic
// — see ATTRIBUTION.md for the same list):
//   1. shop-sports-skateboard-skate: shop (or disused:shop) is "sports",
//      "skateboard" or "skate", AND EITHER its `sport` tag contains
//      skateboard/scooter/bmx OR its name matches /skate|scoot|bmx/i.
//   2. bicycle-bmx: shop (or disused:shop) is "bicycle", AND its name or
//      any other tag value matches /\bbmx\b/i (word boundary, so "bmxeter"
//      wouldn't count, but plain OSM tag values rarely have that problem).
//   3. any-shop-name-skate-scoot: any shop (or disused:shop) at all whose
//      name matches /skate|scoot/i — EXCEPT a shop=bicycle, where a bare
//      "scoot" isn't enough evidence (see NON_TARGET_SHOP_VALUES below)
//      and /skate|bmx/i is required instead.
// Exclusions (dropped even if a rule above matched):
//   a. NON_TARGET_SHOP_VALUES: shop/disused:shop is a motor-scooter
//      (motorcycle*), mobility-scooter (mobility*), car (car*), rental
//      (e-scooter/e-bike share-scheme parking bays), or scooter_parts
//      value — a strong, consistently-tagged false-positive family found
//      during a dry run (see the comment above that set for detail).
//   b. NAME_MOBILITY_MOTOR: name or description says "mobility",
//      "motorcycle", "moped", "vespa", "lambretta" or "stairlift" — the
//      same false-positive family under a generic shop=yes/shop=repair tag
//      the value blocklist can't catch by value alone.
//   c. Ice rinks / roller-skating / roller-disco venues whose name happens
//      to contain "skate" (as in "skating") or "scoot": dropped, UNLESS
//      the name also matches /skateboard|bmx|scoot/i (a venue that
//      explicitly says "skateboard", "bmx" or "scoot" is kept — e.g. a
//      joint ice-rink-and-skatepark venue).

import { writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { encodeGeohash } from "./geohash.mjs";
import {
  QUERY_TIMEOUT_S,
  overpassQuery,
  coordsOf,
  round6,
  SPORT_MAP,
  deriveAccess,
  deriveStatus,
  sleep,
} from "./osm-common.mjs";

const __dirname = dirname(fileURLToPath(import.meta.url));
const OUT_FILE = join(__dirname, "..", "..", "catalogue", "spots", "gb-shops-osm.json");

// Two candidate queries, run sequentially, deliberately kept separate:
//
// FAST_QUERY matches by an exact shop/disused:shop VALUE (sports,
// skateboard, skate, bicycle) — Overpass answers these from its tag-value
// index in well under a minute, GB-wide. It also covers
// disused:shop+name regex, which is cheap because disused:shop is a rare
// key (~10k elements GB-wide) even though it needs a per-element regex
// check.
//
// SLOW_QUERY matches shop=*(any value) with a name regex — this has to
// per-element regex-check every "shop"-tagged node/way/relation in Great
// Britain (several hundred thousand), which measured ~130s against the
// primary endpoint. Kept as its own query so it gets the full
// QUERY_TIMEOUT_S/FETCH_TIMEOUT_MS budget without the (fast) exact-match
// clauses' results sitting in the same response, and so a slow-query
// timeout doesn't also cost the fast, cheap matches.
const FAST_QUERY = `
[out:json][timeout:${QUERY_TIMEOUT_S}];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
(
  nwr["shop"="sports"](area.gb);
  nwr["shop"="skateboard"](area.gb);
  nwr["shop"="skate"](area.gb);
  nwr["shop"="bicycle"](area.gb);
  nwr["disused:shop"="sports"](area.gb);
  nwr["disused:shop"="skateboard"](area.gb);
  nwr["disused:shop"="skate"](area.gb);
  nwr["disused:shop"="bicycle"](area.gb);
  nwr["disused:shop"]["name"~"skate|scoot",i](area.gb);
);
out center tags;
`.trim();

const SLOW_QUERY = `
[out:json][timeout:${QUERY_TIMEOUT_S}];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
(
  nwr["shop"]["name"~"skate|scoot",i](area.gb);
);
out center tags;
`.trim();

// ---- matching rules (docs/decisions-v0.2.md §12 "Shops") ------------------

const SKATE_SPORT_TAGS = new Set(["skateboard", "scooter", "bmx"]);
const NAME_SKATE_SCOOT_BMX = /skate|scoot|bmx/i;
const NAME_SKATE_SCOOT = /skate|scoot/i;
const NAME_SKATE_BMX = /skate|bmx/i;
const NAME_BMX_WORD = /\bbmx\b/i;
const NAME_ICE_RINK_ROLLER = /ice|rink|roller/i;
const NAME_SKATEBOARD_BMX_SCOOT = /skateboard|bmx|scoot/i;
const NAME_MOBILITY_MOTOR = /\bmobility\b|\bmotorcycle\b|\bmoped\b|\bvespa\b|\blambretta\b|\bstairlift\b/i;

// A dry run of the "any shop whose name matches /skate|scoot/i" rule
// turned up a strong, consistent false-positive pattern in UK OSM data:
// "scooter" overwhelmingly means a *motor* scooter (moped/Vespa dealer or
// repair shop) or a *mobility* scooter (disability aid) — not a kick/push
// scooter — and Overpass's shop=rental is used for dockless e-scooter
// share-scheme parking bays, not retail shops at all. These are tagged
// with a small, consistent set of `shop`/`disused:shop` values, so they
// are dropped by value rather than guessed at from the name.
const NON_TARGET_SHOP_VALUES = new Set([
  "motorcycle", "motorcycle_repair", "motorcycle_parts", // moped/Vespa/Lambretta dealers and repairers
  "mobility", "mobility_scooter", "mobility_scooters", "mobility_aids", "mobility_aid", // disability mobility scooters
  "car", "car_repair", "car_parts", "car_accessories", // seen misused for scooter-adjacent motor dealers
  "rental", // e-scooter/e-bike share-scheme parking bays (Voi/Tier), not shops
  "scooter_parts", // observed used for motor-scooter parts, not kick-scooter parts
]);

// Returns { rule } if the element should be kept, or null if it doesn't
// match any rule or is caught by an exclusion.
function classifyShop(tags, name) {
  const shop = tags.shop ?? tags["disused:shop"];
  if (!shop) return null;
  if (NON_TARGET_SHOP_VALUES.has(shop)) return null;

  const sportList = (tags.sport || "").toLowerCase().split(";").map((s) => s.trim());
  const hasSkateSportTag = sportList.some((s) => SKATE_SPORT_TAGS.has(s));

  let rule = null;
  if (shop === "sports" || shop === "skateboard" || shop === "skate") {
    if (hasSkateSportTag || NAME_SKATE_SCOOT_BMX.test(name)) rule = "shop-sports-skateboard-skate";
  }
  if (!rule && shop === "bicycle") {
    const anyTagBmx = Object.values(tags).some((v) => typeof v === "string" && NAME_BMX_WORD.test(v));
    if (anyTagBmx) rule = "bicycle-bmx";
  }
  if (!rule) {
    // A dry run showed several shop=bicycle points with "Scooter" in the
    // name that were, on inspection, mistagged motor-scooter dealers (the
    // same business also mapped elsewhere as shop=motorcycle). A bare
    // "scoot" match isn't enough evidence for a bicycle shop specifically
    // — require it to also say "skate" or "bmx"; any other shop value
    // keeps the plain skate-or-scoot match.
    const nameTest = shop === "bicycle" ? NAME_SKATE_BMX : NAME_SKATE_SCOOT;
    if (nameTest.test(name)) rule = "any-shop-name-skate-scoot";
  }
  if (!rule) return null;

  // Exclusion: ice rinks / roller-skating / roller-disco venues whose name
  // happens to contain "skate" (as in "skating") or "scoot" are dropped,
  // unless the name also explicitly says skateboard/bmx/scoot.
  if (NAME_ICE_RINK_ROLLER.test(name) && !NAME_SKATEBOARD_BMX_SCOOT.test(name)) {
    return null;
  }

  // Exclusion: a handful of the shop-value blocklist's target businesses
  // turn up under a generic shop=yes/shop=repair tag instead (so the
  // value blocklist above misses them), but say what they really are in
  // their own name or description — a mobility-scooter dealer, a
  // moped/Vespa/Lambretta dealer, or a stairlift fitter.
  if (NAME_MOBILITY_MOTOR.test(name) || NAME_MOBILITY_MOTOR.test(tags.description || "")) {
    return null;
  }

  return { rule };
}

// ---- tag -> Shop mapping ----------------------------------------------

function deriveName(tags) {
  if (tags.name) return tags.name;
  const place = tags["addr:city"] || tags["addr:town"] || tags["addr:suburb"];
  return place ? `Shop near ${place}` : "Unnamed shop";
}

// skateboard->skate, scooter->scooter, bmx->bmx from the sport tag, plus
// the same three inferred from the name if the sport tag doesn't say so
// (a shop=sports with sport=skateboard only stays ["skate"]; a name
// mentioning several sports lists them all); defaults to ["skate"].
function deriveShopSports(tags, name) {
  const out = new Set();
  const sportList = (tags.sport || "").split(";").map((s) => s.trim());
  for (const s of sportList) {
    const mapped = SPORT_MAP[s];
    if (mapped) out.add(mapped);
  }
  if (/skate/i.test(name)) out.add("skate");
  if (/scoot/i.test(name)) out.add("scooter");
  if (NAME_BMX_WORD.test(name)) out.add("bmx");
  if (out.size === 0) out.add("skate");
  return [...out];
}

function toShop(el, runTime) {
  const c = coordsOf(el);
  const tags = el.tags || {};
  const name = deriveName(tags);
  const id = `osm:${el.type}:${el.id}`;

  const lat = round6(c.lat);
  const lon = round6(c.lon);

  const shop = {
    id,
    name,
    kind: "shop",
    geohash: encodeGeohash(lat, lon, 8),
    lat,
    lon,
    sports: deriveShopSports(tags, name),
    features: [],
  };

  shop.indoor = tags.indoor !== "no";
  shop.lit = tags.lit === "yes";
  shop.access = deriveAccess(tags);

  if (tags.opening_hours) shop.hours = tags.opening_hours;
  const website = tags.website || tags["contact:website"];
  if (website) shop.website = website;
  if (tags.description) shop.description = tags.description.trim();

  const phone = tags.phone || tags["contact:phone"];
  if (phone) shop.phone = phone;
  if (tags.brand) shop.brands = tags.brand;
  shop.onlineOnly = false;

  shop.status = deriveStatus(tags);
  shop.source = "osm";
  shop.sourceRef = id;
  shop.updatedAt = runTime;

  return shop;
}

// ---- main -------------------------------------------------------------

async function main() {
  const runTime = new Date().toISOString();

  const fastData = await overpassQuery(FAST_QUERY, "shops-fast");
  await sleep(2000); // be polite between the two requests
  const slowData = await overpassQuery(SLOW_QUERY, "shops-slow");

  // Merge and dedupe by type:id — the two queries' clauses don't overlap
  // in principle, but a belt-and-braces id-keyed merge costs nothing.
  const byId = new Map();
  for (const el of [...(fastData.elements || []), ...(slowData.elements || [])]) {
    byId.set(`${el.type}:${el.id}`, el);
  }
  const rawElements = [...byId.values()];
  const withCoords = rawElements.filter((el) => coordsOf(el) !== null);
  const skippedNoCoords = rawElements.length - withCoords.length;

  const byRule = {};
  const dropped = [];
  const matched = [];
  for (const el of withCoords) {
    const tags = el.tags || {};
    const name = deriveName(tags);
    const result = classifyShop(tags, name);
    if (!result) {
      dropped.push({ id: `osm:${el.type}:${el.id}`, name });
      continue;
    }
    byRule[result.rule] = (byRule[result.rule] || 0) + 1;
    matched.push(el);
  }

  const shops = matched
    .map((el) => toShop(el, runTime))
    .sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));

  const idSet = new Set(shops.map((s) => s.id));
  if (idSet.size !== shops.length) {
    throw new Error(`duplicate shop ids in output (${shops.length} shops, ${idSet.size} unique ids)`);
  }

  const out = {
    schemaVersion: 1,
    generatedAt: runTime,
    source: "OpenStreetMap",
    licence: "ODbL 1.0",
    attribution: "© OpenStreetMap contributors",
    spots: shops,
  };

  writeFileSync(OUT_FILE, JSON.stringify(out, null, 1) + "\n");

  const bySport = {};
  const byStatus = {};
  for (const s of shops) {
    byStatus[s.status] = (byStatus[s.status] || 0) + 1;
    for (const sp of s.sports) bySport[sp] = (bySport[sp] || 0) + 1;
  }

  console.log(`\nWrote ${OUT_FILE}`);
  console.log(`  raw candidate elements from Overpass: ${rawElements.length} (${skippedNoCoords} skipped, no coords)`);
  console.log(`  candidates dropped (no rule matched, or ice/rink/roller exclusion): ${dropped.length}`);
  console.log(`  final shop count: ${shops.length}`);
  console.log(`  by rule matched: ${JSON.stringify(byRule)}`);
  console.log(`  by sport: ${JSON.stringify(bySport)}`);
  console.log(`  by status: ${JSON.stringify(byStatus)}`);

  const sample = shops.slice(0, 10).map((s) => s.name);
  console.log(`\nSample of ${sample.length} names (eyeball for false positives):`);
  for (const n of sample) console.log(`  - ${n}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
