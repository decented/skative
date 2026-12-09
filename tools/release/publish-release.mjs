#!/usr/bin/env node
// Publish one Skative release: load the pinned release key, check the APK's
// own versionCode/versionName and signing certificate against the flags and
// the pinned release certificate, upload it to the Blossom mirrors, verify
// each mirror the way a DEVICE will use it, then announce a signed
// kind-30063 event on the release relays.
//
//   node publish-release.mjs <path-to-apk> --version 0.1.0 --version-code 1 \
//     [--notes "…"] [--mirror https://extra.mirror] [--dry-run] [--self-test]
//   node publish-release.mjs --create-key     (key rotation only; publishes nothing)
//
// The paragraphs below describe how this started out. The key is no longer
// bootstrapped on a publishing run and is now pinned (release-helpers.mjs's
// RELEASE_PUBKEY_HEX, checked by release-key.mjs), as is the certificate.
//
// Ported from Vitark Train's tools/release/publish-train-release.mjs, itself
// ported from Fathom's client/scripts/release/publish-release.mjs (see
// <fathom-repo>/docs/21-app-versioning-and-updates.md §8). See
// docs/decisions-v0.2.md §8 in this repo for the Skative-specific channel.
//
// Two differences from Vitark/Fathom, both because Skative has no release
// key yet when this tooling is first used:
//
//  1. The key is bootstrapped here, not by a separate ceremony script: if
//     ~/.skative-release/release-key.hex is absent, one is generated (0700
//     dir, 0600 file) and its npub/pubkey are printed with instructions to
//     paste the hex into the app's ReleaseTrust.kt constant. The secret
//     itself is NEVER printed.
//  2. There is no pinned RELEASE_PUBKEY_HEX to check the loaded key against
//     — whatever key is at that file IS the release key. Once ReleaseTrust.kt
//     is set, keeping the two in step is the operator's job (see README).
//
// The signing certificate's sha256 (the `cert` tag) is read from the APK
// itself via `apksigner verify --print-certs`, not passed on the command
// line — see cert tag rationale in docs/decisions-v0.2.md §8.
//
// Env: SKATIVE_RELEASE_KEY_FILE (default ~/.skative-release/release-key.hex)
//      SKATIVE_APKSIGNER (default ~/Android/Sdk/build-tools/36.0.0/apksigner)
//      SKATIVE_AAPT2 (default: aapt2 beside apksigner)
//
// Exit non-zero when: no Blossom mirror served the bytes back at their
// canonical address with a direct 200 and a matching sha256; or every relay
// refused the event. --dry-run signs and prints the event but never uploads
// or publishes — see its own section below for what it does with the cert.
import { finalizeEvent, generateSecretKey, getPublicKey, verifyEvent } from 'nostr-tools/pure';
import { nip19 } from 'nostr-tools';
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync, statSync } from 'node:fs';
import { homedir } from 'node:os';
import { dirname, join } from 'node:path';
import {
	DEFAULT_BLOSSOM_MIRRORS,
	RELEASE_CHANNEL,
	RELEASE_RELAYS,
	apkMismatches,
	buildBlossomAuth,
	buildReleaseEvent,
	isCanonicalBlossomUrl,
	parseBadging
} from './release-helpers.mjs';
import { createReleaseKey, loadReleaseKey } from './release-key.mjs';

const KEY_FILE = process.env.SKATIVE_RELEASE_KEY_FILE ?? join(homedir(), '.skative-release', 'release-key.hex');
const APKSIGNER =
	process.env.SKATIVE_APKSIGNER ?? join(homedir(), 'Android', 'Sdk', 'build-tools', '36.0.0', 'apksigner');
const AAPT2 = process.env.SKATIVE_AAPT2 ?? join(dirname(APKSIGNER), 'aapt2');

function parseArgs(argv) {
	const args = { notes: '', mirrors: [] };
	for (let i = 0; i < argv.length; i++) {
		const a = argv[i];
		if (a === '--dry-run') args.dryRun = true;
		else if (a === '--self-test') args.selfTest = true;
		else if (a === '--create-key') args.createKey = true;
		else if (a === '--version') args.version = argv[++i];
		else if (a === '--version-code') args.versionCode = Number(argv[++i]);
		else if (a === '--notes') args.notes = argv[++i];
		else if (a === '--mirror') args.mirrors.push(argv[++i]);
		else if (a.startsWith('-')) throw new Error(`unknown argument: ${a}`);
		else if (args.apkPath === undefined) args.apkPath = a;
		else throw new Error(`unexpected extra positional argument: ${a}`);
	}
	return args;
}

