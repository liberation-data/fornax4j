#!/usr/bin/env bash
# secrets-scope.py on workflows made up here: a release-environment secret read in the environment passes; read in a
# job outside it, outside any job, or through secrets: inherit, secrets[...] or toJSON(secrets), fails, naming the file
# and job; and this repository's own workflows pass.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
bad() { echo "FAILED: $*"; exit 1; }
# expect <exit> <text>: secrets-scope.py on $d/wf
expect() {
  local got=0
  out=$(python3 -I "$here/secrets-scope.py" "$d/wf" 2>&1) || got=$?
  [ "$got" = "$1" ] && [[ $out == *"$2"* ]] || bad "expected $1 and '$2', got $got: $out"
}
# wf <file> <job yaml>: one workflow whose jobs: holds <job yaml>
wf() { rm -rf "$d/wf"; mkdir "$d/wf"; printf 'name: x\non: push\njobs:\n%s\n' "$2" > "$d/wf/$1"; }

in_env=$'  publish:\n    runs-on: ubuntu-24.04\n    environment: ${{ inputs.dry && \'\' || \'release\' }}\n    steps:\n      - if: env.DRY_RUN != \'true\'\n        env:\n          U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n        run: true'
wf a.yml "$in_env"; expect 0 "read only in the release environment"
# environment: after steps still counts: it's the job's key
wf a.yml $'  publish:\n    runs-on: ubuntu-24.04\n    steps:\n      - env:\n          U: ${{ secrets.CENTRAL_PORTAL_PASSWORD }}\n        run: true\n    environment: release'
expect 0 "read only"
# outside the environment: named, with its file and job
wf a.yml $'  probe:\n    runs-on: ubuntu-24.04\n    steps:\n      - env:\n          U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n          P: ${{ secrets.CENTRAL_PORTAL_PASSWORD }}\n        run: true'
expect 1 "file=$d/wf/a.yml::job probe reads CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD outside the release environment"
# several reads on one line, one read twice: each name, once
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}:${{ secrets.CENTRAL_PORTAL_PASSWORD }}\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 1 "job probe reads CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD outside"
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
# read as YAML: an anchor in the environment's job, aliased into another job, is that job's read too
wf a.yml "  publish:
    environment: release
    env: &creds
      U: \${{ secrets.CENTRAL_PORTAL_USERNAME }}
    steps:
      - run: true
  verify:
    env: *creds
    steps:
      - run: true"
expect 1 "job verify reads CENTRAL_PORTAL_USERNAME outside"
[[ $out != *"job publish"* ]] || bad "flagged the environment's job: $out"
# ... and through a merge key
wf a.yml "  publish:
    environment: release
    env: &creds
      U: \${{ secrets.CENTRAL_PORTAL_PASSWORD }}
    steps:
      - run: true
  verify:
    env:
      <<: *creds
      X: y
    steps:
      - run: true"
