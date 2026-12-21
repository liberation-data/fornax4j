#!/usr/bin/env bash
# verification-hint.sh <command...>: runs a Gradle command, and when it fails on dependency verification (#1166) says
# which file is out of date and what to run. Gradle's own message names the artifact and points at its manual, not at
# this repository's script. The command's output and exit status are passed through unchanged.
set -uo pipefail
log=$(mktemp); trap 'rm -f "$log"' EXIT
"$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if [ "$status" != 0 ] && grep -qiE 'dependency verification failed|failed verification' "$log"; then
  echo "::error title=Dependency verification::An artifact the build resolved isn't in gradle/verification-metadata.xml (or samples/hello-fornax/gradle/verification-metadata.xml), or its SHA-256 differs; the log above names it. If this change adds or bumps a dependency or plugin, run scripts/update-verification-metadata.sh and commit both files (CONTRIBUTING.md). If it doesn't, don't regenerate: the download may not be the published artifact."
fi
exit "$status"
