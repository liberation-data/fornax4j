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
#       The jar from repo1 into <file>: a 200, or a plain 404.
#   state-fetch <version> <state dir>                   found | none
#       What any run of this repository kept of this version's upload: the artifacts central-deployment-<version> (the
#       intent marker) and central-deployment-<version>-id (the deployment id), found by name through the GitHub API
#       (GH_TOKEN, GITHUB_REPOSITORY; not a fork's pull request runs) and unpacked into <state dir>. "none" is GitHub's
#       own answer that no such artifact exists (none expired counts): a listing or download that fails is can't tell.
#   prepare <version> <state dir>                       deployment | published | absent
#       Before the upload. An id in <state dir>: "deployment", without asking anything (publish waits on it). Else the
#       Portal's published for fornax-core: true is "published". false is "absent" only with no intent marker either;
#       then the marker is written for this attempt, and the workflow keeps it as an artifact before publish runs.
#       false with a marker from an earlier attempt or run is can't tell: that attempt may have uploaded.
#   publish <bundle> <version> <state dir>              publishing | published | failed | refused
#       With an id: waits on that deployment. With this attempt's intent marker and no id: uploads the bundle
#       (POST /api/v1/publisher/upload), writes the id, and waits until the Portal has validated it. "refused": the
#       Portal answered the upload 4xx (not 429), so it took nothing. A 5xx, a timeout or an unreadable answer to the
#       upload is can't tell, and the marker stays, so no attempt uploads again on its own.
#   await-published <version> <state dir>               published | failed
#       Until the Portal says the deployment (or, with no id, fornax-bom) is PUBLISHED.
#   await-served                                        served | missing
#       Lines on stdin, <group> <artifact> <version> [jar|pom]: until repo1 answers 200 for every one. "missing": one
#       was still a plain 404 when the budget ran out.
#
# Exit 0 ONLY with one of those answers, written as answer=<word> to $GITHUB_OUTPUT and as the last line on stdout.
# Any other exit is "couldn't tell": a 429, 5xx, timeout or dropped connection to the end, an answer that doesn't parse,
# a bad setting, a missing argument, a crash or a kill. Workflow steps branch on the answer output, never on the exit.
#
# Everything from outside -- the arguments, the environment, stdin, the state dir's files and the artifacts' contents,
# and curl's bodies, headers, HTTP codes and exits -- is read in one place, the parse layer (between its begin and end
# comments below). Each parse_* checks a value against its allow-list and either sets v_* names, the only values the
# rest of the script uses, or fails as couldn't tell. A probe's answer is v_result, which only a parser sets beyond
# unknown, so nothing from outside can steer an answer but through a parser. The log comes from say() alone, and say()
# is given only literals, numbers and v_* values (codes, validated ids and states), never a body or a header; it strips
# control characters and workflow-command markers too. central-lint-test.sh fails the build when code outside the layer
# reads anything raw, or when say() is given anything else.
# The Portal token goes from CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD straight into a curl config file
# (mode 0600, in a mode-700 temp dir) that curl reads with --config: never on a command line, never in a shell variable,
# and xtrace is off. The same for GH_TOKEN. Every request and every wait comes out of one deadline per run,
# CENTRAL_BUDGET seconds, so a server that takes the connection and then stalls holds it no longer than that.
#
# Settings (whole seconds): CENTRAL_BUDGET (per subcommand: exists 1200, published and prepare 300, fetch 600,
# state-fetch 120, publish 2400, await-published 1500, await-served 1800), CENTRAL_BACKOFF (the first wait on a throttle
# without Retry-After, 5, doubling) and CENTRAL_BACKOFF_MAX (180), CENTRAL_POLL (between status asks, 15; between repo1
# polls of a missing file, doubling to 300). A Retry-After in seconds is honoured; one in any other form (an HTTP date)
# falls back to the backoff. CENTRAL_PORTAL_URL and REPO1_URL replace the real hosts for tests and, on GitHub Actions,
# only in a dry run: a run started by hand (workflow_dispatch) with CENTRAL_DRY_RUN=true. A release (a tag) can't point
# them anywhere else: there, setting either is a bad setting. Needs bash 5, curl, jq, base64 and unzip.
{ set +x; } 2> /dev/null
set -Eeuo pipefail
umask 077

