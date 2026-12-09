#!/usr/bin/env node
// The owner's command-line tool for issuing Skative verifier attestations
// (decisions v0.2 §12 "verifier" fallback, §21d "qualified" and "dbs", §21e
// the ceremony).
//
//   node verify.mjs key
//   node verify.mjs owner <spot id> <owner pubkey hex|npub> --checked "…" [--dry-run|--publish]
//   node verify.mjs qualified <pubkey> --body "…" --level "…" [--expires YYYY-MM-DD] --checked "…" [--dry-run|--publish]
//   node verify.mjs dbs <pubkey> --date YYYY-MM-DD --checked "…" [--dry-run|--publish]
//   node verify.mjs revoke <event id or address> [--reason "…"] [--dry-run|--publish]
//
// `revoke` re-publishes the named attestation with `status` = `revoked` (the
// only withdrawal Skative clients read) and then asks the relays to delete
// the old copy as well. It works only on something this machine's ledger
// holds, because the withdrawal has to carry the original tags.
//   node verify.mjs list
//
// `--dry-run` (the default when neither flag is given) signs and prints the
// event but never opens a socket and never touches the ledger — nothing was
// actually issued, so nothing is recorded as issued. `--publish` sends it to
// the relays (`--relay <url>`, repeatable, to override the default three)
// and, on success, appends the issuance to `~/.skative-verifier/issued.json`
// with the `--checked` note and the time (§21e: "nothing is issued without a
// `--checked` note").
//
// See `docs/decisions-v0.2.md` §12, §21d, §21e and this directory's README
// for the ceremony and what the owner is expected to check before issuing
// each attestation type.

import { nip19 } from 'nostr-tools';

import { parseArgs } from './args.mjs';
import {
  buildOwnerAttestation,
  buildQualifiedAttestation,
  buildDbsAttestation,
  buildRevocation,
  buildRevocationReplacement,
  addressOf,
  resolvePubkey,
  ATTESTATION_KIND
} from './builders.mjs';
import { existsSync } from 'node:fs';

import {
  DEFAULT_KEY_FILE,
  VERIFIER_PUBKEY_HEX,
  VERIFIER_RELAYS,
  loadOrCreateVerifierKey,
  loadVerifierKey,
  sign,
  publishAll
} from './nostr.mjs';
import { DEFAULT_LEDGER_FILE, appendEntry, findEntry, loadLedger, markRevoked, formatLedger } from './ledger.mjs';

function printPubkeyBlock(pubkey, created) {
  console.log(created ? `generated a new verifier key at ${DEFAULT_KEY_FILE}` : `existing verifier key at ${DEFAULT_KEY_FILE}`);
  console.log('');
  console.log(`verifier pubkey (hex)  = ${pubkey}`);
  console.log(`verifier pubkey (npub) = ${nip19.npubEncode(pubkey)}`);
  console.log('');
  console.log('Pin the hex pubkey above in SkativeVerifiers.pinned in');
  console.log('  protocol/src/main/kotlin/dev/forgesworn/skative/protocol/Ownership.kt');
  console.log('so the app trusts attestations signed by this key (decisions-v0.2 §12, §21e).');
}

async function publishOrPrint(event, args, { onPublished }) {
  if (!args.publish) {
    console.log('--dry-run: signed event follows; nothing published, nothing recorded in the ledger');
    console.log(JSON.stringify(event, null, 2));
    return;
  }
  const relays = args.relays && args.relays.length ? args.relays : VERIFIER_RELAYS;
  const relayStats = {};
  const { results } = await publishAll([event], relays, { log: (line) => console.log(line), relayStats });
  const accepted = results[0]?.accepted ?? 0;
  if (accepted === 0) {
    console.error('every relay refused the event — nothing recorded in the ledger');
    process.exitCode = 1;
    return;
  }
  console.log(`published: ${accepted}/${relays.length} relay(s) accepted`);
  await onPublished();
}

