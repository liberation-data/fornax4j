# Changelog fragments

Each pull request that changes what Fornax4j does adds its changelog entry here, in a file of its own, instead of
editing `CHANGELOG.md`: two pull requests never touch the same file, so neither has to be rebased for the other's entry.

- **Name:** `<number>.<kind>.md`, where the number is the issue's (or the pull request's, when there is no issue), and
  the kind is `added`, `changed`, `fixed`, `removed` or `security`. A second entry for the same number and kind is
  `<number>-2.<kind>.md`.
- **Text:** one entry or more, written as `CHANGELOG.md`'s are: each starts with `- `, and its other lines are
  indented two spaces, wrapped at 120 characters. Link the issue as the entries do:
  `([#123](https://github.com/liberation-data/fornax4j/issues/123))`.
- **A security fix** stays out of this directory, as out of every public file, until its release is on Maven Central
  and its advisory is out (see `SECURITY.md`). Its fragment goes in with the release.

The release (step 1 of `RELEASING.md`) runs `scripts/changelog.sh release <version>`: it writes the section, added
then changed then fixed then removed, each by number, then `### Security`, and deletes the fragments.
`scripts/changelog.sh section` shows that section now.

CI fails a pull request that changes shipped code (a module's `src/main`, `src/dist` or `native/`, the top-level
`native/`, `plugins/`) without a fragment. Label it `no-changelog` when nobody using Fornax4j would notice the change.
