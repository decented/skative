// Pure builders for the Skative release pipeline — no network, no
// filesystem, so `node --test` covers them exactly. Ported from Vitark
// Train's `tools/release/release-helpers.mjs`, itself ported from Fathom's
// `client/scripts/release/release-helpers.mjs` (see
// <fathom-repo>/docs/21-app-versioning-and-updates.md §8).
//
// The release key and the release signing certificate are pinned here, as
// Vitark/Fathom pin theirs. The app's compiled-in trust anchor
// (`ReleaseTrust.kt`) is the source of truth for the pubkey; these copies
// make publish-release.mjs refuse to announce with any other key, or any APK
// not signed by the release keystore. Rotating either is the ceremony in
// README.md, "Rotating the key": change the app's constant and this one
// together.
export const SOFTWARE_RELEASE_KIND = 30063;
/** `ReleaseTrust.RELEASE_PUBKEY_HEX`, minted 2026-09-08 (docs/RELEASING.md). */
export const RELEASE_PUBKEY_HEX = 'e7b1b24c4b5039800d2fefef0e59a6d0a3760fe2f87dbf060f936c564d5d7a75';
/** The release keystore's certificate SHA-256 (docs/RELEASING.md, step 0). */
export const RELEASE_CERT_SHA256 = 'ffe7b27f28c46ad870af0caa9d7e983e61780859aac4b250483125468b63073a';
export const RELEASE_RELAYS = ['wss://relay.trotters.cc', 'wss://relay.damus.io', 'wss://nos.lol'];
export const RELEASE_CHANNEL = 'skative-android-apk';
/** BUD-02 Blossom upload authorization kind. */
export const BLOSSOM_AUTH_KIND = 24242;
/**
 * Default Blossom mirror set; --mirror on publish-release.mjs adds more.
 *
 * blossom.primal.net is not in it: probed on 2026-09-08 with slices of a
 * real APK signed by the release key, it takes 3 MB and answers
 * "blob import error" (HTTP 500) at 4 MB — a per-account quota for a key
 * that is not a Primal user, not a transport limit. An APK is 66 MB.
 */
export const DEFAULT_BLOSSOM_MIRRORS = ['https://nostr.download'];

const HEX64 = /^[0-9a-f]{64}$/;
const DECIMAL = /^[0-9]+$/;

/** True for a 64-lowercase-hex string — the shape shared by `x` and `cert`. */
function isHex64(value) {
	return typeof value === 'string' && HEX64.test(value);
}

/** True for an already-typed positive integer (buildReleaseEvent's inputs). */
function isPositiveInteger(n) {
	return Number.isInteger(n) && n > 0;
}

/**
 * True for a tag value shaped like a positive integer: plain decimal digits
 * only — no sign, no leading `+`, no `1.5`/`1e2` — and safely representable
 * as a Number. Mirrors ReleaseEvent.kt's `adapt()`, which parses
 * `version_code`/`size` with a `^[0-9]+$` regex before `toIntOrNull()` /
 * `toLongOrNull()`; summarizeReleaseEvent must reject anything that would
 * make the app's gate reject the event.
 */
function isPositiveIntegerTag(raw) {
	return typeof raw === 'string' && DECIMAL.test(raw) && Number.isSafeInteger(Number(raw)) && Number(raw) > 0;
}

/**
 * Does a raw Nostr relay frame TYPE ("EVENT" | "EOSE" | "CLOSED" | "NOTICE" |
 * …) count as the relay having ANSWERED a REQ — used by check-release.mjs's
 * per-relay "answered" tracking. EVENT and EOSE do: the relay actually
 * responded to the query (some relays never send EOSE for a REQ they
 * immediately satisfy with EVENTs, so EVENT alone must count too). CLOSED
 * does NOT: it is how a relay reports a REFUSAL of the subscription itself
 * (`auth-required:`, `error:`, `rate-limited:`, …), not an answer to it.
 * check-release.mjs's exit-3 "no relay answered" gate depends on this being
 * false for CLOSED — three relays all refusing the REQ must read as
 * "couldn't determine the latest release", never as "none exists".
 */
export function isAnsweringFrameType(type) {
	return type === 'EVENT' || type === 'EOSE';
}

