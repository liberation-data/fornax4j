#!/usr/bin/env bash
# central.sh: every question the release asks Maven Central (repo1.maven.org) and the Central Portal, and its one upload
# (#823, #923, #1126). Subcommands, and the answers each gives:
#
#   exists <group> <artifact> <version> [jar|pom]       yes | no
#       With the Portal token in the environment, the Portal first (GET /api/v1/publisher/published); when it can't
#       tell, repo1 (a HEAD of the jar or POM), waiting out its throttling. "no" is the Portal's published:false or a plain
#       404: not published now. A deployment may still be on its way, so publishing never takes "no" alone (prepare).
#   published <group> <version> <artifact>...           yes | no | mixed
#       The Portal alone, for each artifact: all published, none, or some.
#   fetch <group> <artifact> <version> <file>           fetched | absent
#       The jar from repo1 into <file>: a 200 (of at most 400 MiB), or a plain 404.
#   state-fetch <version> <state dir>                   found | none
#       What any run of this repository kept of this version's upload: the artifacts central-deployment-<version> (the
#       intent marker) and central-deployment-<version>-id (the deployment id), found by name through the GitHub API
#       (GH_TOKEN, GITHUB_REPOSITORY; not a fork's pull request runs) and unpacked into <state dir>. "none" is GitHub's
#       own answer that no such artifact exists (none expired counts): a listing or download that fails is can't tell.
#       A release from before #1126 kept its id under the intent's name, as the one file id: that is unpacked as an id
#       (#1251), and an id from both artifacts is can't tell.
#       In a dry run (CENTRAL_DRY_RUN=true, below) both names start dryrun-<GITHUB_RUN_ID>-, as the release workflow
#       names a fake-Portal run's artifacts: a dry run's marker never names a release's, nor a release's a dry run's.
#   prepare <version> <state dir>                       deployment | published | absent
#       Before the upload. An id in <state dir>: "deployment", without asking anything (publish waits on it). Else the
#       Portal's published for fornax-core: true is "published". false is "absent" only with no intent marker either;
#       then the marker is written for this attempt, and the workflow keeps it as an artifact before publish runs.
#       false with a marker from an earlier attempt or run is can't tell: that attempt may have uploaded.
#   publish <bundle> <version> <state dir>              publishing | published | failed
#       With an id: waits on that deployment. With this attempt's intent marker and no id: uploads the bundle
#       (POST /api/v1/publisher/upload), writes the id, and waits until the Portal has validated it. The upload is sent
#       AT MOST ONCE for an intent marker, and never again on any answer: before it is sent, <state dir>/posted is
#       written, and a publish that finds it uploads nothing. Only a 200 or 201 whose body is a deployment id is an
#       answer; anything else (a 4xx, a 429, a 5xx, a timeout, a body that isn't an id) is can't tell, and the marker
#       stays, so no attempt uploads again on its own: a person looks at the Portal's Deployments (the error says how).
#       A dry run (CENTRAL_DRY_RUN=true) uploads to http://127.0.0.1[:<port>] alone: any other Portal is a bad setting.
#   await-served                                        served | missing
#       Lines on stdin, <group> <artifact> <version> [jar|pom]: until repo1 answers 200 for every one. "missing": one
#       was still a plain 404 when the budget ran out.
#   say [error|warning|notice] <text>...                (no answer)
#       Writes <text> to the log as the subcommands do (see say() below), for scripts that log outside values
#       (scripts/natives-central.sh): one sanitiser. Exits 0, and writes nothing to $GITHUB_OUTPUT.
#
# Exit 0 ONLY with one of those answers, written as answer=<word> to $GITHUB_OUTPUT and as the last line on stdout.
# Any other exit is "couldn't tell": a 429, 5xx, timeout or dropped connection to the end, an answer that doesn't parse,
# a bad setting, a missing argument, a crash or a kill. Workflow steps branch on the answer output, never on the exit.
#
# Threat line. Anyone who controls a step's environment or the runner already has its secrets; env-level hardening
# beyond the clean re-exec is out of scope. This is a release-reliability check, not a CI sandbox. The re-exec keeps a
# setting left in the environment by accident away from curl, and claims no more: what runs before this file's first
# line is the step's own code (BASH_ENV, the bash that runs it, LD_PRELOAD, a false GITHUB_ACTIONS, the caller), which
# the steps narrow (release.yml and plugin.yml set BASH_ENV empty), and no scrub from in here can undo. Of the bash, one
# accident is in reach: on GitHub Actions central.sh (and scripts/natives-central.sh) refuses to run under any bash but
# /usr/bin/bash, a bad setting, so a step that runs it another way (bash central.sh, or ./central.sh, with another bash
# first on PATH) fails, wherever it is called from. A bash that lies about $BASH is deliberate, and out of scope.
# The clean re-exec (the prologue below): central.sh first runs itself again under bash --noprofile --norc with only the
# variables it parses exported (the list is pro_keep), PATH=/usr/bin:/bin and LC_ALL=C, every shell function dropped (so
# an exported `jq` or `curl` function is gone), and BASH_ENV, BASHOPTS, SHELLOPTS, TMPDIR, IFS and the proxy and CA
# settings curl would read (HTTPS_PROXY, ALL_PROXY, NO_PROXY, CURL_CA_BUNDLE, SSL_CERT_FILE, SSL_CERT_DIR,
# SSLKEYLOGFILE...) not exported. It is not `env -i NAME=value`, which would put the Portal token on env's command line.
# The re-exec is skipped only when the shell is already in that state (no function defined, nothing exported but those
# names, that PATH and LC_ALL): the check is of the state itself, not of a variable that says so. Off GitHub Actions,
# CENTRAL_TEST_PATH (directories, for central-test.sh's curl that logs its command line) goes before PATH.
#
# Everything from outside -- the arguments, the environment, stdin, the state dir's files and the artifacts' contents,
# and curl's bodies, headers, HTTP codes and exits -- is read in one place, the parse layer (between its begin and end
# comments below). Each parse_* checks a value against its allow-list and either sets v_* names, the only values the
# rest of the script uses, or fails as couldn't tell. A probe's answer is v_result, which only a parser sets beyond
# unknown, so nothing from outside can steer an answer but through a parser. Code outside the layer reaches it through
# one dispatcher, ask (which sends a request and parses its answer), and every global is a v_* set first in the globals
# block. Files are read with a size cap and NULs made harmless (read_small), zips are looked into (one regular entry of
# at most 4 KiB) before anything is taken out of them, and stdin is read against the deadline. The log comes from say()
# alone, and say() is given only literals, numbers and v_* values (codes, validated ids and states), never a body or a
# header; it strips control characters and workflow-command markers too. central-lint-test.sh fails the build when code
# outside the layer reads anything raw, or when say() is given anything else.
# The Portal token goes from CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD straight into a curl config file
# (mode 0600, in a mode-700 temp dir) that curl reads with --config: never on a command line, never in a shell variable,
# and xtrace is off. The same for GH_TOKEN. Every request and every wait comes out of one deadline per run,
# CENTRAL_BUDGET seconds, so a server that takes the connection and then stalls holds it no longer than that.
#
# Settings (whole seconds): CENTRAL_BUDGET (per subcommand: exists 1200, published and prepare 300, fetch 600,
# state-fetch 120, publish 2400, await-served 1800), CENTRAL_BACKOFF (the first wait on a throttle
# without Retry-After, 5, doubling) and CENTRAL_BACKOFF_MAX (180), CENTRAL_POLL (between status asks, 15; between repo1
# polls of a missing file, doubling to 300). Every wait is at least 1 s, so a 0 from a setting or a Retry-After can't
# spin. A Retry-After in seconds is honoured; one in any other form (an HTTP date) falls back to the backoff.
# CENTRAL_PORTAL_URL, REPO1_URL and GITHUB_API_URL replace the real hosts for tests and, on GitHub Actions, only in a
# dry run: a run started by hand (workflow_dispatch) with CENTRAL_DRY_RUN=true. A release (a tag) can't point them
# anywhere else: there, setting the first two, or GITHUB_API_URL to anything but https://api.github.com, is a bad
# setting. On GitHub Actions every host is https, but in that dry run, where a host may be http://127.0.0.1:<port>: the
# fake Portal (fake-central.py), a stub in the same job. The dry-run support here (CENTRAL_DRY_RUN, the dryrun-<run id>-
# artifacts, that loopback exception and the dry run's upload to the stub alone) is used by the fake-Portal harness,
# which lives on the branch central-dryrun-harness (kept for good; RELEASING.md says when to run it). release.yml on
# main sets none of it: no step, its own dry_run included, sets CENTRAL_DRY_RUN or a host. That loopback exception
# rather than a self-signed certificate for 127.0.0.1, which curl would trust only through a CA setting the clean
# re-exec drops (or a CA put into the runner's trust store for the whole job): the exception is one check, which a
# release can't reach, as it can't set a host at all, and it adds no setting. Redirects are https anywhere. Off
# Actions, CENTRAL_DRY_RUN=true names the artifacts as a dry run's too (for central-test.sh); on Actions it is refused
# but in a run started by hand.
# The temp dir is made in RUNNER_TEMP (a checked path), else /tmp.
# Needs bash 5, curl, jq, base64, wc, tr, head and unzip, in /usr/bin or /bin.

