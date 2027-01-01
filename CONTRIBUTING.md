# Contributing to Fornax

Thanks for helping. These are the rules a change is held to, written down before the first outside contribution
arrives so that nobody finds out about them in review.

## Before you start

- **Open an issue first for anything bigger than a bug fix.** A new engine, model family, public API or option is a
  design conversation before it is code. A bug fix with a test can go straight to a pull request.
- Look at the [open issues](https://github.com/liberation-data/fornax4j/issues) and the [roadmap](README.md#roadmap)
  to see whether someone is already on it.

## Building and testing

See [Building](README.md#building) for the toolchain and `native/build.sh`. Then:

```sh
./gradlew build
```

The integration tests (`*IT`) skip themselves when their model isn't in the Hugging Face cache, so on a machine with
no models downloaded `./gradlew build` needs only JDK 25. Those model-free tests must pass on every change. If you
do have models downloaded, build the natives first (`native/build.sh`): a test whose model is there loads it. When you touch an engine, also run its integration tests (`*IT`) with the model downloaded, and say in
the pull request which ones you ran and on what hardware. A local build's natives jars hold the libraries as they
are; `-Pfornax.natives.pack=true` packs them into one `natives.tar.xz`, as a release does (a few minutes the first time).

## What every change needs

- **Code that matches the code around it.** Follow the file's style (4-space indent, lines up to about 120 characters,
  Javadoc that says why rather than what); `.editorconfig` tells your editor the basics. CI's format check
  (`./gradlew spotlessCheck`) fails on unused imports, tab indentation, trailing whitespace and a missing final
  newline, and `./gradlew spotlessApply` fixes them. It doesn't rewrap lines, so the rest is yours. The build compiles
  with `-Xlint:all,-restricted`, so keep it free of new warnings.
- **Checksums with every dependency change.** Gradle checks every artifact a build resolves, plugins included, against
  the SHA-256 in `gradle/verification-metadata.xml`, and fails on one that isn't listed or doesn't match. A change that
  adds or bumps a dependency or plugin runs `scripts/update-verification-metadata.sh` (it resolves what CI and the
  release do, a few minutes each run) and commits the file with it. Read its diff: each new entry should be an
  artifact you meant to bring in. CI's "Check dependency checksums" step fails, naming the script, when it's out of
  date. The sample (`samples/hello-fornax`) has no such file: it is what users copy. A checksum that differs on a change
  that bumps nothing isn't fixed by regenerating: the download may not be the published artifact, so say so in the pull
  request. Reviewers: CI checks the build against the file, not the file against what was published, so a pull request
  that changes a version and its checksum together passes with any hash. Read the file's diff as part of the change:
  every changed entry follows from a version or dependency changed in the build files, and a hash that changes for a
  version that didn't is a reason to stop and ask.
- **Binary compatibility with the last release.** Code compiled against the last release must still link against
  yours. CI's "Check binary compatibility" step runs `./gradlew apiCompat`, which compares each module published to
  Maven Central (the keys of `published` in `build.gradle`) with the same module of the baseline: the newest release
  on Maven Central older than `gradle.properties`' version (`MAJOR.MINOR.PATCH`: never a pre-release such as `0.4.10-rc1`), whose `fornax-bom` names the modules it published. So `0.4.15-SNAPSHOT` checks against 0.4.14, and the
  baseline moves on by itself when a release moves main to the next `-SNAPSHOT` (`RELEASING.md` step 11). The API
  is every public and protected class and member, except in `*.internal` packages, which aren't API. It fails on a
  change that breaks binary compatibility (a public method, constructor, field or class removed or made less
  accessible, a changed return or parameter type, a method made static, a module the baseline published that this
  build doesn't, and the like), naming each in the job log.
  Keep the old element instead where you can: deprecate it and have it call the new one, as `SharedLocations` keeps
  its 0.4.9 constructor. When a break is the right call, list it in `api-changes.txt`, one line per element: the
  element as the check names it, then the reason, which a user upgrading should be able to act on. Above the first
  entry, a `baseline <version>` line names the release they break against:
  ```
  baseline 0.4.9
  org.fornax4j.hub.FornaxHub$Builder#token(java.lang.String) call token(token, null), which does the same
  ```
  An entry that matches no change fails the check, so a mistyped one shows. Once the baseline has passed the
  file's `baseline` (the release that published those changes is out, and main is on the next `-SNAPSHOT`), the
  check ignores its entries and says so: take them out, with the `baseline` line. Name the break in the pull request
  and in its changelog fragment too, since users read those. Third-party classes are taken at this build's
  versions on both sides, so a change that only a dependency's own upgrade makes isn't seen.
- **Tests.** A new branch or failure path needs a test that drives it. A bug fix needs a test that failed before it.
  Each test of an integration test (`*IT`) declares the models it loads with `@Models`, on the method or its class
  (catalogue ids, or `org/repo/file` for a model the catalogue hasn't got, `org/repo/file@commit` where the test finds
  it at a commit; `@Models({})` for none), so that `-Pfornax.gpuMemory` can tell whether it fits a smaller GPU, and
  what it reads without loading onto a GPU (a tokenizer, a header) as `@Models(reads = ...)`, so that it is downloaded
  for it too; `./gradlew checkModels`, part of `check`, fails while one doesn't.
- **Docs in the same pull request.** If behaviour a user can see changes, update the Javadoc, the README and the
  guide under `website/src/content/docs/` that describes it.
- **A changelog fragment, not an edit to `CHANGELOG.md`.** A change to shipped code adds its entry as
  `changelog.d/<number>.<kind>.md` ([`changelog.d/README.md`](changelog.d/README.md)); CI fails without one unless
  the pull request is labelled `no-changelog`, for a change nobody using Fornax4j would notice.
- **Java examples in the docs come from compiled code.** Every ```` ```java ```` block in the README and the guides is
  copied from a region of a class in `fornax-examples/src/snippets/java/org/fornax4j/snippets/` (one
  class per page), between `// --8<-- [start:tag]` and `// --8<-- [end:tag]`, and is marked by a
  `<!-- snippet: Class#tag -->` line before it (`{/* snippet: Class#tag */}` in `.mdx`). A line ending in
  `// --8<-- [skip]` compiles but doesn't show. Edit the snippet, not the block, then run `./gradlew syncSnippets` to
  copy it into the docs; `./gradlew build` fails while a block differs from its region or has no marker. See
  `scripts/Snippets.java` for the details.
- **A Gradle bump pins the distribution's checksum.** Both `gradle/wrapper/gradle-wrapper.properties` and the
  sample's set `distributionSha256Sum`, which the wrapper checks before it runs a downloaded Gradle. Update both with
  `./gradlew wrapper --gradle-version <v> --gradle-distribution-sha256-sum <sum>` (and the same in
  `samples/hello-fornax`), taking `<sum>` for the `-bin.zip` from https://gradle.org/release-checksums/. Run it twice:
  the second run, on the new Gradle, updates `gradle-wrapper.jar` and the scripts too. CI fails if the two
  `gradle-wrapper.properties` differ.
- **Workflow changes go through zizmor.** The "Workflow audit" check (`.github/workflows/zizmor.yml`) runs
  [zizmor](https://docs.zizmor.sh) over `.github/workflows/` and `.github/actions/` on every pull request and shows its
  findings in the job summary. It is report-only until the first findings are triaged (#1304): findings don't fail
  it, but a failed download, checksum or run does. zizmor is the release binary pinned in `.github/tool-pins.txt` by
  version and SHA-256, checked before it runs, like the JDKs in `.github/jdk-pins.txt`. To bump it, take the new
  release's `zizmor-x86_64-unknown-linux-gnu.tar.gz` and its SHA-256 from GitHub's asset digest
  (`gh api repos/zizmorcore/zizmor/releases/tags/v<version>`, `.assets[].digest`), as the file's header says.
- **Numbers for performance claims.** Say what got faster, by how much, on what hardware, and give the command that
  produced the numbers (for example `./gradlew bench --args='out/bench acestep'` from `fornax-bench`, or the
  integration test's own timing output), so a reviewer can rerun it.
- **A new single-model engine follows the contract.** One model behind one handle, JSON in and JSON and audio out:
  `native/fornax_engine.h`, bound by `SingleModelEngine` (see "Single-model engines" in `docs/engine-notes.md`).
- **Proof for new engines and model families.** Integration tests that load the real model and check its output
  against a reference: the engine's own CLI on the same input, or a known-good fixture.

## What we decline, however good the code

- **Runtime dependencies in the library modules.** `fornax-api`, `fornax-gpu-arbiter`, `fornax-core` and the engine
  modules (`fornax-llama`, `fornax-sd`, and the rest) depend only on the JDK and the native engines. Tooling that isn't
  published, like `fornax-bench`, can use libraries.
- **Options nobody asked for.** Every option is a promise to keep it working. Add one when a user needs it, with that
  need in the issue.

## AI-assisted contributions

Welcome. Say in the pull request which tool you used. You must have read every line you submit and be able to
explain and defend it in review; "the tool wrote it" isn't an answer to a review question.

## Commits and pull requests

- **One change per pull request.** A refactor that a feature needs can come with it; unrelated cleanups go in their
  own.
- **Commit subjects** are a short sentence saying what the change does, without a type prefix
  (`Embeddings and reranking in an isolated worker`, not `feat: add isolated embed`). The body says why, and anything
  a reviewer would otherwise have to work out.
- **Pull request descriptions** say what changed, why, how you tested it, and what's left. Link the issue.
- Rebase or merge `main` as you like; don't force-push `main`.
- By contributing you agree your work is licensed under the project's [Apache License 2.0](LICENSE).

## Security

Don't report vulnerabilities in public issues. See [SECURITY.md](SECURITY.md).