/**
 * A URL a device may be told to fetch `sha256` from: https, and the blob at
 * the server ROOT, addressed by its own hash (`https://host/<sha>` or
 * `https://host/<sha>.<ext>`, BUD-01). That path is the one address a
 * Blossom server promises to keep serving. Anything else — in particular a
 * CDN redirect *target* — is an implementation detail that can vanish (see
 * the Vitark/Fathom incident this rule was hard-learned from, documented in
 * their release-helpers.mjs / docs).
 */
export function isCanonicalBlossomUrl(url, sha256) {
	if (typeof url !== 'string' || !HEX64.test(sha256 ?? '')) return false;
	let u;
	try {
		u = new URL(url);
	} catch {
		return false;
	}
	if (u.protocol !== 'https:' || u.search || u.hash || u.username || u.password) return false;
	const m = /^\/([0-9a-f]{64})(\.[A-Za-z0-9]{1,8})?$/.exec(u.pathname);
	return m !== null && m[1] === sha256;
}

/**
 * The unsigned kind-30063 template announcing one artifact. Throws on any
 * invalid field — a malformed release event must never reach finalizeEvent.
 * Skative has one release channel (`skative-android-apk`) and the cert is
 * always required — there is no artifact type here without a signing
 * certificate.
 */
export function buildReleaseEvent({
	channel,
	versionName,
	versionCode,
	sha256,
	sizeBytes,
	urls,
	certSha256,
	notes,
	createdAt
}) {
	if (channel !== RELEASE_CHANNEL) throw new Error(`bad channel: ${channel}`);
	if (typeof versionName !== 'string' || versionName.length === 0)
		throw new Error('versionName required');
	if (!isPositiveInteger(versionCode)) throw new Error('versionCode must be a positive integer');
	if (!isHex64(sha256)) throw new Error('sha256 must be 64 lowercase hex chars');
	if (!isPositiveInteger(sizeBytes)) throw new Error('sizeBytes must be a positive integer');
	if (!Array.isArray(urls) || urls.length === 0) throw new Error('at least one url required');
	for (const u of urls) {
		if (typeof u !== 'string' || !u.startsWith('https://'))
			throw new Error(`mirror url must be https: ${u}`);
		if (!isCanonicalBlossomUrl(u, sha256))
			throw new Error(
				`mirror url must be the blob's canonical root address (https://host/<sha>[.ext]): ${u}`
			);
	}
	if (!isHex64(certSha256)) throw new Error('certSha256 required (64 lowercase hex chars)');
	if (!Number.isInteger(createdAt) || createdAt <= 0) throw new Error('createdAt required');

	const tags = [
		['d', channel],
		['version', versionName],
		['version_code', String(versionCode)],
		['x', sha256],
		['size', String(sizeBytes)],
		['cert', certSha256]
	];
	for (const u of urls) tags.push(['url', u]);
	return {
		kind: SOFTWARE_RELEASE_KIND,
		created_at: createdAt,
		tags,
		content: notes ?? ''
	};
}

/**
 * The unsigned BUD-02 upload-authorization template. Signed with the release
 * key and sent as `Authorization: Nostr <base64(signed json)>` on the PUT.
 */
export function buildBlossomAuth({ sha256, createdAt }) {
	if (!HEX64.test(sha256)) throw new Error('sha256 must be 64 lowercase hex chars');
	if (!Number.isInteger(createdAt) || createdAt <= 0) throw new Error('createdAt required');
	return {
		kind: BLOSSOM_AUTH_KIND,
		created_at: createdAt,
		tags: [
			['t', 'upload'],
			['x', sha256],
			['expiration', String(createdAt + 600)]
		],
		content: 'Skative release artifact upload'
	};
}

/**
 * Parse a verified release event's tags into a plain summary object, used by
 * check-release.mjs. Returns null if the event doesn't look like a
 * well-formed release on RELEASE_CHANNEL (caller is expected to have already
 * run verifyEvent + pubkey checks).
 *
 * Enforces exactly the same tag shapes as the app's own gate,
 * `ReleaseEvent.kt`'s `adapt()`: a non-empty `version`, a positive-integer
 * `version_code`, a 64-lowercase-hex `x` (sha256), a positive-integer
 * `size`, a 64-lowercase-hex `cert`, and at least one `url` tag that all
 * pass `isCanonicalBlossomUrl` against that `x`. A summary this function
 * returns non-null for must be an event the app would also accept — this is
 * the operator-facing "did the publish land correctly" check, so it must
 * never be looser than the device's own verification.
 */