# --- globals: every variable read outside the parse layer is set here first, so none comes from the environment
answered="" child="" tmp="" portal_auth="" http_exit=99 kind=""
declare -i deadline=0 found=0 yes=0 no=0 i=0 wait_for=0 pb=0 full=0
v_cmd="" v_portal_url="" v_repo1_url="" v_api_url="" v_output="" v_mark="" v_repository=""
v_group="" v_artifact="" v_version="" v_ext="" v_file="" v_state="" v_bundle="" v_bundle_name=""
v_sid="" v_intent_present=no v_intent_mark="" v_marker="" v_id="" v_result=unknown v_code=000 v_deploy_state=""
v_upload_id="" v_artifact_value="" v_what="" v_deployment="" v_artifact_name=""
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
  answered=1
  exit 0
}

# cant <text>: couldn't tell; the step stops
cant() { say error "$* (couldn't tell)"; exit 2; }

on_exit() {
  local rc=$?
  [[ -z $child ]] || kill "$child" 2> /dev/null || true
  [[ -z $tmp ]] || rm -rf "$tmp"
  # exit 0 is an answer, or nothing: a path that ends without one is couldn't tell
  if (( rc == 0 )) && [[ -z $answered ]]; then exit 70; fi
  exit "$rc"
}
trap on_exit EXIT
trap 'say error "central.sh stopped at line $LINENO (couldn'"'"'t tell)"' ERR
trap 'say error "central.sh was stopped by a signal (couldn'"'"'t tell)"; exit 143' TERM INT HUP

usage() {
  say error "usage: central.sh exists <group> <artifact> <version> [jar|pom] | published <group> <version> <artifact>... | fetch <group> <artifact> <version> <file> | state-fetch <version> <state dir> | prepare <version> <state dir> | publish <bundle> <version> <state dir> | await-published <version> <state dir> | await-served < coordinates"
  exit 64
}

# --- parse layer: begin ----------------------------------------------------------------------------------------------
# The only code that reads anything from outside. Each parser below sets v_* names from a value it has checked against
# an allow-list, or fails (cant, usage, or a return of 1 that its caller turns into one). Messages name what was wrong,
# never the raw value.

# a letter, digit or _ first: "." and ".." would be path segments, which curl resolves to another file
coord_re='^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$'
version_re='^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$'
# paths given as arguments or GITHUB_OUTPUT: no control characters, quotes, ";" or "," (which curl's -F would read)
path_re='^[A-Za-z0-9_./ +@=-]{1,4096}$'

# parse_command <word>: v_cmd, one of the subcommands, or usage
parse_command() {
  case $1 in
    exists | published | fetch | state-fetch | prepare | publish | await-published | await-served) v_cmd=$1 ;;
    *) usage ;;
  esac
}

# parse_seconds <name> <value>: <name> (a v_*) set to a whole number of seconds; 1 when <value> isn't one
parse_seconds() {
  [[ $2 =~ ^[0-9]{1,6}$ ]] || return 1
  printf -v "$1" '%d' "$(( 10#$2 ))"
}

