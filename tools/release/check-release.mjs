#!/usr/bin/env node
// Query the release relays for the latest verified skative-android-apk
// release event from a given pubkey, and print it — for an operator to
// confirm a publish actually landed and reads back correctly.
//
//   node check-release.mjs <pubkey-hex-or-npub> [--verbose]
//
// Prints a human summary (version, version_code, sha256, cert, urls) plus
// the raw verified event JSON, or "no verified release found" if the
// channel is empty. Exit codes:
//   0 — at least one relay answered (a release was found, or genuinely none
//       exists yet for this pubkey/channel)
//   1 — bad arguments
//   3 — no relay answered at all; this must NOT be read as "no release
//       exists" (see release-helpers.mjs isAnsweringFrameType)
//
// Ported from Vitark Train's tools/release/query-latest.mjs, itself ported
// from Fathom's client/scripts/release/query-latest.mjs.
import { verifyEvent } from 'nostr-tools/pure';
import { nip19 } from 'nostr-tools';
import {
	RELEASE_CHANNEL,
	RELEASE_RELAYS,
	SOFTWARE_RELEASE_KIND,
	isAnsweringFrameType,
	summarizeReleaseEvent
} from './release-helpers.mjs';

const QUERY_TIMEOUT_MS = 8_000;

function parseArgs(argv) {
	const args = { verbose: false };
	for (const a of argv) {
		if (a === '--verbose') args.verbose = true;
		else if (args.pubkeyInput === undefined) args.pubkeyInput = a;
		else throw new Error(`unexpected extra argument: ${a}`);
	}
	return args;
}

function resolvePubkeyHex(input) {
	if (/^[0-9a-f]{64}$/i.test(input)) return input.toLowerCase();
	if (input.startsWith('npub1')) {
		const { type, data } = nip19.decode(input);
		if (type !== 'npub') throw new Error(`not an npub: ${input}`);
		return data;
	}
	throw new Error(`not a 64-hex pubkey or npub: ${input}`);
}

/**
 * One relay round-trip. Resolves { answered, events } — `answered` tracks
 * isAnsweringFrameType (release-helpers.mjs): true on EOSE or any EVENT,
 * false on a CLOSED frame (a refusal of the subscription, not an answer to
 * it), a timeout, a socket error, or a connection that closes without ever
 * answering. CLOSED still ends collection for that relay (no more events
 * are coming) — it just doesn't count as having answered.
 */
function queryOneRelay(url, pubkeyHex, log) {
	return new Promise((resolve) => {
		const events = [];
		let answered = false;
		let settled = false;
		let ws;
		const finish = () => {
			if (settled) return;
			settled = true;
			clearTimeout(timer);
			try {
				ws?.close();
			} catch {
				/* already closed */
			}
			resolve({ url, answered, events });
		};
		const timer = setTimeout(() => {
			log(`${url}: timeout after ${QUERY_TIMEOUT_MS}ms`);
			finish();
		}, QUERY_TIMEOUT_MS);
		try {
			ws = new WebSocket(url);
		} catch (err) {
			log(`${url}: WebSocket ctor threw: ${err.message}`);
			finish();
			return;
		}
		const subId = `check-${Math.random().toString(36).slice(2, 10)}`;
		ws.onopen = () => {
			ws.send(
				JSON.stringify([
					'REQ',
					subId,
					{ kinds: [SOFTWARE_RELEASE_KIND], authors: [pubkeyHex], '#d': [RELEASE_CHANNEL], limit: 10 }
				])
			);
		};
		ws.onmessage = (m) => {
			let msg;
			try {
				msg = JSON.parse(String(m.data));
			} catch {
				return;
			}
			if (msg[1] !== subId) return;
			const type = msg[0];
			if (isAnsweringFrameType(type)) answered = true;
			if (type === 'EVENT') {
				events.push(msg[2]);
			} else if (type === 'EOSE') {
				finish();
			} else if (type === 'CLOSED') {
				log(`${url}: CLOSED ${msg[2] ?? ''}`);
				finish();
			}
		};
		ws.onerror = () => {
			log(`${url}: socket error`);
			finish();
		};
		ws.onclose = () => finish();
	});
}

async function main() {
	const args = parseArgs(process.argv.slice(2));
	if (!args.pubkeyInput) {
		console.error('usage: check-release.mjs <pubkey-hex-or-npub> [--verbose]');
		process.exit(1);
	}
	const pubkeyHex = resolvePubkeyHex(args.pubkeyInput);
	const log = (...a) => {
		if (args.verbose) console.error(...a);
	};

	const results = await Promise.all(RELEASE_RELAYS.map((r) => queryOneRelay(r, pubkeyHex, log)));

	let anyAnswered = false;
	let best = null;
	let bestSummary = null;
	for (const r of results) {
		if (r.answered) anyAnswered = true;
		log(`${r.url}: ${r.answered ? `answered, ${r.events.length} event(s)` : 'no answer'}`);
		for (const ev of r.events) {
			if (!verifyEvent(ev)) {
				log(`  skipped: signature does not verify (${ev?.id ?? '?'})`);
				continue;
			}
			if (ev.pubkey !== pubkeyHex) {
				log(`  skipped: pubkey mismatch (${ev.pubkey})`);
				continue;
			}
			const summary = summarizeReleaseEvent(ev);
			if (summary === null) {
				log(`  skipped: not a well-formed ${RELEASE_CHANNEL} release (${ev.id})`);
				continue;
			}
			log(`  verified release: version=${summary.version} version_code=${summary.versionCode}`);
			if (best === null || summary.versionCode > best.versionCode) {
				best = summary;
				bestSummary = ev;
			}
		}
	}

	if (!anyAnswered) {
		process.stderr.write('no relay answered — cannot determine the latest release\n', () => process.exit(3));
		return;
	}

	if (best === null) {
		process.stdout.write(`no verified release found for ${pubkeyHex} on channel ${RELEASE_CHANNEL}\n`, () =>
			process.exit(0)
		);
		return;
	}

	console.log(`channel:      ${best.channel}`);
	console.log(`pubkey:       ${best.pubkey}`);
	console.log(`version:      ${best.version}`);
	console.log(`version_code: ${best.versionCode}`);
	console.log(`sha256:       ${best.sha256}`);
	console.log(`size:         ${best.sizeBytes}`);
	console.log(`cert:         ${best.certSha256}`);
	console.log(`urls:`);
	for (const u of best.urls) console.log(`  ${u}`);
	console.log(`notes:        ${best.notes}`);
	console.log('');
	console.log('raw event:');
	console.log(JSON.stringify(bestSummary, null, 2));
	process.exit(0);
}

main().catch((err) => {
	process.stderr.write(`${err.message}\n`, () => process.exit(3));
});
