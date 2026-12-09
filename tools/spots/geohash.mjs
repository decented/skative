// Minimal base32 geohash encoder (no dependencies).
// Standard geohash algorithm: http://geohash.org/ — alternating bits of
// longitude/latitude bisection, packed 5 bits per base32 character.

const BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";

/**
 * Encode a lat/lon pair as a base32 geohash string.
 * @param {number} lat latitude in degrees, -90..90
 * @param {number} lon longitude in degrees, -180..180
 * @param {number} precision number of base32 characters to produce
 * @returns {string}
 */
export function encodeGeohash(lat, lon, precision = 8) {
  if (typeof lat !== "number" || typeof lon !== "number" || Number.isNaN(lat) || Number.isNaN(lon)) {
    throw new Error(`encodeGeohash: invalid lat/lon (${lat}, ${lon})`);
  }

  let latMin = -90, latMax = 90;
  let lonMin = -180, lonMax = 180;
  let isEvenBit = true; // longitude bits come first
  let bit = 0;
  let charBits = 0;
  let geohash = "";

  while (geohash.length < precision) {
    if (isEvenBit) {
      const mid = (lonMin + lonMax) / 2;
      if (lon >= mid) {
        charBits = (charBits << 1) | 1;
        lonMin = mid;
      } else {
        charBits = charBits << 1;
        lonMax = mid;
      }
    } else {
      const mid = (latMin + latMax) / 2;
      if (lat >= mid) {
        charBits = (charBits << 1) | 1;
        latMin = mid;
      } else {
        charBits = charBits << 1;
        latMax = mid;
      }
    }
    isEvenBit = !isEvenBit;

    if (bit < 4) {
      bit++;
    } else {
      geohash += BASE32[charBits];
      bit = 0;
      charBits = 0;
    }
  }

  return geohash;
}
