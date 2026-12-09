// Key handling for the verifier key, and relay publishing reused from
// `tools/events/nostr.mjs`.
//
// The publish/backoff/pacing machinery (`sign`, `publishToRelay`,
// `publishToRelayWithBackoff`, `publishEventToRelays`, `publishAll`) is
// imported, not copied: it is already generic (an unsigned event in, a
// signed one out; a relay URL and an event in, an OK/refusal out) and
// carries no calendar-specific assumption this tool would have to work
// around. `tools/events/nostr.mjs` itself explains why *it* couldn't import
// from `tools/release` the same way — that file isn't a module built to be
// imported (it's a `main()` script) and predates the calendar tool. Neither
// problem applies here: `tools/events/nostr.mjs` already IS a small library
// of pure exports, and reusing it keeps one implementation of "send this
// paced, with backoff, and tell me per-relay what happened" rather than
// three.
//
// What is NOT reused: `loadOrCreateCalendarKey`. Its log lines name the
// calendar's own key file and the calendar's own pinned constant
// (`SkativeCalendar.CALENDAR_PUBKEY_HEX`) — copying it and swapping two
// strings would be more code than writing the verifier's own version below,
// which points at `Ownership.kt`'s `pinned` list instead (decisions v0.2
// §21e: "generate outside the repo, pin the pubkey in Ownership.kt, ship").

import { getPublicKey, generateSecretKey } from 'nostr-tools/pure';
import { nip19 } from 'nostr-tools';
import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';

export {
  sign,
  publishToRelay,
  publishToRelayWithBackoff,
  publishEventToRelays,
  publishAll,
  realSleep,
  DEFAULT_PACE_MS
} from '../events/nostr.mjs';

/** §21e: "generate outside the repo" — mirrors the release and calendar keys' own directory. */
export const DEFAULT_KEY_FILE = join(homedir(), '.skative-verifier', 'verifier-key.hex');

/** §21e's ceremony is the release key's; §8/§18c's three relays are the ones already in use. */
export const VERIFIER_RELAYS = ['wss://relay.trotters.cc', 'wss://relay.damus.io', 'wss://nos.lol'];

const HEX64 = /^[0-9a-f]{64}$/;

/**
 * Load the verifier key, generating one on first run (0700 directory, 0600
 * file — the same permissions `publish-release.mjs` and
 * `tools/events/nostr.mjs` use for their own keys).
 *
 * There is no pinned pubkey to check the loaded key against: the file *is*
 * the verifier key, the same way the release and calendar keys work. What
 * this can do is tell the operator where to pin it — `Ownership.kt`'s
 * `pinned` list — which is the ceremony §21e describes. The secret is never
 * printed, never logged, never written anywhere but this file.
 */
export function loadOrCreateVerifierKey(keyFile = DEFAULT_KEY_FILE, log = console.log) {
  // Used only by `verify.mjs key`, the explicit creation step. Every issuing
  // command uses `loadVerifierKey` below instead.
  if (!existsSync(keyFile)) {
    mkdirSync(join(keyFile, '..'), { recursive: true, mode: 0o700 });
    const sk = generateSecretKey();
    writeFileSync(keyFile, Buffer.from(sk).toString('hex') + '\n', { mode: 0o600 });
    chmodSync(keyFile, 0o600);
    const pk = getPublicKey(sk);
    log(`no verifier key found — generated a new one at ${keyFile}`);
    log('');
    log(`  verifier pubkey (hex)  = ${pk}`);
    log(`  verifier pubkey (npub) = ${nip19.npubEncode(pk)}`);
    log('');
    log('Pin the hex pubkey above in SkativeVerifiers.pinned in');
    log('  protocol/src/main/kotlin/dev/forgesworn/skative/protocol/Ownership.kt');
    log('so the app trusts attestations signed by this key (decisions-v0.2 §12, §21e).');
    log(`The secret stays in ${keyFile} (mode 0600) — it is not printed here and never should be.`);
    log('');
    return { sk, pubkey: pk, created: true };
  }
  const hex = readFileSync(keyFile, 'utf8').trim();
  if (!HEX64.test(hex)) throw new Error(`${keyFile} is not a 64-hex secret`);
  const sk = Uint8Array.from(Buffer.from(hex, 'hex'));
  return { sk, pubkey: getPublicKey(sk), created: false };
}

/**
 * `SkativeVerifiers.MAINTAINER` in `Ownership.kt`, from the 2026-09-09
 * ceremony (§21e). Rotating it means changing both, and shipping.
 */
export const VERIFIER_PUBKEY_HEX = '5ff1dbf2ab9e5b67e735189abe1fd059edfb99aff20695687de0619d1dfafadb';

/**
 * The verifier key for an issuing command: never created here, and refused
 * unless its pubkey is `expected`. Issuing commands used to generate a key on
 * a missing file and sign with it in the same run, publishing an attestation
 * no build trusts; creating one is `verify.mjs key`, a step of its own.
 */
export function loadVerifierKey(keyFile = DEFAULT_KEY_FILE, expected = VERIFIER_PUBKEY_HEX) {
  if (!existsSync(keyFile)) {
    throw new Error(
      `no verifier key at ${keyFile}. Restore it from backup (the pinned verifier pubkey is ${expected}); ` +
        'only to rotate it, run `node verify.mjs key` and update the pin.'
    );
  }
  const { sk, pubkey } = loadOrCreateVerifierKey(keyFile, () => {});
  if (pubkey !== expected) {
    throw new Error(`${keyFile} holds the key for ${pubkey}, not the pinned verifier key ${expected}; refusing to sign with it`);
  }
  return { sk, pubkey };
}