# parse_settings: every setting from the environment. v_budget, v_backoff, v_backoff_max and v_poll (whole seconds),
# v_portal_url, v_repo1_url and v_api_url (plain http(s) URLs, the real hosts unless replaced off Actions or in a dry
# run), v_output (GITHUB_OUTPUT, a path, or empty), v_mark (this attempt's intent marker, empty without a valid run id
# and attempt: this_attempt refuses then)
parse_settings() {
  local budget u portal=https://central.sonatype.com repo1=https://repo1.maven.org/maven2 api
  local url_re='^https?://[A-Za-z0-9.:-]+(/[A-Za-z0-9._/-]*)?$'
  case $v_cmd in
    exists) budget=1200 ;;
    published | prepare) budget=300 ;;
    fetch) budget=600 ;;
    state-fetch) budget=120 ;;
    publish) budget=2400 ;;
    await-published) budget=1500 ;;
    await-served) budget=1800 ;;
  esac
  parse_seconds v_budget "${CENTRAL_BUDGET:-$budget}" || cant "CENTRAL_BUDGET must be a whole number of seconds"
  parse_seconds v_backoff "${CENTRAL_BACKOFF:-5}" || cant "CENTRAL_BACKOFF must be a whole number of seconds"
  parse_seconds v_backoff_max "${CENTRAL_BACKOFF_MAX:-180}" || cant "CENTRAL_BACKOFF_MAX must be a whole number of seconds"
  parse_seconds v_poll "${CENTRAL_POLL:-15}" || cant "CENTRAL_POLL must be a whole number of seconds"

  api=${GITHUB_API_URL:-https://api.github.com}
  if [[ -n ${CENTRAL_PORTAL_URL:-} || -n ${REPO1_URL:-} ]]; then
    # The hosts are fixed for a release. On GitHub Actions they may be replaced only in a run started by hand that sets
    # CENTRAL_DRY_RUN=true (no workflow sets it, or either URL, today); a release, which a tag starts, can't be pointed
    # at another Portal or repository by any setting.
    if [[ ${GITHUB_ACTIONS:-} == true ]] && ! [[ ${GITHUB_EVENT_NAME:-} == workflow_dispatch && ${CENTRAL_DRY_RUN:-} == true ]]; then
      cant "CENTRAL_PORTAL_URL and REPO1_URL may be set only in a dry run started by hand"
    fi
    portal=${CENTRAL_PORTAL_URL:-$portal}
    repo1=${REPO1_URL:-$repo1}
  fi
  for u in "$portal" "$repo1" "$api"; do [[ $u =~ $url_re ]] || cant "a host URL setting isn't a plain http(s) URL"; done
  v_portal_url=${portal%/} v_repo1_url=${repo1%/} v_api_url=${api%/}

  v_output=""
  if [[ -n ${GITHUB_OUTPUT:-} ]]; then
    [[ $GITHUB_OUTPUT =~ $path_re ]] || cant "GITHUB_OUTPUT isn't a path central.sh writes to"
    v_output=$GITHUB_OUTPUT
  fi
  v_mark=""
  if [[ ${GITHUB_RUN_ID:-} =~ ^[0-9]{1,20}$ && ${GITHUB_RUN_ATTEMPT:-} =~ ^[0-9]{1,6}$ ]]; then
    v_mark="run=$GITHUB_RUN_ID attempt=$GITHUB_RUN_ATTEMPT"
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
  [[ $2 =~ $path_re ]] || return 1
  printf -v "$1" '%s' "$2"
}

# parse_deployment_id <plain|answer> <file>: v_id, a Central Portal deployment id (hex digits and dashes, 8 to 64),
# from a kept id file (spaces and line ends dropped) or the Portal's answer to an upload (the id, quoted or not, alone);
# 1 when the file doesn't hold one
parse_deployment_id() {
  local s
  v_id=""
  [[ -f $2 ]] || return 1
  case $1 in
    plain)
      s=$(tr -d ' \r\n' < "$2")
      [[ $s =~ ^[0-9a-fA-F-]{8,64}$ ]] || return 1
      v_id=$s ;;
    answer)
      [[ $(< "$2") =~ ^[[:space:]]*\"?([0-9a-fA-F-]{8,64})\"?[[:space:]]*$ ]] || return 1
      v_id=${BASH_REMATCH[1]} ;;
    *) return 1 ;;
  esac
}

# parse_intent_marker <file>: v_marker, an intent marker ("run=<id> attempt=<n>"); 1 when the file doesn't hold one
parse_intent_marker() {
  local m
  v_marker=""
  [[ -f $1 ]] || return 1
  m=$(< "$1")
  [[ $m =~ ^run=[0-9]{1,20}\ attempt=[0-9]{1,6}$ ]] || return 1
  v_marker=$m
}

# parse_state <dir>: what a state dir holds, at most two files: intent (written before the upload) and id (the
# deployment). v_sid, the id, or empty without one (cant on a garbled one); v_intent_present, yes or no; v_intent_mark,
# the marker, or "invalid" when the intent file holds something else.
parse_state() {
  v_sid="" v_intent_present=no v_intent_mark=""
  if [[ -e $1/id ]]; then
    parse_deployment_id plain "$1/id" || cant "The state dir's id file doesn't hold a deployment id: look at the Central Portal's deployments"
    v_sid=$v_id
  fi
  if [[ -e $1/intent ]]; then
    v_intent_present=yes v_intent_mark=invalid
    if parse_intent_marker "$1/intent"; then v_intent_mark=$v_marker; fi
  fi
}

