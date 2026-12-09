// Argument parsing for `node verify.mjs <command> …`. Pure — takes
// `process.argv.slice(3)` (after the command word) and a spec, returns
// `{ positionals, flags }` or throws a one-line usage error. No I/O, so
// `node --test` covers every command's argument shape without a key file or
// a network call.

/**
 * `spec`:
 *  - `valued`: flag names (without `--`) that take one following value,
 *    e.g. `checked` for `--checked "…"`.
 *  - `repeatable`: flag names that take one value and may appear more than
 *    once, collected into an array, e.g. `relay` for `--relay <url>`.
 *  - `boolean`: flag names that take no value, e.g. `dry-run`.
 */
export function extractFlags(argv, spec) {
  const valued = new Set(spec.valued ?? []);
  const repeatable = new Set(spec.repeatable ?? []);
  const boolean = new Set(spec.boolean ?? []);
  const positionals = [];
  const flags = {};
  for (const name of repeatable) flags[name] = [];

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg.startsWith('--')) {
      const name = arg.slice(2);
      if (boolean.has(name)) {
        flags[name] = true;
      } else if (valued.has(name)) {
        const value = argv[++i];
        if (value === undefined) throw new Error(`--${name} needs a value`);
        flags[name] = value;
      } else if (repeatable.has(name)) {
        const value = argv[++i];
        if (value === undefined) throw new Error(`--${name} needs a value`);
        flags[name].push(value);
      } else {
        throw new Error(`unknown flag: --${name}`);
      }
    } else {
      positionals.push(arg);
    }
  }
  return { positionals, flags };
}

/** `--dry-run` and `--publish` are mutually exclusive; default is dry-run. */
export function resolvePublishMode(flags) {
  if (flags['dry-run'] && flags.publish) throw new Error('pass only one of --dry-run or --publish');
  return Boolean(flags.publish);
}

const COMMANDS = ['key', 'owner', 'qualified', 'dbs', 'revoke', 'list'];

const USAGE = `usage: node verify.mjs <command> … [--dry-run|--publish] [--relay <url>]

commands:
  key                                                          bootstrap/show the verifier key
  owner <spot id> <owner pubkey hex|npub> --checked "…"        issue the §12 "verifier" attestation
  qualified <pubkey> --body "…" --level "…" [--expires YYYY-MM-DD] --checked "…"
  dbs <pubkey> --date YYYY-MM-DD --checked "…"
  revoke <event id or address> [--reason "…"]                  withdraw one attestation (status=revoked, + deletion)
  list                                                          what this key has issued`;

export function parseArgs(argv) {
  const [command, ...rest] = argv;
  if (!command) throw new Error(USAGE);
  if (!COMMANDS.includes(command)) throw new Error(`unknown command: ${command}\n\n${USAGE}`);

  if (command === 'key') {
    // `--dry-run` was parsed and then discarded here: accepted on the
    // command line, never reaching `verify.mjs`, so `node verify.mjs key
    // --dry-run` bootstrapped a brand-new key file exactly as `node
    // verify.mjs key` does (review round 6, gap survey item 10). Returned
    // now so `key`'s handler can skip creating one when it is absent.
    const { flags } = extractFlags(rest, { boolean: ['dry-run'] });
    return { command, dryRun: Boolean(flags['dry-run']) };
  }

  if (command === 'list') {
    extractFlags(rest, {});
    return { command };
  }

  if (command === 'owner') {
    const { positionals, flags } = extractFlags(rest, {
      valued: ['checked'],
      repeatable: ['relay'],
      boolean: ['dry-run', 'publish']
    });
    if (positionals.length !== 2) throw new Error('usage: node verify.mjs owner <spot id> <owner pubkey hex|npub> --checked "…"');
    if (!flags.checked) throw new Error('owner requires --checked "what was checked, e.g. called the venue\'s listed number on …"');
    return {
      command,
      spotId: positionals[0],
      ownerPubkey: positionals[1],
      checked: flags.checked,
      publish: resolvePublishMode(flags),
      relays: flags.relay
    };
  }

  if (command === 'qualified') {
    const { positionals, flags } = extractFlags(rest, {
      valued: ['body', 'level', 'expires', 'checked'],
      repeatable: ['relay'],
      boolean: ['dry-run', 'publish']
    });
    if (positionals.length !== 1) throw new Error('usage: node verify.mjs qualified <pubkey> --body "…" --level "…" [--expires YYYY-MM-DD] --checked "…"');
    if (!flags.body) throw new Error('qualified requires --body "<awarding body>"');
    if (!flags.level) throw new Error('qualified requires --level "<level>"');
    if (!flags.checked) throw new Error('qualified requires --checked "saw the certificate …"');
    return {
      command,
      pubkey: positionals[0],
      body: flags.body,
      level: flags.level,
      expires: flags.expires,
      checked: flags.checked,
      publish: resolvePublishMode(flags),
      relays: flags.relay
    };
  }

  if (command === 'dbs') {
    const { positionals, flags } = extractFlags(rest, {
      valued: ['date', 'checked'],
      repeatable: ['relay'],
      boolean: ['dry-run', 'publish']
    });
    if (positionals.length !== 1) throw new Error('usage: node verify.mjs dbs <pubkey> --date YYYY-MM-DD --checked "…"');
    if (!flags.date) throw new Error('dbs requires --date YYYY-MM-DD');
    if (!flags.checked) throw new Error('dbs requires --checked "saw the certificate and date …"');
    return {
      command,
      pubkey: positionals[0],
      date: flags.date,
      checked: flags.checked,
      publish: resolvePublishMode(flags),
      relays: flags.relay
    };
  }

  // revoke
  const { positionals, flags } = extractFlags(rest, {
    valued: ['reason'],
    repeatable: ['relay'],
    boolean: ['dry-run', 'publish']
  });
  if (positionals.length !== 1) throw new Error('usage: node verify.mjs revoke <event id or address> [--reason "…"]');
  return {
    command,
    target: positionals[0],
    reason: flags.reason ?? '',
    publish: resolvePublishMode(flags),
    relays: flags.relay
  };
}

export { USAGE, COMMANDS };
