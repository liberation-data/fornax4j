#!/usr/bin/env bash
# The JDK pins (#1288): .github/jdk-pins.txt is well-formed (<major> <platform> <build> <sha256> <url>, one line per major
# and platform, the build in the URL), every workflow's JDK comes through .github/actions/setup-jdk and never
# actions/setup-java directly, and each such step's major is pinned for every platform its job runs on, read roughly
# from runs-on (a label, or the runner: values of the job's matrix when it is ${{ matrix.runner }}). A pin no step uses
# fails too, so the file names only what runs.
#   jdk-pins-check.sh [<pins file> [<workflows dir>]]   (defaults: the repository's)
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
pins=${1:-$root/.github/jdk-pins.txt}
workflows=${2:-$root/.github/workflows}
errors=0
err() { echo "jdk-pins: $*" >&2; errors=$((errors + 1)); }
[ -f "$pins" ] || { echo "jdk-pins: no pins file at $pins" >&2; exit 1; }
[ -d "$workflows" ] || { echo "jdk-pins: no workflows at $workflows" >&2; exit 1; }

# The pins: "<major> <platform>" for each good line, in $have
have=""
n=0
while IFS= read -r line || [ -n "$line" ]; do
  n=$((n + 1)); line=${line%$'\r'}
  [[ -z ${line//[[:space:]]/} || $line =~ ^[[:space:]]*# ]] && continue
  read -r major platform build sha url extra <<< "$line"
  where="$pins:$n"
  if [ -z "$url" ] || [ -n "$extra" ]; then err "$where: not <major> <platform> <build> <sha256> <url>: $line"; continue; fi
  [[ $major =~ ^[1-9][0-9]*$ ]] || err "$where: major '$major' is not a number"
  case "$platform" in linux-x64 | linux-aarch64 | mac-aarch64 | windows-x64 | windows-aarch64) ;;
    *) err "$where: unknown platform '$platform' (linux-x64, linux-aarch64, mac-aarch64, windows-x64, windows-aarch64)" ;;
  esac
  [[ $build =~ ^$major(\.[0-9]+)*\+[0-9]+$ ]] || err "$where: build '$build' is not a JDK $major build like $major.0.1+8"
  [[ $sha =~ ^[0-9a-f]{64}$ ]] || err "$where: '$sha' is not a SHA-256 (64 lowercase hex digits)"
  if [[ $platform == windows-* ]]; then ext=zip; else ext=tar.gz; fi
  [[ $url =~ ^https://[^[:space:]]+/[^/[:space:]]+\.$ext$ ]] || err "$where: the URL is not an https .$ext: $url"
  # the archive's name carries the build, + as _ (OpenJDK25U-jdk_x64_linux_hotspot_25.0.1_8.tar.gz)
  [[ ${url##*/} == *"_${build/+/_}.$ext" ]] || err "$where: the URL's file isn't build $build's: ${url##*/}"
  case " $have " in *" $major/$platform "*) err "$where: JDK $major for $platform is pinned twice" ;; esac
  have="$have $major/$platform"
done < "$pins"

# The steps: "<file> <job> <major> <runner label>" for each setup-jdk step and each runner its job runs on
uses=$(for f in "$workflows"/*.yml "$workflows"/*.yaml; do
  [ -f "$f" ] || continue
  awk -v f="${f##*/}" '
    function flush(   i, j) {
      for (i = 1; i <= nm; i++) {
        if (runs == "") print f, job, majors[i], "(no-runs-on)"
        else if (runs ~ /^\$\{\{ *matrix\.runner *\}\}$/) {
          if (nr == 0) print f, job, majors[i], "(no-matrix-runner)"
          for (j = 1; j <= nr; j++) print f, job, majors[i], runners[j]
        } else print f, job, majors[i], runs
      }
      nm = 0; nr = 0; runs = ""; pending = 0; inm = 0
    }
    { sub(/\r$/, "") }
    /^[ ]*#/ { next }
    /^jobs:/ { injobs = 1; next }
    /^[^ #]/ { if (injobs) flush(); injobs = 0 }
    !injobs { next }
    /^  [A-Za-z0-9_-]+:[ ]*$/ { flush(); job = $1; sub(/:$/, "", job); next }
    /^    runs-on:/ { runs = $0; sub(/^    runs-on:[ ]*/, "", runs); sub(/[ ]+#.*$/, "", runs); gsub(/["\047]/, "", runs) }
    # the matrix block: from its matrix: line to the next line indented no deeper
    inm && /[^ ]/ && match($0, /^ */) && RLENGTH <= mind { inm = 0 }
    /^ +matrix:/ { inm = 1; match($0, /^ */); mind = RLENGTH; next }
    inm && /runner:[ ]*[^ ,}]+/ {
      r = $0; sub(/.*runner:[ ]*/, "", r); sub(/[ ,}].*$/, "", r); gsub(/["\047]/, "", r); runners[++nr] = r
    }
    /actions\/setup-java@/ { print f, job, "setup-java", "-" }
    /uses:[ ]*\.\/\.github\/actions\/setup-jdk[ ]*$/ {
      if (pending) print f, job, "(no-version)", "-"
      pending = 1; next
    }
    pending && /^[ ]*- / { print f, job, "(no-version)", "-"; pending = 0 }
    pending && /^[ ]*version:/ {
      v = $0; sub(/^[ ]*version:[ ]*/, "", v); sub(/[ ]+#.*$/, "", v); gsub(/["\047 ]/, "", v)
      if (v == "") print f, job, "(no-version)", "-"; else majors[++nm] = v
      pending = 0
    }
    END { if (pending) print f, job, "(no-version)", "-"; if (injobs) flush() }
  ' "$f"
done)

used=""
while read -r file job major label; do
  [ -n "$file" ] || continue
  case "$major" in
    setup-java) err "$file: job $job uses actions/setup-java directly: use ./.github/actions/setup-jdk"; continue ;;
    "(no-version)") err "$file: job $job has a setup-jdk step with no version"; continue ;;
  esac
  [[ $major =~ ^[1-9][0-9]*$ ]] || { err "$file: job $job asks setup-jdk for version '$major', not a major"; continue; }
  case "$label" in
    ubuntu-*-arm | ubuntu-*-arm64) platform=linux-aarch64 ;;
    ubuntu-*) platform=linux-x64 ;;
    macos-13 | macos-*-intel | macos-*-large) platform="" ;;
    macos-*) platform=mac-aarch64 ;;
    windows-*-arm | windows-*-arm64) platform=windows-aarch64 ;;
    windows-*) platform=windows-x64 ;;
    *) platform="" ;;
  esac
  if [ -z "$platform" ]; then err "$file: job $job: can't tell which platform runner '$label' is, or it has no pins"; continue; fi
  used="$used $major/$platform"
  case " $have " in *" $major/$platform "*) ;; *) err "$file: job $job needs JDK $major for $platform ($label), not pinned in ${pins##*/}" ;; esac
done <<< "$uses"
for p in $have; do
  case " $used " in *" $p "*) ;; *) err "${pins##*/}: JDK ${p%/*} for ${p#*/} is pinned, but no workflow's setup-jdk step runs on it" ;; esac
done

if [ "$errors" -gt 0 ]; then echo "jdk-pins: $errors problem(s)" >&2; exit 1; fi
echo "jdk-pins: $(wc -w <<< "$have" | tr -d ' ') pins, each used, and every setup-jdk step's platforms pinned"