# parse_served: stdin's lines, <group> <artifact> <version> [jar|pom] (blank lines skipped), into v_served_g,
# v_served_a, v_served_v and v_served_ext; cant on a line that isn't one, or on none
parse_served() {
  local line f one; local -i n=0
  v_served_g=() v_served_a=() v_served_v=() v_served_ext=()
  while IFS= read -r line || [[ -n $line ]]; do
    n=$(( n + 1 ))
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
  printf 'header = "Authorization: Bearer ' > "$tmp/portal.cfg" || return 2
  printf '%s:%s' "$CENTRAL_PORTAL_USERNAME" "$CENTRAL_PORTAL_PASSWORD" | base64 -w0 >> "$tmp/portal.cfg" || return 2
  printf '"\n' >> "$tmp/portal.cfg" || return 2
  portal_auth=$tmp/portal.cfg
}
need_portal() { [[ -n $portal_auth ]] || cant "CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD must be set"; }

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
      [[ ${GH_TOKEN:-} =~ ^[A-Za-z0-9_.-]{1,255}$ ]] || cant "GH_TOKEN must be set"
      { printf 'header = "Authorization: Bearer '; printf '%s' "$GH_TOKEN"; printf '"\n'; } > "$tmp/github.cfg"
      unset GH_TOKEN
      mkdir -p "$v_state" ;;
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
      v_bundle_name=$(basename "$v_bundle")
      { parse_path v_state "$3" && [[ -d $v_state ]]; } || cant "no state dir"
      need_portal
      parse_state "$v_state" ;;
    await-published)
      (( $# == 2 )) || usage
      parse_version "$1"
      need_portal
      v_sid=""
      if [[ -d $2 ]]; then parse_state "$2"; fi ;;
    await-served)
      (( $# == 0 )) || usage
      parse_served ;;
  esac
}

# --- what curl brought back. http (below) leaves curl's exit in http_exit, the status in $tmp/code, the body in
# $tmp/body and the headers in $tmp/headers; these turn them into v_result, the one answer to a request: yes/no,
# state (v_deploy_state), id (v_upload_id), refused, list (v_ids), got (v_artifact_value), retry (worth asking again:
# a throttle, a 5xx, no connection) or unknown.

# parse_exchange <retry|once>: v_crc, curl's exit (99: no time was left to ask), and v_code, the HTTP status (000 when
# none); v_result unknown. 1 when curl got no answer at all (timed out, refused, dropped): v_result is then retry if
# asking again is safe (retry) and there was time to ask, else unknown. An upload may have reached the Portal all the
# same, so it is asked once.
parse_exchange() {
  local c=""
  v_result=unknown v_crc=99 v_code=000
  if [[ $http_exit =~ ^[0-9]{1,3}$ ]]; then v_crc=$http_exit; fi
  if [[ -f $tmp/code ]]; then c=$(< "$tmp/code"); fi
  if [[ $c =~ ^[0-9]{3}$ ]]; then v_code=$c; fi
  (( v_crc != 0 )) || return 0
  if (( v_crc != 99 )) && [[ $1 == retry ]]; then v_result=retry; fi
  return 1
}

# parse_portal_published: GET /api/v1/publisher/published; yes or no only from a JSON object whose published is a
# boolean
parse_portal_published() {
  local j
  parse_exchange retry || return 0
  case $v_code in
    200)
      j=$(jq -r 'if type == "object" and (.published | type) == "boolean" then .published | tostring else "-" end' "$tmp/body" 2> /dev/null) || j=-
      case $j in true) v_result=yes ;; false) v_result=no ;; esac ;;
    429 | 5??) v_result=retry ;;
  esac
}

# parse_portal_status <name>: POST /api/v1/publisher/status; state, with v_deploy_state ([A-Z_], 1 to 40), only when
# the deployment's deploymentName is <name> (fornax4j-<version>), as an id kept in an artifact could be another version's
parse_portal_status() {
  local j
  v_deploy_state=""
  parse_exchange retry || return 0
  case $v_code in
    200)
      j=$(jq -r --arg n "$1" 'if type == "object" and (.deploymentState | type) == "string" and .deploymentName == $n
            then .deploymentState else "-" end' "$tmp/body" 2> /dev/null) || j=-
      if [[ $j =~ ^[A-Z_]{1,40}$ ]]; then v_result=state v_deploy_state=$j; fi ;;
    429 | 5??) v_result=retry ;;
  esac
}

# parse_upload_answer: POST /api/v1/publisher/upload; id (v_upload_id) from a 200 or 201 whose body is an id, retry on a
# 429 (throttled before it took anything), refused on any other 4xx (nothing taken); anything else, a 5xx included,
# is unknown: it may have taken the bundle
parse_upload_answer() {
  v_upload_id=""
  parse_exchange once || return 0
  case $v_code in
    200 | 201) if parse_deployment_id answer "$tmp/body"; then v_result=id v_upload_id=$v_id; fi ;;
    429) v_result=retry ;;
    4??) v_result=refused ;;
  esac
}

