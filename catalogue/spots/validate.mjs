#!/usr/bin/env node
// Validates the Skative spot seed data files (catalogue/spots/*.json)
// against the Spot shape in docs/decisions-v0.2.md §12.
//
// Usage: node catalogue/spots/validate.mjs

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { encodeGeohash } from "../../tools/spots/geohash.mjs";

const __dirname = dirname(fileURLToPath(import.meta.url));

const FILES = ["gb-osm.json", "classic-gb.json", "gb-shops-osm.json", "builders-gb.json", "brands-gb.json"];

const KIND_VALUES = new Set([
  "park", "indoor", "street", "pump-track", "bowl", "diy", "classic", "shop", "builder", "supplier", "brand",
]);
const SPORT_VALUES = new Set(["skate", "scooter", "bmx"]);
const FEATURE_VALUES = new Set([
  "bowl", "mini-ramp", "vert", "street", "rails", "ledges", "stairs", "flat", "pump-track", "foam-pit",
]);
const SURFACE_VALUES = new Set(["concrete", "wood", "tarmac", "metal", "mixed"]);
const ACCESS_VALUES = new Set(["free", "paid", "private"]);
const STATUS_VALUES = new Set(["open", "closed", "unknown"]);
const SOURCE_VALUES = new Set(["osm", "user", "classic", "curated"]);
const BUILDER_KINDS = new Set(["builder", "supplier"]);

// geohash/lat/lon are required for every kind EXCEPT an onlineOnly business
// (§13: "no fixed location ... no geohash, still searchable").
const REQUIRED_FIELDS = [
  "id", "name", "kind", "sports", "features",
  "indoor", "lit", "access", "status", "source", "updatedAt",
];
const LOCATION_FIELDS = ["geohash", "lat", "lon"];
// phone, brands and onlineOnly are shop (kind: "shop") extras — see §12
// "Shops"; builtBy (on a park) and builtParks (on a builder/supplier) are
// §13 "Builders and equipment" extras. Kept optional file-wide rather than
// kind-conditional so all four seed files can share one validator pass.
const OPTIONAL_FIELDS = [
  "areaM2", "surface", "hours", "website", "description", "sourceRef",
  "phone", "brands", "onlineOnly", "builtBy", "builtParks", "builtYear",
  ...LOCATION_FIELDS,
];
const ALLOWED_FIELDS = new Set([...REQUIRED_FIELDS, ...OPTIONAL_FIELDS]);

const globalIds = new Map(); // id -> file it first appeared in
const allSpots = []; // { file, spot } for every spot in every file, for cross-file checks below
let totalErrors = 0;
const summary = [];