/**
 * Tiny hermetic self-test: builds a sample release event with an ephemeral
 * throwaway key, signs it, and checks nostr-tools' own verifyEvent accepts
 * it. Touches no files, no network, no real release key — safe to run any
 * time as a smoke test of the signing/verification path itself.
 */
function runSelfTest() {
	const sk = generateSecretKey();
	const sha256 = 'a'.repeat(64);
	const cert = 'b'.repeat(64);
	const event = finalizeEvent(
		buildReleaseEvent({
			channel: RELEASE_CHANNEL,
			versionName: '0.0.1',
			versionCode: 1,
			sha256,
			sizeBytes: 1234,
			urls: [`https://blossom.primal.net/${sha256}`],
			certSha256: cert,
			notes: 'self-test',
			createdAt: Math.floor(Date.now() / 1000)
		}),
		sk
	);
	const ok = verifyEvent(event);
	console.log(`self-test: built + signed a sample kind-${event.kind} event`);
	console.log(`self-test: verifyEvent(event) = ${ok}`);
	if (!ok) {
		console.error('self-test FAILED: signed event did not verify');
		process.exit(1);
	}
	console.log('self-test PASSED');
}

/**
 * `--create-key`: the rotation ceremony's first step, on its own. Makes a
 * key, prints its pubkey and stops; nothing is signed or published, and the
 * next real run refuses the new key until RELEASE_PUBKEY_HEX (here and in
 * ReleaseTrust.kt) names it.
 */
function createKeyAndStop() {
	const pk = createReleaseKey(KEY_FILE);
	console.log(`generated a new release key at ${KEY_FILE}`);
	console.log('');
	console.log(`  release pubkey (hex) = ${pk}`);
	console.log(`  release pubkey (npub) = ${nip19.npubEncode(pk)}`);
	console.log('');
	console.log('Nothing was published. To use this key, set RELEASE_PUBKEY_HEX to the hex above in both');
	console.log('ReleaseTrust.kt and tools/release/release-helpers.mjs, and ship a build with it (README.md,');
	console.log(`"Rotating the key"). The secret stays in ${KEY_FILE} (mode 0600) and is never printed.`);
}

/**
 * The pinned release key. A `--dry-run` on a machine with no key file at all
 * signs with a throwaway key instead, said so and never written, so the
 * rehearsal stays runnable anywhere; a key file that is there but is not the
 * pinned key stops a dry run too.
 */
function releaseKeyFor(args) {
	if (args.dryRun && !existsSync(KEY_FILE)) {
		console.error(`--dry-run: no release key at ${KEY_FILE}; signing with a throwaway key — NOT valid for a real publish`);
		return generateSecretKey();
	}
	return loadReleaseKey(KEY_FILE).sk;
}

/**
 * versionCode/versionName from the APK's own manifest, via `aapt2 dump
 * badging`, so `--version`/`--version-code` can be checked rather than trusted.
 */
function badgingFromApk(apkPath) {
	try {
		return parseBadging(
			execFileSync(AAPT2, ['dump', 'badging', apkPath], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] })
		);
	} catch {
		return null;
	}
}

/**
 * The signing certificate's sha256, read from the APK itself via
 * `apksigner verify --print-certs` (see docs/decisions-v0.2.md §8) — never
 * passed on the command line, so the announced cert can never drift from
 * what's actually on the artifact being announced.
 */
function certSha256FromApk(apkPath) {
	let out;
	try {
		out = execFileSync(APKSIGNER, ['verify', '--print-certs', apkPath], {
			encoding: 'utf8',
			stdio: ['ignore', 'pipe', 'pipe']
		});
	} catch (err) {
		// Don't let apksigner's own stack trace print twice (once inherited,
		// once re-thrown) — fold its stderr into our own error message.
		throw new Error((err.stderr || err.message || '').toString().trim().split('\n')[0] || String(err));
	}
	const m = /Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})/.exec(out);
	if (!m) throw new Error(`could not parse a SHA-256 cert digest from apksigner output:\n${out}`);
	return m[1].toLowerCase();
}

