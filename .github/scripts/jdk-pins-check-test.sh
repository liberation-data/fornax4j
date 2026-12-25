#!/usr/bin/env bash
# jdk-pins-check.py on the repository's own pins, workflows and actions, then on stand-ins: a good set passes, and each
# way a pin or a workflow can be wrong fails, naming the problem. The pins: a platform a job runs on unpinned, a pin
# nothing uses, a pin twice, a malformed line, a URL that isn't its build's. The allowlist: setup-java in any case or in
# another local action, an action not in INPUTS (setup-graalvm), a docker:// step, a container (eclipse-temurin,
# gradle:jdk25, an ordinary image), a service, a reusable workflow outside .github/workflows, a local action outside
# .github/actions, missing or not composite; a custom shell, in a step, a job's or workflow's defaults or a matrix. The
# inputs: one not in INPUTS (another server, submodules, a mirror, run-id), a key in another case or given twice, a
# with: that isn't a mapping, another repository or ref, a path to the tool cache, the workspace itself, .git, .github
# or .gitmodules in any case, not ASCII, a Windows short name, outside the workspace, with .. (in a ! line too, outside
# a cache's path), through a matrix (one with a line break too) or an expression; setup-java in setup-jdk with another
# file; and every allowed form passes.
# Triggers: pull_request_target, workflow_run. env: BASH_ENV, JAVA_HOME_*, INPUT_* and the rest, in any case and at
# each level; empty ones pass. setup-jdk: no version, last in its job too, spelled as another path;
# a runner it can't place (a refused label, a list, a matrix it can't read). The tripwire: apt, sdkman, curl from
# adoptium, default-jdk, an msys2 install: list. Read as YAML: flow-style steps, a quoted uses: with a comment, a
# commented job key, CRLF, a matrix's lists, exclude and include; and a name, a description or a run: that only mentions
# Temurin passes. A pins file or workflow that isn't UTF-8, or a workflow of the wrong shape, fails with a message, not
# a traceback; a .YML workflow is read.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
trap 'rm -rf "${d:?}"' EXIT
bad() { echo "FAILED: $*"; exit 1; }
# expect <exit> <text>: jdk-pins-check.py on $d/pins.txt and $d/wf (its actions: $d/actions), its output in $out
expect() {
  local want=$1 text=$2 got=0
  out=$(python3 -I "$here/jdk-pins-check.py" "$d/pins.txt" "$d/wf" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || bad "expected $want and '$text', got $got: $out"
}
# job <jobs yaml>: b.yml, beside the good a.yml, holding these jobs
job() { printf 'on: push\njobs:\n%s\n' "$1" > "$d/wf/b.yml"; }
# action <name> <steps yaml>: a composite local action in $d/actions/<name>
action() { mkdir -p "$d/actions/$1"; printf 'name: %s\nruns:\n  using: composite\n  steps:\n%s\n' "$1" "$2" > "$d/actions/$1/action.yml"; }

# the repository's own
python3 -I "$here/jdk-pins-check.py" > /dev/null || bad "the repository's pins and workflows: $(python3 -I "$here/jdk-pins-check.py" 2>&1)"

sha=$(printf '%064d' 0 | tr 0 a)
u25=https://example.invalid/jdk-25.0.1%2B8/OpenJDK25U-jdk
u22=https://example.invalid/jdk-22.0.2%2B9/OpenJDK22U-jdk
good_pins() {
  cat > "$d/pins.txt" <<EOF
# a comment, and a blank line

25 linux-x64 25.0.1+8 $sha ${u25}_x64_linux_hotspot_25.0.1_8.tar.gz
25 linux-aarch64 25.0.1+8 $sha ${u25}_aarch64_linux_hotspot_25.0.1_8.tar.gz
25 mac-aarch64 25.0.1+8 $sha ${u25}_aarch64_mac_hotspot_25.0.1_8.tar.gz
25 windows-x64 25.0.1+8 $sha ${u25}_x64_windows_hotspot_25.0.1_8.zip
22 linux-x64 22.0.2+9 $sha ${u22}_x64_linux_hotspot_22.0.2_9.tar.gz
EOF
}
good_wf() {
  rm -rf "$d/wf" "$d/actions"; mkdir "$d/wf"
  cat > "$d/wf/a.yml" <<'EOF'
name: a
on: push
jobs:
  build:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v7
      # 22 then 25
      - uses: ./.github/actions/setup-jdk
        with:
          version: 22 # the tests'
      - uses: ./.github/actions/setup-jdk
        with:
          version: '25'
      - uses: gradle/actions/setup-gradle@v6
  matrixed:
    name: Build (${{ matrix.platform }})
    runs-on: ${{ matrix.runner }}
    strategy:
      matrix:
        include:
          - { platform: linux-aarch64, runner: ubuntu-24.04-arm }
          # - { platform: macos-x86_64, runner: macos-13 }
          - platform: windows
            runner: windows-latest
    steps:
      - name: Set up Java
        uses: ./.github/actions/setup-jdk
        with:
          version: 25
          cache: maven
      - run: 'echo "runner: not-a-runner"'
  mac:
    runs-on: macos-15
    steps:
      - uses: ./.github/actions/setup-jdk
        with:
          version: 25
  nojava:
    runs-on: self-hosted
    steps:
      - run: true
  called:
    uses: ./.github/workflows/c.yml
EOF
}

good_pins; good_wf
expect 0 "5 pins, each used"
# ... with CRLF line ends, as a Windows checkout may have them
sed -i 's/$/\r/' "$d/pins.txt" "$d/wf/a.yml"
expect 0 "5 pins, each used"

# a platform a job runs on, unpinned
good_pins; good_wf
sed -i '/linux-aarch64/d' "$d/pins.txt"
expect 1 "a.yml: job matrixed needs JDK 25 for linux-aarch64 (ubuntu-24.04-arm), not pinned in pins.txt"
# ... and a major nothing pins
good_wf; good_pins
sed -i 's/version: 22/version: 21/' "$d/wf/a.yml"
expect 1 "a.yml: job build needs JDK 21 for linux-x64 (ubuntu-24.04), not pinned"
# a pin nothing uses
good_wf; good_pins
echo "25 windows-aarch64 25.0.1+8 $sha ${u25}_aarch64_windows_hotspot_25.0.1_8.zip" >> "$d/pins.txt"
expect 1 "JDK 25 for windows-aarch64 is pinned, but no workflow's setup-jdk step runs on it"
# a pin twice
good_pins
echo "22 linux-x64 22.0.2+9 $sha ${u22}_x64_linux_hotspot_22.0.2_9.tar.gz" >> "$d/pins.txt"
expect 1 "pins.txt:8: JDK 22 for linux-x64 is pinned twice"

# malformed lines, each named
bad_line() {   # <line> <text>
  good_pins; echo "$1" >> "$d/pins.txt"; expect 1 "$2"
  [[ $out == *"pins.txt:8: "* ]] || bad "not named by its line: $out"
}
bad_line "25 linux-x64 25.0.1+8 $sha" "not <major> <platform> <build> <sha256> <url>"
bad_line "25 linux-x64 25.0.1+8 $sha ${u25}_x64_linux_hotspot_25.0.1_8.tar.gz extra" "not <major> <platform> <build> <sha256> <url>"
bad_line "x 1 2 3 4" "major 'x' is not a number"
bad_line "25 linux-riscv64 25.0.1+8 $sha ${u25}_riscv64_linux_hotspot_25.0.1_8.tar.gz" "unknown platform 'linux-riscv64'"
bad_line "25 linux-x64 22.0.2+9 $sha ${u22}_x64_linux_hotspot_22.0.2_9.tar.gz" "build '22.0.2+9' is not a JDK 25 build"
bad_line "25 linux-x64 25.0.1 $sha ${u25}_x64_linux_hotspot_25.0.1.tar.gz" "build '25.0.1' is not a JDK 25 build"
bad_line "25 linux-x64 25.0.1+8 ${sha^^} ${u25}_x64_linux_hotspot_25.0.1_8.tar.gz" "is not a SHA-256"
bad_line "25 linux-x64 25.0.1+8 ${sha:1} ${u25}_x64_linux_hotspot_25.0.1_8.tar.gz" "is not a SHA-256"
bad_line "25 linux-x64 25.0.1+8 $sha http://example.invalid/OpenJDK25U-jdk_x64_linux_hotspot_25.0.1_8.tar.gz" "the URL is not an https .tar.gz"
bad_line "25 windows-x64 25.0.1+8 $sha ${u25}_x64_windows_hotspot_25.0.1_8.tar.gz" "the URL is not an https .zip"
bad_line "25 linux-x64 25.0.1+8 $sha ${u25}_x64_linux_hotspot_25.0.2_7.tar.gz" "the URL's file isn't build 25.0.1+8's"
# a pins file that isn't UTF-8 fails with a message, not a traceback
good_pins; printf '\xff\n' >> "$d/pins.txt"
expect 1 "pins.txt: can't read it"
[[ $out != *Traceback* ]] || bad "a traceback: $out"

# a workflow it can't read, or one of the wrong shape, fails with a message, not a traceback
good_pins; good_wf
x=$'on: push\njobs:\n  x: {runs-on: ubuntu-24.04, steps: '
for w in '' $'\xff' '- a' 'on: push' $'on: push\njobs: [a]' "${x}run}" "${x}[3]}" "${x}[{uses: 5}]}"; do
  printf '%s\n' "$w" > "$d/wf/b.yml"
  expect 1 "b.yml"
  [[ $out != *Traceback* ]] || bad "a traceback: $out"
done
# ... and a workflow file whose extension is in upper case is read too
job $'  x:\n    runs-on: ubuntu-24.04\n    container: eclipse-temurin:25\n    steps:\n      - run: true'
mv "$d/wf/b.yml" "$d/wf/b.YML"
expect 1 "b.YML: job x runs in a container"
rm "$d/wf/b.YML"

# setup-java used directly, in any case
good_pins; good_wf
job $'  direct:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: actions/setup-java@v6\n        with:\n          distribution: temurin\n          java-version: 25'
expect 1 "b.yml: job direct, step 1 uses actions/setup-java directly: use ./.github/actions/setup-jdk"
sed -i 's|actions/setup-java@v6|Actions/Setup-Java@v6|' "$d/wf/b.yml"
expect 1 "b.yml: job direct, step 1 uses actions/setup-java directly"
# ... in flow style
job $'  direct:\n    runs-on: ubuntu-24.04\n    steps: [{uses: actions/setup-java@v6, with: {distribution: temurin}}]'
expect 1 "b.yml: job direct, step 1 uses actions/setup-java directly"
# an action not on the list: setup-graalvm, or any other
for a in graalvm/setup-graalvm@v1 actions/github-script@v8 'gradle/actions/wrapper-validation@v6'; do
  job "  other:
    runs-on: ubuntu-24.04
    steps:
      - name: x
        uses: $a"
  expect 1 "b.yml: job other, step x: $a: not on the list of actions that get no JDK; if it gets none, add it to INPUTS in a reviewed change"
done
job $'  other:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: actions/checkout'
expect 1 "actions/checkout: not owner/repo[/path]@ref"
# a Docker image, as a step, a container (a JDK image or any other) or a service
job $'  other:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: docker://ibm-semeru-runtimes:open-25-jdk'
expect 1 "b.yml: job other, step 1: docker://ibm-semeru-runtimes:open-25-jdk: a Docker image can hold any JDK"
job $'  other:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: docker://alpine:3'
expect 1 "docker://alpine:3: a Docker image can hold any JDK"
for c in eclipse-temurin:25 gradle:9-jdk25 ubuntu:24.04 $'\n      image: example/builder\n      options: --cpus 2'; do
  job "  other:
    runs-on: ubuntu-24.04
    container: $c
    steps:
      - run: true"
  expect 1 "b.yml: job other runs in a container, whose image can hold any JDK"
done
job $'  other:\n    runs-on: ubuntu-24.04\n    services:\n      db:\n        image: postgres:17\n    steps:\n      - run: true'
expect 1 "b.yml: job other has services:, whose images can hold any JDK"
# a reusable workflow from outside the repository or .github/workflows; ./.github/workflows/ ones pass (a.yml's called)
job $'  remote:\n    uses: octo-org/ci/.github/workflows/java.yml@v1'
expect 1 "b.yml: job remote calls 'octo-org/ci/.github/workflows/java.yml@v1', a reusable workflow this check doesn't read"
# ... or one in the repository but not in the workflows dir this check reads
for w in ./.github/workflows/../../tools/java.yml ./.github/workflows/sub/java.yml; do
  job "  local:
    uses: $w"
  expect 1 "b.yml: job local calls '$w', a reusable workflow this check doesn't read"
done

# the inputs an allowed action or setup-jdk may take (INPUTS), read as GitHub reads the keys (any case, a space as _)
# uses <action> [<with: line>...]: b.yml's job other, one step using the action with these inputs
uses() {
  local a=$1 w="" l; shift
  if (($#)); then w=$'\n        with:'; for l in "$@"; do w+=$'\n          '"$l"; done; fi
  job "  other:
    runs-on: ubuntu-24.04
    strategy:
      matrix:
        include:
          - { dir: linux-x86_64-vulkan, up: ../.., gh: .GitHub/actions, nl: \"x\\n.github/actions\" }
    steps:
      - uses: $a$w"
}
co=actions/checkout@v7
unlisted="isn't in INPUTS. Add it in a reviewed change (.github/scripts/jdk-pins-check.py) only if it fetches nothing from outside this repository and the commit under check, and writes nothing under .git, .github or the tool cache."
# ... another repository's files, another commit, another server, submodules, another mirror, a download from elsewhere
uses $co 'repository: octo-org/jdk'
expect 1 "b.yml: job other, step 1: actions/checkout: with: repository 'octo-org/jdk' isn't '\${{ github.repository }}'"
uses $co 'REPOSITORY: evil/x'
expect 1 "step 1: actions/checkout: with: REPOSITORY 'evil/x' isn't '\${{ github.repository }}'"
uses $co 'ref: other-branch'
expect 1 "actions/checkout: with: ref 'other-branch' isn't '\${{ github.sha }}' or '\${{ github.event.pull_request.head.sha }}'"
uses $co 'Ref: ${{ github.head_ref }}'
expect 1 "actions/checkout: with: Ref '\${{ github.head_ref }}' isn't"
uses $co 'github-server-url: https://git.example.invalid'
expect 1 "step 1: actions/checkout: with: github-server-url $unlisted"
uses $co 'submodules: recursive'
expect 1 "actions/checkout: with: submodules $unlisted"
uses $co 'fetch depth: 0'
expect 1 "actions/checkout: with: fetch depth $unlisted"
uses actions/download-artifact@v8 'repository: octo-org/jdk' 'run-id: 1'
expect 1 "actions/download-artifact: with: repository $unlisted"
[[ $out == *"with: run-id $unlisted"* ]] || bad "run-id: $out"
uses actions/setup-node@v6 'node-version: 24' 'mirror: https://nodejs.example.invalid'
expect 1 "actions/setup-node: with: mirror $unlisted"
uses actions/setup-node@v6 'node-version: lts/*'
expect 1 "actions/setup-node: with: node-version 'lts/*' isn't a number"
uses actions/upload-artifact@v6 'name: x' 'path: out' 'overwrite: true'
expect 1 "actions/upload-artifact: with: overwrite $unlisted"
uses actions/deploy-pages@v5 'token: x'
expect 1 "actions/deploy-pages: with: token $unlisted"
uses gradle/actions/setup-gradle@v6 'gradle-version: 9.2'
expect 1 "gradle/actions/setup-gradle: with: gradle-version $unlisted"
uses ./.github/actions/setup-jdk 'version: 25' 'cache: zulu'
expect 1 "./.github/actions/setup-jdk: with: cache 'zulu' isn't 'maven' or 'gradle' or empty"
uses ./.github/actions/setup-jdk 'version: 25' 'jdk-file: /tmp/jdk.tar.gz'
expect 1 "./.github/actions/setup-jdk: with: jdk-file $unlisted"
# ... two keys GitHub reads as one, a with: that isn't a mapping, a value that isn't text
uses $co 'ref: ${{ github.sha }}' 'REF: other-branch'
expect 1 "actions/checkout: with: REF is given twice (keys match in any case)"
uses $co 'fetch-depth: 0' 'Fetch-Depth: 1'
expect 1 "actions/checkout: with: Fetch-Depth is given twice"
for w in '[repository, evil/x]' "'repository=evil/x'"; do
  job "  other:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v7
        with: $w"
  expect 1 "b.yml: job other, step 1: actions/checkout: with: isn't a mapping"
done
uses $co 'persist-credentials: [false]'
expect 1 "actions/checkout: with: persist-credentials isn't text"
uses gradle/actions/setup-gradle@v6 'cache-read-only: yes please'
expect 1 "gradle/actions/setup-gradle: with: cache-read-only 'yes please' isn't true or false"
# ... a path a step writes to: the tool cache, the workspace itself, .github in any case, outside the workspace, ..
for p in '${{ runner.tool_cache }}/Java_jdkfile/25.0.1/x64' '${{ env.RUNNER_TOOL_CACHE }}/x'; do
  for a in actions/cache@v5 actions/cache/restore@v5; do
    uses $a "path: $p" 'key: k'
    expect 1 "with: path: '$p' is an expression this check doesn't resolve"
  done
done
uses actions/cache@v5 'path: |' '  ~/.gradle/caches' '  /opt/hostedtoolcache/Java_jdkfile' 'key: k'
expect 1 "actions/cache: with: path: '/opt/hostedtoolcache/Java_jdkfile' is outside the workspace"
for p in . ./ 'a/..' .github .github/actions/setup-jdk ./.github/workflows .GitHub/actions .GITHUB '.github./x' \
    .git/hooks .GIT/hooks .git .gitmodules; do
  uses $co "path: '$p'"
  expect 1 "actions/checkout: with: path: '$p' is "
  [[ $out == *"the workspace itself"* || $out == *"under .git or .github"* || $out == *"a .. segment"* ]] || bad "$p: $out"
done
# shellcheck disable=SC2088 # a literal ~, as a workflow writes it
for p in /tmp/jdk 'C:\hostedtoolcache' '~/.m2' '~/.gradle/../x' 'a/../b' '${{ runner.temp }}/../work/x' \
    '~/.cache/huggingface/../../.m2' 'build/native/${{ matrix.up }}/x' '${{ matrix.gh }}' '.git*/actions' \
    '${{ runner.temp }}/' 'a\..\.github' './.\.github' $'.g\u0131thub/actions' 'GITHUB~1/actions'; do
  uses actions/download-artifact@v8 "path: '$p'"
  expect 1 "actions/download-artifact: with: path: '"
done
# ... a matrix value with a line break: the action reads two paths
uses actions/cache@v5 'path: build/${{ matrix.nl }}' 'key: k'
expect 1 "actions/cache: with: path: '.github/actions' is under .git or .github"
# ... a ! line is an exclude only in actions/cache's path: download-artifact and checkout read the whole value as one
# path, which a ! line's .. can take out of the workspace
uses actions/download-artifact@v8 'path: "a\n!x/../../../../opt/hostedtoolcache"'
expect 1 "actions/download-artifact: with: path: '!x/../../../../opt/hostedtoolcache' is a .. segment"
uses $co 'path: "src\n!x/../../.github"'
expect 1 "actions/checkout: with: path: '!x/../../.github' is a .. segment"
uses actions/cache/save@v5 'path: build/${{ matrix.missing }}' 'key: k'
expect 1 "actions/cache/save: with: path: can't read build/\${{ matrix.missing }}, whose value isn't one path in every combination (None)"
uses actions/cache@v5 "path: ''" 'key: k'
expect 1 "actions/cache: with: path names no path"
uses actions/setup-node@v6 'cache-dependency-path: ../package-lock.json'
expect 1 "actions/setup-node: with: cache-dependency-path: '../package-lock.json' is a .. segment"
# ... a path in a local action can't use the matrix
action other $'    - uses: actions/cache@v5\n      with:\n        path: build/${{ matrix.dir }}\n        key: k'
job $'  via:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: ./.github/actions/other'
expect 1 "other/action.yml, step 1: actions/cache: with: path: can't read build/\${{ matrix.dir }}, with no matrix this can read"
rm -rf "$d/actions/other"
# ... and every allowed form passes
job $'  other:
    runs-on: ${{ matrix.runner }}
    strategy:
      matrix:
        runner: [ubuntu-24.04]
        dir: [linux-x86_64-vulkan, macos-arm64-metal]
    steps:
      - uses: actions/checkout@v7
        with:
          repository: ${{ github.repository }}
          ref: ${{ github.sha }}
          path: src/fornax
          fetch-depth: 0
          persist-credentials: false
      - uses: actions/checkout@v7
        with: { ref: "${{github.event.pull_request.head.sha}}", fetch-depth: 2, persist-credentials: False }
      - uses: actions/download-artifact@v8
        with:
          name: natives-${{ matrix.dir }}
          pattern: ffmpeg-*
          path: ${{ runner.temp }}/bundle
          merge-multiple: true
      - uses: actions/download-artifact@v8
        with: { name: x, path: build\\native\\x }
      - uses: actions/cache@v5
        with:
          path: |
            ~/.gradle/caches/modules-2
            ~/.gradle/wrapper/dists
            ${{ runner.temp }}/m2
            ~/.cache/huggingface/hub/models--Qwen--Qwen3-0.6B-GGUF
            !~/.gradle/caches/modules-2/*.lock
            build/native/${{ matrix.dir }}
            out
          key: m2-${{ hashFiles(\'**/*.gradle\') }}
          restore-keys: |
            m2-
      - uses: actions/cache/restore@v5
        with:
          path: ${{ runner.temp }}/m2
          key: ${{ steps.key.outputs.key }}
          restore-keys: release-deps-
          lookup-only: true
          fail-on-cache-miss: TRUE
      - uses: actions/cache/save@v5
        with: { path: "~/.gradle/caches/modules-2", key: k }
      - uses: actions/upload-artifact@v6
        with:
          name: logs-${{ matrix.dir }}
          path: /anything/*.log
          if-no-files-found: error
          retention-days: 7
      - uses: actions/upload-pages-artifact@v4
        with: { path: website/dist }
      - uses: actions/deploy-pages@v5
      - uses: actions/setup-node@v6
        with:
          node-version: 24
          cache: npm
          cache-dependency-path: website/package-lock.json
      - uses: gradle/actions/setup-gradle@v6
        with:
          cache-read-only: true
      - uses: msys2/setup-msys2@v2
        with: { msystem: UCRT64, update: true, install: make, pacboy: gcc:p }
      - uses: ./.github/actions/setup-jdk
        with:
          version: 25
          cache: maven
          cache-dependency-path: .github/metal-smoke/pom.xml
      - uses: ./.github/actions/setup-jdk
        with: { version: 25, cache: "" }'
expect 0 "5 pins, each used"
# ... setup-java in setup-jdk: only the pin step's file, as setup-jdk installs it; a hard-coded file fails
action setup-jdk $'    - uses: actions/setup-java@v6\n      with:\n        distribution: jdkfile\n        jdk-file: ${{ steps.pin.outputs.file }}\n        java-version: ${{steps.pin.outputs.build}}\n        cache: ${{ inputs.cache }}\n        cache-dependency-path: ${{ inputs.cache-dependency-path }}'
expect 0 "5 pins, each used"
sed -i 's|jdk-file: .*|jdk-file: /tmp/jdk-25.tar.gz|' "$d/actions/setup-jdk/action.yml"
expect 1 "setup-jdk/action.yml, step 1: actions/setup-java: with: jdk-file '/tmp/jdk-25.tar.gz' isn't '\${{ steps.pin.outputs.file }}'"
action setup-jdk $'    - uses: actions/setup-java@v6\n      with:\n        distribution: jdkfile\n        java-version: 25\n        jdk-file: ${{ inputs.file }}'
expect 1 "actions/setup-java: with: jdk-file '\${{ inputs.file }}' isn't"
[[ $out == *"with: java-version '25' isn't '\${{ steps.pin.outputs.build }}'"* ]] || bad "java-version: $out"
action setup-jdk $'    - uses: actions/setup-java@v6\n      with:\n        distribution: jdkfile\n        token: x'
expect 1 "actions/setup-java: with: token $unlisted"
rm -rf "$d/actions"

# triggers that run a fork's code with this repository's secrets
for on in 'pull_request_target' '[push, pull_request_target]' $'\n  workflow_run:\n    workflows: [ci]\n    types: [completed]'; do
  printf 'on: %s\njobs:\n  x:\n    runs-on: ubuntu-24.04\n    steps:\n      - run: true\n' "$on" > "$d/wf/b.yml"
  expect 1 "b.yml: on: "
  [[ $out == *"on: pull_request_target runs with this repository's secrets"* || $out == *"on: workflow_run runs"* ]] || bad "$on: $out"
done
printf 'on: { pull_request: {}, workflow_call: {}, workflow_dispatch: {} }\njobs:\n  x:\n    runs-on: ubuntu-24.04\n    steps:\n      - run: true\n' > "$d/wf/b.yml"
expect 0 "5 pins, each used"

# env: that changes how a shell, Node or the JVM starts, in a workflow, a job, a step, or a local action's step
printf 'on: push\nenv:\n  BASH_ENV: ./evil.sh\njobs:\n  x:\n    runs-on: ubuntu-24.04\n    steps:\n      - run: true\n' > "$d/wf/b.yml"
expect 1 "b.yml: env: BASH_ENV changes how a shell, Node or the JVM starts"
for e in 'java_home_25_x64: /opt/jdk' 'JAVA_HOME: /opt/jdk' 'NODE_OPTIONS: --require ./x.js' 'GRADLE_OPTS: -Dx=1' \
    'Path: /opt/jdk/bin' 'LD_PRELOAD: ./x.so' 'DYLD_INSERT_LIBRARIES: ./x.dylib' 'RUNNER_TOOL_CACHE: ./t' 'ENV: ./x' \
    'JAVA_TOOL_OPTIONS: -javaagent:x.jar' 'bash_env: 0' 'JDK_JAVA_OPTIONS: x' '_JAVA_OPTIONS: x' 'JDK_HOME: x' \
    'AGENT_TOOLSDIRECTORY: x' 'INPUT_MIRROR: https://nodejs.example.invalid' 'input_github-server-url: x' \
    'JAVA_OPTS: -javaagent:x.jar' 'MAVEN_OPTS: -javaagent:x.jar'; do
  job "  x:
    runs-on: ubuntu-24.04
    steps:
      - run: java -version
        env:
          $e"
  expect 1 "b.yml: job x, step 1: env: ${e%%:*} changes how a shell, Node or the JVM starts"
done
job $'  x:\n    runs-on: ubuntu-24.04\n    env: { GRADLE_OPTS: -Xmx4g }\n    steps:\n      - run: true'
expect 1 "b.yml: job x: env: GRADLE_OPTS changes"
job $'  x:\n    runs-on: ubuntu-24.04\n    env: ${{ fromJSON(inputs.env) }}\n    steps:\n      - run: true'
expect 1 "b.yml: job x: env: isn't a mapping this check can read"
action other $'    - run: true\n      shell: bash\n      env:\n        BASH_ENV: ./x.sh'
expect 1 "other/action.yml, step 1: env: BASH_ENV changes"
rm -rf "$d/actions"
# ... an empty one, and names that only contain one, pass
printf 'on: push\nenv:\n  BASH_ENV: ""\n  MY_PATH: x\n  PATHS: x\n  JAVA_VERSION: x\njobs:\n  x:\n    runs-on: ubuntu-24.04\n    env: { ENV_FILE: x }\n    steps:\n      - { run: true, env: { BASH_ENV: "", NODE_OPTIONS: } }\n' > "$d/wf/b.yml"
expect 0 "5 pins, each used"
# a shell other than the built-in ones and msys2's (a custom one can run each step in a container), in a step, a job's
# or a workflow's defaults, or a matrix's value; the built-in ones, and msys2 {0} through a matrix, pass
job $'  other:\n    runs-on: ubuntu-24.04\n    steps:\n      - run: java -version\n        shell: docker run --rm -v .:/w eclipse-temurin:25 sh {0}'
expect 1 "b.yml: job other, step 1: shell 'docker run --rm -v .:/w eclipse-temurin:25 sh {0}' isn't one this check knows"
job $'  other:\n    runs-on: ${{ matrix.runner }}\n    strategy:\n      matrix:\n        include:\n          - { runner: ubuntu-24.04, shell: bash }\n          - { runner: windows-latest, shell: \'msys2 {0}\' }\n          - { runner: macos-15, shell: \'podman run eclipse-temurin:25 sh {0}\' }\n    defaults:\n      run:\n        shell: ${{ matrix.shell }}\n    steps:\n      - run: java -version'
expect 1 "b.yml: job other: shell 'podman run eclipse-temurin:25 sh {0}' isn't one this check knows"
sed -i '/podman/d' "$d/wf/b.yml"
expect 0 "5 pins, each used"
printf 'defaults:\n  run:\n    shell: ${{ inputs.shell }}\n' >> "$d/wf/b.yml"
expect 1 "b.yml: shell '\${{ inputs.shell }}' isn't one this check knows"
job $'  other:\n    runs-on: windows-latest\n    defaults: { run: { shell: pwsh } }\n    steps:\n      - { run: x, shell: bash }\n      - { run: x, shell: sh }\n      - { run: x, shell: cmd }\n      - { run: x, shell: powershell }\n      - { run: x, shell: python }'
expect 0 "5 pins, each used"

# the tripwire: commands that install or download a JDK, in a run: or an allowed action's input
for other in 'sudo apt-get install -y openjdk-25-jdk' 'sdk install java 25-tem' \
    'curl -fLo j.tgz "https://api.adoptium.net/v3/binary/latest/25/ga/linux/x64/jdk/hotspot/normal/eclipse?a=1&b=2"' \
    'sudo apt-get update && sudo apt-get install -y default-jdk-headless' 'brew install --cask temurin@25' \
    'winget install EclipseAdoptium.Temurin.25.JDK' 'wget -q https://cdn.azul.com/zulu/bin/x.tar.gz'; do
  job "  other:
    runs-on: ubuntu-24.04
    steps:
      - run: |
          set -e
          $other"
  expect 1 "b.yml: job other, step 1 gets a JDK outside ./.github/actions/setup-jdk"
done
job $'  other:\n    runs-on: ubuntu-24.04\n    steps:\n      - run: sudo apt-get install -y \\\n          make \\\n          openjdk-25-jdk-headless'
expect 1 "step 1 gets a JDK outside ./.github/actions/setup-jdk (apt install of a JDK)"
job $'  other:\n    runs-on: windows-latest\n    steps:\n      - uses: msys2/setup-msys2@v2\n        with:\n          install: >-\n            make\n            mingw-w64-ucrt-x86_64-openjdk'
expect 1 "b.yml: job other, step 1: with: install gets a JDK outside ./.github/actions/setup-jdk"
# ... but a name, a description, a comment or a run: that only mentions Temurin passes
job "  named: # not on Temurin's own runners
    name: Built on a pinned Temurin (not apt-get install openjdk-25-jdk)
    runs-on: ubuntu-24.04
    steps:
      - name: Set up JDK 25 (Temurin, pinned; not actions/setup-java@v6)
        uses: ./.github/actions/setup-jdk # replaces actions/setup-java@v6 with distribution temurin
        with:
          version: 25 # was openjdk-25-jdk from apt
      - run: |
          # not: sudo apt-get install -y openjdk-25-jdk, nor curl from api.adoptium.net
          echo \"built on temurin, as apt would say openjdk\" # curl https://api.adoptium.net
          java -version 2>&1 | grep -i temurin"
expect 0 "5 pins, each used"
# ... and a job whose key has a comment is its own job: its runs-on isn't the one before's
job $'  a: # first\n    runs-on: windows-11-arm\n    steps:\n      - run: true\n  b: # second\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: ./.github/actions/setup-jdk\n        with:\n          version: 25\n  c: # third\n    runs-on: windows-11-arm\n    steps:\n      - run: true'
expect 0 "5 pins, each used"
rm "$d/wf/b.yml"

# local actions: setup-jdk alone may use setup-java, as jdkfile; another is checked by the same rules wherever it's used
action setup-jdk $'    - uses: actions/setup-java@v6\n      with:\n        distribution: jdkfile'
action other $'    # not actions/setup-java@v6\n    - run: true'
expect 0 "5 pins, each used"
printf 'name: Other (not Temurin)\ndescription: Uses no openjdk\nruns:\n  using: composite\n  steps:\n    - run: true # not actions/setup-java@v6\n' > "$d/actions/other/action.yml"
expect 0 "5 pins, each used"
printf '    - uses: actions/setup-java@v6\n' >> "$d/actions/other/action.yml"
expect 1 "other/action.yml, step 2 uses actions/setup-java directly: use ./.github/actions/setup-jdk"
action setup-jdk $'    - uses: actions/setup-java@v6\n      with:\n        distribution: temurin'
action other $'    - run: true'
expect 1 "setup-jdk/action.yml, step 1: actions/setup-java in setup-jdk must use distribution: jdkfile"
action setup-jdk $'    - uses: actions/setup-java@v6\n      with:\n        distribution: jdkfile'
# ... a step in another action: the allowlist, docker:// and the tripwire
action other $'    - uses: graalvm/setup-graalvm@v1'
expect 1 "other/action.yml, step 1: graalvm/setup-graalvm@v1: not on the list of actions that get no JDK"
action other $'    - run: sdk install java 25-tem\n      shell: bash'
expect 1 "other/action.yml, step 1 gets a JDK outside ./.github/actions/setup-jdk (sdkman install of java)"
# ... reached through another local action a workflow uses
action other $'    - uses: ./.github/actions/inner'
action inner $'    - uses: docker://eclipse-temurin:25'
expect 1 "inner/action.yml, step 1: docker://eclipse-temurin:25: a Docker image can hold any JDK"
# ... a setup-jdk step in a local action counts for each job that uses it
action other $'    - uses: ./.github/actions/setup-jdk\n      with:\n        version: 22'
job $'  via:\n    runs-on: macos-15\n    steps:\n      - uses: ./.github/actions/other'
expect 1 "b.yml: job via needs JDK 22 for mac-aarch64 (macos-15), not pinned"
# ... one that isn't composite, isn't there, or is outside .github/actions
printf 'runs:\n  using: docker\n  image: eclipse-temurin:25\n' > "$d/actions/other/action.yml"
expect 1 "other/action.yml: runs.using is 'docker': a local action must be composite"
rm -rf "$d/actions/other"
job $'  via:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: ./.github/actions/other'
expect 1 "b.yml: job via, step 1: ./.github/actions/other: no action.yml there"
job $'  via:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: ./tools/jdk'
expect 1 "b.yml: job via, step 1: ./tools/jdk: a local action outside ./.github/actions"
rm -rf "$d/actions" "$d/wf/b.yml"

# a quoted setup-jdk uses: with a comment is still read
good_pins; good_wf
sed -i "s|uses: ./.github/actions/setup-jdk$|uses: './.github/actions/setup-jdk' # pinned|" "$d/wf/a.yml"
sed -i '/mac-aarch64/d' "$d/pins.txt"
expect 1 "a.yml: job mac needs JDK 25 for mac-aarch64 (macos-15), not pinned"
# ... and one in flow style
good_pins
job $'  flow:\n    runs-on: windows-11-arm\n    steps: [{uses: actions/checkout@v7}, {uses: ./.github/actions/setup-jdk, with: {version: 25}}]'
expect 1 "b.yml: job flow needs JDK 25 for windows-aarch64 (windows-11-arm), not pinned"
# ... and one spelled as another path to the same action
for p in ./.github/actions/./setup-jdk ./.github/actions//setup-jdk/; do
  job "  spelled:
    runs-on: windows-11-arm
    steps:
      - uses: $p
        with:
          version: 25"
  expect 1 "b.yml: job spelled needs JDK 25 for windows-aarch64 (windows-11-arm), not pinned"
done
# a setup-jdk step with no version, an empty one, one that isn't a major
job $'  noversion:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: ./.github/actions/setup-jdk\n      - run: true'
expect 1 "b.yml: job noversion, step 1 has a setup-jdk step with no version"
sed -i 's/      - run: true/        with:\n          version:\n      - run: true/' "$d/wf/b.yml"
expect 1 "b.yml: job noversion, step 1 has a setup-jdk step with no version"
job $'  noversion:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: ./.github/actions/setup-jdk\n        with:\n          version: 25.0.1'
expect 1 "b.yml: job noversion, step 1 asks setup-jdk for version '25.0.1', not a major"
# ... last in its job, before the next
job $'  noversion:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: ./.github/actions/setup-jdk\n  next:\n    runs-on: ubuntu-24.04\n    steps:\n      - run: true'
expect 1 "b.yml: job noversion, step 1 has a setup-jdk step with no version"

# runners it can't place: a refused label, a list, a group, an expression, a matrix it can't read
jdk_job() { job "  odd:
    runs-on: $1
${2:-}
    steps:
      - uses: ./.github/actions/setup-jdk
        with:
          version: 25"; }
for runner in macos-13 macos-15-intel macos-15-large self-hosted 'ubuntu-${{ matrix.v }}' '${{ inputs.runner }}'; do
  jdk_job "$runner"
  expect 1 "b.yml: job odd: can't place runner '$runner' on a platform, or it has no pins"
done
jdk_job '[ubuntu-24.04]'; expect 1 "b.yml: job odd: can't place runs-on on a platform (['ubuntu-24.04'])"
jdk_job $'\n      group: big\n      labels: ubuntu-24.04'; expect 1 "b.yml: job odd: can't place runs-on on a platform ({'group'"
jdk_job '${{ matrix.os }}'; expect 1 "b.yml: job odd: can't place runs-on on a platform (\${{ matrix.os }}, with no matrix this can read)"
jdk_job '${{ matrix.os }}' $'    strategy:\n      matrix: ${{ fromJSON(inputs.matrix) }}'
expect 1 "b.yml: job odd: can't place runs-on on a platform (\${{ matrix.os }}, with no matrix this can read)"
jdk_job '${{ matrix.os }}' $'    strategy:\n      matrix:\n        include:\n          - os: ubuntu-24.04\n          - backend: x'
expect 1 "b.yml: job odd: can't place runs-on on a platform (\${{ matrix.os }}, whose value isn't one label in every combination (None))"
jdk_job '${{ matrix.os }}' $'    strategy:\n      matrix:\n        os: [[ubuntu-24.04, gpu]]'
expect 1 "whose value isn't one label in every combination (['ubuntu-24.04', 'gpu'])"
# a matrix's runners as a plain list are read, exclude drops one, include adds one
jdk_job '${{ matrix.os }}' $'    strategy:\n      matrix:\n        os: [ubuntu-24.04, windows-11-arm]\n        backend: [cpu, vulkan]'
expect 1 "b.yml: job odd needs JDK 25 for windows-aarch64 (windows-11-arm), not pinned"
sed -i 's/^\(        backend: \[cpu, vulkan\]\)$/\1\n        exclude:\n          - os: windows-11-arm/' "$d/wf/b.yml"
expect 0 "5 pins, each used"
sed -i 's/^\(        exclude:\)$/        include:\n          - { os: macos-13, backend: metal }\n\1/' "$d/wf/b.yml"
expect 1 "b.yml: job odd: can't place runner 'macos-13' on a platform"
rm "$d/wf/b.yml"

# no pins file, no workflows, a usage error, no PyYAML (python3 -S drops site-packages, where PyYAML lives): exit 2
rm "$d/pins.txt"
expect 2 "no pins file at $d/pins.txt"
good_pins; rm -rf "$d/wf"
expect 2 "no workflows at $d/wf"
got=0; out=$(python3 -I "$here/jdk-pins-check.py" a b c 2>&1) || got=$?
[ "$got" = 2 ] && [[ $out == *"usage: jdk-pins-check.py"* ]] || bad "three arguments: $got $out"
if ! python3 -I -S -c 'import yaml' 2> /dev/null; then
  got=0; out=$(python3 -I -S "$here/jdk-pins-check.py" 2>&1) || got=$?
  [ "$got" = 2 ] && [[ $out == *"needs PyYAML"* ]] || bad "no PyYAML: $got $out"
fi
echo "jdk-pins-check-test: all passed"
