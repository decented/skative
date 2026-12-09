#!/usr/bin/env node
// Imports UK skate/scooter/BMX spots from OpenStreetMap via Overpass and
// writes catalogue/spots/gb-osm.json.
//
// Usage: node tools/spots/import-osm.mjs
//
// Node 22+, no dependencies beyond built-in fetch.
//
// Queries Overpass once for all matching elements (nodes, ways, relations)
// tagged sport=~skateboard (matches any semicolon-separated sport list that
// contains "skateboard") or leisure=skate_park or leisure=skatepark, within
// Great Britain. A second, smaller query asks for way geometry only, so
// that ways can get an approximate areaM2. Both queries are polite: a
// single shot each, server-side timeout 180s, and one retry with a wait if
// the server answers 429 (rate limited) or 504 (gateway timeout) — falling
// back to a mirror if the primary endpoint still won't cooperate.
//
// Elements carrying a shop/disused:shop tag are dropped from this file
// even if they also match sport~skateboard (a skate shop is often tagged
// that way): those belong in the shops directory instead, produced by
// tools/spots/import-osm-shops.mjs -> catalogue/spots/gb-shops-osm.json.
//
// After fetching, tools/spots/built-by.json (a hand-curated { spotId:
// [builderId, ...] } map — see catalogue/spots/builders-gb.json and §13
// "Builders and equipment") is applied to add `builtBy` to any matching
// spot, so a rerun of this script keeps those links deterministically
// instead of them living only in the builder file's `builtParks`.

import { writeFileSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { encodeGeohash } from "./geohash.mjs";
import {
  QUERY_TIMEOUT_S,
  overpassQuery,
  coordsOf,
  haversineMeters,
  round6,
  normaliseName,
  SPORT_MAP,
  deriveAccess,
  deriveStatus,
  sleep,
} from "./osm-common.mjs";

const __dirname = dirname(fileURLToPath(import.meta.url));
const OUT_FILE = join(__dirname, "..", "..", "catalogue", "spots", "gb-osm.json");
const BUILT_BY_FILE = join(__dirname, "built-by.json");

const DEDUPE_RADIUS_M = 60;

// Applies the hand-curated { spotId: [builderId, ...] } map to `spots` in
// place, sorting each builtBy array for determinism. Keys that don't match
// any spot in this run are reported (not fatal — Overpass ids/positions
// can drift as OSM data changes) so a human can go fix built-by.json.
function applyBuiltBy(spots, idSet) {
  let raw;
  try {
    raw = JSON.parse(readFileSync(BUILT_BY_FILE, "utf8"));
  } catch (err) {
    if (err.code === "ENOENT") return { applied: 0, staleKeys: [] };
    throw err;
  }

  const byId = new Map(spots.map((s) => [s.id, s]));
  let applied = 0;
  const staleKeys = [];
  for (const [spotId, builderIds] of Object.entries(raw)) {
    const spot = byId.get(spotId);
    if (!spot || !idSet.has(spotId)) {
      staleKeys.push(spotId);
      continue;
    }
    spot.builtBy = [...builderIds].sort();
    applied++;
  }
  return { applied, staleKeys };
}

// The three matching clauses, shared by both queries (main uses nwr, the
// geometry query restricts to way so we can compute an area).
function matchClauses(elementType) {
  return [
    `${elementType}["sport"~"skateboard"](area.gb);`,
    `${elementType}["leisure"="skate_park"](area.gb);`,
    `${elementType}["leisure"="skatepark"](area.gb);`,
  ].join("\n  ");
}

const MAIN_QUERY = `
[out:json][timeout:${QUERY_TIMEOUT_S}];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
(
  ${matchClauses("nwr")}
);
out center tags;
`.trim();

const WAY_GEOMETRY_QUERY = `
[out:json][timeout:${QUERY_TIMEOUT_S}];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
(
  ${matchClauses("way")}
);
out geom;
`.trim();

// ---- geometry helpers ----------------------------------------------------

// Approximate polygon area in m^2 via the shoelace formula on an
// equirectangular projection around the polygon's mean latitude. Good
// enough for a "roughly how big is this park" figure; not survey-grade.
function wayAreaM2(geometry) {
  if (!Array.isArray(geometry) || geometry.length < 4) return undefined; // need a closed ring
  const first = geometry[0];
  const last = geometry[geometry.length - 1];
  const closed = Math.abs(first.lat - last.lat) < 1e-9 && Math.abs(first.lon - last.lon) < 1e-9;
  if (!closed) return undefined;

  const R = 6_371_000;
  const avgLat = geometry.reduce((s, p) => s + p.lat, 0) / geometry.length;
  const latRad = (avgLat * Math.PI) / 180;
  const xs = geometry.map((p) => ((p.lon * Math.PI) / 180) * R * Math.cos(latRad));
  const ys = geometry.map((p) => (p.lat * Math.PI) / 180 * R);

  let area = 0;
  for (let i = 0; i < xs.length - 1; i++) {
    area += xs[i] * ys[i + 1] - xs[i + 1] * ys[i];
  }
  area = Math.abs(area) / 2;
  return Math.round(area);
}

// ---- dedupe ---------------------------------------------------------------

// "a node within 60 m of a way centre with the same normalised name (or
// unnamed) is dropped in favour of the way." Relations behave like ways
// here (both have a Overpass-supplied "center").
function dedupe(elements) {
  const nodes = elements.filter((e) => e.type === "node");
  const areas = elements.filter((e) => e.type !== "node");

  const droppedNodeIds = new Set();
  for (const node of nodes) {
    const nc = coordsOf(node);
    if (!nc) continue;
    const nName = normaliseName(node.tags?.name);
    for (const area of areas) {
      const ac = coordsOf(area);
      if (!ac) continue;
      if (normaliseName(area.tags?.name) !== nName) continue;
      if (haversineMeters(nc.lat, nc.lon, ac.lat, ac.lon) <= DEDUPE_RADIUS_M) {
        droppedNodeIds.add(node.id);
        break;
      }
    }
  }

  const kept = elements.filter((e) => !(e.type === "node" && droppedNodeIds.has(e.id)));
  return { kept, droppedCount: droppedNodeIds.size };
}

// ---- tag -> Spot mapping ---------------------------------------------------

function deriveSports(tags) {
  const raw = (tags.sport || "").split(";").map((s) => s.trim());
  const out = [];
  for (const s of raw) {
    const mapped = SPORT_MAP[s];
    if (mapped && !out.includes(mapped)) out.push(mapped);
  }
  if (out.length === 0) out.push("skate");
  return out;
}

function deriveName(tags) {
  if (tags.name) return tags.name;
  const place = tags["addr:city"] || tags["addr:town"] || tags["addr:suburb"];
  return place ? `Skatepark near ${place}` : "Unnamed skatepark";
}

function deriveKind(tags, name) {
  if (tags.indoor === "yes" || tags.building) return "indoor";
  const sport = tags.sport || "";
  if (sport.includes("pump_track") || /pump/i.test(name)) return "pump-track";
  if (/bowl/i.test(name)) return "bowl";
  return "park";
}

// Documented heuristic: presence (and not explicitly "no"/"0"/"false") of
// any of these OSM keys implies the feature. This is deliberately simple —
// OSM skatepark micro-tagging is inconsistent, so we only trust the
// clearest, most common keys plus a couple of name-text signals.
const TRUTHY = (v) => v !== undefined && v !== "no" && v !== "0" && v !== "false";

const FEATURE_TAGS = [
  ["bowl", ["bowl", "skatepark:bowl"]],
  ["mini-ramp", ["ramp:mini", "miniramp", "mini_ramp"]],
  ["vert", ["vert", "skatepark:vert", "ramp:vert"]],
  ["rails", ["rail", "rails", "skatepark:rail"]],
  ["ledges", ["ledge", "ledges", "skatepark:ledge"]],
  ["stairs", ["stairs", "skatepark:stairs"]],
  ["flat", ["flat", "skatepark:flat"]],
  ["foam-pit", ["foam_pit", "foampit"]],
];

function deriveFeatures(tags, name) {
  const set = new Set();
  for (const [feature, keys] of FEATURE_TAGS) {
    if (keys.some((k) => TRUTHY(tags[k]))) set.add(feature);
  }
  if ((tags.sport || "").includes("pump_track")) set.add("pump-track");
  if (/bowl/i.test(name)) set.add("bowl");
  return [...set];
}

const SURFACE_MAP = {
  concrete: "concrete",
  wood: "wood",
  asphalt: "tarmac",
  paved: "tarmac",
  paving_stones: "tarmac",
  metal: "metal",
  mixed: "mixed",
  composite: "mixed",
};

function deriveSurface(tags) {
  if (!tags.surface) return undefined;
  const mapped = new Set(
    tags.surface
      .split(";")
      .map((s) => SURFACE_MAP[s.trim()])
      .filter(Boolean),
  );
  if (mapped.size === 0) return undefined;
  return mapped.size > 1 ? "mixed" : [...mapped][0];
}

function toSpot(el, runTime, areaByWayId) {
  const c = coordsOf(el);
  const tags = el.tags || {};
  const name = deriveName(tags);
  const id = `osm:${el.type}:${el.id}`;

  const lat = round6(c.lat);
  const lon = round6(c.lon);

  const spot = {
    id,
    name,
    kind: deriveKind(tags, name),
    // Geohash is derived from the rounded lat/lon actually stored below, so
    // a downstream consumer recomputing it from the JSON fields gets the
    // same value.
    geohash: encodeGeohash(lat, lon, 8),
    lat,
    lon,
    sports: deriveSports(tags),
    features: deriveFeatures(tags, name),
  };

  const surface = deriveSurface(tags);
  if (surface) spot.surface = surface;

  if (el.type === "way" && areaByWayId.has(el.id)) {
    spot.areaM2 = areaByWayId.get(el.id);
  }

  spot.indoor = tags.indoor === "yes" || Boolean(tags.building);
  spot.lit = tags.lit === "yes";
  spot.access = deriveAccess(tags);

  if (tags.opening_hours) spot.hours = tags.opening_hours;
  const website = tags.website || tags["contact:website"];
  if (website) spot.website = website;
  if (tags.description) spot.description = tags.description.trim();

  spot.status = deriveStatus(tags);
  spot.source = "osm";
  spot.sourceRef = id;
  spot.updatedAt = runTime;

  return spot;
}

// ---- main -------------------------------------------------------------

async function main() {
  const runTime = new Date().toISOString();

  const mainData = await overpassQuery(MAIN_QUERY, "main");
  const withCoords = (mainData.elements || []).filter((el) => coordsOf(el) !== null);
  const skippedNoCoords = (mainData.elements || []).length - withCoords.length;

  // The sport~"skateboard" match also catches a handful of shop points
  // (a skate shop tagged sport=skateboard on top of its shop=* tag) —
  // those belong in the shops directory (tools/spots/import-osm-shops.mjs
  // -> gb-shops-osm.json), not here, and keeping both would violate the
  // cross-file unique-id rule validate.mjs enforces.
  const elements = withCoords.filter((el) => !el.tags?.shop && !el.tags?.["disused:shop"]);
  const skippedShopTagged = withCoords.length - elements.length;

  const { kept, droppedCount } = dedupe(elements);

  await sleep(2000); // be polite between the two requests

  const areaByWayId = new Map();
  try {
    const geomData = await overpassQuery(WAY_GEOMETRY_QUERY, "way-geometry");
    for (const el of geomData.elements || []) {
      if (el.type !== "way") continue;
      const area = wayAreaM2(el.geometry);
      if (area !== undefined) areaByWayId.set(el.id, area);
    }
  } catch (err) {
    console.error(`[way-geometry] query failed, continuing without areaM2: ${err.message}`);
  }

  const spots = kept
    .map((el) => toSpot(el, runTime, areaByWayId))
    .sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));

  // Sanity: ids must be unique (they are, being type:id pairs from OSM).
  const idSet = new Set(spots.map((s) => s.id));
  if (idSet.size !== spots.length) {
    throw new Error(`duplicate spot ids in output (${spots.length} spots, ${idSet.size} unique ids)`);
  }

  const { applied: builtByApplied, staleKeys: builtByStale } = applyBuiltBy(spots, idSet);

  const out = {
    schemaVersion: 1,
    generatedAt: runTime,
    source: "OpenStreetMap",
    licence: "ODbL 1.0",
    attribution: "© OpenStreetMap contributors",
    spots,
  };

  writeFileSync(OUT_FILE, JSON.stringify(out, null, 1) + "\n");

  const byKind = {};
  const bySport = {};
  const byStatus = {};
  for (const s of spots) {
    byKind[s.kind] = (byKind[s.kind] || 0) + 1;
    byStatus[s.status] = (byStatus[s.status] || 0) + 1;
    for (const sp of s.sports) bySport[sp] = (bySport[sp] || 0) + 1;
  }

  console.log(`\nWrote ${OUT_FILE}`);
  console.log(`  raw elements from Overpass: ${withCoords.length + skippedNoCoords} (${skippedNoCoords} skipped, no coords)`);
  console.log(`  shop-tagged elements skipped (belong in gb-shops-osm.json instead): ${skippedShopTagged}`);
  console.log(`  nodes dropped as duplicates of a way/relation within ${DEDUPE_RADIUS_M}m: ${droppedCount}`);
  console.log(`  ways with computed areaM2: ${areaByWayId.size}`);
  console.log(`  final spot count: ${spots.length}`);
  console.log(`  by kind: ${JSON.stringify(byKind)}`);
  console.log(`  by sport: ${JSON.stringify(bySport)}`);
  console.log(`  by status: ${JSON.stringify(byStatus)}`);
  console.log(`  builtBy links applied from built-by.json: ${builtByApplied}`);
  if (builtByStale.length) {
    console.log(`  built-by.json keys that matched no current spot (stale — OSM data may have moved on): ${JSON.stringify(builtByStale)}`);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