async function uploadToBlossom(server, bytes, sha256, sk) {
	const auth = finalizeEvent(buildBlossomAuth({ sha256, createdAt: Math.floor(Date.now() / 1000) }), sk);
	const header = `Nostr ${Buffer.from(JSON.stringify(auth)).toString('base64')}`;
	const res = await fetch(`${server}/upload`, {
		method: 'PUT',
		headers: {
			Authorization: header,
			'Content-Type': 'application/octet-stream',
			'X-SHA-256': sha256
		},
		body: bytes
	});
	if (!res.ok) throw new Error(`${server}: upload HTTP ${res.status}`);
}

async function fetchDirect(url) {
	// redirect: 'manual' — a device's installer refuses redirects, so this
	// simulates exactly what a device will experience.
	const res = await fetch(url, { redirect: 'manual' });
	if (res.status === 200) return { bytes: Buffer.from(await res.arrayBuffer()) };
	if ([301, 302, 307, 308].includes(res.status)) return { location: res.headers.get('location') };
	return { error: `HTTP ${res.status}` };
}

/**
 * Verify a mirror the way a DEVICE will use it: GET, no redirects, full-body
 * sha256. The event may only ever carry the blob's CANONICAL root address
 * (isCanonicalBlossomUrl) — never a redirect target. A redirecting server
 * still counts as an upload success (the blob is there), but it contributes
 * no URL: "blob present, not device-servable."
 */
async function verifyBlossom(server, sha256) {
	for (const url of [`${server}/${sha256}.apk`, `${server}/${sha256}`]) {
		const r = await fetchDirect(url);
		if (r.bytes) {
			const got = createHash('sha256').update(r.bytes).digest('hex');
			if (got !== sha256) {
				console.error(`mirror ${url}: serves WRONG bytes (${got})`);
				return null;
			}
			return url;
		}
		if (r.location) {
			console.error(`mirror ${url}: blob present, not device-servable (redirects to ${r.location})`);
			continue;
		}
		console.error(`mirror ${url}: ${r.error}`);
	}
	return null;
}

function publishToRelay(url, event, timeoutMs = 10_000) {
	return new Promise((resolve) => {
		let settled = false;
		let ws;
		const done = (ok, reason) => {
			if (settled) return;
			settled = true;
			try {
				ws?.close();
			} catch {
				/* already closed */
			}
			resolve({ url, ok, reason });
		};
		try {
			ws = new WebSocket(url);
		} catch (err) {
			done(false, err.message);
			return;
		}
		const timer = setTimeout(() => done(false, 'timeout'), timeoutMs);
		ws.onopen = () => ws.send(JSON.stringify(['EVENT', event]));
		ws.onmessage = (m) => {
			try {
				const [type, id, ok, reason] = JSON.parse(m.data);
				if (type === 'OK' && id === event.id) {
					clearTimeout(timer);
					done(Boolean(ok), reason ?? '');
				}
			} catch {
				/* ignore non-JSON frames */
			}
		};
		ws.onerror = () => {
			clearTimeout(timer);
			done(false, 'socket error');
		};
		ws.onclose = () => {
			clearTimeout(timer);
			done(false, 'closed-before-ok');
		};
	});
}