# --- prologue: begin -------------------------------------------------------------------------------------------------
# The clean re-exec (the threat line above). Nothing here reads a value but to choose what to export.
# First the builtins it uses back from any function of their name (an exported `compgen` would list nothing to drop):
# an assignment can't be shadowed, and in posix mode the special builtin unset is found before any function. Posix
# mode leaves inherit_errexit on when it ends, so that goes back off.
POSIXLY_CORRECT=y; unset -f compgen shopt set unset export exit exec; unset POSIXLY_CORRECT
{ set +x; } 2> /dev/null
shopt -u nocasematch nocaseglob inherit_errexit
IFS=$' \t\n'
pro_keep=' CENTRAL_BUDGET CENTRAL_BACKOFF CENTRAL_BACKOFF_MAX CENTRAL_POLL CENTRAL_PORTAL_URL REPO1_URL GITHUB_API_URL '
pro_keep+=' CENTRAL_DRY_RUN GITHUB_ACTIONS GITHUB_EVENT_NAME GITHUB_OUTPUT GITHUB_RUN_ID GITHUB_RUN_ATTEMPT GITHUB_REPOSITORY GH_TOKEN '
pro_keep+=' CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD RUNNER_TEMP CENTRAL_TEST_PATH PATH LC_ALL PWD OLDPWD SHLVL '
pro_path=/usr/bin:/bin
# (no {m,n} bounds in these regular expressions: glibc compiles a large one slowly; lengths are checked apart)
if [[ ${GITHUB_ACTIONS:-} != true && ${#CENTRAL_TEST_PATH} -le 4000 && ${CENTRAL_TEST_PATH:-} =~ ^/[A-Za-z0-9_./:-]*$ ]]; then
  pro_path=$CENTRAL_TEST_PATH:$pro_path
fi
pro_clean=yes
[[ ${PATH:-} == "$pro_path" && ${LC_ALL:-} == C && -z $(compgen -A function) ]] || pro_clean=no
for pro_name in $(compgen -e); do [[ $pro_keep == *" $pro_name "* ]] || pro_clean=no; done
if [[ $pro_clean == no ]]; then
  for pro_name in $(compgen -A function); do unset -f "$pro_name"; done
  for pro_name in $(compgen -e); do [[ $pro_keep == *" $pro_name "* ]] || export -n "${pro_name?}"; done
  export PATH=$pro_path LC_ALL=C
  # the child sees what is exported now; when that still isn't clean, it would run itself again without end
  for pro_name in $(compgen -e); do [[ $pro_keep == *" $pro_name "* ]] || exit 2; done
  [[ -z $(compgen -A function) && $BASH == /* ]] || exit 2
  exec -- "$BASH" --noprofile --norc -- "$0" "$@"
fi
# --- prologue: end ---------------------------------------------------------------------------------------------------
set -Eeuo pipefail
umask 077

# --- globals: every variable read outside the parse layer is set here first, so none comes from the environment
v_answered="" v_child="" v_tmp="" v_portal_auth="" v_kind="" v_tmp_root=/tmp v_bash=""
declare -i v_deadline=0 v_found=0 v_yes=0 v_no=0 v_i=0 v_wait_for=0 v_pb=0 v_full=0 v_auth_rc=0
v_cmd="" v_proto="=https" v_portal_url="" v_repo1_url="" v_api_url="" v_output="" v_mark="" v_repository="" v_level="" v_text=""
v_group="" v_artifact="" v_version="" v_ext="" v_file="" v_state="" v_bundle="" v_bundle_name="" v_posted=no
v_sid="" v_intent_present=no v_intent_mark="" v_marker="" v_id="" v_result=unknown v_code=000 v_deploy_state=""
v_upload_id="" v_artifact_value="" v_artifact_file="" v_got_id=no v_what="" v_deployment="" v_artifact_name=""
v_artifact_prefix="" v_portal_stub=no
declare -i v_budget=0 v_backoff=0 v_backoff_max=0 v_poll=0 v_crc=99 v_retry_after=-1
v_artifacts=() v_served_g=() v_served_a=() v_served_v=() v_served_ext=() v_ids=()

# --- logging: one way out -------------------------------------------------------------------------------------------
# say [error|warning|notice] <text>: one line on stderr. Control characters (newlines too) become spaces, "::" and "##["
# can't start a workflow command anywhere in it, and it is cut to 400 characters.
say() {
  local level="" s colons='::' legacy='##['
  case ${1:-} in error | warning | notice) level=$1; shift ;; esac
  s="$*"
  s=${s//[[:cntrl:]]/ }
  s=${s//"$colons"/': :'}
  s=${s//"$legacy"/'# #['}
  s=${s:0:400}
  printf '%s%s\n' "${level:+::$level::}" "$s" >&2
}

# answer <word>: the definite answer, the only way to exit 0
answer() {
  [[ $1 =~ ^[a-z-]{1,30}$ ]] || exit 70
  if [[ -n $v_output ]]; then printf 'answer=%s\n' "$1" >> "$v_output"; fi
  printf 'answer=%s\n' "$1"
  v_answered=1
  exit 0
}

# cant <text>: couldn't tell; the step stops
cant() { say error "$* (couldn't tell)"; exit 2; }

on_exit() {
  local rc=$?
  [[ -z $v_child ]] || kill "$v_child" 2> /dev/null || true
  [[ -z $v_tmp ]] || rm -rf -- "$v_tmp"
  # exit 0 is an answer, or nothing: a path that ends without one is couldn't tell
  if (( rc == 0 )) && [[ -z $v_answered ]]; then exit 70; fi
  exit "$rc"
}
on_err() { local -i line=${BASH_LINENO[0]}; say error "central.sh stopped at line $line (couldn't tell)"; }
on_signal() { say error "central.sh was stopped by a signal (couldn't tell)"; exit 143; }
trap on_exit EXIT
trap on_err ERR
trap on_signal TERM INT HUP

usage() {
  say error "usage: central.sh exists <group> <artifact> <version> [jar|pom] | published <group> <version> <artifact>... | fetch <group> <artifact> <version> <file> | state-fetch <version> <state dir> | prepare <version> <state dir> | publish <bundle> <version> <state dir> | await-served < coordinates | say [error|warning|notice] <text>"
  exit 64
}

# nap <seconds>: sleeps at least 1 s, unless that would pass the deadline (then 1)
nap() {
  local -i s=$1
  (( s >= 1 )) || s=1
  (( EPOCHSECONDS + s < v_deadline )) || return 1
  sleep "$s" & v_child=$!
  wait "$v_child"; v_child=""
}

# --- parse layer: begin ----------------------------------------------------------------------------------------------
# The only code that reads anything from outside. Each parser below sets v_* names from a value it has checked against
# an allow-list, or fails (cant, usage, or a return of 1 that its caller turns into one). Messages name what was wrong,
# never the raw value. Code outside reaches the layer through ask alone.

# a letter, digit or _ first: "." and ".." would be path segments, which curl resolves to another file
coord_re='^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$'
version_re='^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$'
# paths given as arguments, GITHUB_OUTPUT or RUNNER_TEMP: no control characters, quotes, ";" or "," (which curl's -F
# would read), and not "-" first (which a command would take for an option); at most 4096 characters (path_ok)
path_re='^[A-Za-z0-9_./ +@=][A-Za-z0-9_./ +@=-]*$'
path_ok() { (( ${#1} <= 4096 )) && [[ $1 =~ $path_re ]]; }

# parse_shell: on GitHub Actions, cant unless the bash running this is /usr/bin/bash (the threat line). The clean
# re-exec runs "$BASH" again, so the child checks the bash the step started, GITHUB_ACTIONS kept. v_bash names that
# bash for the message, when it is a path as path_re allows
parse_shell() {
  [[ ${GITHUB_ACTIONS:-} == true && $BASH != /usr/bin/bash ]] || return 0
  v_bash="a bash whose path central.sh doesn't print"
  if path_ok "$BASH"; then v_bash=$BASH; fi
  cant "On GitHub Actions central.sh runs under /usr/bin/bash alone, and this is $v_bash:" \
    "run it as /usr/bin/bash .github/scripts/central.sh"
}

# parse_command <word>: v_cmd, one of the subcommands, or usage
parse_command() {
  case $1 in
    exists | published | fetch | state-fetch | prepare | publish | await-served | say) v_cmd=$1 ;;
    *) usage ;;
  esac
}

# parse_seconds <name> <value>: <name> (a v_*) set to a whole number of seconds; 1 when <value> isn't one
parse_seconds() {
  [[ $2 =~ ^[0-9]{1,6}$ ]] || return 1
  printf -v "$1" '%d' "$(( 10#$2 ))"
}

# parse_settings: every setting from the environment. v_budget, v_backoff, v_backoff_max and v_poll (whole seconds),
# v_portal_url, v_repo1_url and v_api_url (plain http(s) URLs, https on Actions, the real hosts unless replaced off
# Actions or in a dry run), v_output (GITHUB_OUTPUT, a path, or empty), v_tmp_root (RUNNER_TEMP, a directory, or /tmp),
# v_mark (this attempt's intent marker, empty without a valid run id and attempt: this_attempt refuses then),
# v_artifact_prefix (dryrun-<run id>- in a dry run, else empty) and v_portal_stub (yes when the Portal is
# http://127.0.0.1[:<port>], the fake Portal, else no)
parse_settings() {
  local budget u portal=https://central.sonatype.com repo1=https://repo1.maven.org/maven2 api=https://api.github.com
  local url_re='^https?://[A-Za-z0-9.:-]+(/[A-Za-z0-9._/-]*)?$' actions=no dry=no
  local loopback_re='^http://127\.0\.0\.1(:[0-9]{1,5})?(/[A-Za-z0-9._/-]*)?$' plain=no
  local stub_re='^http://127\.0\.0\.1(:[0-9]{1,5})?$'
  case $v_cmd in
    exists) budget=1200 ;;
    published | prepare) budget=300 ;;
    fetch) budget=600 ;;
    state-fetch) budget=120 ;;
    publish) budget=2400 ;;
    await-served) budget=1800 ;;
  esac
  parse_seconds v_budget "${CENTRAL_BUDGET:-$budget}" || cant "CENTRAL_BUDGET must be a whole number of seconds"
  parse_seconds v_backoff "${CENTRAL_BACKOFF:-5}" || cant "CENTRAL_BACKOFF must be a whole number of seconds"
  parse_seconds v_backoff_max "${CENTRAL_BACKOFF_MAX:-180}" || cant "CENTRAL_BACKOFF_MAX must be a whole number of seconds"
  parse_seconds v_poll "${CENTRAL_POLL:-15}" || cant "CENTRAL_POLL must be a whole number of seconds"

  if [[ ${GITHUB_ACTIONS:-} == true ]]; then actions=yes; fi
  if [[ ${GITHUB_EVENT_NAME:-} == workflow_dispatch && ${CENTRAL_DRY_RUN:-} == true ]]; then dry=yes; fi
  if [[ $actions == no && ${CENTRAL_DRY_RUN:-} == true ]]; then dry=yes; fi
  if [[ $actions == yes && $dry == no && ${CENTRAL_DRY_RUN:-} == true ]]; then
    cant "CENTRAL_DRY_RUN=true may be set only in a run started by hand"
  fi
  if [[ -n ${CENTRAL_PORTAL_URL:-} || -n ${REPO1_URL:-} || ( -n ${GITHUB_API_URL:-} && $GITHUB_API_URL != "$api" ) ]]; then
    # The hosts are fixed for a release. On GitHub Actions they may be replaced only in a run started by hand that sets
    # CENTRAL_DRY_RUN=true (main's release.yml never does; the harness on branch central-dryrun-harness does); a
    # release, which a tag starts, can't be pointed at another Portal, repository or GitHub API by any setting. The
    # runner sets GITHUB_API_URL to the real one.
    if [[ $actions == yes && $dry == no ]]; then
      cant "CENTRAL_PORTAL_URL, REPO1_URL and GITHUB_API_URL (but https://api.github.com) may be set only in a dry run started by hand"
    fi
    portal=${CENTRAL_PORTAL_URL:-$portal}
    repo1=${REPO1_URL:-$repo1}
    api=${GITHUB_API_URL:-$api}
  fi
  for u in "$portal" "$repo1" "$api"; do
    [[ $u =~ $url_re ]] || cant "a host URL setting isn't a plain http(s) URL"
    # on Actions, http only to the fake Portal on this runner's loopback, in a dry run started by hand (see the head)
    if [[ $actions == yes && $u != https://* ]]; then
      [[ $dry == yes && $u =~ $loopback_re ]] || cant "on GitHub Actions every host URL must be https (but http://127.0.0.1 in a dry run started by hand)"
      plain=yes
    fi
  done
  v_portal_url=${portal%/} v_repo1_url=${repo1%/} v_api_url=${api%/}
  v_portal_stub=no
  if [[ $v_portal_url =~ $stub_re ]]; then v_portal_stub=yes; fi
  # and curl itself: https alone on Actions (and http only when a host is that loopback one), and a redirect (GitHub's
  # artifact downloads) https anywhere
  v_proto='=http,https'
  if [[ $actions == yes && $plain == no ]]; then v_proto='=https'; fi

  v_output=""
  if [[ -n ${GITHUB_OUTPUT:-} ]]; then
    path_ok "$GITHUB_OUTPUT" || cant "GITHUB_OUTPUT isn't a path central.sh writes to"
    v_output=$GITHUB_OUTPUT
  fi
  v_tmp_root=/tmp
  if [[ -n ${RUNNER_TEMP:-} ]]; then
    path_ok "$RUNNER_TEMP" && [[ $RUNNER_TEMP == /* && -d $RUNNER_TEMP && ! -L $RUNNER_TEMP ]] || cant "RUNNER_TEMP isn't a directory central.sh makes its temp dir in"
    v_tmp_root=$RUNNER_TEMP
  fi
  v_mark=""
  if [[ ${GITHUB_RUN_ID:-} =~ ^[0-9]{1,20}$ && ${GITHUB_RUN_ATTEMPT:-} =~ ^[0-9]{1,6}$ ]]; then
    v_mark="run=$GITHUB_RUN_ID attempt=$GITHUB_RUN_ATTEMPT"
  fi
  v_artifact_prefix=""
  if [[ $dry == yes ]]; then
    [[ ${GITHUB_RUN_ID:-} =~ ^[0-9]{1,20}$ ]] || cant "GITHUB_RUN_ID must be set in a dry run (its artifacts are named by it)"
    v_artifact_prefix="dryrun-$GITHUB_RUN_ID-"
  fi
}

# parse_version <value>: v_version, a Fornax4j release version, or cant
parse_version() {
  [[ $1 =~ $version_re ]] || cant "not a version"
  v_version=$1
}

# parse_coordinate <name> <part|packaging> <value>: <name> set to <value>, a part of a Maven coordinate (a group,
# artifact or version: letters, digits, _ . -, not starting with . or -) or a packaging (jar or pom); 1 when it isn't
parse_coordinate() {
  case $2 in
    part) [[ $3 =~ $coord_re ]] || return 1 ;;
    packaging) [[ $3 == jar || $3 == pom ]] || return 1 ;;
    *) return 1 ;;
  esac
  printf -v "$1" '%s' "$3"
}

# parse_path <name> <value>: <name> set to <value>, a path as path_re allows; 1 when it isn't one
parse_path() {
  path_ok "$2" || return 1
  printf -v "$1" '%s' "$2"
}

# read_small <name> <file> <cap>: <name> set to the file's text (trailing line ends dropped), a regular file (not a
# link) of at most <cap> bytes; a NUL in it becomes \001, which no parser allows, so bash never drops one. 1 otherwise.
read_small() {
  local got size
  [[ -f $2 && ! -L $2 ]] || return 1
  size=$(wc -c < "$2") || return 1
  [[ $size =~ ^[[:space:]]*([0-9]{1,12})[[:space:]]*$ ]] && (( 10#${BASH_REMATCH[1]} <= $3 )) || return 1
  got=$(head -c "$3" < "$2" | tr '\000' '\001') || return 1
  printf -v "$1" '%s' "$got"
}

# parse_deployment_id <plain|answer> <file>: v_id, a Central Portal deployment id (hex digits and dashes, 8 to 64),
# from a kept id file (spaces and line ends dropped) or the Portal's answer to an upload (the id, quoted or not, alone);
# 1 when the file doesn't hold one
parse_deployment_id() {
  local s
  v_id=""
  read_small s "$2" 4096 || return 1
  case $1 in
    plain)
      s=${s//[$' \r\n']/}
      [[ $s =~ ^[0-9a-fA-F-]{8,64}$ ]] || return 1
      v_id=$s ;;
    answer)
      [[ $s =~ ^[[:space:]]*\"?([0-9a-fA-F-]{8,64})\"?[[:space:]]*$ ]] || return 1
      v_id=${BASH_REMATCH[1]} ;;
    *) return 1 ;;
  esac
}

# parse_intent_marker <file>: v_marker, an intent marker ("run=<id> attempt=<n>"); 1 when the file doesn't hold one
parse_intent_marker() {
  local m
  v_marker=""
  read_small m "$1" 4096 || return 1
  [[ $m =~ ^run=[0-9]{1,20}\ attempt=[0-9]{1,6}$ ]] || return 1
  v_marker=$m
}

# parse_state <dir>: what a state dir holds: intent (written before the upload), posted (written just before the POST),
# and id (the deployment). v_sid, the id, or empty without one (cant on a garbled one); v_intent_present, yes or no;
# v_intent_mark, the marker, or "invalid" when the intent file holds something else; v_posted, yes when the upload was
# sent from this dir before.
parse_state() {
  v_sid="" v_intent_present=no v_intent_mark="" v_posted=no
  if [[ -e $1/id || -L $1/id ]]; then
    parse_deployment_id plain "$1/id" || cant "The state dir's id file doesn't hold a deployment id: look at the Central Portal's deployments"
    v_sid=$v_id
  fi
  if [[ -e $1/intent || -L $1/intent ]]; then
    v_intent_present=yes v_intent_mark=invalid
    if parse_intent_marker "$1/intent"; then v_intent_mark=$v_marker; fi
  fi
  if [[ -e $1/posted || -L $1/posted ]]; then v_posted=yes; fi
}

# parse_served: stdin's lines, <group> <artifact> <version> [jar|pom] (blank lines skipped; at most 1000 lines of 1000
# characters, each read before the deadline), into v_served_g, v_served_a, v_served_v and v_served_ext; cant on a line
# that isn't one, or on none
parse_served() {
  local line f one; local -i n=0 left rc
  v_served_g=() v_served_a=() v_served_v=() v_served_ext=()
  while :; do
    left=$(( v_deadline - EPOCHSECONDS ))
    (( left >= 1 )) || cant "stdin wasn't read within this check's $v_budget s"
    line="" rc=0
    IFS= read -r -t "$left" -n 1001 line || rc=$?
    (( rc <= 128 )) || cant "stdin wasn't read within this check's $v_budget s"
    if (( rc != 0 )) && [[ -z $line ]]; then break; fi
    n=$(( n + 1 ))
    (( n <= 1000 && ${#line} <= 1000 )) || cant "stdin has more than 1000 lines, or a line over 1000 characters"
    [[ -n ${line// /} ]] || continue
    read -ra f <<< "$line"
    { (( ${#f[@]} == 3 || ${#f[@]} == 4 )) && parse_coordinate one packaging "${f[3]:-jar}"; } \
      || cant "line $n on stdin is not <group> <artifact> <version> [jar|pom]"
    v_served_ext+=("$one")
    parse_coordinate one part "${f[0]}" || cant "not a Maven coordinate: the group on line $n of stdin"
    v_served_g+=("$one")
    parse_coordinate one part "${f[1]}" || cant "not a Maven coordinate: the artifact on line $n of stdin"
    v_served_a+=("$one")
    parse_coordinate one part "${f[2]}" || cant "not a Maven coordinate: the version on line $n of stdin"
    v_served_v+=("$one")
  done
  (( ${#v_served_g[@]} )) || cant "no files on stdin"
}

# The Portal token, straight into a curl config file: never in a variable or on a command line. 1 when it isn't set,
# 2 when the file couldn't be made.
make_portal_auth() {
  { set +x; } 2> /dev/null
  [[ -n ${CENTRAL_PORTAL_USERNAME:-} && -n ${CENTRAL_PORTAL_PASSWORD:-} ]] || return 1
  printf 'header = "Authorization: Bearer ' > "$v_tmp/portal.cfg" || return 2
  printf '%s:%s' "$CENTRAL_PORTAL_USERNAME" "$CENTRAL_PORTAL_PASSWORD" | base64 -w0 >> "$v_tmp/portal.cfg" || return 2
  printf '"\n' >> "$v_tmp/portal.cfg" || return 2
  v_portal_auth=$v_tmp/portal.cfg
}
need_portal() { [[ -n $v_portal_auth ]] || cant "CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD must be set"; }
# GH_TOKEN, the same way, into github.cfg. GitHub's installation tokens, github.token among them, are ghs_<app id>_<a
# JWT> since October 2026: some 520 characters, of a length that varies with what they carry (#1247). So the bound is
# far above that, and checked apart from the characters, as the other lengths here are.
make_github_auth() {
  { set +x; } 2> /dev/null
  [[ -n ${GH_TOKEN:-} ]] && (( ${#GH_TOKEN} <= 4096 )) && [[ $GH_TOKEN =~ ^[A-Za-z0-9_.-]+$ ]] || cant "GH_TOKEN must be set"
  { printf 'header = "Authorization: Bearer '; printf '%s' "$GH_TOKEN"; printf '"\n'; } > "$v_tmp/github.cfg"
  unset GH_TOKEN
}

# parse_say <args...>: v_level (error, warning, notice or empty) and v_text, for the say subcommand
parse_say() {
  v_level=""
  case ${1:-} in error | warning | notice) v_level=$1; shift ;; esac
  v_text="$*"
}

# parse_args <args...>: the dispatcher, each subcommand's arguments (and the environment and state it needs) into v_*
parse_args() {
  local one
  case $v_cmd in
    exists)
      (( $# == 3 || $# == 4 )) || usage
      parse_coordinate v_ext packaging "${4:-jar}" || usage
      parse_coordinate v_group part "$1" || cant "not a Maven coordinate: the group"
      parse_coordinate v_artifact part "$2" || cant "not a Maven coordinate: the artifact"
      parse_coordinate v_version part "$3" || cant "not a Maven coordinate: the version" ;;
    published)
      (( $# >= 3 )) || usage
      need_portal
      parse_coordinate v_group part "$1" || cant "not a Maven coordinate: the group"
      parse_coordinate v_version part "$2" || cant "not a Maven coordinate: the version"
      shift 2
      for one in "$@"; do
        parse_coordinate one part "$one" || cant "not a Maven coordinate: an artifact"
        v_artifacts+=("$one")
      done ;;
    fetch)
      (( $# == 4 )) || usage
      parse_coordinate v_group part "$1" || cant "not a Maven coordinate: the group"
      parse_coordinate v_artifact part "$2" || cant "not a Maven coordinate: the artifact"
      parse_coordinate v_version part "$3" || cant "not a Maven coordinate: the version"
      parse_path v_file "$4" || cant "not a path central.sh writes the jar to"
      v_ext=jar ;;
    state-fetch)
      (( $# == 2 )) || usage
      parse_version "$1"
      parse_path v_state "$2" || cant "not a state dir path"
      [[ ${GITHUB_REPOSITORY:-} =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || cant "GITHUB_REPOSITORY must be set"
      v_repository=$GITHUB_REPOSITORY
      make_github_auth
      mkdir -p -- "$v_state" ;;
    prepare)
      (( $# == 2 )) || usage
      parse_version "$1"
      { parse_path v_state "$2" && [[ -d $v_state ]]; } || cant "no state dir"
      need_portal
      parse_state "$v_state" ;;
    publish)
      (( $# == 3 )) || usage
      parse_version "$2"
      { parse_path v_bundle "$1" && [[ -f $v_bundle ]]; } || cant "no bundle"
      v_bundle_name=${v_bundle##*/}
      { parse_path v_state "$3" && [[ -d $v_state ]]; } || cant "no state dir"
      need_portal
      parse_state "$v_state" ;;
    await-served)
      (( $# == 0 )) || usage
      parse_served ;;
  esac
}

# --- what curl brought back. http (below) returns curl's exit and leaves the status in $v_tmp/code, the body in
# $v_tmp/body and the headers in $v_tmp/headers; these turn them into v_result, the one answer to a request: yes/no,
# state (v_deploy_state), id (v_upload_id), list (v_ids), got (v_artifact_value), retry (worth asking again: a throttle,
# a 5xx, no connection) or unknown.

# parse_exchange <retry|once> <curl exit>: v_crc, curl's exit (99: no time was left to ask), and v_code, the HTTP status
# (000 when none); v_result unknown. 1 when curl got no answer at all (timed out, refused, dropped): v_result is then
# retry if asking again is safe (retry) and there was time to ask, else unknown.
parse_exchange() {
  local c=""
  v_result=unknown v_crc=99 v_code=000
  if [[ $2 =~ ^[0-9]{1,3}$ ]]; then v_crc=$2; fi
  if read_small c "$v_tmp/code" 16; then :; else c=""; fi
  if [[ $c =~ ^[0-9]{3}$ ]]; then v_code=$c; fi
  (( v_crc != 0 )) || return 0
  if (( v_crc != 99 )) && [[ $1 == retry ]]; then v_result=retry; fi
  return 1
}

# parse_portal_published <curl exit>: GET /api/v1/publisher/published; yes or no only from a JSON object whose published
# is a boolean
parse_portal_published() {
  local j
  parse_exchange retry "$1" || return 0
  case $v_code in
    200)
      j=$(jq -r 'if type == "object" and (.published | type) == "boolean" then .published | tostring else "-" end' "$v_tmp/body" 2> /dev/null < /dev/null) || j=-
      case $j in true) v_result=yes ;; false) v_result=no ;; esac ;;
    429 | 5??) v_result=retry ;;
  esac
}

