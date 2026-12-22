#!/usr/bin/env bash
# secrets-scope.sh [<workflows dir>]: fails when a workflow job reads a release-environment secret outside the `release`
# environment (#1170). The secrets below live in the `release` environment alone, so a job that isn't in it gets them
# empty, and a job that reads one there either needs the environment (and a maintainer's approval) or shouldn't have
# it. A job is in the environment when its `environment:` names `release` (the word, not pre-release), as the publish
# job's does on a real release (`${{ ... && 'release' || '' }}`). `secrets: inherit`, `secrets[...]` and
# `toJSON(secrets)` anywhere fail too: the first hands every secret a caller can see to a reusable workflow, and the
# others read secrets by a name this check can't see. Expressions ignore case, so these are matched in any case
# (secrets.central_portal_username, toJson).
#
# Reads the workflows' text, not their YAML: jobs are the two-space keys under `jobs:` and their keys four spaces in,
# as every workflow here is written. Exit 0 all in scope, 1 a secret out of scope (each named), 2 no workflows.
set -euo pipefail
dir=${1:-$(cd "$(dirname "$0")/.." && pwd)/workflows}
# One line each: a secret moved into the `release` environment
env_only=(
  CENTRAL_PORTAL_USERNAME
  CENTRAL_PORTAL_PASSWORD
)
shopt -s nullglob
files=("$dir"/*.yml "$dir"/*.yaml)
(( ${#files[@]} )) || { echo "::error::no workflows in $dir"; exit 2; }
names=$(IFS='|'; echo "${env_only[*]}")
awk -v names="$names" '
  function done_job() {
    if (job != "" && reads != "" && !in_env) { printf "::error file=%s::job %s reads %s outside the release environment\n", file, job, reads; bad = 1 }
    job = ""; reads = ""; in_env = 0
  }
  FNR == 1 { done_job(); in_jobs = 0; file = FILENAME }
  /^jobs:[[:space:]]*$/ { in_jobs = 1; next }
  /^[^[:space:]#]/ { done_job(); in_jobs = 0 }
  in_jobs && /^  [A-Za-z0-9_-]+:[[:space:]]*(#.*)?$/ { done_job(); job = $1; sub(/:$/, "", job); next }
  # its value without a trailing comment (" # was release" names no environment)
  job != "" && /^    environment:/ { e = $0; sub(/[[:space:]]+#.*$/, "", e); if (e ~ /(^|[^A-Za-z0-9_-])release([^A-Za-z0-9_-]|$)/) in_env = 1 }
  /^[[:space:]]*secrets:[[:space:]]*inherit/ { printf "::error file=%s::line %d: secrets: inherit\n", FILENAME, FNR; bad = 1 }
  # expressions ignore case (secrets.central_portal_username, toJson(secrets)): the lines are matched upper-cased
  { up = toupper($0) }
  up ~ /SECRETS[[:space:]]*\[|TOJSON\([[:space:]]*SECRETS[[:space:]]*\)/ { printf "::error file=%s::line %d reads secrets in a form this check can'"'"'t follow (secrets[...] or toJSON(secrets)): name the secret\n", FILENAME, FNR; bad = 1 }
  {
    line = up
    while (match(line, "SECRETS\\.(" toupper(names) ")([^A-Za-z0-9_]|$)")) {
      s = substr(line, RSTART + 8, RLENGTH - 8); sub(/[^A-Za-z0-9_]$/, "", s)
      if (job == "") { printf "::error file=%s::line %d reads %s outside any job\n", FILENAME, FNR, s; bad = 1 }
      else if (index(" " reads " ", " " s " ") == 0) reads = reads (reads == "" ? "" : " ") s
      line = substr(line, RSTART + RLENGTH)
    }
  }
  END { done_job(); exit bad }
' "${files[@]}" || exit 1
echo "secrets-scope: ${env_only[*]} read only in the release environment"
