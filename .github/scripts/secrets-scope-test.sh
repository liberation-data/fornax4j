#!/usr/bin/env bash
# secrets-scope.sh on workflows made up here: a release-environment secret read in the environment passes; read in a
# job outside it, outside any job, or through secrets: inherit, secrets[...] or toJSON(secrets), fails, naming the file
# and job; and this repository's own workflows pass.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
bad() { echo "FAILED: $*"; exit 1; }
# expect <exit> <text>: secrets-scope.sh on $d/wf
expect() {
  local got=0
  out=$("$here/secrets-scope.sh" "$d/wf" 2>&1) || got=$?
  [ "$got" = "$1" ] && [[ $out == *"$2"* ]] || bad "expected $1 and '$2', got $got: $out"
}
# wf <file> <job yaml>: one workflow whose jobs: holds <job yaml>
wf() { rm -rf "$d/wf"; mkdir "$d/wf"; printf 'name: x\non: push\njobs:\n%s\n' "$2" > "$d/wf/$1"; }

in_env=$'  publish:\n    runs-on: ubuntu-24.04\n    environment: ${{ inputs.dry && \'\' || \'release\' }}\n    steps:\n      - env:\n          U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n        run: true'
wf a.yml "$in_env"; expect 0 "read only in the release environment"
# environment: after steps still counts: it's the job's key
wf a.yml $'  publish:\n    runs-on: ubuntu-24.04\n    steps:\n      - env:\n          U: ${{ secrets.CENTRAL_PORTAL_PASSWORD }}\n        run: true\n    environment: release'
expect 0 "read only"
# outside the environment: named, with its file and job
wf a.yml $'  probe:\n    runs-on: ubuntu-24.04\n    steps:\n      - env:\n          U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n          P: ${{ secrets.CENTRAL_PORTAL_PASSWORD }}\n        run: true'
expect 1 "file=$d/wf/a.yml::job probe reads CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD outside the release environment"
# another environment isn't release; a step's own env named release isn't the job's environment
wf a.yml $'  probe:\n    environment: github-pages\n    steps:\n      - env:\n          release: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n        run: true'
expect 1 "job probe reads CENTRAL_PORTAL_USERNAME"
# the job after an environment job starts afresh
wf a.yml "$in_env"$'\n  verify:\n    runs-on: ubuntu-24.04\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_PASSWORD }}'
expect 1 "job verify reads CENTRAL_PORTAL_PASSWORD"
[[ $out != *"job publish"* ]] || bad "flagged the environment's job: $out"
# a longer name that starts with one isn't it
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME_OLD }}'
expect 0 "read only"
# other secrets aren't this check's
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ secrets.GITHUB_TOKEN }}'
expect 0 "read only"
# expressions ignore case: secrets.central_portal_username is the same secret
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ secrets.central_portal_username }}'
expect 1 "job probe reads CENTRAL_PORTAL_USERNAME"
# an environment whose name only holds release isn't it
wf a.yml $'  probe:\n    environment: pre-release\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 1 "job probe reads CENTRAL_PORTAL_USERNAME"
# release in a comment after the environment isn't its name
wf a.yml $'  probe:\n    environment: staging # not release\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 1 "job probe reads CENTRAL_PORTAL_USERNAME"
# a job key with a comment after it is still a job: its reads aren't the environment job's before it
wf a.yml "$in_env"$'\n  verify: # after publish\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_PASSWORD }}'
expect 1 "job verify reads CENTRAL_PORTAL_PASSWORD"
# the ways past a name
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ toJson(secrets) }}'
expect 1 "a form this check can't follow"
wf a.yml $'  call:\n    uses: ./.github/workflows/b.yml\n    secrets: inherit'
expect 1 "secrets: inherit"
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ secrets[\'CENTRAL_PORTAL_USERNAME\'] }}'
expect 1 "a form this check can't follow"
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ toJSON(secrets) }}'
expect 1 "a form this check can't follow"
# outside any job (a workflow-level env)
rm -rf "$d/wf"; mkdir "$d/wf"
printf 'name: x\non: push\nenv:\n  U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\njobs:\n  a:\n    runs-on: x\n' > "$d/wf/a.yml"
expect 1 "reads CENTRAL_PORTAL_USERNAME outside any job"
# ... after jobs: too, where it isn't the environment job's before it
printf 'name: x\non: push\njobs:\n%s\nenv:\n  U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n' "$in_env" > "$d/wf/a.yml"
expect 1 "reads CENTRAL_PORTAL_USERNAME outside any job"
# the last job of one file is named with that file, not the next
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
printf 'name: y\non: push\njobs:\n  other:\n    runs-on: x\n' > "$d/wf/b.yml"
expect 1 "file=$d/wf/a.yml::job probe"
# a .yaml workflow is read too
wf a.yaml $'  probe:\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 1 "file=$d/wf/a.yaml::job probe"
# nothing to read
rm -rf "$d/wf"; mkdir "$d/wf"; expect 2 "no workflows"
# portal-token-check.yml checks each secret release.yml reads, and each moved into the environment, is set
check_yml=$here/../workflows/portal-token-check.yml
for n in $(grep -o 'secrets\.[A-Z_]*' "$here/../workflows/release.yml" | cut -d. -f2) $(sed -n 's/^  \([A-Z_]*\)$/\1/p' "$here/secrets-scope.sh"); do
  grep -q "^          SET_$n: \${{ secrets\.$n != '' }}$" "$check_yml" || bad "portal-token-check.yml doesn't check that $n is set"
done
# and this repository's
"$here/secrets-scope.sh" > /dev/null || bad "this repository's workflows"
echo "secrets-scope.sh: all pass"