# parse_portal_status <curl exit> <name>: POST /api/v1/publisher/status; state, with v_deploy_state ([A-Z_], 1 to 40),
# only when the deployment's deploymentName is <name> (fornax4j-<version>), as an id kept in an artifact could be
# another version's
parse_portal_status() {
  local j
  v_deploy_state=""
  parse_exchange retry "$1" || return 0
  case $v_code in
    200)
      j=$(jq -r --arg n "$2" 'if type == "object" and (.deploymentState | type) == "string" and .deploymentName == $n
            then .deploymentState else "-" end' "$v_tmp/body" 2> /dev/null < /dev/null) || j=-
      if [[ $j =~ ^[A-Z_]{1,40}$ ]]; then v_result=state v_deploy_state=$j; fi ;;
    429 | 5??) v_result=retry ;;
  esac
}

# parse_upload_answer <curl exit>: POST /api/v1/publisher/upload; id (v_upload_id) from a 200 or 201 whose body is an id
# alone. Anything else -- a 4xx, a 429, a 5xx, no answer, a body that isn't an id -- is unknown: it may have taken the
# bundle, and it is never asked again. (The Portal documents no refusal whose form says it took nothing.)
parse_upload_answer() {
  v_upload_id=""
  parse_exchange once "$1" || return 0
  case $v_code in
    200 | 201) if parse_deployment_id answer "$v_tmp/body"; then v_result=id v_upload_id=$v_id; fi ;;
  esac
  [[ $v_result == id ]] || v_result=unknown
}

