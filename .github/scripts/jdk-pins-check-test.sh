#!/usr/bin/env bash
# jdk-pins-check.py on the repository's own pins, workflows and actions, then on stand-ins: a good set passes, and each
# way a pin or a workflow can be wrong fails, naming the problem. The pins: a platform a job runs on unpinned, a pin
# nothing uses, a pin twice, a malformed line, a URL that isn't its build's. The allowlist: setup-java in any case or in
# another local action, an action not on ALLOWED (setup-graalvm), a docker:// step, a container (eclipse-temurin,
# gradle:jdk25, an ordinary image), a service, a reusable workflow outside .github/workflows, a local action outside
# .github/actions, missing or not composite; another repository's files checked out or downloaded; a custom shell, in a
# step, a job's or workflow's defaults or a matrix. setup-jdk: no version, last in its job too, spelled as another path;
# a runner it can't place (a refused label, a list, a matrix it can't read). The tripwire: apt, sdkman, curl from
# adoptium, default-jdk, an msys2 install: list. Read as YAML: flow-style steps, a quoted uses: with a comment, a
# commented job key, CRLF, a matrix's lists, exclude and include; and a name, a description or a run: that only mentions
# Temurin passes.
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
  expect 1 "b.yml: job other, step x: $a: not on the list of actions that get no JDK; if it gets none, add it to ALLOWED in a reviewed change"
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

# another repository's files, checked out or downloaded (over setup-jdk too); this one's pass (a.yml's checkout)
for a in 'actions/checkout@v7
        with:
          repository: octo-org/jdk
          path: .' 'actions/download-artifact@v8
        with: { repository: octo-org/jdk, run-id: 1, path: jdk }'; do
  job "  other:
    runs-on: ubuntu-24.04
    steps:
      - uses: $a"
  expect 1 "b.yml: job other, step 1: ${a%%$'\n'*}: with: repository 'octo-org/jdk' brings another repository's files"
done
job $'  other:\n    runs-on: ubuntu-24.04\n    steps:\n      - uses: actions/checkout@v7\n        with:\n          repository: ${{ github.repository }}'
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
