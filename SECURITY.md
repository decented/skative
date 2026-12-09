# Security Policy

## Reporting a vulnerability

Please **don't** open a public GitHub issue for a security problem.

Report it privately through this repository's
[private vulnerability reporting](../../security/advisories/new). We don't have
an email address for security reports, so please use that channel.

## Scope

This covers the Skative Android app (`app`, `core`, `protocol`): its identity
and signing stack (the local key and NIP-46 remote signers such as Signet), what
it publishes to Nostr relays and Blossom servers, sharing with friends
(NIP-59 gift wraps), backups and restore, and the tools in `tools/` and
`catalogue/`. Problems in the contacts SDK (`third_party/signet-contacts-kotlin`)
are welcome here too, or in its own repository.

## What we especially want to hear about

In rough priority order:

1. A way to read, export or sign with a rider's key without their consent, or
   to recover it from a backup, log or crash report.
2. Anything that publishes something the rider kept private (a clip, a note,
   who their friends are, where they ride), or sends it to someone it wasn't
   shared with, or that keeps it published after the rider withdrew it.
3. A forged identity or claim: getting the app to show a vouch, attestation,
   spot claim or supporter badge that the named key didn't sign.
4. Code execution, or a crash, on another rider's device from a relay event,
   a shared link, a pasted page or a media file.

Lower-severity issues (denial of service, non-sensitive information
disclosure and so on) are still welcome, just not as urgent.

## Supported versions

Only the latest published release gets fixes. If you are on an older build,
please update before reporting, or say which version you tested.

## What to expect

This is a small, mostly one-person project, so reports are handled on a
best-effort basis. You can expect an acknowledgement within about 7 days. We
aim to disclose within 90 days of a confirmed report, or sooner once a fix has
shipped, whichever is later; we'll coordinate timing with you if there's a
reason to wait. There's no bug bounty. If you'd like credit, tell us the name
(or npub) to credit you under and we'll include it in the release notes.
