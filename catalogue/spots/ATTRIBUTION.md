# Spot data attribution

## OpenStreetMap (`gb-osm.json`)

© OpenStreetMap contributors. Data is available under the **Open Database
Licence (ODbL) 1.0** — https://opendatacommons.org/licenses/odbl/1-0/.

Any bulk reuse or redistribution of `gb-osm.json` (or a derivative produced
by substantially the same collection effort) must carry this same
attribution and remain available under ODbL's share-alike terms for the
data layer. Skative's application and tooling code is MIT licensed
regardless; only this seed dataset carries the ODbL obligation.

**Generated:** 2026-09-07, by `tools/spots/import-osm.mjs`.

**Query used** (against `https://overpass-api.de/api/interpreter`, with
`https://overpass.kumi.systems/api/interpreter` as a fallback mirror):

```
[out:json][timeout:180];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
(
  nwr["sport"~"skateboard"](area.gb);
  nwr["leisure"="skate_park"](area.gb);
  nwr["leisure"="skatepark"](area.gb);
);
out center tags;
```

A second, way-only query with `out geom;` (same three match clauses,
restricted to `way`) supplies polygon geometry so an approximate `areaM2`
can be computed for way-shaped spots.

**Dedup rule applied:** an OSM node is dropped when an OSM way or relation
in the result set has the same normalised name (or both are unnamed) and
lies within 60 metres of that way/relation's centre — the way or relation
is kept in preference to the node, since it usually carries richer tagging.

**Tag-to-feature heuristic** (documented also in `tools/spots/import-osm.mjs`):
`features` are derived from the presence (and not an explicit `no`/`0`/
`false`) of a small set of common OSM keys — `bowl`/`skatepark:bowl` →
bowl, `ramp:mini`/`miniramp`/`mini_ramp` → mini-ramp, `vert`/
`skatepark:vert`/`ramp:vert` → vert, `rail(s)`/`skatepark:rail` → rails,
`ledge(s)`/`skatepark:ledge` → ledges, `stairs`/`skatepark:stairs` →
stairs, `flat`/`skatepark:flat` → flat, `foam_pit`/`foampit` → foam-pit,
plus a `sport=*pump_track*` tag or a name containing "pump" → pump-track,
and a name containing "bowl" → bowl. OSM's own skatepark micro-tagging is
inconsistent, so this heuristic is deliberately conservative: it will
under-report features rather than guess.

**Shop points excluded:** the `sport~"skateboard"` match also catches a
handful of non-spot points such as skate shops that happen to carry a
`sport=skateboard` tag. Any element carrying a `shop` or `disused:shop` tag
is dropped from this file — those belong in the shops directory instead
(see below) — so ids stay unique across all three seed files.

**`builtBy` applied from `tools/spots/built-by.json`:** after every fetch,
the importer merges in a small hand-curated `{ spotId: [builderId, ...] }`
map (see "Builders and equipment" below) so a park built by a business in
`builders-gb.json` carries a `builtBy` tag even after a fresh Overpass
fetch reassigns nothing else about it. `built-by.json` itself is not
Overpass output — it's maintained by hand alongside `builders-gb.json`.

## Shops (`gb-shops-osm.json`)

Same licence and attribution as above. `kind: "shop"` records for skate,
scooter and BMX shops, per `docs/decisions-v0.2.md` §12 "Shops".

**Generated:** 2026-09-07, by `tools/spots/import-osm-shops.mjs`.

**Queries used** (against `https://overpass-api.de/api/interpreter`, with
`https://overpass.kumi.systems/api/interpreter` as a fallback mirror), run
sequentially — the second is expensive (a per-element name regex check
over every `shop`-tagged point in Great Britain, measured ~130s) so it gets
its own request and its own full timeout budget rather than sharing one
with the cheap exact-value clauses:

```
[out:json][timeout:180];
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
```