# parse_repo1_answer <curl exit>: a HEAD or GET of repo1; yes on a 200, no on a plain 404, retry on a 404 with
# Retry-After (repo1 throttles with those too), a 403, a 429 or a 5xx; else unknown
parse_repo1_answer() {
  parse_exchange retry "$1" || return 0
  case $v_code in
    200) v_result=yes ;;
    404) if grep -qi '^retry-after:' "$v_tmp/headers" 2> /dev/null < /dev/null; then v_result=retry; else v_result=no; fi ;;
    403 | 429 | 5??) v_result=retry ;;
  esac
}

# parse_zip_entry <name>: $v_tmp/body is a zip of one regular file <name> of at most 4 KiB, which goes to
# $v_tmp/unzip/<name> (at most 4 KiB of it whatever its header says); cant otherwise. Not a directory or a link (d or l
# in zipinfo's mode)
parse_zip_entry() {
  local names list zre='^[^dl ][^ ]* ([0-9]{1,4})$'
  rm -rf -- "$v_tmp/unzip"; mkdir -- "$v_tmp/unzip"
  unzip -tqq "$v_tmp/body" < /dev/null > /dev/null 2>&1 || cant "The artifact $v_artifact_name isn't a zip"
  names=$(unzip -Z1 "$v_tmp/body" < /dev/null 2> /dev/null | head -c 4096) || cant "The artifact $v_artifact_name isn't a zip"
  [[ $names == "$1" ]] || cant "The artifact $v_artifact_name holds something other than its $v_kind file"
  list=$(unzip -Z -l "$v_tmp/body" < /dev/null 2> /dev/null | head -c 4096 | awk -v n="$1" '$NF == n { print $1, $4 }') \
    || cant "The artifact $v_artifact_name isn't a zip"
  [[ $list =~ $zre ]] && (( 10#${BASH_REMATCH[1]} <= 4096 )) \
    || cant "The artifact $v_artifact_name holds something other than its $v_kind file (a regular file of at most 4 KiB)"
  { unzip -o -qq -p "$v_tmp/body" "$1" < /dev/null 2> /dev/null || true; } | head -c 4096 > "$v_tmp/unzip/$1"
}

# parse_github_artifacts <curl exit> artifacts <name>: GitHub's listing of the artifacts named <name>: list, with v_ids
# the ids of those not expired and not from a fork's pull request, from a listing of at most 100 that GitHub says is
# whole. parse_github_artifacts <curl exit> zip <intent|id>: one artifact's zip: got, with v_artifact_value the intent
# marker or the deployment id it holds, as its one file of that name (or, for intent, id: a release's from before
# #1126), and v_artifact_file that file's name; cant when it holds anything else (v_artifact_name names it)
parse_github_artifacts() {
  local j
  v_artifact_value="" v_artifact_file=""
  [[ $2 != artifacts ]] || v_ids=()
  parse_exchange retry "$1" || return 0
  case $2:$v_code in
    artifacts:200)
      # A fork's pull request runs here without the Portal token, so an artifact one kept says nothing of an upload
      # (and could name any id): only one GitHub says came from a fork is left out.
      j=$(jq -r --arg n "$3" 'def from_fork: (.workflow_run | type) == "object" and (.workflow_run.repository_id | type) == "number"
            and (.workflow_run.head_repository_id | type) == "number" and .workflow_run.head_repository_id != .workflow_run.repository_id;
          if type == "object" and (.total_count | type) == "number" and .total_count <= 100
            and (.artifacts | type) == "array" and (.artifacts | length) == .total_count
            and all(.artifacts[]; type == "object" and (.id | type) == "number" and (.name | type) == "string" and (.expired | type) == "boolean")
          then "ids:" + ([.artifacts[] | select(.name == $n and .expired == false and (from_fork | not)) | .id | tostring] | join(" ")) else "-" end' "$v_tmp/body" 2> /dev/null < /dev/null) || j=-
      if (( ${#j} <= 2000 )) && [[ $j =~ ^ids:([0-9 ]*)$ ]]; then v_result=list; read -ra v_ids <<< "${BASH_REMATCH[1]}"; fi ;;
    zip:200)
      case $3 in
        intent)
          # A release from before #1126 kept its deployment's id under the intent marker's name, as its one file id
          # (#1251): that is a kept upload with that id, as an -id artifact's is, never a garbled marker
          if [[ $(unzip -Z1 "$v_tmp/body" < /dev/null 2> /dev/null | head -c 4096) == id ]]; then
            parse_zip_entry id
            parse_deployment_id plain "$v_tmp/unzip/id" || cant "The artifact $v_artifact_name doesn't hold a deployment id"
            v_artifact_value=$v_id v_artifact_file=id
          else
            parse_zip_entry intent
            parse_intent_marker "$v_tmp/unzip/intent" || cant "The artifact $v_artifact_name isn't an intent marker"
            v_artifact_value=$v_marker v_artifact_file=intent
          fi ;;
        id)
          parse_zip_entry id
          parse_deployment_id plain "$v_tmp/unzip/id" || cant "The artifact $v_artifact_name doesn't hold a deployment id"
          v_artifact_value=$v_id v_artifact_file=id ;;
        *) return 0 ;;
      esac
      v_result=got ;;
    *:429 | *:5??) v_result=retry ;;
  esac
}

