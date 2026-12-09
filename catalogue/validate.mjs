#!/usr/bin/env node
// Validates the Skative trick catalogue JSON files against schema.json and
// then against the rules a schema cannot express (cross-references).
// Usage: node validate.mjs

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

const __dirname = dirname(fileURLToPath(import.meta.url));

const schema = JSON.parse(readFileSync(join(__dirname, "schema.json"), "utf8"));

// ---------------------------------------------------------------------------
// A very small JSON Schema draft-07 subset, enough for schema.json and no more.
//
// schema.json sat beside these files declaring what a catalogue must contain
// and nothing read it: a trick missing its `description`, or a stray key
// nobody meant to add, went through. Rather than take an ajv dependency for
// six keywords, the keywords schema.json actually uses are implemented here.
// The schema stays the single source of truth -- this walks it, it does not
// restate it -- so adding a required field to schema.json is enough to make
// this enforce it.
//
// Supported: $ref (local), type, const, enum, required, properties,
// additionalProperties: false, items, minItems, maxItems, minLength, minimum,
// maximum, pattern. A keyword schema.json grows that is not in that list is
// reported as an error rather than quietly passing, so the schema can never
// say more than this file enforces.
// ---------------------------------------------------------------------------

const SUPPORTED_KEYWORDS = new Set([
  "$schema", "$id", "title", "description", "definitions",
  "$ref", "type", "const", "enum", "required", "properties",
  "additionalProperties", "items", "minItems", "maxItems",
  "minLength", "minimum", "maximum", "pattern",
]);

function resolveRef(ref) {
  if (!ref.startsWith("#/")) throw new Error(`only local $refs are supported, got ${ref}`);
  return ref
    .slice(2)
    .split("/")
    .reduce((node, segment) => {
      if (node === undefined) throw new Error(`$ref ${ref} does not resolve`);
      return node[segment];
    }, schema);
}

function typeOf(value) {
  if (value === null) return "null";
  if (Array.isArray(value)) return "array";
  if (Number.isInteger(value)) return "integer";
  return typeof value;
}

function matchesType(value, expected) {
  if (expected === "integer") return Number.isInteger(value);
  if (expected === "number") return typeof value === "number";
  return typeOf(value) === expected;
}

/** Collects every way [value] fails [node], as human-readable strings. */
function validate(value, node, path, errors) {
  if (node.$ref) {
    validate(value, resolveRef(node.$ref), path, errors);
    return;
  }

  for (const keyword of Object.keys(node)) {
    if (!SUPPORTED_KEYWORDS.has(keyword)) {
      errors.push(`${path}: schema.json uses "${keyword}", which validate.mjs does not check`);
    }
  }

  if (node.const !== undefined && value !== node.const) {
    errors.push(`${path}: must be ${JSON.stringify(node.const)}, got ${JSON.stringify(value)}`);
    return;
  }
  if (node.enum && !node.enum.includes(value)) {
    errors.push(`${path}: must be one of ${node.enum.join(", ")}, got ${JSON.stringify(value)}`);
    return;
  }
  if (node.type && !matchesType(value, node.type)) {
    errors.push(`${path}: must be ${node.type}, got ${typeOf(value)}`);
    return;
  }

  if (typeof value === "string") {
    if (node.minLength !== undefined && value.length < node.minLength) {
      errors.push(`${path}: must not be empty`);
    }
    if (node.pattern && !new RegExp(node.pattern).test(value)) {
      errors.push(`${path}: ${JSON.stringify(value)} does not match ${node.pattern}`);
    }
  }

  if (typeof value === "number") {
    if (node.minimum !== undefined && value < node.minimum) {
      errors.push(`${path}: must be at least ${node.minimum}, got ${value}`);
    }
    if (node.maximum !== undefined && value > node.maximum) {
      errors.push(`${path}: must be at most ${node.maximum}, got ${value}`);
    }
  }

  if (Array.isArray(value)) {
    if (node.minItems !== undefined && value.length < node.minItems) {
      errors.push(`${path}: needs at least ${node.minItems} item(s), got ${value.length}`);
    }
    if (node.maxItems !== undefined && value.length > node.maxItems) {
      errors.push(`${path}: takes at most ${node.maxItems} item(s), got ${value.length}`);
    }
    if (node.items) {
      value.forEach((item, index) => validate(item, node.items, `${path}[${index}]`, errors));
    }
  }

  if (value !== null && typeof value === "object" && !Array.isArray(value)) {
    for (const key of node.required || []) {
      if (!(key in value)) errors.push(`${path}: missing required field "${key}"`);
    }
    if (node.additionalProperties === false && node.properties) {
      for (const key of Object.keys(value)) {
        if (!(key in node.properties)) errors.push(`${path}: unexpected field "${key}"`);
      }
    }
    for (const [key, child] of Object.entries(node.properties || {})) {
      if (key in value) validate(value[key], child, path === "" ? key : `${path}.${key}`, errors);
    }
  }
}