for (const file of FILES) {
  const path = join(__dirname, file);
  const errors = [];
  let data;

  try {
    data = JSON.parse(readFileSync(path, "utf8"));
  } catch (err) {
    console.error(`[${file}] Failed to read/parse: ${err.message}`);
    totalErrors++;
    continue;
  }

  if (data.schemaVersion !== 1) {
    errors.push(`schemaVersion must be 1, got ${JSON.stringify(data.schemaVersion)}`);
  }
  if (!Array.isArray(data.spots)) {
    errors.push(`"spots" must be an array`);
    console.error(`[${file}] ${errors.length} error(s):`);
    for (const e of errors) console.error(`  - ${e}`);
    totalErrors += errors.length;
    continue;
  }

  const fileIds = new Set();
  const byKind = {}, bySport = {}, bySource = {}, byStatus = {};

  for (const spot of data.spots) {
    const where = `spot ${JSON.stringify(spot.id ?? "?")}`;

    for (const field of REQUIRED_FIELDS) {
      if (spot[field] === undefined) errors.push(`${where}: missing required field "${field}"`);
    }
    for (const field of Object.keys(spot)) {
      if (!ALLOWED_FIELDS.has(field)) errors.push(`${where}: unexpected field "${field}"`);
    }

    // geohash/lat/lon are required for every kind EXCEPT an onlineOnly
    // business (§13: no fixed location, no geohash, still searchable) —
    // and must be *absent* when onlineOnly is true, not just optional.
    const isOnlineOnly = spot.onlineOnly === true;
    for (const field of LOCATION_FIELDS) {
      const present = spot[field] !== undefined;
      if (!isOnlineOnly && !present) {
        errors.push(`${where}: missing required field "${field}" (required unless onlineOnly)`);
      }
      if (isOnlineOnly && present) {
        errors.push(`${where}: "${field}" must be omitted when onlineOnly is true`);
      }
    }

    if (typeof spot.id === "string") {
      if (fileIds.has(spot.id)) errors.push(`duplicate id within ${file}: "${spot.id}"`);
      fileIds.add(spot.id);
      if (globalIds.has(spot.id) && globalIds.get(spot.id) !== file) {
        errors.push(`id "${spot.id}" also appears in ${globalIds.get(spot.id)}`);
      } else {
        globalIds.set(spot.id, file);
      }
    } else {
      errors.push(`${where}: id must be a string`);
    }

    if (spot.kind !== undefined && !KIND_VALUES.has(spot.kind)) {
      errors.push(`${where}: invalid kind ${JSON.stringify(spot.kind)}`);
    }
    if (spot.access !== undefined && !ACCESS_VALUES.has(spot.access)) {
      errors.push(`${where}: invalid access ${JSON.stringify(spot.access)}`);
    }
    if (spot.status !== undefined && !STATUS_VALUES.has(spot.status)) {
      errors.push(`${where}: invalid status ${JSON.stringify(spot.status)}`);
    }
    if (spot.source !== undefined && !SOURCE_VALUES.has(spot.source)) {
      errors.push(`${where}: invalid source ${JSON.stringify(spot.source)}`);
    }
    if (spot.surface !== undefined && !SURFACE_VALUES.has(spot.surface)) {
      errors.push(`${where}: invalid surface ${JSON.stringify(spot.surface)}`);
    }

    if (Array.isArray(spot.sports)) {
      if (spot.sports.length === 0) errors.push(`${where}: sports must not be empty`);
      for (const s of spot.sports) {
        if (!SPORT_VALUES.has(s)) errors.push(`${where}: invalid sport ${JSON.stringify(s)}`);
      }
    } else if (spot.sports !== undefined) {
      errors.push(`${where}: sports must be an array`);
    }

    if (Array.isArray(spot.features)) {
      for (const f of spot.features) {
        if (!FEATURE_VALUES.has(f)) errors.push(`${where}: invalid feature ${JSON.stringify(f)}`);
      }
    } else if (spot.features !== undefined) {
      errors.push(`${where}: features must be an array`);
    }

    if (typeof spot.indoor !== "boolean" && spot.indoor !== undefined) {
      errors.push(`${where}: indoor must be a boolean`);
    }
    if (typeof spot.lit !== "boolean" && spot.lit !== undefined) {
      errors.push(`${where}: lit must be a boolean`);
    }
    if (spot.areaM2 !== undefined && !(typeof spot.areaM2 === "number" && spot.areaM2 >= 0)) {
      errors.push(`${where}: areaM2 must be a non-negative number`);
    }
    if (spot.phone !== undefined && typeof spot.phone !== "string") {
      errors.push(`${where}: phone must be a string`);
    }
    if (spot.brands !== undefined && typeof spot.brands !== "string") {
      errors.push(`${where}: brands must be a string`);
    }
    if (spot.onlineOnly !== undefined && typeof spot.onlineOnly !== "boolean") {
      errors.push(`${where}: onlineOnly must be a boolean`);
    }
    if (spot.builtBy !== undefined) {
      if (Array.isArray(spot.builtBy)) {
        for (const b of spot.builtBy) {
          if (typeof b !== "string") errors.push(`${where}: builtBy entries must be strings`);
        }
      } else {
        errors.push(`${where}: builtBy must be an array`);
      }
    }
    if (spot.builtParks !== undefined) {
      if (Array.isArray(spot.builtParks)) {
        for (const p of spot.builtParks) {
          if (typeof p !== "string") errors.push(`${where}: builtParks entries must be strings`);
        }
      } else {
        errors.push(`${where}: builtParks must be an array`);
      }
    }
    if (spot.builtYear !== undefined && !(typeof spot.builtYear === "number" && Number.isInteger(spot.builtYear))) {
      errors.push(`${where}: builtYear must be an integer`);
    }

    // Only validate lat/lon/geohash shape when at least one is present —
    // an onlineOnly business correctly has none, and is already flagged
    // above if it has some but not all.
    if (spot.lat !== undefined || spot.lon !== undefined) {
      if (typeof spot.lat === "number" && typeof spot.lon === "number") {
        if (spot.lat < -90 || spot.lat > 90) errors.push(`${where}: lat out of range: ${spot.lat}`);
        if (spot.lon < -180 || spot.lon > 180) errors.push(`${where}: lon out of range: ${spot.lon}`);

        if (typeof spot.geohash === "string") {
          const expected = encodeGeohash(spot.lat, spot.lon, spot.geohash.length || 8);
          if (spot.geohash !== expected) {
            errors.push(`${where}: geohash ${JSON.stringify(spot.geohash)} does not match lat/lon (expected ${expected})`);
          }
          if (spot.geohash.length !== 8) {
            errors.push(`${where}: geohash must be precision 8, got length ${spot.geohash.length}`);
          }
        }
      } else {
        errors.push(`${where}: lat/lon must be numbers`);
      }
    }

    if (typeof spot.updatedAt === "string" && Number.isNaN(Date.parse(spot.updatedAt))) {
      errors.push(`${where}: updatedAt is not a valid ISO date: ${spot.updatedAt}`);
    }

    if (spot.kind) byKind[spot.kind] = (byKind[spot.kind] || 0) + 1;
    if (spot.status) byStatus[spot.status] = (byStatus[spot.status] || 0) + 1;
    if (spot.source) bySource[spot.source] = (bySource[spot.source] || 0) + 1;
    for (const s of spot.sports || []) bySport[s] = (bySport[s] || 0) + 1;

    allSpots.push({ file, spot });
  }

  summary.push({ file, count: data.spots.length, byKind, bySport, bySource, byStatus, errorCount: errors.length });

  if (errors.length) {
    console.error(`\n[${file}] ${errors.length} error(s):`);
    for (const e of errors.slice(0, 50)) console.error(`  - ${e}`);
    if (errors.length > 50) console.error(`  ... and ${errors.length - 50} more`);
    totalErrors += errors.length;
  } else {
    console.log(`[${file}] OK — ${data.spots.length} spots`);
  }
}