async function main() {
	const args = parseArgs(process.argv.slice(2));

	if (args.selfTest && args.apkPath === undefined) {
		runSelfTest();
		return;
	}

	if (args.createKey) {
		if (args.apkPath !== undefined) throw new Error('--create-key is a step of its own; it takes no APK and publishes nothing');
		createKeyAndStop();
		return;
	}

	if (args.apkPath === undefined) throw new Error('usage: publish-release.mjs <path-to-apk> --version <semver> --version-code <int> [--notes "…"] [--mirror <url>] [--dry-run] [--self-test]');
	if (typeof args.version !== 'string' || args.version.length === 0) throw new Error('--version is required');
	if (!Number.isInteger(args.versionCode) || args.versionCode <= 0)
		throw new Error('--version-code is required and must be a positive integer');
	if (!existsSync(args.apkPath)) throw new Error(`no such file: ${args.apkPath}`);

	const sk = releaseKeyFor(args);
	console.log(`release key: ${getPublicKey(sk)}`);

	const bytes = readFileSync(args.apkPath);
	const sha256 = createHash('sha256').update(bytes).digest('hex');
	const sizeBytes = statSync(args.apkPath).size;
	console.log(`${args.apkPath}: sha256=${sha256} size=${sizeBytes}`);

	let cert;
	try {
		cert = certSha256FromApk(args.apkPath);
		console.log(`signing certificate sha256: ${cert}`);
	} catch (err) {
		if (args.dryRun) {
			// A dry run must still be exercisable against a throwaway file that
			// apksigner can't parse (e.g. a placeholder used to test this
			// script) — a real run never takes this branch.
			cert = createHash('sha256').update('skative-dry-run-placeholder-cert').digest('hex');
			console.error(`--dry-run: could not read a real signing certificate (${err.message})`);
			console.error(`--dry-run: using placeholder cert ${cert} — NOT valid for a real publish`);
		} else {
			throw new Error(`could not read the signing certificate via apksigner: ${err.message}`);
		}
	}

	// The APK has to be what the flags say, signed by the release keystore.
	const problems = apkMismatches({ badging: badgingFromApk(args.apkPath), certSha256: cert }, args);
	for (const problem of problems) console.error(`${args.dryRun ? '--dry-run: ' : ''}${problem}`);
	if (problems.length && !args.dryRun) {
		throw new Error('refusing to announce this APK (see above); a --dry-run only warns');
	}

	const servers = [...new Set([...DEFAULT_BLOSSOM_MIRRORS, ...args.mirrors])].map((s) => s.replace(/\/$/, ''));

	const urls = [];
	if (args.dryRun) {
		// A dry-run event must still be VALID: derive mirror URLs without
		// uploading or touching the network at all. Bare form (no extension) —
		// isCanonicalBlossomUrl accepts both, and nothing was actually verified
		// to prefer the extension-bearing one.
		for (const s of servers) urls.push(`${s}/${sha256}`);
	} else {
		let uploaded = 0;
		for (const server of servers) {
			try {
				await uploadToBlossom(server, bytes, sha256, sk);
				uploaded++;
				const verified = await verifyBlossom(server, sha256);
				if (verified) {
					urls.push(verified);
					console.log(`mirror ok: ${verified}`);
				} else {
					console.error(`mirror ${server}: uploaded, but no device-servable URL`);
				}
			} catch (err) {
				console.error(`mirror FAILED: ${err.message}`);
			}
		}
		if (uploaded === 0) {
			console.error('no Blossom mirror accepted the upload — refusing to announce');
			process.exit(1);
		}
	}

	if (urls.length === 0) {
		console.error(
			'no Blossom mirror serves these bytes at a canonical address; refusing to announce a release nothing can download'
		);
		process.exit(1);
	}

	// Belt and braces: buildReleaseEvent throws on a non-canonical URL too.
	const bad = urls.filter((u) => !isCanonicalBlossomUrl(u, sha256));
	if (bad.length) {
		console.error(`refusing to announce non-canonical mirror url(s): ${bad.join(', ')}`);
		process.exit(1);
	}

	const event = finalizeEvent(
		buildReleaseEvent({
			channel: RELEASE_CHANNEL,
			versionName: args.version,
			versionCode: args.versionCode,
			sha256,
			sizeBytes,
			urls: [...new Set(urls)],
			certSha256: cert,
			notes: args.notes,
			createdAt: Math.floor(Date.now() / 1000)
		}),
		sk
	);

	if (args.selfTest) {
		console.log(`self-test: verifyEvent(event) = ${verifyEvent(event)}`);
	}

	if (args.dryRun) {
		console.log('--dry-run: signed event follows; nothing uploaded or published');
		console.log(JSON.stringify(event, null, 2));
		return;
	}

	const results = await Promise.all(RELEASE_RELAYS.map((r) => publishToRelay(r, event)));
	for (const r of results) {
		console.log(`${r.ok ? 'relay ok  ' : 'relay FAIL'}: ${r.url} ${r.reason ?? ''}`);
	}
	if (!results.some((r) => r.ok)) {
		console.error('every relay refused the release event');
		process.exit(1);
	}
	console.log(`announced ${RELEASE_CHANNEL} ${args.version} (code ${args.versionCode})`);
}

main().catch((err) => {
	console.error(err.message);
	process.exit(1);
});