async function main() {
  const args = parseArgs(process.argv.slice(2));

  if (args.command === 'key') {
    // `--dry-run` means what it means everywhere else in this tool: nothing
    // is actually created. Only relevant here when there is no key yet --
    // once one exists, reading it back has no side effect either way
    // (review round 6, gap survey item 10).
    if (args.dryRun && !existsSync(DEFAULT_KEY_FILE)) {
      console.log(`--dry-run: no verifier key at ${DEFAULT_KEY_FILE} yet, and none was created.`);
      console.log('Run `node verify.mjs key` without --dry-run to generate one.');
      return;
    }
    const { pubkey, created } = loadOrCreateVerifierKey(DEFAULT_KEY_FILE, () => {});
    printPubkeyBlock(pubkey, created);
    if (pubkey !== VERIFIER_PUBKEY_HEX) {
      console.log('');
      console.log(`This is not the pinned verifier key (${VERIFIER_PUBKEY_HEX}); every issuing command refuses`);
      console.log('it until VERIFIER_PUBKEY_HEX in tools/verify/nostr.mjs and Ownership.kt both name it.');
    }
    return;
  }

  if (args.command === 'list') {
    console.log(formatLedger(loadLedger()));
    console.log('');
    console.log(`(${DEFAULT_LEDGER_FILE})`);
    return;
  }

  // Never created here, and only the pinned key signs: an issuing command
  // that made a key and published with it in the same run sent out
  // attestations no build trusts. `key` is the creation step.
  const { sk, pubkey } = loadVerifierKey(DEFAULT_KEY_FILE);
  const createdAt = Math.floor(Date.now() / 1000);

  if (args.command === 'revoke') {
    // A withdrawal is the same `d` re-published with `status` = `revoked`.
    // That is the only form the app acts on: nothing in Skative reads a kind
    // 5 for an attestation, so a deletion alone would leave a device that had
    // already believed this one believing it forever. The deletion still goes
    // out afterwards, because asking the relays to drop the old copy is worth
    // doing — it is just not the part that does the work.
    const entry = findEntry(args.target);
    if (!entry) {
      console.error(
        `${args.target} is not in ${DEFAULT_LEDGER_FILE}, so this tool cannot rebuild the attestation to withdraw it.\n` +
          'A withdrawal has to carry the original tags (the app reads `p` and `spot` off it), and a kind 5 deletion\n' +
          'on its own withdraws nothing. Re-issue the attestation from this machine, or revoke it from the machine\n' +
          'whose ledger holds it.'
      );
      process.exitCode = 1;
      return;
    }
    const replacement = sign(buildRevocationReplacement({ entry, reason: args.reason, createdAt }), sk);
    await publishOrPrint(replacement, args, {
      onPublished: async () => {
        const updated = markRevoked(args.target, { revokedEventId: replacement.id, revokedAt: createdAt });
        console.log(updated ? `marked ${args.target} revoked in the ledger` : `${args.target} vanished from the ledger mid-run`);
        // The tidy-up, after the part that matters. A relay that refuses it
        // costs nothing: the revocation above is already on the relays that
        // took it, and that is what every client actually reads.
        const deletion = sign(
          buildRevocation({ target: entry.id ?? args.target, kind: ATTESTATION_KIND, reason: args.reason, createdAt }),
          sk
        );
        const relays = args.relays && args.relays.length ? args.relays : VERIFIER_RELAYS;
        const { results } = await publishAll([deletion], relays, { log: () => {}, relayStats: {} });
        console.log(`also asked relays to delete the old copy: ${results[0]?.accepted ?? 0}/${relays.length} accepted`);
      }
    });
    return;
  }

  let unsigned;
  let ledgerFields;

  if (args.command === 'owner') {
    // Trimmed once, here, rather than left to buildOwnerAttestation's own
    // requireNonBlank: that trims the copy it puts in the `d`/`spot` tags,
    // but ledgerFields below is built independently, and an untrimmed
    // args.spotId there would record e.g. `verifier: classic:foo ` in the
    // ledger while the signed event's `d` reads `verifier:classic:foo` —
    // the one local record of what was issued no longer matching what was.
    const spotId = args.spotId.trim();
    unsigned = buildOwnerAttestation({ spotId, ownerPubkey: args.ownerPubkey, checked: args.checked, createdAt });
    const owner = resolvePubkey(args.ownerPubkey);
    ledgerFields = { type: 'verifier', d: `verifier:${spotId}`, spot: spotId, subject: owner, checked: args.checked };
  } else if (args.command === 'qualified') {
    unsigned = buildQualifiedAttestation({
      pubkey: args.pubkey,
      body: args.body,
      level: args.level,
      expires: args.expires,
      checked: args.checked,
      createdAt
    });
    const subject = resolvePubkey(args.pubkey);
    ledgerFields = {
      type: 'dev.skative:qualified',
      d: `dev.skative:qualified:${subject}`,
      subject,
      body: args.body,
      level: args.level,
      expires: args.expires || undefined,
      checked: args.checked
    };
  } else if (args.command === 'dbs') {
    unsigned = buildDbsAttestation({ pubkey: args.pubkey, date: args.date, checked: args.checked, createdAt });
    const subject = resolvePubkey(args.pubkey);
    ledgerFields = { type: 'dev.skative:dbs', d: `dev.skative:dbs:${subject}`, subject, date: args.date, checked: args.checked };
  } else {
    throw new Error(`unhandled command: ${args.command}`);
  }

  const event = sign(unsigned, sk);
  await publishOrPrint(event, args, {
    onPublished: async () => {
      const address = addressOf(ATTESTATION_KIND, pubkey, ledgerFields.d);
      appendEntry({ id: event.id, address, kind: ATTESTATION_KIND, ...ledgerFields, issuedAt: createdAt });
      console.log(`recorded in the ledger: ${address}`);
    }
  });
}

main().catch((err) => {
  console.error(err.message);
  process.exitCode = 1;
});
