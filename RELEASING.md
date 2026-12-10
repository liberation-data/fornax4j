# Releasing Fornax

A Fornax release includes Fornax4j Studio. It isn't done until Studio is out on that version, and the JBang catalog, the
skills plugin, the site and the docs name it.

Each upload waits in the `release` environment for a maintainer's approval. Nobody else approves it, and an approval is
for that release only. Security fixes are developed in private and stay out of public issues, pull requests and commit
messages until the release that has them is on Maven Central and its advisory is out (see [SECURITY.md](SECURITY.md)).

| # | Step | Done when | Who says go |
|---|---|---|---|
| 1 | **Freeze** a commit; `scripts/changelog.sh release <version>` has written the changelog's section from `changelog.d/` (and deleted the fragments), then edited by hand into a summary, its behaviour changes and groups by area, as 0.3.6's is, and `jbang-catalog.json` names the version (the dry run checks it) | nothing is merged after it but fixes found below | maintainer |
| 2 | **Test** it: the full suites on Vulkan, HIP and Metal, and the model-free build | the raw logs are read, the skips counted against the last release's, and the libraries' hashes are of this commit | |
| 3 | **Dry run:** `gh workflow run release.yml --ref <branch> -f dry_run=true` (add `-f version=<version>` if `gradle.properties` doesn't say `<version>-SNAPSHOT`) | it passes, every job. Before tagging, every time: it runs tests without a GPU, which the suites don't, and checks `jbang-catalog.json` against the version | |
| 4 | **Tag and publish** `v<version>` on GitHub, from that commit | the release workflow waits for approval | maintainer |
| 5 | **Upload** to Maven Central | `verify-central` passes: the sample builds from repo1.maven.org; and `release-assets`: install.sh's downloads and the docs zip are on the release | maintainer, in `release` |
| 6 | **JBang catalog:** pull `fornax4j/jbang-catalog`, then copy the tag's `jbang-catalog.json` | its `check-drift.sh` passes, and `jbang fornax@fornax4j --version` says the version (GitHub caches the file for 5 minutes) | |
| 7 | **Studio:** `fornax.ref` is the tag's commit, `package.json` has its version, `npm test`, and the install checks for rpm and deb | the packaging jobs pass on the pull request and, by hand, the signed Mac build on main | maintainer, to merge |
| 8 | **Studio's release:** publish `v<version>` as a pre-release, so that it isn't the latest before its downloads are there | the .deb, .rpm, .dmg and .zip are attached | maintainer, in `release`, once per workflow |
| 9 | **Check what was attached:** each file's hash is that of the file in the release run's own artifacts, which that run tested (step 7's are another build) | then mark it the latest | |
| 10 | **Site and docs:** the pull request that names the version in the README, guides and samples, and `VERSION` in `plugins/fornax4j/scripts/fornax` (with a new `version` in its `plugin.json`), then the Website workflow | the live Studio links give the files whose hashes were checked, and the pull request's Skills plugin workflow passed | maintainer, to merge |
| 11 | **Main** goes to the next `-SNAPSHOT` (with step 10) | | |
| 12 | **The train check:** `scripts/release-train.sh` | it says Studio, the catalog and the skills plugin are on the version (it doesn't look at the site or the docs; GitHub caches the plugin's and the catalog's files for 5 minutes). It also runs daily, and fails if one of them is behind for more than a day | |

The skills plugin is published by merging: people who install it get what is on main. So it names a version only once
that is on Maven Central, and not at the freeze. It names final versions only. Its workflow isn't a required check, so
look that it passed. A security release also raises `MIN_MAJOR`, `MIN_MINOR` and `MIN_PATCH` in the same file and step:
a `fornax` on PATH from that version up is used as it is, whatever `VERSION` says.

Report what was run, what was only read, and what was neither. Hold the release on any of them that doesn't come out as
written.

**When a step fails after approval,** fix it on main and release the next patch version; a version on Maven Central
can't be replaced. A run that failed on a download (Maven Central answers 429 to GitHub's runners now and then) can be
run again on the same tag.

**Before the approval,** the release workflow's `gradle-deps` job fetches every plugin and dependency the upload job
builds with and caches them for the run; the upload job builds from that cache offline. When `gradle-deps` fails, a
repository (Maven Central and its mirror, the Gradle Plugin Portal, or Gradle's own downloads) refused the runner four
times, or the cache couldn't be saved; its log shows which. Re-run it, which costs no approval. GitHub deletes the cache
after 7 days unused, or sooner when the repository's caches pass 10 GB (the least recently used go first). When the
upload job then fails at once on a missing cache, "Re-run failed jobs" fails the same way: re-run `gradle-deps` instead,
which runs the upload job again after it.

## The docs zip

Each release attaches `fornax4j-docs-<version>.zip`: the docs pages of fornax4j.org (`website/src/content/docs/docs/`)
at that tag, as plain Markdown. Its sha256 is in the release's `SHA256SUMS` and in `fornax4j-docs-<version>.zip.sha256`
(`sha256sum`'s line, which `sha256sum -c` checks). The release workflow's `docs` job builds it with
`website/scripts/docs-markdown.ts`, the generator that makes the site's `/llms.txt` and `/llms-full.txt`; the Website
workflow builds it on every pull request that touches `website/`, and fails on a page it can't flatten.

**The format is stable.** Apps pin a Fornax4j version and ingest that version's zip, so a reader written for one
release reads the next. Any change to the format is called out in the changelog, and a change that could break a
reader raises `format`. Format 1:

- **Pages** are at the zip's root, in a tree that mirrors their URLs on fornax4j.org: the page at
  `https://fornax4j.org/docs/guides/cli/` is `docs/guides/cli.md`, and `https://fornax4j.org/docs/` is
  `docs/index.md`. Each is UTF-8 Markdown that starts with `# <title>`.
- **Flattened:** no front matter, MDX import, component or `{expression}` is left. Asides are block quotes under a bold
  `Note:`, `Tip:`, `Caution:` or `Danger:` and their title; tabs are a bold label over each tab's content; cards are a
  list of links; the site's data components (benchmark and model tables, the model list) are Markdown tables and lists
  of the same data. Code blocks are as on the site.
- **Links** are absolute, to `https://fornax4j.org/...` (anchors included), never relative. Images the site serves
  are linked absolutely; an image beside a page is dropped for its alt text. Audio is a `[Listen](...)` link.
- **`index.md`** lists every page by the site's sidebar sections, in its order, in the llms.txt convention: a line
  each, `- [<title>](<path>) (<url>): <description>`, under `## <section>`. A `[`, `]` or `\` in a title is backslash-escaped there; `index.json` has it as it is.
- **`index.json`**, for programs:

  ```json
  {"format": 1, "version": "0.3.9", "commit": "<the tag's commit, 40 hex>",
   "pages": [{"path": "docs/guides/cli.md", "title": "The fornax command", "url": "https://fornax4j.org/docs/guides/cli/"}]}
  ```

  `pages` is every page in the zip, in `index.md`'s order. `url` is the page's canonical address, exactly as the site
  serves it, trailing slash included. Readers should ignore keys they don't know: adding one doesn't raise `format`.
- **The bytes:** entries are deflated in `index.md`'s order and dated 1980-01-01, so the same tree built with the same
  Node makes the same zip.