export function summarizeReleaseEvent(ev) {
	if (typeof ev !== 'object' || ev === null) return null;
	const tags = Array.isArray(ev.tags) ? ev.tags : [];
	const get = (name) => tags.find((t) => t[0] === name)?.[1];

	const d = get('d');
	if (d !== RELEASE_CHANNEL) return null;

	const version = get('version');
	if (typeof version !== 'string' || version.length === 0) return null;

	const versionCodeRaw = get('version_code');
	if (!isPositiveIntegerTag(versionCodeRaw)) return null;
	const versionCode = Number(versionCodeRaw);

	const sha256 = get('x');
	if (!isHex64(sha256)) return null;

	const sizeRaw = get('size');
	if (!isPositiveIntegerTag(sizeRaw)) return null;
	const sizeBytes = Number(sizeRaw);

	const certSha256 = get('cert');
	if (!isHex64(certSha256)) return null;

	const urls = tags.filter((t) => t[0] === 'url').map((t) => t[1]);
	if (urls.length === 0 || urls.some((u) => !isCanonicalBlossomUrl(u, sha256))) return null;

	return {
		id: ev.id,
		pubkey: ev.pubkey,
		createdAt: ev.created_at,
		channel: d,
		version,
		versionCode,
		sha256,
		sizeBytes,
		certSha256,
		urls,
		notes: ev.content ?? ''
	};
}

/**
 * `versionCode`/`versionName` out of `aapt2 dump badging <apk>`'s first
 * line (`package: name='…' versionCode='17' versionName='0.5.2' …`), or null.
 */
export function parseBadging(out) {
	const line = String(out ?? '').split('\n').find((l) => l.startsWith('package:'));
	if (!line) return null;
	const code = /\bversionCode='(\d+)'/.exec(line);
	const name = /\bversionName='([^']*)'/.exec(line);
	if (!code || !name) return null;
	return { versionCode: Number(code[1]), versionName: name[1] };
}

/**
 * Why this APK must not be announced as `--version`/`--version-code`, or an
 * empty list. The flags used to be taken on trust, and the cert read off the
 * APK was announced whatever it was — a debug-signed build, or one of an
 * older version, went out as the new release.
 */
export function apkMismatches({ badging, certSha256 }, { version, versionCode }, pinnedCert = RELEASE_CERT_SHA256) {
	const problems = [];
	if (!badging) problems.push('could not read versionCode/versionName from the APK');
	else {
		if (badging.versionCode !== versionCode)
			problems.push(`--version-code ${versionCode} but the APK says versionCode ${badging.versionCode}`);
		if (badging.versionName !== version)
			problems.push(`--version ${version} but the APK says versionName ${badging.versionName}`);
	}
	if (certSha256 !== pinnedCert)
		problems.push(`the APK is signed by ${certSha256 ?? 'an unreadable certificate'}, not the release certificate ${pinnedCert}`);
	return problems;
}

/**
 * Whether a relay's event is a release announcement `reoffer-release.mjs`
 * may copy: the release kind, from the pinned key, on this channel, and
 * well-formed enough for the app to accept (signature checked separately).
 */
export function isReleaseAnnouncement(ev, pubkey = RELEASE_PUBKEY_HEX) {
	return ev?.kind === SOFTWARE_RELEASE_KIND && ev.pubkey === pubkey && summarizeReleaseEvent(ev) !== null;
}

/**
 * The newer of two release announcements, by `version_code` and then
 * `created_at` — one rule for picking within a relay's answer and across
 * relays, so a relay holding a re-signed copy of an older version never
 * outranks the newest release.
 */
export function newerRelease(a, b) {
	if (!a) return b;
	if (!b) return a;
	const code = (ev) => Number(ev.tags.find((t) => t[0] === 'version_code')?.[1] ?? 0);
	if (code(a) !== code(b)) return code(b) > code(a) ? b : a;
	return b.created_at > a.created_at ? b : a;
}