```
[out:json][timeout:180];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
(
  nwr["shop"]["name"~"skate|scoot",i](area.gb);
);
out center tags;
```

Both queries return a superset; the exact matching rules below are applied
in JavaScript (`tools/spots/import-osm-shops.mjs`).

**Matching rules** (each independently documented and droppable):

1. `shop-sports-skateboard-skate` — shop (or `disused:shop`) is `sports`,
   `skateboard` or `skate`, AND EITHER its `sport` tag contains
   skateboard/scooter/bmx OR its name matches `/skate|scoot|bmx/i`.
2. `bicycle-bmx` — shop (or `disused:shop`) is `bicycle`, AND its name or
   any other tag value matches `/\bbmx\b/i`.
3. `any-shop-name-skate-scoot` — any shop (or `disused:shop`) at all whose
   name matches `/skate|scoot/i` — except a `shop=bicycle`, where a bare
   "scoot" isn't enough evidence (see exclusion (a) below) and
   `/skate|bmx/i` is required instead.

**Exclusion rules applied** (a candidate can match a rule above and still
be dropped):

- **(a) Non-target shop values.** A dry run of rule 3 turned up a strong,
  consistent false-positive family in UK OSM data: "scooter" overwhelmingly
  means a *motor* scooter (moped/Vespa/Lambretta dealer or repairer) or a
  *mobility* scooter (a disability aid), not a kick/push scooter, and
  `shop=rental` is used for dockless e-scooter share-scheme parking bays
  (Voi, Tier — OSM notes on these literally say "this is not an actual
  building"), not retail shops. Dropped when `shop`/`disused:shop` is one
  of: `motorcycle`, `motorcycle_repair`, `motorcycle_parts`, `mobility`,
  `mobility_scooter`, `mobility_scooters`, `mobility_aids`, `mobility_aid`,
  `car`, `car_repair`, `car_parts`, `car_accessories`, `rental`,
  `scooter_parts`.
- **(b) Mobility/motor-scooter wording.** A handful of the same
  false-positive family turn up under a generic `shop=yes`/`shop=repair`
  tag instead (so (a) misses them by value), but say what they really are
  in their own name or description. Dropped when the name or description
  matches `/\bmobility\b|\bmotorcycle\b|\bmoped\b|\bvespa\b|\blambretta\b|\bstairlift\b/i`.
- **(c) Ice rinks / roller venues.** A name matching `/ice|rink|roller/i`
  is dropped (ice-skating and roller-skating/roller-disco venues whose
  name happens to contain "skate", as in "skating") UNLESS the name also
  matches `/skateboard|bmx|scoot/i` (kept — e.g. a joint
  ice-rink-and-skatepark venue).

**Known residual imprecision:** a small number of "X Scooters"-named shops
(e.g. a couple of `shop=yes` points sharing a `scootamart.com`-style
domain with a confirmed mobility-scooter dealer, and one or two combined
mobile-phone-and-mobility-scooter or motor-scooter-and-e-scooter shops)
could not be resolved by a general, reusable rule and were left in rather
than hand-coding a single-business exclusion. The run prints all matched
names for a human eyeball pass; further false positives found there should
become a new named exclusion rule here, not a name-specific patch.

## Builders and equipment (`builders-gb.json`)

Hand-curated by the Skative project, `source: "curated"`, `kind: "builder"`
(designs/builds parks) or `kind: "supplier"` (ramps, modular equipment,
surfacing), per `docs/decisions-v0.2.md` §13 "Builders and equipment".
Not scraped: each of the 17 entries was found by web search, then verified
by fetching the business's own current website. Only businesses with a
live, working website that clearly does UK skatepark/ramp/BMX-track design,
build or equipment work are included — several names that came up in
research were checked and left out, e.g. Beton Hurlant (Paris-based, no UK
activity found), Pillar Design Studios (US-based, no UK activity found),
Radlands (a former skatepark venue, not a builder), "Ramp Ready" (no
verifiable UK business by that name found), and Freestyle Skateparks — a
real, long-established UK skatepark builder (Companies House history, an
active Facebook business page, third-party industry-directory listings)
whose own site (freestyleskateparks.com) returns HTTP 403 to every
automated fetch attempted for this dataset; since it could not actually be
verified by fetching it, per this file's own rule it is left out rather
than included on indirect evidence alone.

**Fields:** `name`, `website`, `sports` (only what the business's own site
states or clearly implies it serves), `description` (one original sentence
per business, written by us from what its site says — no copied text),
`onlineOnly` (`false` only when the site publishes a public office,
workshop or showroom address, in which case `geohash`/`lat`/`lon` are the
precision-8 geohash of that address via the free
[postcodes.io](https://postcodes.io) UK postcode lookup; `true`, with no
`geohash`/`lat`/`lon` fields at all, otherwise — most of these businesses
work UK-wide from a base that isn't a public-facing address).

**`builtParks`:** where a builder's own website names specific UK parks it
built, those names were matched against `gb-osm.json` spot names (matching
on the distinctive part of the name — generic single words like "Park" or
"Skatepark" don't count as a match on their own) and, where a confident
match was found, added as a `builtParks` array of `gb-osm.json` spot ids on
the builder's entry, with the reciprocal `builtBy: ["builder:<slug>"]`
added to that spot in `gb-osm.json` via `tools/spots/built-by.json` (see
above). Matches were only made against `gb-osm.json`, not
`classic-gb.json`, per how this file is scoped; a couple of builders'
named projects (e.g. Adrenaline Alley, which is `classic-gb.json`'s
`classic:adrenaline-alley-corby`) exist only in the classic file and so
carry no `builtBy` link despite a builder's site naming them. A generic
name that matched several unrelated `gb-osm.json` spots (e.g. a bare
"Park" or "Skatepark") was left unlinked rather than guessed at; where a
builder's claimed town narrowed a multi-candidate name down to exactly one
plausible spot (e.g. "Cardiff Skatepark" resolving to Cardiff Barrage
Skate Park once an unrelated same-city indoor venue with "Cardiff" in its
name was ruled out), that one was linked. Every candidate match was cross-
checked against the builder's own published project list before being
added — a first pass surfaced a couple of plausible-looking but wrong
matches (an OSM spot in the right sort of place but not actually named on
the builder's site), which were corrected by re-checking each builder's
project page directly rather than matching on name alone. One park, Dean
Lane Skatepark, is independently listed as a project on two different
builders' sites (Bendcrete Skateparks and Canvas Spaces) — both are kept
in its `builtBy`, since a park can plausibly have been built or rebuilt by
more than one company over time.

**A note on OSM id churn:** `built-by.json` keys a spot by its OSM
type:id (e.g. `osm:way:411939060`), but Overpass occasionally returns the
same real-world feature as a different element or type between runs (a
way promoted to a multipolygon relation, or a feature briefly missing from
one query and present in the next) — observed firsthand while building
this file. `import-osm.mjs` treats a `built-by.json` key that matches
nothing in a given run as non-fatal (logged as "stale", not an error), so
a rerun during a burst of such churn can silently drop a `builtBy` link
until someone notices the logged warning and updates the id.

## Brands (`brands-gb.json`)

Hand-curated by the Skative project, `source: "curated"`, `kind: "brand"`,
per `docs/decisions-v0.2.md` §17 "Brands and sponsorship". All 29 entries
are `onlineOnly: true` (a brand is not a physical spot), with no
`geohash`/`lat`/`lon` fields, per the same convention used for an
`onlineOnly` builder/supplier in `builders-gb.json`.

Each brand was found by web search and then verified by fetching the
brand's own current website (not a stockist, distributor, or shop page
about it); only a brand whose own site was actually fetched successfully
is included. This ruled out a long list of otherwise well-known names:
some had gone out of business or their domain had lapsed and now resolves
to something unrelated or actively malicious (e.g. `isleskateboards.com`
and `blueprintskateboards.com`, both squatted domains serving unrelated —
in the latter case fraudulent — content at the time of writing, despite
Isle and Blueprint both being real, historically UK skateboard brands);
some had no dedicated site of their own at all, selling only through
third-party skate shops (e.g. The National Skateboard Co., Baglady
Supplies, Dear Skating, Wayward London, Yardsale's earlier domain, Karma
Skateboards' site, which refused every fetch attempt); and several brands
that *did* have a fetchable site turned out, once checked, not to be
UK-based — Sacrifice, Grit, Native and Ride 858 (Australia), AO, Phoenix,
Fuzion, Hella Grip, Mutiny, Fiend, Standard Byke and Fit Bike Co (USA),
Salt+ and Radio Bikes (Germany), Apex (Australia), and Stay Strong, whose
own site now lists a Netherlands address — so all were left out despite
being widely stocked by UK shops. A brand that is primarily a shop selling
mostly other brands' products (Welcome Skate Store, Route One, Rollersnakes,
Note, Lost Art, Wight Trash, Slick Willie's) is out per §17/§12's shop vs.
brand distinction, even where it also sells own-branded merchandise —
those shops are already covered by `gb-shops-osm.json`. A brand that has
pivoted away from selling physical product (Rogue Skateboards, now a media
platform) is also excluded, since it no longer fits the brand shape.

**Fields:** `name`, `website`, `sports` (what the brand's own site shows it
makes — several, like CORE Action Sports and Xootz, make gear for more
than one of the three sports), `description` (one original sentence per
brand written by us from what its site says, not copied text). No `image`
is set on any entry: per §17, a logo is only included when the site
exposes a stable logo URL, and none was confirmed stable enough (a
CDN-hosted product-page asset, not a dedicated brand-asset URL) to include
with confidence — every entry omits `image` rather than risk a broken or
wrong logo link.

**Sport counts:** skate 18, scooter 7, bmx 7 (a brand making gear for more
than one sport is counted once per sport, so these sum to more than 29).

## Classic spots (`classic-gb.json`)

Hand-curated by the Skative project, `source: "classic"`. Coordinates were
independently verified against OpenStreetMap (for spots already mapped
there) and via web search / Wikipedia / Historic England / local authority
listings (for the rest); descriptions are original one-line summaries
written for this project, not copied from any directory site.

## Towns (`../places/gb-towns.json`)

Same licence and attribution as above. The towns and cities behind "Choose
a town" on the Spots tab (`docs/plans/2026-09-30-directory-location.md`):
name, point, kind and population where tagged, nothing else.

**Generated:** 2026-09-30, by `tools/places/import-towns.mjs`.

**Query used** (against `https://overpass-api.de/api/interpreter`, with
`https://overpass.kumi.systems/api/interpreter` as a fallback mirror):

```
[out:json][timeout:180];
area["ISO3166-1"="GB"][admin_level=2]->.gb;
node["place"~"^(city|town)$"]["name"](area.gb);
out;
```

Villages and hamlets are not included. Two nodes with the same name within
5 km of each other are one place, and the more populous is kept. Points are
rounded to four decimal places (about 10 m); the app only ever encodes one
to a cell of 1 km or more.

## skateparks.co.uk was deliberately not used

skateparks.co.uk claims all rights to its content and publishes no reuse
terms. Its park list and descriptions are a curated database that, even
though the underlying facts (names, locations) are not themselves
copyrightable, is protected in the UK by database right where substantial
effort went into compiling it. Skative does not copy from skateparks.co.uk
— neither its text nor its list of parks — for this seed data. OpenStreetMap
carries the same underlying facts under a licence that explicitly permits
bulk reuse with attribution, which is why it is the source for the
generated dataset instead. If the project owner separately obtains a
licence from skateparks.co.uk, its entries can be merged in with proper
attribution at that point — but that has not happened here.