# parse_answer <kind> <expect> <curl exit>: the parser for a kind of request (published, status, upload, head, get,
# artifacts, zip), given what it expects (status: the deployment's name; artifacts: the artifacts' name; zip: the file
# in it)
parse_answer() {
  case $1 in
    published) parse_portal_published "$3" ;;
    status) parse_portal_status "$3" "$2" ;;
    upload) parse_upload_answer "$3" ;;
    head | get) parse_repo1_answer "$3" ;;
    artifacts | zip) parse_github_artifacts "$3" "$1" "$2" ;;
    *) parse_exchange once "$3" || true; v_result=unknown ;;
  esac
}

# parse_retry_after: v_retry_after, the last request's Retry-After in whole seconds, or -1 when there is none in that
# form (an HTTP date is none)
parse_retry_after() {
  local ra
  v_retry_after=-1
  ra=$(head -c 65536 "$v_tmp/headers" 2> /dev/null < /dev/null | tr -d '\000\r' | awk 'tolower($1) == "retry-after:" { v = $2 } END { print v }') || ra=""
  if [[ $ra =~ ^[0-9]{1,6}$ ]]; then v_retry_after=$(( 10#$ra )); fi
}

# http <cap> <method> <url> [curl args...]: one request, cut off at <cap> seconds or the deadline, whichever is first.
# Returns curl's exit (99: no time left to ask), and leaves the status in $v_tmp/code, the body in $v_tmp/body and the
# headers in $v_tmp/headers, for a parser. In the background and waited for, so a TERM stops it at once. -q: no .curlrc.
# v_proto: https alone on Actions; redirects are followed to https alone.
http() {
  local cap=$1 method=$2 url=$3; local -i left mt rc=0; shift 3
  rm -f -- "$v_tmp/body" "$v_tmp/headers" "$v_tmp/code"
  left=$(( v_deadline - EPOCHSECONDS ))
  (( left >= 1 )) || return 99
  mt=$(( left < cap ? left : cap ))
  if [[ $method == HEAD ]]; then set -- --head "$@"; else set -- -X "$method" "$@"; fi
  curl -q -sS --proto "$v_proto" --proto-redir =https --connect-timeout $(( mt < 15 ? mt : 15 )) --max-time "$mt" \
      -o "$v_tmp/body" -D "$v_tmp/headers" -w '%{http_code}' "$@" "$url" > "$v_tmp/code" 2> "$v_tmp/curl-errors" < /dev/null &
  v_child=$!
  wait "$v_child" || rc=$?
  v_child=""
  return "$rc"
}

# ask <kind> <expect> <cap> <method> <url> [curl args...]: the dispatcher, the one way code outside the layer reaches it:
# http + parse_answer, asked again on a retry (after Retry-After in seconds when given, else the backoff; at least 1 s)
# while time is left. Ends with v_result anything but retry. v_what says what is asked, for the log.
# An upload (kind upload) is sent at most once, whatever comes back: <state dir>/posted is written before it, and a
# state dir that has one is refused here as well as by publish.
ask() {
  local kind=$1 expect=$2 why; local -i backoff=$v_backoff w rc; shift 2
  if [[ $kind == upload ]]; then
    { [[ $v_posted == no && -n $v_state && ! -e $v_state/posted && ! -L $v_state/posted ]] \
        && printf '%s\n' "$v_mark" > "$v_state/posted"; } || cant "the upload was sent from this state dir before"
    v_posted=yes
    rc=0; http "$@" || rc=$?
    parse_answer upload - "$rc"
    [[ $v_result == id ]] || v_result=unknown
    return 0
  fi
  while :; do
    rc=0; http "$@" || rc=$?
    parse_answer "$kind" "$expect" "$rc"
    [[ $v_result == retry ]] || return 0
    parse_retry_after
    if (( v_retry_after >= 0 )); then w=$v_retry_after; why="asked to wait"
    else w=$backoff; why="backing off"; backoff=$(( backoff * 2 > v_backoff_max ? v_backoff_max : backoff * 2 )); fi
    (( w >= 1 )) || w=1
    if ! nap "$w"; then
      say "$v_what: answered $v_code (curl $v_crc), and waiting $w s more would pass this check's $v_budget s"
      v_result=unknown; return 0
    fi
    say "$v_what: answered $v_code (curl $v_crc); $why $w s"
  done
}

# --- at entry: the bash, the subcommand, the settings, the token, then the subcommand's arguments
parse_shell
[[ -n ${EPOCHSECONDS:-} ]] || cant "central.sh needs bash 5"
parse_command "${1:-}"; shift
if [[ $v_cmd == say ]]; then
  parse_say "$@"
  if [[ -n $v_level ]]; then say "$v_level" "$v_text"; else say "$v_text"; fi
  v_answered=1; exit 0
fi
parse_settings
v_deadline=$(( EPOCHSECONDS + v_budget ))
v_tmp=$(mktemp -d -p "$v_tmp_root" central.XXXXXXXX)
chmod 700 -- "$v_tmp"
make_portal_auth || v_auth_rc=$?
unset CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD
(( v_auth_rc != 2 )) || cant "The Portal token's curl config couldn't be made"
parse_args "$@"
# --- parse layer: end ------------------------------------------------------------------------------------------------

# --- requests -----------------------------------------------------------------------------------------------------------
# portal_published: the Portal on v_group v_artifact v_version; v_result yes, no or unknown
portal_published() {
  v_what="the Central Portal, on whether $v_artifact $v_version is published"
  ask published - 60 GET "$v_portal_url/api/v1/publisher/published?namespace=$v_group&name=$v_artifact&version=$v_version" \
      --config "$v_portal_auth" --max-filesize 1048576
}
# repo1_probe <head|get>: repo1 on v_group v_artifact v_version v_ext; v_result yes, no or unknown. A GET (a natives
# jar, the largest about 100 MB) is cut off past 400 MiB.
repo1_probe() {
  local kind=$1 method=GET; local -i cap=60
  [[ $kind == get ]] && cap=600
  [[ $kind == head ]] && method=HEAD
  v_what="repo1.maven.org, on $v_artifact-$v_version.$v_ext"
  ask "$kind" - "$cap" "$method" "$v_repo1_url/${v_group//.//}/$v_artifact/$v_version/$v_artifact-$v_version.$v_ext" \
      --max-filesize 419430400
}

# --- the state of an upload ---------------------------------------------------------------------------------------------
this_attempt() {   # v_mark is the intent marker this attempt writes; there must be one
  [[ -n $v_mark ]] || cant "GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT must be set (the upload's intent marker names the attempt)"
}
intent_stop() {   # an attempt may have uploaded, and nothing says which deployment: only a person can tell
  say error "An attempt meant to upload Fornax4j $v_version to the Central Portal and kept no deployment id, so it may or may not have uploaded. Nothing is uploaded until a person checks: on central.sonatype.com, Publish, Deployments, find the deployments named fornax4j-$v_version (couldn't tell)"
  say "  PUBLISHED: Central has it. Re-run, and this step finds it published."
  say "  PUBLISHING, VALIDATED, VALIDATING or PENDING: wait until it is PUBLISHED, then re-run."
  say "  FAILED: Central refused it. Fix it on main and release the next patch version."
  say "  None at all: no upload happened. Delete the artifact ${v_artifact_prefix}central-deployment-$v_version (Actions, the run that kept it, Artifacts), then re-run."
  exit 2
}

# wait_deployment: until deployment v_deployment is PUBLISHING (validated, being published), PUBLISHED or FAILED;
# answers. The Portal must name the deployment fornax4j-<version>, as the upload did.
wait_deployment() {
  v_what="the Central Portal, on deployment $v_deployment"
  while :; do
    ask status "fornax4j-$v_version" 60 POST "$v_portal_url/api/v1/publisher/status?id=$v_deployment" \
        --config "$v_portal_auth" --max-filesize 1048576
    [[ $v_result == state ]] || cant "The Central Portal gave no state for deployment $v_deployment of fornax4j-$v_version (answered $v_code)"
    case $v_deploy_state in
      PUBLISHED) say "Deployment $v_deployment is PUBLISHED"; answer published ;;
      PUBLISHING) say "Deployment $v_deployment is PUBLISHING: validated, and Central is publishing it"; answer publishing ;;
      FAILED) say error "The Central Portal failed deployment $v_deployment: its validation errors are on central.sonatype.com, Publish, Deployments"; answer failed ;;
    esac
    say "Deployment $v_deployment is $v_deploy_state: asking again in $v_poll s"
    nap "$v_poll" || cant "Deployment $v_deployment is still $v_deploy_state after this check's $v_budget s; run it again, which waits on the same deployment"
  done
}

