// Produces one approved Sign in with Signet answer the way My Signet does:
// signet/src/relay-events.ts buildAuthResponseEventTemplate,
// signet-app/src/lib/signet.ts signAuthChallenge,
// signet-app/src/lib/relay-publish.ts giftWrap (0-30 s backdating).
// Uses signet-app's own installed nostr-tools, with fixed keys and times (the
// NIP-44 nonces are random, so the ciphertext differs on every run; any run's
// output is a valid fixture). Run from this directory, with SIGNET_APP naming a
// signet-app checkout that has its node_modules installed:
//   SIGNET_APP=../signet-app node sign-in-approved.mjs > sign-in-approved.json
const base = `${process.env.SIGNET_APP}/node_modules/nostr-tools/lib/esm/`;
const { finalizeEvent, getPublicKey, getEventHash } = await import(base + 'pure.js');
const nip44 = await import(base + 'nip44.js');

const hex = (s) => Uint8Array.from(s.match(/../g).map((b) => parseInt(b, 16)));
const personaSk = hex('7f'.repeat(31) + '01');
const sessionSk = hex('3c'.repeat(31) + '02');
const bunkerSk = hex('5a'.repeat(31) + '03');
const ephSk = hex('11'.repeat(31) + '04');
const persona = getPublicKey(personaSk);
const session = getPublicKey(sessionSk);
const bunker = getPublicKey(bunkerSk);

const now = 1790000000;
const challenge = 'a1'.repeat(32);
const origin = 'https://skative.org';

// signAuthChallenge
const authEvent = finalizeEvent(
  { kind: 21236, created_at: now, tags: [['challenge', challenge], ['origin', origin]], content: '' },
  personaSk,
);

// AuthResponse as App.tsx builds it, with a name that needs JSON escaping.
const response = {
  type: 'signet-auth-response',
  requestId: challenge,
  authEvent,
  displayName: 'Søren "Tre" 🛹',
  bunkerUri: `bunker://${bunker}?relay=wss%3A%2F%2Frelay.trotters.cc&secret=one-time-secret`,
};

// buildAuthResponseEventTemplate
const inner = {
  kind: 29999,
  pubkey: persona,
  created_at: now,
  tags: [['session', response.requestId], ['status', 'approved']],
  content: JSON.stringify(response),
};

// giftWrap
const rumor = { ...inner, id: getEventHash(inner) };
const encryptedRumor = nip44.v2.encrypt(JSON.stringify(rumor), nip44.v2.utils.getConversationKey(personaSk, session));
const seal = finalizeEvent({ kind: 13, created_at: now - 17, tags: [], content: encryptedRumor }, personaSk);
const encryptedSeal = nip44.v2.encrypt(JSON.stringify(seal), nip44.v2.utils.getConversationKey(ephSk, session));
const wrap = finalizeEvent({ kind: 1059, created_at: now - 29, tags: [['p', session]], content: encryptedSeal }, ephSk);

const toHex = (u) => Array.from(u, (b) => b.toString(16).padStart(2, '0')).join('');
process.stdout.write(JSON.stringify({
  producedBy: 'nostr-tools ' + '2.24.1' + ' from signet-app/node_modules, mirroring signet-app giftWrap',
  sessionSecretKey: toHex(sessionSk),
  challenge,
  now,
  personaPubkey: persona,
  displayName: response.displayName,
  bunkerUri: response.bunkerUri,
  wrap,
}, null, 2) + '\n');
