#!/usr/bin/env bash
# jdk-pins-check.sh on the repository's own pins and workflows, then on stand-ins: a good pair passes, and each way a
# pin or a workflow can be wrong (a platform a job runs on unpinned, a pin nothing uses, a pin twice, a malformed line,
# a URL that isn't its build's, setup-java used directly, a setup-jdk step with no version, a runner it can't place)
# fails, naming the problem. Comments, a "runner:" outside the matrix and CRLF line ends are read as they should be.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
trap 'rm -rf "${d:?}"' EXIT
bad() { echo "FAILED: $*"; exit 1; }
# expect <exit> <text>: jdk-pins-check.sh on $d/pins.txt and $d/wf, its output in $out
expect() {
  local want=$1 text=$2 got=0
  out=$("$here/jdk-pins-check.sh" "$d/pins.txt" "$d/wf" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || bad "expected $want and '$text', got $got: $out"
}

# the repository's own
"$here/jdk-pins-check.sh" > /dev/null || bad "the repository's pins and workflows: $("$here/jdk-pins-check.sh" 2>&1)"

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
  rm -rf "$d/wf"; mkdir "$d/wf"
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
      - run: echo "runner: not-a-runner"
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

# setup-java used directly, a setup-jdk step with no version, and runners it can't place
good_pins; good_wf
cat > "$d/wf/b.yml" <<'EOF'
on: push
jobs:
  direct:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/setup-java@v6
        with:
          distribution: temurin
          java-version: 25
EOF
expect 1 "b.yml: job direct uses actions/setup-java directly"
cat > "$d/wf/b.yml" <<'EOF'
on: push
jobs:
  noversion:
    runs-on: ubuntu-24.04
    steps:
      - uses: ./.github/actions/setup-jdk
      - run: true
EOF
expect 1 "b.yml: job noversion has a setup-jdk step with no version"
sed -i 's/      - run: true/        with:\n          version:\n      - run: true/' "$d/wf/b.yml"
expect 1 "b.yml: job noversion has a setup-jdk step with no version"
for runner in macos-13 macos-15-intel self-hosted '${{ matrix.os }}'; do
  printf 'on: push\njobs:\n  odd:\n    runs-on: %s\n    steps:\n      - uses: ./.github/actions/setup-jdk\n        with:\n          version: 25\n' \
    "$runner" > "$d/wf/b.yml"
  expect 1 "b.yml: job odd: can't tell which platform runner '$runner' is"
done
printf 'on: push\njobs:\n  odd:\n    runs-on: ${{ matrix.runner }}\n    steps:\n      - uses: ./.github/actions/setup-jdk\n        with:\n          version: 25\n' \
  > "$d/wf/b.yml"
expect 1 "b.yml: job odd: can't tell which platform runner '(no-matrix-runner)' is"

# no pins file
rm "$d/pins.txt"
expect 1 "no pins file at $d/pins.txt"
echo "jdk-pins-check-test: all passed"
