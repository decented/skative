import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { geocodeQuery, matchVenue, nameSimilarity, nameTokens, parseNominatim, ukPostcode, venueKey } from './venues.mjs';

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), '..', 'fixtures');
const SPOTS = JSON.parse(readFileSync(join(FIXTURES, 'spots.json'), 'utf8')).spots;

test('nameTokens drops the words every skatepark shares', () => {
  assert.deepEqual(nameTokens('Rampworx Skatepark'), ['rampworx']);
  // The fallback keeps whatever is left rather than returning nothing: a park
  // called only "The Skatepark" still has to be comparable to something.
  assert.deepEqual(nameTokens('The Skatepark'), ['the', 'skatepark']);
  assert.deepEqual(nameTokens('Unit 23 Skatepark'), ['unit', '23']);
});

test('nameSimilarity treats a longer form of the same name as the same name', () => {
  assert.ok(nameSimilarity('Rampworx', 'Rampworx Skatepark Liverpool') >= 0.9);
  assert.ok(nameSimilarity('Adrenaline Alley', 'Adrenaline Alley') >= 0.95);
  assert.ok(nameSimilarity('Rampworx', 'Adrenaline Alley') < 0.2);
});

test('the very same name stands without coordinates', () => {
  const hit = matchVenue('Adrenaline Alley', null, SPOTS);
  assert.equal(hit.spot.id, 'classic:adrenaline-alley-corby');
  assert.equal(hit.distanceM, null);
  assert.equal(matchVenue('Rampworx', null, SPOTS).spot.id, 'osm:way:111');
});

test('H10: without coordinates a name that only contains a spot’s name, or names a town, is no match', () => {
  const spots = [...SPOTS, { id: 'h', name: 'The House', lat: 53.38, lon: -1.47 }];
  // Containment scores 0.95 here; it is a school in Rickmansworth.
  assert.ok(nameSimilarity('York House School, Rickmansworth', 'The House') >= 0.9);
  assert.equal(matchVenue('York House School, Rickmansworth', null, spots), null);
  assert.equal(matchVenue('York House School', null, spots), null);
  // A town the spot record cannot confirm waits for a geocode.
  assert.equal(matchVenue('Adrenaline Alley, Corby', null, SPOTS), null);
  assert.equal(matchVenue('Adrenaline Alley, Corby', { lat: 52.503, lon: -0.6427 }, SPOTS).spot.id, 'classic:adrenaline-alley-corby');
});

test('H10: two spots with the same name and nothing to tell them apart match neither', () => {
  const spots = [
    { id: 'a', name: 'Woodside Skate Park', lat: 50.75, lon: -1.55 },
    { id: 'b', name: 'Woodside Skatepark', lat: 51.66, lon: -0.39 }
  ];
  assert.equal(matchVenue('Woodside Skate Park', null, spots), null);
  assert.equal(matchVenue('Woodside Skate Park', { lat: 51.6565, lon: -0.3903 }, spots).spot.id, 'b');
});

test('coordinates confirm a weaker name and refuse a far one', () => {
  const near = matchVenue('Someplace Park', { lat: 51.5001, lon: -0.1001 }, SPOTS);
  assert.equal(near.spot.id, 'osm:node:333');
  assert.ok(near.distanceM < 500);

  // The same name 500 km away is a different park, however well the names
  // agree.
  assert.equal(matchVenue('Someplace Park', { lat: 55.9, lon: -4.5 }, SPOTS), null);
});

test('coordinates alone never make a match', () => {
  assert.equal(matchVenue(null, { lat: 51.5, lon: -0.1 }, SPOTS), null);
  assert.equal(matchVenue('A Totally Different Place', { lat: 51.5, lon: -0.1 }, SPOTS), null);
});

test('nothing matches nothing', () => {
  assert.equal(matchVenue(null, null, SPOTS), null);
  assert.equal(matchVenue('Rampworx', null, []), null);
});

test('ukPostcode finds and normalises a postcode in free text', () => {
  assert.equal(ukPostcode('133 Rye Lane, London se15 3sn'), 'SE15 3SN');
  assert.equal(ukPostcode('Corby NN17 5QD, Northants'), 'NN17 5QD');
  assert.equal(ukPostcode('no postcode here'), null);
});

test('venueKey separates two venues that share a name', () => {
  const a = venueKey('Unit 23', 'Aberdeen AB11 5RG');
  const b = venueKey('Unit 23', 'Dumbarton G82 2RE');
  assert.notEqual(a, b);
  assert.equal(venueKey('Unit 23', 'Aberdeen AB11 5RG'), a);
});

test('geocodeQuery does not repeat the venue name inside the address', () => {
  assert.equal(geocodeQuery('Flo Skatepark', 'Flo Skatepark, Nottingham'), 'Flo Skatepark');
  assert.equal(geocodeQuery('Flo Skatepark', 'Nottingham NG7'), 'Flo Skatepark, Nottingham NG7');
});

test('parseNominatim refuses a result outside Great Britain', () => {
  assert.deepEqual(parseNominatim([{ lat: '51.5', lon: '-0.1' }]), { lat: 51.5, lon: -0.1 });
  assert.equal(parseNominatim([{ lat: '40.7', lon: '-74.0' }]), null);
  assert.equal(parseNominatim([]), null);
  assert.equal(parseNominatim(null), null);
});