# parse_repo1_answer: a HEAD or GET of repo1; yes on a 200, no on a plain 404, retry on a 404 with Retry-After (repo1
# throttles with those too), a 403, a 429 or a 5xx; else unknown
parse_repo1_answer() {
  parse_exchange retry || return 0
  case $v_code in
    200) v_result=yes ;;
    404) if grep -qi '^retry-after:' "$tmp/headers" 2> /dev/null; then v_result=retry; else v_result=no; fi ;;
    403 | 429 | 5??) v_result=retry ;;
  esac
}

# parse_github_artifacts artifacts <name>: GitHub's listing of the artifacts named <name>: list, with v_ids the ids of
# those not expired and not from a fork's pull request, from a listing of at most 100 that GitHub says is whole.
# parse_github_artifacts zip <intent|id>: one artifact's zip: got, with v_artifact_value the intent marker or the
# deployment id it holds, as its one file of that name; cant when it holds anything else (v_artifact_name names it)
parse_github_artifacts() {
  local j
  v_artifact_value=""
  [[ $1 != artifacts ]] || v_ids=()
  parse_exchange retry || return 0
  case $1:$v_code in
    artifacts:200)
      # A fork's pull request runs here without the Portal token, so an artifact one kept says nothing of an upload
      # (and could name any id): only one GitHub says came from a fork is left out.
      j=$(jq -r --arg n "$2" 'def from_fork: (.workflow_run | type) == "object" and (.workflow_run.repository_id | type) == "number"
            and (.workflow_run.head_repository_id | type) == "number" and .workflow_run.head_repository_id != .workflow_run.repository_id;
          if type == "object" and (.total_count | type) == "number" and .total_count <= 100
            and (.artifacts | type) == "array" and (.artifacts | length) == .total_count
            and all(.artifacts[]; type == "object" and (.id | type) == "number" and (.name | type) == "string" and (.expired | type) == "boolean")
          then "ids:" + ([.artifacts[] | select(.name == $n and .expired == false and (from_fork | not)) | .id | tostring] | join(" ")) else "-" end' "$tmp/body" 2> /dev/null) || j=-
      if [[ $j =~ ^ids:([0-9 ]*)$ ]]; then v_result=list; read -ra v_ids <<< "${BASH_REMATCH[1]}"; fi ;;
    zip:200)
      rm -rf "$tmp/unzip"; mkdir "$tmp/unzip"
      unzip -qq "$tmp/body" -d "$tmp/unzip" 2> /dev/null || cant "The artifact $v_artifact_name isn't a zip"
      case $2 in
        intent)
          [[ $(find "$tmp/unzip" -mindepth 1 | wc -l) == 1 && -f $tmp/unzip/intent && ! -L $tmp/unzip/intent ]] \
            || cant "The artifact $v_artifact_name holds something other than its intent file"
          parse_intent_marker "$tmp/unzip/intent" || cant "The artifact $v_artifact_name isn't an intent marker"
          v_artifact_value=$v_marker ;;
        id)
          [[ $(find "$tmp/unzip" -mindepth 1 | wc -l) == 1 && -f $tmp/unzip/id && ! -L $tmp/unzip/id ]] \
            || cant "The artifact $v_artifact_name holds something other than its id file"
          parse_deployment_id plain "$tmp/unzip/id" || cant "The artifact $v_artifact_name doesn't hold a deployment id"
          v_artifact_value=$v_id ;;
        *) return 0 ;;
      esac
      v_result=got ;;
    *:429 | *:5??) v_result=retry ;;
  esac
}

# parse_answer <kind> [<expect>]: the parser for a kind of request (published, status, upload, head, get, artifacts,
# zip), given what it expects (status: the deployment's name; artifacts: the artifacts' name; zip: the file in it)
parse_answer() {
  case $1 in
    published) parse_portal_published ;;
    status) parse_portal_status "$2" ;;
    upload) parse_upload_answer ;;
    head | get) parse_repo1_answer ;;
    artifacts | zip) parse_github_artifacts "$1" "$2" ;;
    *) parse_exchange once || true; v_result=unknown ;;
  esac
}

