#!/usr/bin/env node
// Copies the newest announced release to the release relays that do not have it.
//
//   node reoffer-release.mjs
//
// It signs nothing and needs no key or APK: it reads the newest kind-30063
// release event from whichever release relay has it, checks the signature and
// the publisher, and offers that same event to the others. Use it when a
// publish reached only some relays (for example from a network a relay does
// not answer), from any machine with this repo.
import { verifyEvent } from 'nostr-tools/pure';
import {
	RELEASE_CHANNEL,
	RELEASE_PUBKEY_HEX as PUBKEY,
	RELEASE_RELAYS,
	SOFTWARE_RELEASE_KIND,
	isReleaseAnnouncement,
	newerRelease
} from './release-helpers.mjs';

const FILTER = { kinds: [SOFTWARE_RELEASE_KIND], authors: [PUBKEY], '#d': [RELEASE_CHANNEL] };

function talk(url, frame, onMessage, timeoutMs) {
	return new Promise((resolve) => {
		let ws;
		let settled = false;
		const done = (value) => {
			if (settled) return;
			settled = true;
			try {
				ws?.close();
			} catch {
				/* already closed */
			}
			resolve(value);
		};
		try {
			ws = new WebSocket(url);
		} catch (err) {
			done({ error: err.message });
			return;
		}
		const timer = setTimeout(() => done({ error: 'no answer' }), timeoutMs);
		ws.onopen = () => ws.send(JSON.stringify(frame));
		ws.onmessage = (m) => {
			let data;
			try {
				data = JSON.parse(m.data);
			} catch {
				return;
			}
			const result = onMessage(data);
			if (result !== undefined) {
				clearTimeout(timer);
				done(result);
			}
		};
		ws.onerror = () => {
			clearTimeout(timer);
			done({ error: 'socket error' });
		};
	});
}

function newestOn(url) {
	let newest = null;
	return talk(
		url,
		['REQ', 'release', FILTER],
		(d) => {
			// A relay's filter is a request, not a guarantee: check the kind,
			// channel and shape here, and rank as across relays below.
			if (d[0] === 'EVENT' && isReleaseAnnouncement(d[2], PUBKEY) && verifyEvent(d[2])) {
				newest = newerRelease(newest, d[2]);
				return undefined;
			}
			if (d[0] === 'EOSE') return { event: newest };
			if (d[0] === 'CLOSED') return { error: String(d[2] ?? 'closed') };
			return undefined;
		},
		12_000,
	);
}

const tag = (event, name) => event.tags.find((t) => t[0] === name)?.[1];
const label = (event) => `${tag(event, 'version')} (code ${tag(event, 'version_code')})`;

const held = new Map();
for (const url of RELEASE_RELAYS) {
	let answer = await newestOn(url);
	for (let i = 0; i < 3 && answer.error === 'socket error'; i++) answer = await newestOn(url);
	held.set(url, answer);
	console.log(`${url}: ${answer.error ? answer.error : answer.event ? label(answer.event) : 'no release'}`);
}
const events = [...held.values()].map((a) => a.event).filter(Boolean);
if (events.length === 0) {
	console.error('no release relay returned a release; nothing to copy');
	process.exit(1);
}
const newest = events.reduce((a, b) => newerRelease(a, b));
console.log(`newest: ${label(newest)}  ${newest.id}`);

let failed = 0;
for (const url of RELEASE_RELAYS) {
	if (held.get(url).event?.id === newest.id) continue;
	const result = await talk(url, ['EVENT', newest], (d) => (d[0] === 'OK' && d[1] === newest.id ? { ok: d[2], reason: d[3] } : undefined), 25_000);
	if (result.ok) console.log(`${url}: accepted`);
	else {
		failed++;
		console.log(`${url}: NOT accepted (${result.error ?? result.reason})`);
	}
}
process.exit(failed === 0 ? 0 : 2);