const FILES = [
  { file: "skate.json", expectedSportId: "skate" },
  { file: "scooter.json", expectedSportId: "scooter" },
  { file: "bmx.json", expectedSportId: "bmx" },
];

let totalErrors = 0;
let totalWarnings = 0;
const summary = [];

for (const { file, expectedSportId } of FILES) {
  const path = join(__dirname, file);
  const errors = [];
  // Printed, counted, and never fatal. A prerequisite the progressions do not
  // mirror is a gap in the data rather than a broken file, and there are
  // enough of them today that failing the build on one would only mean
  // nobody runs this.
  const warnings = [];
  let data;

  try {
    data = JSON.parse(readFileSync(path, "utf8"));
  } catch (err) {
    console.error(`[${file}] Failed to read/parse: ${err.message}`);
    totalErrors++;
    continue;
  }

  // Everything schema.json can say, said by schema.json.
  validate(data, schema, "", errors);

  const { sport, contexts = [], modifiers = [], tricks = [], progressions = [] } = data;

  // And the things it cannot: which sport this particular file is for, and
  // every id that has to resolve to another entry in the same file.
  if (!sport || sport.id !== expectedSportId) {
    errors.push(`sport.id should be "${expectedSportId}", got ${JSON.stringify(sport && sport.id)}`);
  }

  // Uniqueness is not a schema keyword: an id has to be unique across
  // contexts, modifiers and tricks together, because that is the namespace the
  // app looks an id up in.
  const seenIds = new Map(); // id -> where first seen

  function checkId(id, where) {
    if (typeof id !== "string") return; // already reported by the schema pass
    if (seenIds.has(id)) {
      errors.push(`Duplicate id "${id}" used in both ${seenIds.get(id)} and ${where}`);
    } else {
      seenIds.set(id, where);
    }
  }

  const contextIds = new Set();
  for (const c of contexts) {
    checkId(c.id, `contexts`);
    contextIds.add(c.id);
  }

  for (const m of modifiers) checkId(m.id, `modifiers`);

  const trickIds = new Set();
  for (const t of tricks) {
    checkId(t.id, `tricks`);
    trickIds.add(t.id);
  }

  // An alias is what the search box matches on, so two entries sharing one is
  // a search that cannot be disambiguated, and an alias equal to some other
  // entry's id never fires at all because the id wins.
  const aliasOwners = new Map();
  for (const entry of [...tricks, ...contexts]) {
    for (const raw of entry.aliases || []) {
      const alias = String(raw).trim().toLowerCase();
      if (!alias) continue;
      if (seenIds.has(alias)) {
        errors.push(`"${entry.id}": alias "${alias}" is already an id (${seenIds.get(alias)})`);
      }
      if (aliasOwners.has(alias)) {
        errors.push(`alias "${alias}" belongs to both ${aliasOwners.get(alias)} and ${entry.id}`);
      } else {
        aliasOwners.set(alias, entry.id);
      }
    }
  }

  // Now that all trick/context ids are known, validate cross-references.
  for (const t of tricks) {
    for (const p of t.prerequisites || []) {
      if (!trickIds.has(p)) {
        errors.push(`trick "${t.id}": prerequisite "${p}" does not exist`);
      }
    }
    for (const r of t.related || []) {
      if (!trickIds.has(r)) {
        errors.push(`trick "${t.id}": related id "${r}" does not exist`);
      }
    }
    for (const ctx of t.contexts || []) {
      if (!contextIds.has(ctx)) {
        errors.push(`trick "${t.id}": context "${ctx}" does not exist`);
      }
    }
  }

  for (const p of progressions) {
    if (!trickIds.has(p.from)) {
      errors.push(`progression: from "${p.from}" does not exist`);
    }
    if (!trickIds.has(p.to)) {
      errors.push(`progression: to "${p.to}" does not exist`);
    }
  }

  // -------------------------------------------------------------------------
  // The two cross-reference lists against each other, and against difficulty.
  //
  // `prerequisites` and `progressions` say the same thing from opposite ends
  // -- "you need X first" and "you've got X, try Y" -- and nothing checked
  // they agreed. `Recommendations.forSport` builds its PROGRESSION suggestions
  // purely from `progressions`, so a prerequisite with no matching edge is a
  // step the app can never offer anybody.
  //
  // Downhill is the other half: a prerequisite harder than the trick it gates,
  // or an edge pointing from a harder trick to an easier one, tells a rider
  // that the way on from what they have just landed is something they have
  // already outgrown.
  // -------------------------------------------------------------------------
  const difficultyOf = new Map(tricks.map((t) => [t.id, t.difficulty]));
  const edges = new Set(progressions.map((p) => `${p.from} ${p.to}`));

  for (const t of tricks) {
    for (const p of t.prerequisites || []) {
      if (!trickIds.has(p)) continue; // already reported
      if (difficultyOf.get(p) > t.difficulty) {
        errors.push(
          `trick "${t.id}" (difficulty ${t.difficulty}): prerequisite "${p}" is harder (${difficultyOf.get(p)})`,
        );
      }
      if (!edges.has(`${p} ${t.id}`)) {
        warnings.push(`no progression edge "${p}" -> "${t.id}", though "${p}" is a prerequisite of it`);
      }
    }
  }

  const seenEdges = new Set();
  const outgoing = new Map();
  for (const p of progressions) {
    if (p.from === p.to) {
      errors.push(`progression: "${p.from}" leads to itself`);
      continue;
    }
    const key = `${p.from} ${p.to}`;
    if (seenEdges.has(key)) {
      errors.push(`progression: "${p.from}" -> "${p.to}" is listed twice`);
    }
    seenEdges.add(key);
    if (!outgoing.has(p.from)) outgoing.set(p.from, []);
    outgoing.get(p.from).push(p.to);

    if (!trickIds.has(p.from) || !trickIds.has(p.to)) continue; // already reported
    if (difficultyOf.get(p.from) > difficultyOf.get(p.to)) {
      errors.push(
        `progression: "${p.from}" (difficulty ${difficultyOf.get(p.from)}) leads to the easier ` +
          `"${p.to}" (${difficultyOf.get(p.to)})`,
      );
    }
  }

  // A cycle means "what's next" eventually offers a rider a trick they have
  // already been sent round to once, and there is no first step into the loop.
  const WHITE = 0, GREY = 1, BLACK = 2;
  const colour = new Map();
  const reportedCycles = new Set();
  function walk(node, stack) {
    colour.set(node, GREY);
    stack.push(node);
    for (const next of outgoing.get(node) || []) {
      if (colour.get(next) === GREY) {
        const loop = stack.slice(stack.indexOf(next)).concat(next).join(" -> ");
        if (!reportedCycles.has(loop)) {
          reportedCycles.add(loop);
          errors.push(`progression: cycle ${loop}`);
        }
      } else if ((colour.get(next) ?? WHITE) === WHITE) {
        walk(next, stack);
      }
    }
    stack.pop();
    colour.set(node, BLACK);
  }
  for (const node of outgoing.keys()) {
    if ((colour.get(node) ?? WHITE) === WHITE) walk(node, []);
  }

  const counts = {
    contexts: contexts.length,
    modifiers: modifiers.length,
    tricks: tricks.length,
    progressions: progressions.length,
  };
  summary.push({ file, counts, errorCount: errors.length, warningCount: warnings.length });

  if (errors.length) {
    console.error(`\n[${file}] ${errors.length} error(s):`);
    for (const e of errors) console.error(`  - ${e}`);
    totalErrors += errors.length;
  } else {
    console.log(`[${file}] OK — ${counts.tricks} tricks, ${counts.contexts} contexts, ${counts.modifiers} modifiers, ${counts.progressions} progressions`);
  }

  if (warnings.length) {
    console.log(`[${file}] ${warnings.length} warning(s):`);
    for (const w of warnings) console.log(`  ! ${w}`);
    totalWarnings += warnings.length;
  }
}

console.log("\nSummary:");
for (const s of summary) {
  console.log(`  ${s.file}: tricks=${s.counts.tricks} contexts=${s.counts.contexts} modifiers=${s.counts.modifiers} progressions=${s.counts.progressions} errors=${s.errorCount} warnings=${s.warningCount}`);
}

if (totalErrors > 0) {
  console.error(`\nFAILED with ${totalErrors} total error(s).`);
  process.exit(1);
} else if (totalWarnings > 0) {
  console.log(`\nAll catalogue files are valid, with ${totalWarnings} warning(s).`);
  process.exit(0);
} else {
  console.log("\nAll catalogue files are valid.");
  process.exit(0);
}
