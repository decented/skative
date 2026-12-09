// The release announcement key on disk: loaded and checked against the
// pinned pubkey for every run, created only by an explicit `--create-key`.
//
// publish-release.mjs used to generate a key whenever the file was missing
// and announce with it in the same run: a wrong HOME, a typo in
// SKATIVE_RELEASE_KEY_FILE or a lost key file became a release signed by a
// key no device trusts, published before anyone read the "paste this pubkey"
// message. Now a missing file stops the run, and creating one is its own step
// that publishes nothing.
import { generateSecretKey, getPublicKey } from 'nostr-tools/pure';
import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { RELEASE_PUBKEY_HEX } from './release-helpers.mjs';

const HEX64 = /^[0-9a-f]{64}$/;

/**
 * The secret key at `keyFile`, refused unless its pubkey is `expected` (the
 * pinned release key). Throws when the file is missing rather than making one.
 */
export function loadReleaseKey(keyFile, expected = RELEASE_PUBKEY_HEX) {
	if (!existsSync(keyFile)) {
		throw new Error(
			`no release key at ${keyFile}. Restore it from backup (the pinned release pubkey is ${expected}). ` +
				'Only for a deliberate key rotation, run with --create-key and follow README.md, "Rotating the key".'
		);
	}
	const hex = readFileSync(keyFile, 'utf8').trim();
	if (!HEX64.test(hex)) throw new Error(`${keyFile} is not a 64-hex secret`);
	const sk = Uint8Array.from(Buffer.from(hex, 'hex'));
	const pubkey = getPublicKey(sk);
	if (pubkey !== expected) {
		throw new Error(
			`${keyFile} holds the key for ${pubkey}, not the pinned release key ${expected}; refusing to sign with it`
		);
	}
	return { sk, pubkey };
}

/**
 * A fresh key at `keyFile` (0700 directory, 0600 file). Refuses to overwrite
 * one. Returns only the pubkey: the secret is never printed or handed back.
 */
export function createReleaseKey(keyFile) {
	if (existsSync(keyFile)) throw new Error(`${keyFile} already exists; refusing to overwrite a release key`);
	mkdirSync(join(keyFile, '..'), { recursive: true, mode: 0o700 });
	const sk = generateSecretKey();
	writeFileSync(keyFile, Buffer.from(sk).toString('hex') + '\n', { mode: 0o600, flag: 'wx' });
	chmodSync(keyFile, 0o600);
	return getPublicKey(sk);
}
