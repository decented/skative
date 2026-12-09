#!/usr/bin/env node
// Imports the cities and towns of Great Britain from OpenStreetMap via
// Overpass and writes catalogue/places/gb-towns.json: the list behind the
// "Choose a town" sheet on the Spots tab (docs/plans/2026-09-30-directory-location.md).
//
// Usage: node tools/places/import-towns.mjs
//
// Node 22+, no dependencies beyond built-in fetch. Reuses the Overpass
// client (retry, mirror fallback) the spot importers share.
//
// One query for place=city|town nodes. Villages and hamlets are left out on
// purpose: the list is for picking an area, and a rider in a village picks
// the nearest town. Sorted by population descending (untagged last), then by
// name, so the search's own tie-break is already the file's order.

import { writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { QUERY_TIMEOUT_S, overpassQuery, haversineMeters } from "../spots/osm-common.mjs";

const __dirname = dirname(fileURLToPath(import.meta.url));
const OUT_FILE = join(__dirname, "..", "..", "catalogue", "places", "gb-towns.json");

// Two nodes with the same name this close are one place mapped twice (a
// town node beside its own admin centre), so the first, larger one is kept.
const DEDUPE_RADIUS_M = 5_000;

const QUERY = `[out:json][timeout:${QUERY_TIMEOUT_S}];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
node["place"~"^(city|town)$"]["name"](area.gb);
out;`;

const round4 = (n) => Math.round(n * 1e4) / 1e4;

function population(tags) {
  const n = parseInt(String(tags.population ?? "").replace(/[, ]/g, ""), 10);
  return Number.isFinite(n) && n > 0 ? n : null;
}

async function main() {
  const runTime = new Date().toISOString();
  const data = await overpassQuery(QUERY, "towns");

  const all = [];
  for (const el of data.elements ?? []) {
    if (el.type !== "node" || typeof el.lat !== "number" || !el.tags?.name) continue;
    const kind = el.tags.place;
    if (kind !== "city" && kind !== "town") continue;
    const town = { name: el.tags.name.trim(), lat: round4(el.lat), lon: round4(el.lon), kind };
    const pop = population(el.tags);
    if (pop) town.population = pop;
    all.push(town);
  }

  all.sort(
    (a, b) =>
      (b.population ?? 0) - (a.population ?? 0) ||
      a.name.localeCompare(b.name, "en") ||
      a.lat - b.lat,
  );

  const towns = [];
  let droppedCount = 0;
  for (const t of all) {
    const twin = towns.find(
      (k) => k.name === t.name && haversineMeters(k.lat, k.lon, t.lat, t.lon) < DEDUPE_RADIUS_M,
    );
    if (twin) {
      droppedCount++;
      continue;
    }
    towns.push(t);
  }

  const out = {
    schemaVersion: 1,
    generatedAt: runTime,
    source: "OpenStreetMap",
    licence: "ODbL 1.0",
    attribution: "© OpenStreetMap contributors",
    towns,
  };

  // Compact on purpose: the file ships in the APK and is read whole.
  writeFileSync(OUT_FILE, JSON.stringify(out) + "\n");

  const byKind = {};
  for (const t of towns) byKind[t.kind] = (byKind[t.kind] || 0) + 1;

  console.log(`\nWrote ${OUT_FILE}`);
  console.log(`  raw nodes from Overpass: ${all.length}`);
  console.log(`  dropped as duplicates within ${DEDUPE_RADIUS_M}m: ${droppedCount}`);
  console.log(`  final town count: ${towns.length}`);
  console.log(`  by kind: ${JSON.stringify(byKind)}`);
  console.log(`  with a population: ${towns.filter((t) => t.population).length}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