# parse_retry_after: v_retry_after, the last request's Retry-After in whole seconds, or -1 when there is none in that
# form (an HTTP date is none)
parse_retry_after() {
  local ra
  v_retry_after=-1
  ra=$(awk 'tolower($1) == "retry-after:" { v = $2 } END { print v }' "$tmp/headers" 2> /dev/null | tr -d '\r') || ra=""
  if [[ $ra =~ ^[0-9]{1,6}$ ]]; then v_retry_after=$(( 10#$ra )); fi
}

# --- at entry: the subcommand, the settings, the token, then the subcommand's arguments
[[ -n ${EPOCHSECONDS:-} ]] || cant "central.sh needs bash 5"
parse_command "${1:-}"; shift
parse_settings
deadline=$(( EPOCHSECONDS + v_budget ))
tmp=$(mktemp -d)
chmod 700 "$tmp"
rc=0; make_portal_auth || rc=$?
unset CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD
(( rc != 2 )) || cant "The Portal token's curl config couldn't be made"
parse_args "$@"
# --- parse layer: end ------------------------------------------------------------------------------------------------

# --- requests -----------------------------------------------------------------------------------------------------------
# http <cap> <method> <url> [curl args...]: one request, cut off at <cap> seconds or the deadline, whichever is first.
# Leaves curl's exit in http_exit (99: no time left to ask), the status in $tmp/code, the body in $tmp/body and the
# headers in $tmp/headers, for a parser. In the background and waited for, so a TERM stops it at once. -q: no .curlrc.
http() {
  local cap=$1 method=$2 url=$3; local -i left mt; shift 3
  rm -f "$tmp/body" "$tmp/headers" "$tmp/code"
  http_exit=99
  left=$(( deadline - EPOCHSECONDS ))
  (( left >= 1 )) || return 0
  mt=$(( left < cap ? left : cap ))
  if [[ $method == HEAD ]]; then set -- --head "$@"; else set -- -X "$method" "$@"; fi
  curl -q -sS --proto =http,https --connect-timeout $(( mt < 15 ? mt : 15 )) --max-time "$mt" \
      -o "$tmp/body" -D "$tmp/headers" -w '%{http_code}' "$@" "$url" > "$tmp/code" 2> "$tmp/curl-errors" &
  child=$!
  http_exit=0; wait "$child" || http_exit=$?
  child=""
}

# nap <seconds>: sleeps, unless that would pass the deadline (then 1)
nap() {
  (( EPOCHSECONDS + $1 < deadline )) || return 1
  sleep "$1" & child=$!
  wait "$child"; child=""
}

# ask <kind> <expect> <cap> <method> <url> [curl args...]: http + parse_answer, asked again on a retry (after
# Retry-After in seconds when given, else the backoff) while time is left. Ends with v_result anything but retry.
# v_what says what is asked, for the log.
ask() {
  local kind=$1 expect=$2 why; local -i backoff=$v_backoff w; shift 2
  while :; do
    http "$@"
    parse_answer "$kind" "$expect"
    [[ $v_result == retry ]] || return 0
    parse_retry_after
    if (( v_retry_after >= 0 )); then w=$v_retry_after; why="asked to wait"
    else w=$backoff; why="backing off"; backoff=$(( backoff * 2 > v_backoff_max ? v_backoff_max : backoff * 2 )); fi
    if ! nap "$w"; then
      say "$v_what: answered $v_code (curl $v_crc), and waiting $w s more would pass this check's $v_budget s"
      v_result=unknown; return 0
    fi
    say "$v_what: answered $v_code (curl $v_crc); $why $w s"
  done
}

# portal_published: the Portal on v_group v_artifact v_version; v_result yes, no or unknown
portal_published() {
  v_what="the Central Portal, on whether $v_artifact $v_version is published"
  ask published - 60 GET "$v_portal_url/api/v1/publisher/published?namespace=$v_group&name=$v_artifact&version=$v_version" \
      --config "$portal_auth" --max-filesize 1048576
}
# repo1_probe <head|get> [curl args]: repo1 on v_group v_artifact v_version v_ext; v_result yes, no or unknown
repo1_probe() {
  local kind=$1 method=GET; local -i cap=60; shift
  [[ $kind == get ]] && cap=600
  [[ $kind == head ]] && method=HEAD
  v_what="repo1.maven.org, on $v_artifact-$v_version.$v_ext"
  ask "$kind" - "$cap" "$method" "$v_repo1_url/${v_group//.//}/$v_artifact/$v_version/$v_artifact-$v_version.$v_ext" "$@"
}

# --- the state of an upload ---------------------------------------------------------------------------------------------
this_attempt() {   # v_mark is the intent marker this attempt writes; there must be one
  [[ -n $v_mark ]] || cant "GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT must be set (the upload's intent marker names the attempt)"
}
intent_stop() {   # an attempt may have uploaded, and nothing says which deployment: only a person can tell
  say error "An earlier attempt meant to upload Fornax4j $v_version to the Central Portal and kept no deployment id, so it may or may not have uploaded. Nothing is uploaded until a person checks: on central.sonatype.com, Publish, Deployments, find the deployments named fornax4j-$v_version (couldn't tell)"
  say "  PUBLISHED: Central has it. Re-run, and this step finds it published."
  say "  PUBLISHING, VALIDATED, VALIDATING or PENDING: wait until it is PUBLISHED, then re-run."
  say "  FAILED: Central refused it. Fix it on main and release the next patch version."
  say "  None at all: no upload happened. Delete the artifact central-deployment-$v_version (Actions, the run that kept it, Artifacts), then re-run."
  exit 2
}

# wait_deployment <until>: until deployment v_deployment is PUBLISHING (validated, being published) or PUBLISHED;
# answers. The Portal must name the deployment fornax4j-<version>, as the upload did.
wait_deployment() {
  local until=$1
  v_what="the Central Portal, on deployment $v_deployment"
  while :; do
    ask status "fornax4j-$v_version" 60 POST "$v_portal_url/api/v1/publisher/status?id=$v_deployment" \
        --config "$portal_auth" --max-filesize 1048576
    [[ $v_result == state ]] || cant "The Central Portal gave no state for deployment $v_deployment of fornax4j-$v_version (answered $v_code)"
    case $v_deploy_state in
      PUBLISHED) say "Deployment $v_deployment is PUBLISHED"; answer published ;;
      PUBLISHING) if [[ $until == PUBLISHING ]]; then say "Deployment $v_deployment is PUBLISHING: validated, and Central is publishing it"; answer publishing; fi ;;
      FAILED) say error "The Central Portal failed deployment $v_deployment: its validation errors are on central.sonatype.com, Publish, Deployments"; answer failed ;;
    esac
    say "Deployment $v_deployment is $v_deploy_state: asking again in $v_poll s"
    nap "$v_poll" || cant "Deployment $v_deployment is still $v_deploy_state after this check's $v_budget s; run it again, which waits on the same deployment"
  done
}

