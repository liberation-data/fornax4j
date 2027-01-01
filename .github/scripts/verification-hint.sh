#!/usr/bin/env bash
# verification-hint.sh <command...>: runs a Gradle command, and when it fails on dependency verification (#1166) says
# which file is out of date and what to run. Gradle's own message names the artifact and points at its manual, not at
# this repository's script. The command's output and exit status are passed through unchanged.
#
# verification-hint.sh --log <file>: for a command already run into <file> (release-deps.sh's fetch, which then stops
# rather than try again): prints the hint and exits 0 when the log shows a verification failure, else exits 1, quietly.
# The one place that knows Gradle's wording: "Dependency verification failed for ...", "One artifact failed
# verification: ...", "<n> artifacts failed verification", "These files failed verification:".
set -uo pipefail
failed_verification() { grep -qiE 'dependency verification failed|failed verification' "$1"; }
hint() {
  echo "::error title=Dependency verification::An artifact the build resolved isn't in gradle/verification-metadata.xml, or its SHA-256 differs; the log above names it. If this change adds or bumps a dependency or plugin, run scripts/update-verification-metadata.sh and commit the file (CONTRIBUTING.md). If it doesn't, don't regenerate: the download may not be the published artifact."
}
if [ "${1:-}" = --log ]; then
  [ $# = 2 ] || { echo "usage: verification-hint.sh --log <file>" >&2; exit 2; }
  failed_verification "$2" || exit 1
  hint; exit 0
fi
log=$(mktemp); trap 'rm -f "$log"' EXIT
"$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if [ "$status" != 0 ] && failed_verification "$log"; then hint; fi
exit "$status"
