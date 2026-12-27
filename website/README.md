# Fornax website

The landing page and the docs for Fornax, built with [Astro](https://astro.build) and, for the docs,
[Starlight](https://starlight.astro.build).

```sh
npm install
npm run dev       # http://localhost:4321
npm run build     # static site in dist/
npm run preview
npm test          # src/lib's tests (node:test)
```

- `src/pages/index.astro` is the whole landing page: content, styles and the little script for tabs and copy buttons.
  Its footer ends with the elements strip, Liberation Data's projects as the four elements of Embabel Worlds
  (Fire: Fornax4j, lit here). `src/components/elements-footer/` is a copy of the strip's one source, the Liberation
  Data site's `shared/elements-footer/` (its README says how to copy it again): change it there, not here.
  `scripts/check-elements-footer.mjs`, run by `.github/workflows/website.yml`, fails a pull request while the copy
  differs from the source on its `master` in the line, the links, the names or the marks; on a push or the daily build
  it only warns, so the deploy goes ahead.
  The top bar's crumb home to liberation-data.com is the same on drivine.org and Desk: a change to one goes to all three.
- **fornax4j.org serves the docs of the latest release on Maven Central, and the rest of the site from main** (#857). On
  a push to main, daily, and when a release has attached its docs (release.yml's `docs-assets`, which runs only after
  `verify-central` and then starts this workflow), `.github/workflows/website.yml` checks out main and runs
  `scripts/docs-from-release.sh`. That picks the newest release by version (not a draft or a pre-release) that has its docs zip,
  single file and `.sha256` files,
  makes the docs paths it lists exactly as they are at that release's tag, and exports `FORNAX_DOCS_TAG`, so the build
  takes `/docs.zip` from the same release (`src/lib/docs-release.ts`; without it, a pull request's build or `npm run
  dev`, the same pick). The docs are the pages (`src/content/docs/`), the sidebar (`src/sidebar.mjs`, which must list
  exactly the tag's pages), what the pages render (`src/data/`: the model catalogue, which the landing page's showcase
  reads too, and the measurements), their pictures (`public/guides/`, `public/benchmarks/`) and `public/install.sh`;
  with them comes the repository's `CHANGELOG.md`, which `npm test` checks the docs against (the site doesn't show it),
  so main's next freeze doesn't fail the build before that release has its docs. `astro.config.mjs`,
  `src/content.config.ts`, the landing page, `src/pages/`, `src/components/`, `src/lib/`, `src/styles/`, `src/assets/`
  and the rest of `public/` come from main, so a fix to them is live after its merge, while a docs change on main
  reaches the site with the next release. `src/content.config.ts` is Starlight's stock docs collection, with no fields
  of ours, so it is the site's: a schema field the pages need would have to move it to the docs. The components and
  `src/lib/` render the release's pages and data, so a change to them must still read those: a pull request builds its
  own head and can't tell, the push's build can. The script warns unless the tag's docs name its version (release.yml's
  freeze check is the gate, [RELEASING.md](../RELEASING.md)), and each docs page names the tag and its commit in a
  `fornax4j:docs-release` meta tag. The landing page links into the docs, so it links only to pages the latest release
  has: one only main has is a 404. Its test is `scripts/docs-from-release-test.sh`. To see the site as it would be
  published: `scripts/docs-from-release.sh [<tag>]` in a scratch clone, then the `npm run build` it prints.
  `npm test` runs on the push against the release's pages too, so a test in `src/lib/` that reads one page by name
  skips, saying so, when `FORNAX_DOCS_TAG` is set and that release hasn't the page yet (`sharing-spec.test.ts`,
  #1355); in a scratch clone, give `npm test` the same `FORNAX_DOCS_TAG`.
- **After a merge, check the deploy.** A pull request's green build doesn't mean the push's deploy is: wait for
  `website.yml`'s run on the merge commit, and fetch each changed page for a 200 and a string it should now hold (not
  a docs page: the deploy has the release's, so a change to one on main shows with the next release).
- The docs are Markdown in `src/content/docs/docs/`, served at `/docs/`; the sidebar is in `src/sidebar.mjs`, which
  `astro.config.mjs` imports.
  `src/styles/docs.css` gives Starlight the landing page's palette, and `src/components/docs/` holds its overrides:
  the fornax4j wordmark in the header, Share beside each page's title, the share card as each page's `og:image`, and
  a line to the docs' downloads under each page.
  Search (Pagefind) is built with the site, so it works in `npm run build` and `npm run preview`, not `npm run dev`.
- Every Java sample in the docs is copied from compiled code in `fornax-examples/src/snippets/`: edit it there and run
  `./gradlew syncSnippets` (see [CONTRIBUTING.md](../CONTRIBUTING.md)). Pages for
  work not yet on `main` start with a `:::note` saying so.
- `src/data/catalog.json` is the model catalogue, written from `ModelCatalog` by `./gradlew syncCatalog` (never by
  hand; `CatalogPageTest` fails while it is stale). The Models page (`src/content/docs/docs/models.mdx`,
  `src/components/docs/ModelList.astro`) and the landing page's "What runs on Fornax4j"
  (`src/components/ModelShowcase.astro`) are built from it, and share the trait control
  (`src/components/TraitControl.astro`) and `src/lib/catalog.ts`, which `npm test` covers. Which models the landing page
  features, and each model's one line, are in `CatalogPage` (fornax-bench). Each model's engine and module come from
  `CatalogPage` too; its card's engine badge links to that module's tile in the landing page's Engines strip, which
  `src/lib/engines.ts` lists (`npm test` fails while a module in catalog.json has no tile).
- `src/assets/splash.jpg` and `src/assets/logo.png` were generated with OpenAI's image API (gpt-image-2.6-sunburst).
  The favicons in `public/` are the logo, resized. Alternates live in `art-candidates/` (not committed).
- `src/lib/github.ts` reads Fornax4j Studio's latest release and the repos' stars from GitHub's API while the site
  builds (with `GITHUB_TOKEN` if it's set), so a visitor's browser never calls GitHub. Without a release, or without
  GitHub, the page says the downloads are on their way. `.github/workflows/website.yml` rebuilds the site daily so a new
  release shows up; `npm test` runs `src/lib/github.test.ts` (node:test) against each answer GitHub can give.
- `scripts/docs-markdown.ts` turns the docs into plain Markdown (`src/lib/docs-markdown.ts`; the site's own components
  in `src/lib/docs-components.ts`): `npm run build` (and `npm run dev`) first writes the downloads into `public/`
  (git ignores them). `/docs.zip` and `/fornax4j-docs.md` are a release's own docs (the one picked above), taken from its
  GitHub release and checked against its sha256s (`src/lib/docs-release.ts`; for 0.4.2 and earlier the `.md` is made from the
  release's zip); `/llms.txt` and `/llms-full.txt` are the site's current pages (on fornax4j.org, the latest
  release's), the ones the sidebar badges Next marked as the next release's. Without GitHub, `npm run build` fails;
  `npm run dev` (not on CI) falls back to the working tree's pages, labelled an unreleased build on the download page
  and in the file's first line.
  `src/pages/docs/download.astro` offers them with their sizes, linked from the docs' footer
  (`src/components/docs/Footer.astro`), the docs' landing page and the landing page's footer, and the build fails
  unless `dist/` has them all, the zip for the release they were taken from (`src/lib/downloads.ts`). Each release attaches
  `fornax4j-docs-<version>.zip` and `.md` from it (format in [RELEASING.md](../RELEASING.md)). A page it can't flatten
  fails the build: a new component in `src/components/docs/` needs a renderer there too, and JSX goes in
  a component, not in a page's `{...}`.
  `npm test` also fails unless the docs pages and `src/data/*.json` are the current release's, the top heading of
  `CHANGELOG.md`: another release named only as history (`since 0.4.3`, `0.4.3 or later`, or a `version-history`
  marker), and no line saying Next with a released version. The release freeze makes them so (`scripts/changelog.sh
  release` runs `node scripts/docs-markdown.ts version --fix`; [RELEASING.md](../RELEASING.md) step 1).
- `scripts/video.sh` makes the explainer's web copy, HLS segments, poster, end frame and captions in `public/video/`
  from the video build's mp4; the page reads its length from the playlist, and serves the poster as AVIF, WebP and
  JPEG at the player's widths (`getImage`, as for the splash), lazily.
- Every number on the page comes from the repository's README or from `out/bench/results.md`. Keep it that way.
