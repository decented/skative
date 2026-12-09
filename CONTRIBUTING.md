# Contributing

Thanks for your interest in Skative. This is a small, mostly one-person
project, so the process is light:

1. **Open an issue first** for anything beyond a small fix, so we can check it
   fits before you put time into a pull request. A typo, dead link or obvious
   bug can go straight to a pull request.
2. **Run the checks before you open a pull request:** `./gradlew test`, plus
   `node catalogue/validate.mjs` if you touched the trick catalogue and
   `node --test` in any `tools/` folder you changed. CI does not run on pull
   requests yet, so nobody else will run them for you.
3. **Keep pull requests focused.** One change per pull request is easier to
   review and easier to revert.
4. **Follow the existing code style and patterns.** If you're not sure why
   something is done a particular way, ask in the issue.
5. By submitting a pull request, you agree that your contribution is licensed
   under this repository's [MIT licence](LICENSE).

## What we won't merge

Skative works offline first and keeps a rider's clips on their phone unless
they choose to share them. A change that uploads, publishes or reports
something without the rider asking for it (analytics, tracking, a central
server the app depends on) will be declined, however well made.

Security problems go through [SECURITY.md](SECURITY.md), not a public issue.