// Cross-file check: §13 says a park's builtBy and a builder's builtParks
// are a matching pair, so every reference in either direction must
// resolve to a real spot and the reverse link must actually be there too.
{
  const bySpotId = new Map(allSpots.map(({ spot }) => [spot.id, spot]));
  const crossErrors = [];

  for (const { file, spot } of allSpots) {
    for (const builderId of spot.builtBy || []) {
      const builder = bySpotId.get(builderId);
      if (!builder) {
        crossErrors.push(`${file}: spot "${spot.id}" builtBy references unknown id "${builderId}"`);
        continue;
      }
      if (!BUILDER_KINDS.has(builder.kind)) {
        crossErrors.push(`${file}: spot "${spot.id}" builtBy "${builderId}" is not a builder/supplier (kind: ${JSON.stringify(builder.kind)})`);
      }
      if (!(builder.builtParks || []).includes(spot.id)) {
        crossErrors.push(`${file}: spot "${spot.id}" lists builtBy "${builderId}", but that builder's builtParks does not list "${spot.id}" back`);
      }
    }
    for (const parkId of spot.builtParks || []) {
      const park = bySpotId.get(parkId);
      if (!park) {
        crossErrors.push(`${file}: spot "${spot.id}" builtParks references unknown id "${parkId}"`);
        continue;
      }
      if (!(park.builtBy || []).includes(spot.id)) {
        crossErrors.push(`${file}: spot "${spot.id}" lists builtParks "${parkId}", but that park's builtBy does not list "${spot.id}" back`);
      }
    }
  }

  if (crossErrors.length) {
    console.error(`\n[cross-file builtBy/builtParks] ${crossErrors.length} error(s):`);
    for (const e of crossErrors) console.error(`  - ${e}`);
    totalErrors += crossErrors.length;
  } else {
    console.log(`\n[cross-file builtBy/builtParks] OK`);
  }
}

console.log("\nSummary:");
for (const s of summary) {
  console.log(`  ${s.file}: count=${s.count} errors=${s.errorCount}`);
  console.log(`    by kind:   ${JSON.stringify(s.byKind)}`);
  console.log(`    by sport:  ${JSON.stringify(s.bySport)}`);
  console.log(`    by source: ${JSON.stringify(s.bySource)}`);
  console.log(`    by status: ${JSON.stringify(s.byStatus)}`);
}

if (totalErrors > 0) {
  console.error(`\nFAILED with ${totalErrors} total error(s).`);
  process.exit(1);
} else {
  console.log("\nAll spot files are valid.");
  process.exit(0);
}