# --- subcommands --------------------------------------------------------------------------------------------------------
case $v_cmd in
  exists)
    if [[ -n $portal_auth ]]; then
      # the Portal gets a quarter of the budget (at least 30 s), so that repo1 still has time when the Portal can't tell
      pb=$(( v_budget / 4 > 30 ? v_budget / 4 : 30 ))
      full=$deadline deadline=$(( EPOCHSECONDS + (pb < v_budget ? pb : v_budget) ))
      portal_published
      deadline=$full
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
    yes=0 no=0
    for v_artifact in "${v_artifacts[@]}"; do
      portal_published
      case $v_result in
        yes) yes=$(( yes + 1 )) ;;
        no) no=$(( no + 1 )) ;;
        *) cant "The Central Portal couldn't tell whether $v_artifact $v_version is published (answered $v_code)" ;;
      esac
    done
    say "The Central Portal says $yes of ${#v_artifacts[@]} are published at $v_version"
    if (( no == 0 )); then answer yes; elif (( yes == 0 )); then answer no; else answer mixed; fi ;;

  fetch)
    repo1_probe get
    case $v_result in
      yes) mv "$tmp/body" "$v_file"; say "Downloaded $v_artifact-$v_version.jar from repo1.maven.org"; answer fetched ;;
      no) say "$v_artifact $v_version isn't on Maven Central (a 404 from repo1.maven.org)"; answer absent ;;
    esac
    cant "Downloading $v_artifact-$v_version.jar: repo1.maven.org last answered $v_code" ;;

  state-fetch)
    found=0
    for kind in intent id; do
      v_artifact_name=central-deployment-$v_version; [[ $kind == intent ]] || v_artifact_name+=-id
      v_what="GitHub, on the artifact $v_artifact_name"
      ask artifacts "$v_artifact_name" 30 GET \
          "$v_api_url/repos/$v_repository/actions/artifacts?name=$v_artifact_name&per_page=100" \
          --config "$tmp/github.cfg" -H 'Accept: application/vnd.github+json' --max-filesize 1048576
      [[ $v_result == list ]] || cant "GitHub didn't list the artifacts named $v_artifact_name (answered $v_code)"
      (( ${#v_ids[@]} <= 1 )) || cant "${#v_ids[@]} artifacts are named $v_artifact_name; there should be one at most"
      (( ${#v_ids[@]} == 1 )) || continue
      v_what="GitHub, downloading $v_artifact_name"
      ask zip "$kind" 60 GET "$v_api_url/repos/$v_repository/actions/artifacts/${v_ids[0]}/zip" \
          --config "$tmp/github.cfg" -L --max-filesize 1048576
      [[ $v_result == got ]] || cant "GitHub didn't give the artifact $v_artifact_name (answered $v_code)"
      printf '%s\n' "$v_artifact_value" > "$v_state/$kind"
      found=$(( found + 1 ))
      say "Found $v_artifact_name (artifact ${v_ids[0]})"
    done
    if (( found )); then answer found; fi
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
    [[ $v_intent_present == no ]] || intent_stop
    this_attempt
    printf '%s\n' "$v_mark" > "$v_state/intent"
    say "Fornax4j $v_version isn't published, and no run has uploaded it: this attempt uploads it, once its intent is kept"
    answer absent ;;

  publish)
    if [[ -n $v_sid ]]; then
      say "Waiting on deployment $v_sid, which an earlier attempt uploaded; not uploading again"
      v_deployment=$v_sid
      wait_deployment PUBLISHING
    fi
    [[ $v_intent_present == yes ]] || cant "publish uploads only after prepare answered absent in this attempt"
    this_attempt
    [[ $v_intent_mark == "$v_mark" ]] || intent_stop
    v_what="the Central Portal, on the upload of $v_bundle_name"
    ask upload - 900 POST "$v_portal_url/api/v1/publisher/upload?name=fornax4j-$v_version&publishingType=AUTOMATIC" \
        --config "$portal_auth" --max-filesize 1048576 -F "bundle=@$v_bundle;type=application/octet-stream"
    case $v_result in
      id)
        printf '%s\n' "$v_upload_id" > "$v_state/id"
        say "Uploaded $v_bundle_name for Fornax4j $v_version: deployment $v_upload_id"
        v_deployment=$v_upload_id
        wait_deployment PUBLISHING ;;
      refused) say error "The Central Portal refused the upload (answered $v_code), so it took nothing. Fix the cause, delete the artifact central-deployment-$v_version (Actions, the run, Artifacts), then re-run."; answer refused ;;
    esac
    say error "The Central Portal answered $v_code (curl $v_crc) to the upload, so it may or may not have taken the bundle."
    intent_stop ;;

  await-published)
    if [[ -n $v_sid ]]; then v_deployment=$v_sid; wait_deployment PUBLISHED; fi
    v_group=org.fornax4j v_artifact=fornax-bom
    while :; do
      portal_published
      case $v_result in
        yes) say "The Central Portal says fornax-bom $v_version is published"; answer published ;;
        no) ;;
        *) cant "The Central Portal couldn't tell whether fornax-bom $v_version is published (answered $v_code)" ;;
      esac
      say "fornax-bom $v_version isn't published yet: asking again in $v_poll s"
      nap "$v_poll" || cant "fornax-bom $v_version still isn't published after this check's $v_budget s"
    done ;;

  await-served)
    # A release appears as one deployment: while the first file isn't there the rest aren't either, so only the first
    # missing one is polled, and the rest are asked about once each after it
    wait_for=$v_poll i=0
    while (( i < ${#v_served_g[@]} )); do
      v_group=${v_served_g[i]} v_artifact=${v_served_a[i]} v_version=${v_served_v[i]} v_ext=${v_served_ext[i]}
      repo1_probe head
      case $v_result in
        yes) i=$(( i + 1 )); continue ;;
        no) ;;
        *) cant "$v_artifact $v_version: repo1.maven.org last answered $v_code ($i of ${#v_served_g[@]} files served); re-run the job" ;;
      esac
      say "$v_artifact $v_version isn't served yet ($i of ${#v_served_g[@]} files served): asking again in $wait_for s"
      if ! nap "$wait_for"; then
        say error "$v_artifact $v_version isn't on repo1.maven.org (a 404) after this check's $v_budget s: $i of ${#v_served_g[@]} files served"
        answer missing
      fi
      wait_for=$(( wait_for * 2 > 300 ? 300 : wait_for * 2 ))
    done
    say "All ${#v_served_g[@]} files are served by repo1.maven.org"
    answer served ;;
esac
