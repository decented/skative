import { test } from 'node:test';
import assert from 'node:assert/strict';

import { parseArgs, extractFlags, resolvePublishMode } from './args.mjs';

// ---- extractFlags -----------------------------------------------------

test('extractFlags separates positionals from flags', () => {
  const { positionals, flags } = extractFlags(['a', '--checked', 'x', 'b'], { valued: ['checked'] });
  assert.deepEqual(positionals, ['a', 'b']);
  assert.equal(flags.checked, 'x');
});

test('extractFlags collects a repeatable flag into an array', () => {
  const { flags } = extractFlags(['--relay', 'wss://a', '--relay', 'wss://b'], { repeatable: ['relay'] });
  assert.deepEqual(flags.relay, ['wss://a', 'wss://b']);
});

test('extractFlags sets a boolean flag true with no value consumed', () => {
  const { positionals, flags } = extractFlags(['--dry-run', 'x'], { boolean: ['dry-run'] });
  assert.equal(flags['dry-run'], true);
  assert.deepEqual(positionals, ['x']);
});

test('extractFlags rejects an unknown flag', () => {
  assert.throws(() => extractFlags(['--nope'], {}), /unknown flag/);
});

test('extractFlags rejects a valued flag with no value', () => {
  assert.throws(() => extractFlags(['--checked'], { valued: ['checked'] }), /needs a value/);
});

// ---- resolvePublishMode -------------------------------------------------

test('resolvePublishMode defaults to false (dry-run)', () => {
  assert.equal(resolvePublishMode({}), false);
});

test('resolvePublishMode is true only with --publish', () => {
  assert.equal(resolvePublishMode({ publish: true }), true);
});

test('resolvePublishMode rejects both flags at once', () => {
  assert.throws(() => resolvePublishMode({ publish: true, 'dry-run': true }), /only one/);
});

// ---- parseArgs: top level ------------------------------------------------

test('parseArgs with no command throws usage', () => {
  assert.throws(() => parseArgs([]), /usage:/);
});

test('parseArgs rejects an unknown command', () => {
  assert.throws(() => parseArgs(['frobnicate']), /unknown command/);
});

// ---- parseArgs: owner -----------------------------------------------------

test('parseArgs owner: happy path defaults to dry-run', () => {
  const args = parseArgs(['owner', 'osm:way:9', 'a'.repeat(64), '--checked', 'called them']);
  assert.equal(args.command, 'owner');
  assert.equal(args.spotId, 'osm:way:9');
  assert.equal(args.ownerPubkey, 'a'.repeat(64));
  assert.equal(args.checked, 'called them');
  assert.equal(args.publish, false);
});

test('parseArgs owner: --publish flips publish on', () => {
  const args = parseArgs(['owner', 'x', 'a'.repeat(64), '--checked', 'y', '--publish']);
  assert.equal(args.publish, true);
});

test('parseArgs owner: --relay is repeatable', () => {
  const args = parseArgs(['owner', 'x', 'a'.repeat(64), '--checked', 'y', '--relay', 'wss://a', '--relay', 'wss://b']);
  assert.deepEqual(args.relays, ['wss://a', 'wss://b']);
});

test('parseArgs owner: requires --checked', () => {
  assert.throws(() => parseArgs(['owner', 'x', 'a'.repeat(64)]), /--checked/);
});

test('parseArgs owner: requires exactly two positionals', () => {
  assert.throws(() => parseArgs(['owner', 'x', '--checked', 'y']), /usage:/);
  assert.throws(() => parseArgs(['owner', 'x', 'y', 'z', '--checked', 'w']), /usage:/);
});

// ---- parseArgs: qualified ---------------------------------------------------

test('parseArgs qualified: happy path', () => {
  const args = parseArgs(['qualified', 'a'.repeat(64), '--body', 'Skateboard GB', '--level', 'L2', '--expires', '2028-01-01', '--checked', 'saw it']);
  assert.equal(args.command, 'qualified');
  assert.equal(args.body, 'Skateboard GB');
  assert.equal(args.level, 'L2');
  assert.equal(args.expires, '2028-01-01');
  assert.equal(args.checked, 'saw it');
});

test('parseArgs qualified: expires is optional', () => {
  const args = parseArgs(['qualified', 'a'.repeat(64), '--body', 'X', '--level', 'Y', '--checked', 'z']);
  assert.equal(args.expires, undefined);
});

test('parseArgs qualified: requires body, level and checked', () => {
  assert.throws(() => parseArgs(['qualified', 'a'.repeat(64), '--level', 'Y', '--checked', 'z']), /--body/);
  assert.throws(() => parseArgs(['qualified', 'a'.repeat(64), '--body', 'X', '--checked', 'z']), /--level/);
  assert.throws(() => parseArgs(['qualified', 'a'.repeat(64), '--body', 'X', '--level', 'Y']), /--checked/);
});

// ---- parseArgs: dbs -----------------------------------------------------------

test('parseArgs dbs: happy path', () => {
  const args = parseArgs(['dbs', 'a'.repeat(64), '--date', '2026-01-01', '--checked', 'saw the certificate']);
  assert.equal(args.command, 'dbs');
  assert.equal(args.date, '2026-01-01');
  assert.equal(args.checked, 'saw the certificate');
});

test('parseArgs dbs: requires --date and --checked', () => {
  assert.throws(() => parseArgs(['dbs', 'a'.repeat(64), '--checked', 'z']), /--date/);
  assert.throws(() => parseArgs(['dbs', 'a'.repeat(64), '--date', '2026-01-01']), /--checked/);
});

// ---- parseArgs: revoke ---------------------------------------------------------

test('parseArgs revoke: happy path with reason', () => {
  const id = 'c'.repeat(64);
  const args = parseArgs(['revoke', id, '--reason', 'mistaken']);
  assert.equal(args.command, 'revoke');
  assert.equal(args.target, id);
  assert.equal(args.reason, 'mistaken');
});

test('parseArgs revoke: reason defaults to empty string', () => {
  const args = parseArgs(['revoke', 'c'.repeat(64)]);
  assert.equal(args.reason, '');
});

test('parseArgs revoke: requires exactly one positional', () => {
  assert.throws(() => parseArgs(['revoke']), /usage:/);
  assert.throws(() => parseArgs(['revoke', 'a', 'b']), /usage:/);
});

// ---- parseArgs: key / list ------------------------------------------------------

test('parseArgs key takes no positionals', () => {
  const args = parseArgs(['key']);
  assert.equal(args.command, 'key');
  assert.equal(args.dryRun, false);
});

// review round 6, gap survey item 10: --dry-run was parsed and then
// discarded, so it never reached verify.mjs's key handler.
test('parseArgs key carries --dry-run through', () => {
  const args = parseArgs(['key', '--dry-run']);
  assert.equal(args.command, 'key');
  assert.equal(args.dryRun, true);
});

test('parseArgs list takes no positionals and rejects flags', () => {
  const args = parseArgs(['list']);
  assert.equal(args.command, 'list');
  assert.throws(() => parseArgs(['list', '--publish']), /unknown flag/);
});