# --- subcommands --------------------------------------------------------------------------------------------------------
case $v_cmd in
  exists)
    if [[ -n $v_portal_auth ]]; then
      # the Portal gets a quarter of the budget (at least 30 s), so that repo1 still has time when the Portal can't tell
      v_pb=$(( v_budget / 4 > 30 ? v_budget / 4 : 30 ))
      v_full=$v_deadline v_deadline=$(( EPOCHSECONDS + (v_pb < v_budget ? v_pb : v_budget) ))
      portal_published
      v_deadline=$v_full
      case $v_result in
        yes) say "$v_artifact $v_version is on Maven Central (the Central Portal says it is published)"; answer yes ;;
        no) say "$v_artifact $v_version isn't on Maven Central (the Central Portal says it isn't published)"; answer no ;;
      esac
      say "The Central Portal couldn't tell whether $v_artifact $v_version is published (answered $v_code): asking repo1.maven.org"
    fi
    repo1_probe head
    case $v_result in
      yes) say "$v_artifact $v_version is on Maven Central (repo1.maven.org)"; answer yes ;;
      no) say "$v_artifact $v_version isn't on Maven Central (a 404 from repo1.maven.org)"; answer no ;;
    esac
    cant "Whether $v_artifact $v_version is on Maven Central: repo1.maven.org last answered $v_code, which isn't saying it's not there" ;;

  published)
    v_yes=0 v_no=0
    for v_artifact in "${v_artifacts[@]}"; do
      portal_published
      case $v_result in
        yes) v_yes=$(( v_yes + 1 )) ;;
        no) v_no=$(( v_no + 1 )) ;;
        *) cant "The Central Portal couldn't tell whether $v_artifact $v_version is published (answered $v_code)" ;;
      esac
    done
    say "The Central Portal says $v_yes of ${#v_artifacts[@]} are published at $v_version"
    if (( v_no == 0 )); then answer yes; elif (( v_yes == 0 )); then answer no; else answer mixed; fi ;;

  fetch)
    repo1_probe get
    case $v_result in
      yes) mv -- "$v_tmp/body" "$v_file"; say "Downloaded $v_artifact-$v_version.jar from repo1.maven.org"; answer fetched ;;
      no) say "$v_artifact $v_version isn't on Maven Central (a 404 from repo1.maven.org)"; answer absent ;;
    esac
    cant "Downloading $v_artifact-$v_version.jar: repo1.maven.org last answered $v_code" ;;

  state-fetch)
    v_found=0
    for v_kind in intent id; do
      v_artifact_name=${v_artifact_prefix}central-deployment-$v_version; [[ $v_kind == intent ]] || v_artifact_name+=-id
      v_what="GitHub, on the artifact $v_artifact_name"
      ask artifacts "$v_artifact_name" 30 GET \
          "$v_api_url/repos/$v_repository/actions/artifacts?name=$v_artifact_name&per_page=100" \
          --config "$v_tmp/github.cfg" -H 'Accept: application/vnd.github+json' --max-filesize 1048576
      [[ $v_result == list ]] || cant "GitHub didn't list the artifacts named $v_artifact_name (answered $v_code)"
      (( ${#v_ids[@]} <= 1 )) || cant "${#v_ids[@]} artifacts are named $v_artifact_name; there should be one at most"
      (( ${#v_ids[@]} == 1 )) || continue
      v_what="GitHub, downloading $v_artifact_name"
      ask zip "$v_kind" 60 GET "$v_api_url/repos/$v_repository/actions/artifacts/${v_ids[0]}/zip" \
          --config "$v_tmp/github.cfg" -L --max-filesize 1048576
      [[ $v_result == got ]] || cant "GitHub didn't give the artifact $v_artifact_name (answered $v_code)"
      # an id from both a pre-#1126 artifact and an -id one: two uploads, or one named twice; a person can tell which
      [[ $v_artifact_file != id || $v_got_id == no ]] || cant "Two artifacts of Fornax4j $v_version name a deployment id"
      [[ $v_artifact_file != id ]] || v_got_id=yes
      printf '%s\n' "$v_artifact_value" > "$v_state/$v_artifact_file"
      v_found=$(( v_found + 1 ))
      say "Found $v_artifact_name (artifact ${v_ids[0]})"
    done
    if (( v_found )); then answer found; fi
    say "No run of $v_repository kept an upload of Fornax4j $v_version"
    answer none ;;

  prepare)
    if [[ -n $v_sid ]]; then
      # publish waits on it, and never uploads again: whether Central has the version yet changes nothing
      say "An earlier attempt uploaded deployment $v_sid: not asking whether Fornax4j $v_version is published"
      answer deployment
    fi
    v_group=org.fornax4j v_artifact=fornax-core
    portal_published
    case $v_result in
      yes) say notice "Fornax4j $v_version is already published on Maven Central: not uploading it again"; answer published ;;
      no) ;;
      *) cant "Whether Fornax4j $v_version is published: the Central Portal answered $v_code, so nothing was uploaded; re-run the job" ;;
    esac
    # published:false isn't "absent" by itself: a deployment can be VALIDATING or PUBLISHING. The intent marker says
    # whether any attempt of any run may have uploaded one (state-fetch looks across every run).
    [[ $v_intent_present == no && $v_posted == no ]] || intent_stop
    this_attempt
    printf '%s\n' "$v_mark" > "$v_state/intent"
    say "Fornax4j $v_version isn't published, and no run has uploaded it: this attempt uploads it, once its intent is kept"
    answer absent ;;

  publish)
    if [[ -n $v_sid ]]; then
      say "Waiting on deployment $v_sid, which an earlier attempt uploaded; not uploading again"
      v_deployment=$v_sid
      wait_deployment
    fi
    [[ $v_intent_present == yes ]] || cant "publish uploads only after prepare answered absent in this attempt"
    this_attempt
    [[ $v_intent_mark == "$v_mark" && $v_posted == no ]] || intent_stop
    # a dry run's bundle goes to the fake Portal on this runner's loopback alone (the release workflow's fake_portal):
    # any other Portal, the real one however spelt included, is refused
    [[ -z $v_artifact_prefix || $v_portal_stub == yes ]] || cant "A dry run uploads to a fake Portal on http://127.0.0.1 (CENTRAL_PORTAL_URL) alone"
    v_what="the Central Portal, on the upload of $v_bundle_name"
    ask upload - 900 POST "$v_portal_url/api/v1/publisher/upload?name=fornax4j-$v_version&publishingType=AUTOMATIC" \
        --config "$v_portal_auth" --max-filesize 1048576 -F "bundle=@$v_bundle;type=application/octet-stream"
    if [[ $v_result == id ]]; then
      printf '%s\n' "$v_upload_id" > "$v_state/id"
      say "Uploaded $v_bundle_name for Fornax4j $v_version: deployment $v_upload_id"
      v_deployment=$v_upload_id
      wait_deployment
    fi
    say error "The Central Portal answered $v_code (curl $v_crc) to the upload, so it may or may not have taken the bundle. It is not sent again."
    intent_stop ;;

  await-served)
    # A release appears as one deployment: while the first file isn't there the rest aren't either, so only the first
    # missing one is polled, and the rest are asked about once each after it
    v_wait_for=$v_poll v_i=0
    while (( v_i < ${#v_served_g[@]} )); do
      v_group=${v_served_g[v_i]} v_artifact=${v_served_a[v_i]} v_version=${v_served_v[v_i]} v_ext=${v_served_ext[v_i]}
      repo1_probe head
      case $v_result in
        yes) v_i=$(( v_i + 1 )); continue ;;
        no) ;;
        *) cant "$v_artifact $v_version: repo1.maven.org last answered $v_code ($v_i of ${#v_served_g[@]} files served); re-run the job" ;;
      esac
      say "$v_artifact $v_version isn't served yet ($v_i of ${#v_served_g[@]} files served): asking again in $v_wait_for s"
      if ! nap "$v_wait_for"; then
        say error "$v_artifact $v_version isn't on repo1.maven.org (a 404) after this check's $v_budget s: $v_i of ${#v_served_g[@]} files served"
        answer missing
      fi
      v_wait_for=$(( v_wait_for * 2 > 300 ? 300 : v_wait_for * 2 ))
    done
    say "All ${#v_served_g[@]} files are served by repo1.maven.org"
    answer served ;;
esac
