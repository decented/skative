// Shared Overpass/OSM helpers for the spot and shop importers
// (import-osm.mjs, import-osm-shops.mjs). Kept dependency-free.

export const ENDPOINTS = [
  "https://overpass-api.de/api/interpreter",
  "https://overpass.kumi.systems/api/interpreter",
];

export const QUERY_TIMEOUT_S = 180; // Overpass server-side [timeout:...]
export const FETCH_TIMEOUT_MS = 220_000; // client-side abort, a bit above the server timeout
export const RETRY_WAIT_MS = 30_000;

export const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function fetchOverpass(url, query) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), FETCH_TIMEOUT_MS);
  try {
    return await fetch(url, {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
        "User-Agent": "skative-spots-import/1.0 (https://github.com/skative; contact via project repo)",
      },
      body: "data=" + encodeURIComponent(query),
      signal: controller.signal,
    });
  } finally {
    clearTimeout(timer);
  }
}

// One query, one retry-on-429/504 with a wait, then fall back to the
// mirror endpoint if the primary still fails.
export async function overpassQuery(query, label) {
  let lastErr;
  for (const url of ENDPOINTS) {
    try {
      console.error(`[${label}] querying ${url} ...`);
      let res = await fetchOverpass(url, query);
      if (res.status === 429 || res.status === 504) {
        console.error(`[${label}] ${url} responded ${res.status}; waiting ${RETRY_WAIT_MS / 1000}s and retrying once`);
        await sleep(RETRY_WAIT_MS);
        res = await fetchOverpass(url, query);
      }
      if (!res.ok) {
        const body = await res.text().catch(() => "");
        throw new Error(`${url} responded ${res.status}${body ? `: ${body.slice(0, 300)}` : ""}`);
      }
      const data = await res.json();
      console.error(`[${label}] OK — ${data.elements?.length ?? 0} elements`);
      return data;
    } catch (err) {
      console.error(`[${label}] ${url} failed: ${err.message}`);
      lastErr = err;
    }
  }
  throw lastErr ?? new Error(`${label}: all Overpass endpoints failed`);
}

// ---- geometry helpers ----------------------------------------------------

export function coordsOf(el) {
  if (el.type === "node" && typeof el.lat === "number") return { lat: el.lat, lon: el.lon };
  if (el.center) return { lat: el.center.lat, lon: el.center.lon };
  return null;
}

export function haversineMeters(lat1, lon1, lat2, lon2) {
  const R = 6_371_000;
  const toRad = (d) => (d * Math.PI) / 180;
  const dLat = toRad(lat2 - lat1);
  const dLon = toRad(lon2 - lon1);
  const a =
    Math.sin(dLat / 2) ** 2 + Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) ** 2;
  return R * 2 * Math.asin(Math.sqrt(a));
}

export function round6(n) {
  return Math.round(n * 1e6) / 1e6;
}

export function normaliseName(name) {
  if (!name) return null;
  return name
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, " ")
    .trim()
    .replace(/\s+/g, " ");
}

// ---- shared tag -> Spot field mapping --------------------------------------

export const SPORT_MAP = { skateboard: "skate", scooter: "scooter", bmx: "bmx" };

export function deriveAccess(tags) {
  if (tags.access === "private") return "private";
  if (tags.fee === "yes") return "paid";
  return "free";
}

// Any `disused:*` key, or `abandoned=yes`, or `access=no` implies the
// place is closed. Shared by parks (disused leisure/sport tags) and shops
// (disused:shop=*).
export function deriveStatus(tags) {
  const hasDisused = Object.keys(tags).some((k) => k.startsWith("disused:"));
  if (hasDisused || tags.abandoned === "yes" || tags.access === "no") return "closed";
  return "open";
}