expect 1 "job verify reads CENTRAL_PORTAL_PASSWORD outside"
# a quoted job key is a job
wf a.yml "$in_env"$'\n  \'verify\':\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_PASSWORD }}'
expect 1 "job verify reads CENTRAL_PORTAL_PASSWORD"
# the environment as a mapping, and in another case: in
wf a.yml $'  publish:\n    environment:\n      name: release\n      url: https://example.invalid\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 0 "read only"
wf a.yml $'  publish:\n    environment: Release\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 0 "read only"
wf a.yml $'  publish:\n    environment:\n      name: pre-release\n    steps:\n      - run: echo ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 1 "job publish reads CENTRAL_PORTAL_USERNAME outside"
# release.yml's own form: in on a real release only, which counts as in
wf a.yml $'  publish:\n    environment: ${{ needs.version.outputs.dry_run != \'true\' && \'release\' || \'\' }}\n    steps:\n      - if: env.DRY_RUN != \'true\'\n        env:\n          U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n        run: true'
expect 0 "read only"
# a name in a comment is no read
wf a.yml $'  probe:\n    steps:\n      # not ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n      - run: true'
expect 0 "read only"
# nor is the word in a script outside an expression a read of secrets as a whole
wf a.yml $'  probe:\n    steps:\n      - run: echo no secrets here'
expect 0 "read only"
# an if: is an expression without ${{ }}
wf a.yml $'  probe:\n    steps:\n      - if: toJSON(secrets) != \'\'\n        run: true'
expect 1 "a form this check can't follow"
# ... a job's own if: too
wf a.yml $'  probe:\n    if: toJSON(secrets) != \'\'\n    steps:\n      - run: true'
expect 1 "job probe reads secrets in a form"
# a }} in an expression's string literal doesn't end it
wf a.yml $'  probe:\n    steps:\n      - run: echo ${{ format(\'{{{0}}}\', toJSON(secrets)) }}'
expect 1 "a form this check can't follow"
# a job that isn't a mapping is still read
wf a.yml $'  probe: ${{ secrets.CENTRAL_PORTAL_USERNAME }}'
expect 1 "job probe reads CENTRAL_PORTAL_USERNAME outside"
# PyYAML reads `on` as True: a top-level walk that trips on it would miss this
rm -rf "$d/wf"; mkdir "$d/wf"
printf 'name: x\non:\n  workflow_dispatch:\n    inputs:\n      u:\n        default: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\njobs:\n  a:\n    runs-on: x\n' > "$d/wf/a.yml"
expect 1 "reads CENTRAL_PORTAL_USERNAME outside any job"
# a workflow it can't read as YAML fails, naming it
rm -rf "$d/wf"; mkdir "$d/wf"; printf 'jobs:\n  a: [\n' > "$d/wf/a.yml"
expect 1 "file=$d/wf/a.yml::can't read it as YAML"
printf 'a: 1\n---\nb: 2\n' > "$d/wf/a.yml"; expect 1 "file=$d/wf/a.yml::can't read it as YAML"
# nor is an empty file, one only of comments, or jobs that aren't a mapping
: > "$d/wf/a.yml"; expect 1 "file=$d/wf/a.yml::isn't a workflow"
printf '# release\n' > "$d/wf/a.yml"; expect 1 "file=$d/wf/a.yml::isn't a workflow"
printf 'on: push\njobs: [a]\n' > "$d/wf/a.yml"; expect 1 "file=$d/wf/a.yml::jobs isn't a mapping"
# a conditional environment is outside it on a dry run: each read there keeps a dry run off the secret (#1171)
cond=$'  publish:\n    environment: ${{ needs.version.outputs.dry_run != \'true\' && \'release\' || \'\' }}\n    steps:\n'
wf a.yml "$cond"$'      - name: Sign\n        env:\n          K: ${{ secrets.SIGNING_KEY }}\n        run: true'
expect 1 "job publish, Sign reads SIGNING_KEY on a dry run too"
# ... read as env.DRY_RUN != 'true' && secrets.<NAME> || '': guarded
wf a.yml "$cond"$'      - name: Sign\n        env:\n          K: ${{ env.DRY_RUN != \'true\' && secrets.SIGNING_KEY || \'\' }}\n          P: ${{ env.DRY_RUN != \'true\' && secrets.SIGNING_PASSWORD || \'\' }}\n        run: true'
expect 0 "read only"
# ... a guard on one name doesn't guard another read on the same line
wf a.yml "$cond"$'      - run: echo ${{ env.DRY_RUN != \'true\' && secrets.SIGNING_KEY || secrets.SIGNING_PASSWORD }}'
expect 1 "reads SIGNING_PASSWORD on a dry run too"
[[ $out != *"reads SIGNING_KEY on a dry run"* ]] || bad "flagged the guarded read: $out"
# ... nor does a guard on a longer name: SIGNING_KEY_OLD isn't SIGNING_KEY
wf a.yml "$cond"$'      - run: echo ${{ env.DRY_RUN != \'true\' && secrets.SIGNING_KEY_OLD }}${{ secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
# ... nor does a guarded read guard another of the same name beside it
wf a.yml "$cond"$'      - run: echo ${{ env.DRY_RUN != \'true\' && secrets.SIGNING_KEY || \'\' }}${{ secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
# ... nor another name ending in DRY_RUN, in a read or an if:
wf a.yml "$cond"$'      - run: echo ${{ env.NOT_DRY_RUN != \'true\' && secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
wf a.yml "$cond"$'      - if: steps.p.outputs.NOT_DRY_RUN != \'true\'\n        run: echo ${{ secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
# ... nor a guard that isn't an operand of its own: after ! or ==, it is true on a dry run too
wf a.yml "$cond"$'      - run: echo ${{ !env.DRY_RUN != \'true\' && secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
wf a.yml "$cond"$'      - run: echo ${{ \'x\' == env.DRY_RUN != \'true\' && secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
# ... nor an if: with text around a ${{ }}: it is a string, so always true
wf a.yml "$cond"$'      - if: env.DRY_RUN != \'true\' && ${{ always() }}\n        run: echo ${{ secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
# ... an if: that || joins the guard to the rest runs on a dry run when the rest is true: not guarded
wf a.yml "$cond"$'      - if: env.DRY_RUN != \'true\' || always()\n        run: echo ${{ secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
wf a.yml "$cond"$'      - if: env.DRY_RUN != \'true\' && success() || failure()\n        run: echo ${{ secrets.SIGNING_KEY }}'
expect 1 "reads SIGNING_KEY on a dry run too"
# ... but a || inside parentheses beside it is that term's, as release.yml's Publish to Maven Central has it, ${{ }} or not
wf a.yml "$cond"$'      - if: ${{ always() && env.DRY_RUN != \'true\' && (steps.p.outputs.a == \'x || y\' || steps.p.outputs.a == \'z\') }}\n        run: echo ${{ secrets.SIGNING_KEY }}'
expect 0 "read only"
# ... a step whose if: holds the guard, with more to it: guarded; one whose if: doesn't: not
wf a.yml "$cond"$'      - if: env.DRY_RUN != \'true\' && steps.p.outputs.answer == \'absent\'\n        env:\n          U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n        run: true'
expect 0 "read only"
wf a.yml "$cond"$'      - name: Upload\n        if: steps.p.outputs.answer == \'absent\'\n        env:\n          U: ${{ secrets.CENTRAL_PORTAL_USERNAME }}\n        run: true'
expect 1 "job publish, Upload reads CENTRAL_PORTAL_USERNAME on a dry run too"
# ... an unnamed step is named by its place; a job-level read in such a job is the job's
wf a.yml "$cond"$'      - run: true\n      - run: echo ${{ secrets.SIGNING_KEY }}'
expect 1 "job publish, step 2 reads SIGNING_KEY"
wf a.yml "$cond"$'      - run: true\n    env:\n      K: ${{ secrets.SIGNING_KEY }}'
expect 1 "job publish reads SIGNING_KEY on a dry run too"
# ... and a plain `environment: release` needs no guard: the job is in it on every run
wf a.yml $'  publish:\n    environment: release\n    steps:\n      - run: echo ${{ secrets.SIGNING_KEY }}'
expect 0 "read only"
# nothing to read
rm -rf "$d/wf"; mkdir "$d/wf"; expect 2 "no workflows"
# a usage error, and no PyYAML (python3 -S drops site-packages, where PyYAML lives): exit 2, said so
got=0; out=$(python3 -I "$here/secrets-scope.py" "$d/wf" extra 2>&1) || got=$?
[ "$got" = 2 ] && [[ $out == *"usage: secrets-scope.py"* ]] || bad "two arguments: $got $out"
if ! python3 -I -S -c 'import yaml' 2> /dev/null; then
  got=0; out=$(python3 -I -S "$here/secrets-scope.py" 2>&1) || got=$?
  [ "$got" = 2 ] && [[ $out == *"needs PyYAML"* ]] || bad "no PyYAML: $got $out"
fi
# portal-token-check.yml checks each secret release.yml reads, and each moved into the environment, is set
check_yml=$here/../workflows/portal-token-check.yml
for n in $(grep -o 'secrets\.[A-Z_]*' "$here/../workflows/release.yml" | cut -d. -f2) $(python3 -I "$here/secrets-scope.py" --list); do
  grep -q "^          SET_$n: \${{ secrets\.$n != '' }}$" "$check_yml" || bad "portal-token-check.yml doesn't check that $n is set"
done
# and this repository's
python3 -I "$here/secrets-scope.py" > /dev/null || bad "this repository's workflows"
echo "secrets-scope.py: all pass"
