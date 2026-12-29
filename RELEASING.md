# Releasing Fornax

A Fornax release includes Fornax4j Studio. It isn't done until Studio is out on that version, and the JBang catalog, the
skills plugin, the site and the docs name it.

Each upload waits in the `release` environment for a maintainer's approval. Nobody else approves it, and an approval is
for that release only. Security fixes are developed in private and stay out of public issues, pull requests and commit
messages until the release that has them is on Maven Central and its advisory is out (see [SECURITY.md](SECURITY.md)).

| # | Step | Done when | Who says go |
|---|---|---|---|
| 1 | **Freeze** a commit; `scripts/changelog.sh release <version>` has written the changelog's section from `changelog.d/` (and deleted the fragments), then edited by hand into a summary, its behaviour changes and groups by area, as 0.3.6's is, and `jbang-catalog.json` names the version (the dry run checks it). The same command makes the docs the release's, the pages the docs zip carries (`website/src/content/docs/`) and `website/src/data/*.json`: it runs `website/scripts/docs-markdown.ts version --fix`, which makes each mention of the last release (the changelog's second heading) the version, except where it is history, and prints each change (`file:line: old -> new`). Check them: a line may have named the last release on purpose. Then it prints every mention of the last release still in the docs: read each, as the check takes wording for history and can miss a form it doesn't know. Look for an install instruction that still names it (a coordinate, a download, a `git checkout`, a link to its release page) or "depends on"/"built on" wording the check allows as history, and fix those by hand. It fails, naming each line left: a mention of another release, a line saying Next with a released version (take the note off), or a Next badge in `website/src/sidebar.mjs` (take it off). Word history as history (`since 0.4.3`, or `from`, `up to`, `until`, `before`, `after`, `on`; `0.4.3 or later`, or `or newer`, `or earlier`, `or older`); where that would hurt, as in a screenshot's alt text or a real run's output, end the line with `<!-- version-history -->` (`{/* version-history */}` in `.mdx`), or put the marker on a line of its own just before a fenced code block to cover the block. The docs zip and single file leave the markers out. `npm test` checks the docs against the changelog's top heading on every pull request, and the release workflow checks that heading is the version and that the docs' `org.fornax4j` coordinates name it (the dry run checks both), so the tag's docs name their release. fornax4j.org serves the docs pages from the tag, with the tag's `CHANGELOG.md` for `npm test` (step 5) | nothing is merged after it but fixes found below | maintainer |
| 2 | **Test** it: the full suites on Vulkan, HIP and Metal, and the model-free build | the raw logs are read, the skips counted against the last release's, and the libraries' hashes are of this commit. Every test task ran: a run that rebuilt the natives passes `--rerun` to its test tasks (`./gradlew :fornax-llama:test --rerun --tests ...`) or runs `cleanTest` first, and no test task in the log says UP-TO-DATE or FROM-CACHE. Until [#880](https://github.com/liberation-data/fornax4j/issues/880) a test task's inputs name the natives' folder but not the libraries in it, so after `native/build.sh` rebuilds one, Gradle can call the task up to date and show the old results, saying nothing (a stale Metal pass, #875) | |
| 3 | **Dry run:** `gh workflow run release.yml --ref <branch> -f dry_run=true` (add `-f version=<version>` if `gradle.properties` doesn't say `<version>-SNAPSHOT`) | it passes, every job. Before tagging, every time: it runs tests without a GPU, which the suites don't, and checks `jbang-catalog.json`, the changelog's top heading and the docs against the version | |
| 4 | **Tag and publish** `v<version>` on GitHub, from that commit | the release workflow waits for approval | maintainer |
| 5 | **Upload** to maven.liberation-data.com, then Maven Central ([below](#our-own-repository)) | `release-assets`: install.sh's downloads, `SHA256SUMS` and the release manifest `manifest.json`, each with its `.minisig`, are on the release; `verify-central` passes: the sample builds from repo1.maven.org; and then `docs-assets`: the docs zip and the docs' single file are on the release, and it has started the Website workflow, which serves the tag's docs pages with them at `/docs.zip` and `/fornax4j-docs.md` (the site serves the newest release by version, not a draft or pre-release, that has its docs zip, single file and their `.sha256` files, so until then it keeps the last release's docs, and each build says, in one line, which release it passed over). If `verify-central` fails or times out, re-run it (Re-run failed jobs): `docs-assets` runs again with it. If only the Website run didn't start (a warning in `docs-assets`), run the Website workflow by hand. If it published the engines', ONNX Runtime's or ffmpeg's jars, their `artifact.sha256` lines it printed are pinned in a pull request of their own, checked against the jars it uploaded and Maven Central's ([the engines'](#the-engines-natives-jars), [ONNX Runtime's](#onnx-runtimes-jars), [ffmpeg's](#ffmpegs-jars)): the next release fails until they are. That pull request also runs `scripts/update-verification-metadata.sh`, which then lists the new jars' checksums from Central, where the next release resolves them (`gradle/verification-metadata.xml`, #1166) | maintainer, in `release` |
| 6 | **JBang catalog:** pull `fornax4j/jbang-catalog`, then copy the tag's `jbang-catalog.json` | its `check-drift.sh` passes, and `jbang fornax@fornax4j --version` says the version (GitHub caches the file for 5 minutes) | |
| 7 | **Studio:** `fornax.ref` is the tag's commit, `package.json` has its version, `npm test`, and the install checks for rpm and deb | the packaging jobs pass on the pull request and, by hand, the signed Mac build on main | maintainer, to merge |
| 8 | **Studio's release:** publish `v<version>` as a pre-release, so that it isn't the latest before its downloads are there | the .deb, .rpm, .dmg and .zip are attached | maintainer, in `release`, once per workflow |
| 9 | **Check what was attached:** each file's hash is that of the file in the release run's own artifacts, which that run tested (step 7's are another build) | then mark it the latest | |
| 10 | **README, samples and the landing page:** what can't name the version until it is on Maven Central. The pull request that names it in the README, the samples and the landing page (`website/src/pages/`), `fornax.version` in `.github/metal-smoke/pom.xml`, and `VERSION` in `plugins/fornax4j/scripts/fornax` (with a new `version` in its `plugin.json`). The docs pages need nothing: the freeze made them the release's, and the site took them from the tag at step 5; it serves main's copy of them only from the next release | the live Studio links give the files whose hashes were checked, the docs pages name the version on fornax4j.org, and the pull request's Skills plugin workflow passed | maintainer, to merge |
| 11 | **Main** goes to the next `-SNAPSHOT` (with step 10). That moves `./gradlew apiCompat`'s baseline, the newest release on Maven Central older than that version, to this release (CONTRIBUTING.md, "Binary compatibility"); the same pull request empties `api-changes.txt` of the entries for the last baseline, which the check now ignores | `gradle.properties` says it, and CI's "Check binary compatibility" step names this release as the baseline | |
| 12 | **The train check:** `scripts/release-train.sh` | it says Studio, the catalog and the skills plugin are on the version (it doesn't look at the site or the docs; GitHub caches the plugin's and the catalog's files for 5 minutes). It also runs daily, and fails if one of them is behind for more than a day | |

The Metal smoke test has two callers: the release compiles `MetalSmoke.java` against the jars it builds, and
`metal-smoke.yml` (on a pull request that changes it) against the release that its pom names. After a release that
renames packages, as 0.4.0 does, the second fails until step 10 names that release.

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
builds with and caches them for the run; the upload job builds from that cache offline. So does `java22`, which runs
the tests on Java 22 in a job of its own, with no secrets and outside the `release` environment, so that a JDK under
test never shares a runner with the signing key or the publishing tokens; nor do the jobs whose caches the upload job
restores (`gradle-deps`, and `release-deps.yml` below) install Java 22, only 25. The upload job needs `java22`: a failed Java 22
test stops a dry run or a release before anything is signed, and before a maintainer is asked to approve. When `gradle-deps` fails, a
repository (Maven Central and its mirror, the Gradle Plugin Portal, or Gradle's own downloads) refused or stalled the
runner on every try (as many as fit in 40 minutes: seven when each fails at once, fewer when they stall; each
stopped after 8 minutes, with waits of 60, 120, 240 and then 480 s between them), or the cache couldn't be saved; its
log shows which. Re-run it, which costs no approval. GitHub deletes the cache after 7 days unused, or sooner when the
repository's caches pass 10 GB (the least recently used go first). When `java22` or the upload job then fails at once on a missing cache, "Re-run failed jobs" fails the same
way: re-run `gradle-deps` instead, which runs `java22` and the upload job again after it.

**The warm dependency cache** (#1165). `gradle-deps` doesn't start empty: it first restores a cache that the
`Release dependencies` workflow (`release-deps.yml`) saved on main, so a release fetches only what changed since, and a
throttling Maven Central (it once answered 429 for a cold fetch's whole 20 minutes) has little to refuse. That workflow
fetches exactly what `gradle-deps` does (both run `.github/scripts/release-deps.sh fetch`, with the natives flags the
next release would pass), and saves it under `release-deps-<flags>-<hash>-<week>`: the flags are whether Maven Central
has the engines', ONNX Runtime's and ffmpeg's natives jars, the hash is of the files that decide what resolves (the
Gradle build files, `gradle.properties`, the wrapper, the sample's build files and POM, the natives properties files,
and any lockfile, version catalog or verification metadata; `release-deps.sh` lists them), and the week is the ISO
week in UTC, as `2026w52`. It builds each key from an empty `~/.gradle` and Maven repository, never from an older key's
cache, and checks that the save landed; with the week in the key, the cache starts again from nothing at least weekly.
A release restores this week's exact key, else the newest of an older week with the same files and flags, else the
newest with the same flags, else the newest of all, and says in its log and summary which it got (a notice, "Warm
cache"). It runs on a push to main that changes one of those files, daily, and by hand on main: before a release, run
it by hand when you want the cache warm for the tagged commit, and check that it passed.

What holds about who writes it. GitHub scopes a cache to the ref that saved it: a tag's runs read their own tag's
caches first, then the main branch's; a branch's or pull request's caches no tag reads. In main's scope only
`release-deps.yml` saves under `release-deps-` (`release.yml` saves only `gradle-release-<run>`, and no workflow here
runs on `pull_request_target` or `workflow_run`), so what a release restores from main came from code on main. A run
on a tag can save under `release-deps-` into that tag's own scope, which that tag's release reads first; but whoever
can push a tag already chooses the code the release builds. The cache holds jars and plugins that run in the build, the
upload job's too, and that is all that is promised about them: they were fetched from the same repositories over HTTPS
that a cold release uses, and the root build checks the SHA-256 of every artifact it resolves, cold or warm, against
`gradle/verification-metadata.xml` (#1166), which is in the key; it checks no signatures, and there are no lockfiles. A
try that fails that check ends the fetch at once, with a hint, rather than try again. The sample's build
(`samples/hello-fornax`, which CI and the release build too) has no metadata of its own, so it checks nothing it
downloads: what it resolves is Fornax4j's own modules and natives jars, and xz, whose version the root's metadata lists,
though the sample's own download of it goes unchecked. So a bad answer one fetch took in that the checksums don't cover
stays in that key's cache while the key lives, a week at most, and a release that finds no exact key may build on an
older one.

## ONNX Runtime's jars

`org.fornax4j:fornax-onnxruntime-<os>-<arch>` hold the same ONNX Runtime release after release, about 25 MB of it, so
they are published at a version of their own, `artifact.version` in `native/onnxruntime/onnxruntime.properties`
(ONNX Runtime's version and a build number, such as `1.29.0-1`), and only once
([#793](https://github.com/liberation-data/fornax4j/issues/793)). The selector POM `fornax-onnxruntime` and the BOM
stay at Fornax4j's version and name those jars at `artifact.version`, so a user's dependencies resolve as before.

**How a release decides.** Its `onnxruntime-central` job runs `scripts/natives-central.sh onnxruntime check` before
anything is built:

- Maven Central has none of the jars at `artifact.version`: the release builds them from source (the onnxruntime
  workflow) and publishes them. The upload job's "Sign into a local repository" step prints the
  `artifact.sha256.<platform>` lines, in its log and its summary.
- Central has all of them: each is downloaded, and its library's SHA-256 must be the pinned `artifact.sha256.<platform>`,
  and its `SOURCE.txt` must name the pinned version, repository, commit and `artifact.inputs`. Then the release neither
  builds nor publishes them (Gradle runs with `-Pfornax.onnxruntime.central=true`), and fornax-onnx's tests run on
  Central's jar.
- Anything else stops the release before the build: a jar unlike the pins (the inputs changed without a new
  `artifact.version`), some platforms there and some not, a pin missing, or pins left beside a version Central hasn't
  got.

**After a release that published them,** at once (step 5), record the lines it printed in `onnxruntime.properties`,
in a pull request of their own; the next release fails until they are there. 0.3.15 published `1.29.0-1` and they
weren't pinned until 0.3.16's dry run failed on it. Check that each matches the library in the
jar on Maven Central (`unzip -p <jar> org/fornax4j/natives/<platform>/libonnxruntime.so | sha256sum`, `.dylib` on
macOS). A dry run prints them too, from its own build: record the release's.

**Changing ONNX Runtime** (its version, the source repository or commit, `platforms`, the build flags or `LICENSE`):
every build fails until `artifact.inputs` is the hash of the new inputs, and its message gives the hash. In the same
pull request, raise `artifact.version` (a new ONNX Runtime version starts again at `-1`; anything else raises the build
number), set `artifact.inputs`, and delete the `artifact.sha256` lines. The onnxruntime workflow then builds the new
libraries on the pull request, and the next release publishes them; its first job (`natives-central.sh onnxruntime inputs`)
runs the release's check on the pull request, and fails it wherever the release would stop (Central already has
`artifact.version` from other inputs, `artifact.sha256` lines left beside a version it hasn't got, or a pin missing or
unlike Central's jar). A change to how `build.gradle`
packs the jars, or to how the onnxruntime workflow builds them, changes no input: raise `artifact.version` for it by
hand. A `-SNAPSHOT` build keeps the jars at its own version, so a local `publishToMavenLocal` never makes one at
`artifact.version`.

## ffmpeg's jars

`org.fornax4j:fornax-ffmpeg-<os>-<arch>` (for `linux-x86_64`, `linux-aarch64`, `macos-aarch64` and `windows-x86_64`)
hold FFmpeg's libavutil, libavcodec, libavformat and libswresample, LGPL-only, decoding only what
`native/ffmpeg/allowlist.properties` lists ([#894](https://github.com/liberation-data/fornax4j/issues/894)), and beside
them fornax-av's shim, `libfornax_av` (Apache-2.0, `native/ffmpeg/fornax_av.c`), linked to them dynamically. The ffmpeg
workflow builds them with `native/ffmpeg/build.sh` on each platform, checks them, runs fornax-av's tests against them
there, and builds their `-sources` jars, which hold the FFmpeg tarball they were built from (the LGPL's corresponding
source) and the shim's source. Their POMs say LGPL-2.1-or-later (and Apache-2.0 for the shim), and the jars carry no
root `META-INF/LICENSE`: their licences are under `META-INF/ffmpeg/`.

They are published as ONNX Runtime's are: at `artifact.version` in `native/ffmpeg/ffmpeg.properties` (ffmpeg's version
and a build number, such as `9.1-1`), and only once. The selector POM `fornax-ffmpeg` (which fornax-av's POM depends on,
so Maven takes the host's jar) and the BOM stay at Fornax4j's version and name them at `artifact.version`. The release's
`ffmpeg-central` job runs `scripts/natives-central.sh ffmpeg check`, which decides as `onnxruntime-central` does:
Central has none of them, and the release builds them (the ffmpeg workflow) and publishes them, printing the
`artifact.sha256.<platform>` lines to record in `ffmpeg.properties`; Central has all of them, each the jar pinned there,
and the release takes them (`-Pfornax.ffmpeg.central=true`); anything else stops it. A jar holds several libraries, so
its pin is the SHA-256 of the list `sha256sum` makes of every file under `org/fornax4j/natives/<platform>/`, sorted by
name (`unzip` the jar and run `sha256sum * | sha256sum` in that folder to check one). Record the lines a release prints
at once after it, in a pull request of their own, as for ONNX Runtime.

**Changing ffmpeg or the shim** (its version, tarball or commit, `platforms`, `configure`, the allowlist, `build.sh`,
`probe.c`, `COPYING.LGPLv2.1`, `NOTICE`, or `fornax_av.c`, `fornax_av.h`, `shim_test.c` and `fornax_av_sandbox.c` in `native/ffmpeg/`): every
build fails until `artifact.inputs` in `ffmpeg.properties` is the hash of the new inputs, and its message gives the
hash. In the same pull request, raise `artifact.version` (a new ffmpeg version starts again at `-1`; anything else
raises the build number), set `artifact.inputs`, and delete the `artifact.sha256` lines. A new release tarball needs
its `source.sha256`, the commit its tag names, and its signature checked against FFmpeg's release key.
`native/ffmpeg/build.sh` then fails any build whose libraries are not LGPL 2.1+ or hold anything the allowlist doesn't
list (`native/ffmpeg/build-test.sh` tests that check; CI runs it). A change to the shim's C ABI changes
`FORNAX_AV_ABI` in `fornax_av.h` and `Shim.ABI` in fornax-av together: fornax-av refuses a shim of another ABI. While
`artifact.version` hasn't been published, its inputs may change without raising it (nothing on Central is built from
them yet).

## Our own repository

A release goes to Liberation Data's own Maven repository, https://maven.liberation-data.com, before Maven Central
([#923](https://github.com/liberation-data/fornax4j/issues/923)), so it reaches builds while Central syncs it, which
has taken hours. The repository is liberation-data/maven's main branch, served by GitHub Pages; Drivine publishes
`org.drivine` there too.

**The signing key** (`SIGNING_KEY`, `SIGNING_PASSWORD`) is a secret of the `release` environment alone, as the Portal
token is ([#1171](https://github.com/liberation-data/fornax4j/issues/1171)). A real release signs with it, or fails at
"Sign into a local repository" when it isn't set: it never signs with another key. A dry run, which isn't in the
environment, is given none (the step reads it as `needs.version.outputs.dry_run != 'true' && secrets.SIGNING_KEY ||
''`, so not even a repository copy reaches it) and signs with a throwaway key that `.github/scripts/signing-key.sh` makes in the step and
deletes after. Then every signature must be that key's: in a release, the release key, whose id `signing-key.sh` pins
(`D69F0A52E1FB250B`), so a release signed by any other key put into the environment stops before anything is uploaded;
in a dry run, never that id. A new release key changes the pin in the pull request that says so.

**The minisign key** (`MINISIGN_SECRET_KEY`, the key file `minisign -G -E` wrote, and `MINISIGN_PASSWORD`) is the
`release` environment's alone too, read on the same condition ([#1378](https://github.com/liberation-data/fornax4j/issues/1378)).
After building the `fornax-cli` downloads, the publish job writes the release manifest (`scripts/release-manifest.sh`,
tested by `scripts/release-manifest-test.sh` in CI), then "Sign the downloads with minisign"
(`.github/scripts/minisign-sign.sh`, tested by `minisign-sign-test.sh` in CI) signs `manifest.json`, `SHA256SUMS` and
each `fornax-cli` zip in legacy mode (`minisign -S -l`, so fornax-api's `Minisign` checks them with the JDK's Ed25519),
with minisign from Ubuntu's archive (the step logs its version). The key goes to minisign through a pipe
(`-s /dev/fd/3`) and the password on its stdin, so neither is written to disk or put on a command line, and the script
runs nothing but minisign while it holds them. Then each signature is checked with `minisign -V` against
`fornax4j-release.pub` at the repository's root, whose key `Minisign.FORNAX4J_KEY` builds in (MinisignTest checks they
are the same). A dry run gets no key and signs with a throwaway one made in the step. `release-assets` checks each of
those files' signature against `fornax4j-release.pub` again, then attaches exactly those files and their `.minisig`.

`portal-token-check.yml` checks the key before a release does: in the `release` environment, with minisign from
Ubuntu's archive (it logs the version), it signs a throwaway file with the environment's key and password, handled as
the release handles them (the same script), and checks the signature's key id and the signature against
`fornax4j-release.pub`. Run it after putting a new minisign key or password into the environment, as for any secret.

If the step fails, nothing has been uploaded yet: fix it and run the job again (Re-run failed jobs, which asks for the
approval again).
- "isn't set in the release environment": put the secret in (`gh secret set MINISIGN_SECRET_KEY --env release <
  key-file`, and the same for `MINISIGN_PASSWORD`), and run `portal-token-check.yml` (above).
- "Wrong password": `MINISIGN_PASSWORD` isn't the key file's password.
- "doesn't verify with fornax4j-release.pub": the environment's key isn't the one whose public key is in the repository.
  Put the right key in. A new key is a change of its own: the new `fornax4j-release.pub`, `Minisign.FORNAX4J_KEY`,
  and the key in the CLI guide and F4J-001, in one pull request, since apps that pinned the old key refuse
  releases signed with the new one.
- minisign itself failed to install or run: Ubuntu 24.04 has 0.11, which reads keys made by 2.0.1 with `-E`. A later
  runner image with a minisign that can't is fixed in the step, never by downloading minisign from elsewhere.

**One signed bundle, both places.** The publish job signs into a local repository and checks it, as before, then zips
what it holds of `org.fornax4j` with each file's checksums: the bundle, kept as the run's artifact
`maven-bundle-<version>`. `.github/scripts/maven-mirror.sh` pushes the bundle's files to liberation-data/maven, then
`.github/scripts/central.sh publish` uploads the same zip to the Central Portal as one deployment and waits until the
Portal has validated it. A re-run of the job publishes the kept bundle, never a new signing (signatures carry the time
they were made), and waits on the deployment an earlier attempt uploaded rather than upload it again. A dry run pushes
the bundle to a stand-in, twice, and checks it byte for byte.

**Asking Maven Central** ([#1126](https://github.com/liberation-data/fornax4j/issues/1126)). Every question the
release asks Central, and its one upload, is a subcommand of `.github/scripts/central.sh` (its head lists them). Each
gives a definite answer (as `answer=` in the step's outputs, which the workflow goes on by) or exits non-zero:
couldn't tell, which stops that step and is never taken for "not there". A 429, a 5xx, a timeout, an answer that
doesn't parse, a bad setting or a crash are all couldn't tell. The Central Portal token is the `release`
environment's alone ([below](#the-central-portal-token)), so only the publish job asks the Portal; every other check
asks repo1.maven.org, whose CDN can answer GitHub's runners 429 for half an hour: then that check can't tell, and its
job is run again. In the publish job the token goes only to the steps that do nothing but ask the Portal or upload to
it; it never reaches a command line or the log, and neither does any part of an answer but its status code and a deployment's id and state. Every wait has a
deadline, requests included, and each step a `timeout-minutes` above it. central.sh reads everything from outside (its
arguments, the environment, stdin, the files it keeps, and every answer: body, header, status and curl's exit) in one
parse layer, where each value is checked against what it may be before the rest of the script sees it, and only a
parser decides an answer; `.github/scripts/central-lint-test.sh` fails CI when code outside that layer reads anything
raw, or when the log is given anything but literals and checked values. The lint is a strong guard, not a proof: a
reviewer still reads the layer. Before anything else central.sh runs itself again in a clean environment (bash
`--noprofile --norc`, only the variables it parses exported, `PATH=/usr/bin:/bin`, no shell functions), so a setting
left in the step's environment by accident (a proxy, CA or key-log setting, an exported function, `BASHOPTS`, `TMPDIR`
or `IFS`) never reaches curl. That is all it claims. What runs before its first line is the step's own code, out of
scope: `BASH_ENV`, the `bash` that runs it, `LD_PRELOAD`, a false `GITHUB_ACTIONS`, and the caller
(`scripts/natives-central.sh`, whose own tools run in the step's environment). The steps keep the two cheap ones
fixed: they run it as `/usr/bin/bash .github/scripts/central.sh` (and `/usr/bin/bash scripts/natives-central.sh`), and
the scripts refuse to run on Actions under any bash but `/usr/bin/bash`, so a step that runs them another way fails;
`release.yml` and `plugin.yml` set `BASH_ENV` empty. Anyone who controls a step's environment or the runner already has
its secrets. This is a release-reliability check, not a CI sandbox.
`scripts/natives-central.sh` logs through `central.sh say`, the same sanitiser.

**One upload, whatever is re-run.** Before the upload, the publish job keeps an artifact
`central-deployment-<version>`, an intent marker, and uploads only in the attempt that kept it, and only when no run
of the repository kept one before (`central.sh state-fetch` asks GitHub for that name across every run but a fork's pull
request's). After the upload it keeps the deployment's id as `central-deployment-<version>-id`, and every later
attempt or run waits on that deployment rather than upload, once the Portal names it `fornax4j-<version>` (an id of
any other deployment is couldn't tell). A release from before #1126 kept its id under the intent's name, as the one
file `id`: state-fetch takes that for a kept id (#1251). So:

- the Portal says the version is published: nothing is uploaded;
- an id kept: the job waits on that deployment;
- not published, and no marker in any run: GitHub's own answer that no attempt got as far as the upload, so it uploads;
- a marker but no id: the upload may or may not have gone through (the Portal answered anything but a 200 or 201 with a
  deployment id: a 4xx, a 429, a 5xx, no answer, or the job stopped between the two), and the job stops until someone
  looks. The upload is sent at most once for a marker and never again on any answer, a 429 included. Its error says how: on
  central.sonatype.com, Publish, Deployments, find the deployments named `fornax4j-<version>`. PUBLISHED: re-run, and
  the job finds it published. Still on its way (PUBLISHING, VALIDATED, VALIDATING, PENDING): wait, then re-run.
  FAILED: release the next patch version. None: delete the `central-deployment-<version>` artifact, then re-run.

The Portal's published:false alone is never "not there" for the upload: a deployment may be VALIDATING or PUBLISHING.
Nor would repo1's 404 help, as repo1 has nothing of a deployment until it is published. A deployment that FAILED is
not uploaded again: its errors are on the Portal's Deployments page, and the fix is the next patch version.

**`verify-central`** waits for repo1 to answer 200 for every file (`served`; `.github/scripts/central-files.sh` lists
them, the BOM first and each natives family's jars at its own `artifact.version`, #1257), then builds the sample, whose
builds resolve from repo1, run again for up to 20 minutes when they fail on a 429, a 5xx or an `org.fornax4j` file not
found yet. A file still a plain 404 at the end fails it; repo1 throttling to the end is couldn't tell: re-run it. A
deployment the Portal fails while validating it fails the publish job, which waits until it is validated; one that fails
after that (while PUBLISHING) never reaches repo1, so this job fails on its files, still 404s.

**The natives jars ride in the same bundle.** The engines', ONNX Runtime's and ffmpeg's jars at their own
`artifact.version` reach Central only inside a release's one deployment, so their "not there" follows the same rule:
the `*-central` jobs' `kept` step (`scripts/natives-central.sh <natives> kept`) asks GitHub for the artifacts
`central-deployment-<release version>` (and, for the engines', `central-deployment-<artifact.version>`, the release
that first published them), and `check` builds them only when repo1 answers a plain 404 for each and no run kept
either. A kept one stops the job, couldn't tell, with what to look at on the Portal's Deployments: wait for PUBLISHED,
or, for FAILED or none, delete those artifacts and re-run.

**Pointing it elsewhere.** `CENTRAL_PORTAL_URL`, `REPO1_URL` and `GITHUB_API_URL` replace the Portal, repo1 and the
GitHub API for `central-test.sh` and for a dry run started by hand (`CENTRAL_DRY_RUN=true` on a `workflow_dispatch`
run). A release, started by its tag, can't: on GitHub Actions, central.sh refuses any of them anywhere else
(`GITHUB_API_URL` but the runner's own `https://api.github.com`), and refuses `CENTRAL_DRY_RUN=true` there too. Every
host must be https, but `http://127.0.0.1:<port>` in such a dry run: the fake Portal (below), a stub in the same job.
(Not a self-signed certificate for 127.0.0.1: curl would trust it only through a CA setting, which central.sh's clean
re-exec drops on purpose, or a CA put into the runner's trust store for the whole job. The loopback exception is one
check a release can't reach, since a release can't set a host at all, and it adds no setting.) In such a dry run
the intent and id artifacts are `dryrun-<run id>-central-deployment-<version>[-id]`, and state-fetch looks for those
alone: a dry run's marker never blocks a release, nor a release's a dry run. And a dry run uploads to
`http://127.0.0.1[:<port>]` alone.

**The fake-Portal harness** ([#1126](https://github.com/liberation-data/fornax4j/issues/1126)) lives on the branch
`central-dryrun-harness`, kept for good: never delete it. Main's `release.yml` has no fake-Portal steps, so the file
that holds the real secrets carries no fake-mode logic; on that branch, a `fake_portal` input runs the whole release
workflow as a dry run, Maven Central steps included, against a stub on 127.0.0.1 (`.github/scripts/fake-central.py`,
playing the Portal, repo1 and GitHub's artifacts API), with central.sh's dry-run support above and no secret, and a
`fake-portal-verdict` job checks the outcome. **When central.sh or the Central steps of `release.yml` change**, rebase
the branch onto main, push it (`git push --force-with-lease`), and dispatch all five scenarios, with `<version>` the
changelog's top version:

```
gh workflow run release.yml --ref central-dryrun-harness -f dry_run=true -f version=<version> -f fake_portal=throttle
gh workflow run release.yml --ref central-dryrun-harness -f dry_run=true -f version=<version> -f fake_portal=post-5xx
gh workflow run release.yml --ref central-dryrun-harness -f dry_run=true -f version=<version> -f fake_portal=stall
gh workflow run release.yml --ref central-dryrun-harness -f dry_run=true -f version=<version> -f fake_portal=garbage
gh workflow run release.yml --ref central-dryrun-harness -f dry_run=true -f version=<version> -f fake_portal=happy
```

Once post-5xx's run ends, `gh run rerun <run id> --failed` for its attempt 2. Read each run's logs (each Central step's
answer and the stub's requests), not only the verdict. Each must show:

| `fake_portal` | the stub | must show |
|---|---|---|
| `throttle` | 429 to every Portal and repo1 request | every Portal and repo1 step can't tell; publish fails at prepare, before any POST |
| `post-5xx` | as `happy`, but the upload: read whole, then 502 | one POST, publish can't tell with the intent-without-id guidance, nothing sent again; the re-run's prepare finds the intent and stops, no POST |
| `stall` | takes the connection and never answers | as throttle, each step ending by itself within its `timeout-minutes`, and each job's stub holding a request until its client hung up |
| `garbage` | 200 with a body that isn't JSON or has the wrong types; repo1 answers bytes that aren't HTTP | can't tell, as throttle |
| `happy` | not published until the upload; then VALIDATING, PUBLISHING, PUBLISHED, and repo1 serves all | prepare absent, one POST, publishing; verify-central served |

**The latest release only.** In the same commit, every `org.fornax4j` artifact there keeps only the versions the new
BOM names, and the release's own: a natives jar an earlier release published stays while the BOM names it. Central
keeps the whole history. The site is capped at 1 GB; the push fails past 900 MB. A pre-release (not x.y.z), or a
release older than the one there (a late re-run, or a fix to an earlier line), is published to Central alone.

**When Central fails a deployment the repository already took,** the next patch release prunes that version, but not
the jars at their own version (the engines', ONNX Runtime's, ffmpeg's) that the failed release built: Central doesn't
have them, so the next release builds and signs them again, other bytes under the same version, and `maven-mirror.sh`
refuses them. Delete those version folders from liberation-data/maven by hand before releasing again.

**The token** is the `release` environment's secret `FORNAX_MAVEN_TOKEN`: fine-grained, liberation-data/maven only,
Contents read and write. It expires on 2027-12-15: renew it before then, or the release stops at this step.

### The Central Portal token

`CENTRAL_PORTAL_USERNAME` and `CENTRAL_PORTAL_PASSWORD`, a Portal user token, are secrets of the `release` environment
and nowhere else ([#1170](https://github.com/liberation-data/fornax4j/issues/1170)): only the publish job, once a
maintainer approves it, can read them. CI's `secrets-scope.py` fails a pull request in which any other job reads
them, or the publish job reads them, or the signing key, other than as an `env:` value written exactly
`${{ needs.version.outputs.dry_run != 'true' && secrets.<NAME> || '' }}`, on the same condition as its
`environment:` expression, so a dry run gets them empty even while a repository copy exists (a copy put back by `gh secret set`
without `--env`, say). It catches a mistake, and is no boundary against a change written to get past it, as a pull request can change
the check too: the boundary is the environment itself, its branch policy (main and `v*` tags) and its required
reviewer. A dry run skips the environment, so it never has the token and can't show that it works.

**Check it** after putting a new token (or any secret) into the environment, before the release that needs it:
`gh workflow run portal-token-check.yml --ref main`, then approve it in `release`. It checks that each secret the
publish job reads is set, then asks the Portal one authenticated, read-only question: whether `fornax-core` at the
changelog's top version is published. Yes or no is the Portal accepting the token; nothing is uploaded. Then it signs
a throwaway file with the minisign key and checks it against `fornax4j-release.pub` ([above](#our-own-repository)). Anything else
fails it: an answer of 401 or 403 is a refused token, and a 429 or 5xx is the Portal unable to answer (run it again).

**Moving a secret into the environment.** An environment secret wins over a repository secret of the same name, so
while both are there the release and the check use the environment's. Put the secret into the environment, see that
the environment holds the name (`gh api repos/liberation-data/fornax4j/environments/release/secrets --jq
'.secrets[].name'`), run the check, and only then delete the repository's copy. Each secret moved gets a line in
`secrets-scope.py`'s list and in the check's first step.

`maven-mirror.sh` is a parameterised copy of drivine4j's. Once both have run cleanly through a release or two, the
proven one moves to a small shared repository that each project pins by tag.

## The engines' natives jars

`org.fornax4j:fornax-natives-<os>-<arch>-<backend>` (for `linux-x86_64-vulkan` and `macos-aarch64-metal`, and
`windows-x86_64-vulkan` and `windows-x86_64-cpu` once `platforms` lists them, below) hold the
engines' libraries that `native/build.sh` builds: llama.cpp, stable-diffusion.cpp, acestep.cpp, yue2.cpp, whisper.cpp
and stems.cpp, each one self-contained library, packed as `natives.tar.xz` with the `natives.sha256` list that unpacking
checks them by ([#795](https://github.com/liberation-data/fornax4j/issues/795)).

They are published as ONNX Runtime's and ffmpeg's are, at `artifact.version` in `native/natives.properties`, and only
when Maven Central hasn't got it. Here `artifact.version` is the Fornax4j release that first published those natives,
such as `0.4.4`, so a release whose native sources didn't change reuses the last one's jars, and uploads about 7 MB
rather than 100. The selector POM `fornax-natives` and the BOM stay at Fornax4j's version and name the jars at
`artifact.version`; a SNAPSHOT build keeps them at its own. The release's `natives-central` job runs
`scripts/natives-central.sh natives check`, which decides as `onnxruntime-central` does: Central has none of them, and
the release builds them (the `natives` jobs, then the Metal smoke test) and publishes them, printing the
`artifact.sha256.<platform>` lines to record in `natives.properties`; Central has all of them, each the jar pinned
there, and the release skips `natives` and `metal-smoke` and takes them (`-Pfornax.natives.central=true`); anything else
stops it. A pin is the SHA-256 of the jar's `natives.sha256`.

**Windows' jars** are built by `windows.yml`, the workflow that tests the DLLs on every pull request that touches them:
the release's `natives-windows` job calls it for each `windows-x86_64-<backend>` that `platforms` in
`native/natives.properties` lists, and it builds them on `windows-latest` in MSYS2's UCRT64 shell from the release's
checkout, checks each DLL's imports and exports, packs the natives jar and loads every DLL from it, and generates text
on each backend (Vulkan on Mesa's lavapipe) before it uploads `natives-windows-x86_64-<backend>`. From there they go
through what the other natives jars do: the stamp, signing, the pins and `natives-central.sh`. The selector POM
`fornax-natives` names one jar per OS and arch, the backend fornax-core prefers, so on Windows the Vulkan one; an app
that wants the CPU build names `fornax-natives-windows-x86_64-cpu` itself. `platforms` doesn't list them until a model
has run on a real Windows GPU ([#137](https://github.com/liberation-data/fornax4j/issues/137)), and until then the
release builds no Windows natives. Listing them is the switch: the inputs hash covers `platforms`, so the build then
asks for the new `artifact.inputs`, and `artifact.version` moves to the release in progress if Central has the current
one already (Central has no Windows jar at it, so `natives-central.sh` would stop the release otherwise). Before that
pull request merges, a dry run on its branch (step 3) must pass with the `natives-windows` jobs in it. The two jars
add about 45 MB to a release that publishes the natives (about 35 MB Vulkan, 10 MB CPU, estimated from the DLLs'
size and the Linux jar's packing; `windows.yml` prints each jar's size), and nothing to one that reuses them.

**Each jar is stamped** with its version and the inputs hash, in `org/fornax4j/natives/<platform>/SOURCE.txt`, and
fornax-core is built knowing the hash its engines bind to. Loading from a natives jar whose stamp has another hash, or
none (0.4.3's and earlier), fails with a message naming both versions: one built from other sources may not export the
functions this fornax-core calls. Libraries from a folder (`fornax.library.path`, `FORNAX_LIBRARY_PATH`) aren't checked.

**Changing the native sources** (`native/build.sh`, `native/winpthreads.sh`, `engines.properties`, `exports.map`, the
headers in `native/`, the patches in `native/patches/`, or a module's shim in `fornax-*/native/`): every build fails
until `artifact.inputs` in `natives.properties` is the hash of the new inputs, and its message gives the hash. The
first such change in a release's cycle also sets `artifact.version` to that release (the message says so) and deletes
the `artifact.sha256` lines; later ones in the same cycle change only `artifact.inputs`, since nothing on Central is
built from them yet.
`native/ffmpeg/` and `native/onnxruntime/` are their own jars' inputs, and `native/test/` is in no library.

## The docs zip

Each release attaches `fornax4j-docs-<version>.zip`: the docs pages of fornax4j.org (`website/src/content/docs/docs/`)
at that tag, as plain Markdown. Beside it is `fornax4j-docs-<version>.md`, every page in one file (the text of
`/llms-full.txt`, with the version and commit in its head), for attaching to an assistant. Their sha256s are in the
release's `SHA256SUMS` and in `fornax4j-docs-<version>.zip.sha256` and `fornax4j-docs-<version>.md.sha256`
(`sha256sum`'s lines, which `sha256sum -c` checks). The release workflow's `docs` job builds both with
`website/scripts/docs-markdown.ts`, the generator that makes the site's `/llms.txt` and `/llms-full.txt`; the Website
workflow builds them on every pull request that touches `website/`, and fails on a page it can't flatten.

The site serves a release's own two at fixed paths, `/docs.zip` and `/fornax4j-docs.md`, offered with `/llms.txt` at
`/docs/download/`. Its build takes them from the release whose tag it took the docs pages from: the newest release by
version (not a draft or pre-release) that has its docs zip, single file and their `.sha256` files, picked from GitHub's
list of releases by `newestWithDocs` (`website/src/lib/docs-release.ts`). `website/scripts/docs-from-release.sh` picks
with it, and a pull request's build, which skips that script, picks the same release; when that isn't the newest
release, the build says so in one line naming both. The release workflow attaches the zip and the single file only
once Maven Central serves the release (`docs-assets`, after `verify-central`), then starts the Website workflow, so the
site's docs are always a release on Central. The build checks each against the release's `SHA256SUMS` and its
`.sha256`, and fails unless the zip's `index.json` names that release; for a release from before the single file (0.4.2
and earlier, taken only when the script is given its tag) it makes `fornax4j-docs.md` from the zip's pages, so both are
exactly that release's docs. Its build fails if GitHub can't be reached, or no release has its docs (or the release it
was given has no docs zip); only `npm run dev`, away from CI, falls back to the
working tree's pages, labelled an unreleased build. `/llms.txt` and `/llms-full.txt` are different: they are the site's
current pages, which on fornax4j.org are the latest release's tag's (`website/scripts/docs-from-release.sh`, which lists
what the docs are), and mark the pages the sidebar badges Next (`src/sidebar.mjs`, which comes with the docs) as the
next release's, in llms.txt's line and under the page's title in llms-full.txt; a pull request's build marks main's that
way. The freeze (step 1) takes every Next badge off, and the build warns about a Next page the latest release already
holds. `npm test` also fails unless the docs' `org.fornax4j:fornax-*` coordinates (not the engines', ONNX Runtime's or
ffmpeg's platform jars, which have a version of their own) name one released version, and unless the docs pages and
`src/data/*.json` name no release but the changelog's top heading, except as history, and say Next with no released
version (the freeze, step 1). On fornax4j.org's build the docs and `CHANGELOG.md` are both the tag's
(`docs-from-release.sh`), so main's next freeze doesn't fail it before that release has its docs. A
`<!-- version-history -->` or `{/* version-history */}` marker that says a line is history is a comment, left out of
the zip, the single file and `/llms-full.txt`; inside a code block it would show, so the check refuses one there.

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
