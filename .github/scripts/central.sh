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
# Every probe starts at R=unknown, and only classify() sets anything else, from curl's exit, the HTTP code and a strict
# jq parse. The log comes from say() alone: it says only what this script decided (codes, numbers, validated ids and
# states), never a body or a header, and strips control characters and workflow-command markers from what it prints.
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

answered="" child="" tmp=""
R=unknown V="" crc=0 code=000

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
  if [[ -n ${GITHUB_OUTPUT:-} ]]; then printf 'answer=%s\n' "$1" >> "$GITHUB_OUTPUT"; fi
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

# --- settings ---------------------------------------------------------------------------------------------------------
[[ -n ${EPOCHSECONDS:-} ]] || cant "central.sh needs bash 5"
cmd=${1:-}; [[ -n $cmd ]] || usage; shift
case $cmd in
  exists) default_budget=1200 ;;
  published | prepare) default_budget=300 ;;
  fetch) default_budget=600 ;;
  state-fetch) default_budget=120 ;;
  publish) default_budget=2400 ;;
  await-published) default_budget=1500 ;;
  await-served) default_budget=1800 ;;
  *) usage ;;
esac
# setting <name> <default>: a whole number of seconds, or a bad setting
setting() {
  local val=${!1:-$2}
  [[ $val =~ ^[0-9]{1,6}$ ]] || cant "$1 must be a whole number of seconds"
  printf -v "$1" '%d' "$(( 10#$val ))"
}
setting CENTRAL_BUDGET "$default_budget"
setting CENTRAL_BACKOFF 5
setting CENTRAL_BACKOFF_MAX 180
setting CENTRAL_POLL 15
deadline=$(( EPOCHSECONDS + CENTRAL_BUDGET ))

portal_url=https://central.sonatype.com
repo1_url=https://repo1.maven.org/maven2
api_url=${GITHUB_API_URL:-https://api.github.com}
if [[ -n ${CENTRAL_PORTAL_URL:-} || -n ${REPO1_URL:-} ]]; then
  # The hosts are fixed for a release. On GitHub Actions they may be replaced only in a run started by hand that sets
  # CENTRAL_DRY_RUN=true (no workflow sets it, or either URL, today); a release, which a tag starts, can't be pointed
  # at another Portal or repository by any setting.
  if [[ ${GITHUB_ACTIONS:-} == true ]] && ! [[ ${GITHUB_EVENT_NAME:-} == workflow_dispatch && ${CENTRAL_DRY_RUN:-} == true ]]; then
    cant "CENTRAL_PORTAL_URL and REPO1_URL may be set only in a dry run started by hand"
  fi
  portal_url=${CENTRAL_PORTAL_URL:-$portal_url}
  repo1_url=${REPO1_URL:-$repo1_url}
fi
url_re='^https?://[A-Za-z0-9.:-]+(/[A-Za-z0-9._/-]*)?$'
for u in "$portal_url" "$repo1_url" "$api_url"; do [[ $u =~ $url_re ]] || cant "a host URL setting isn't a plain http(s) URL"; done
portal_url=${portal_url%/} repo1_url=${repo1_url%/} api_url=${api_url%/}

tmp=$(mktemp -d)
chmod 700 "$tmp"

# The Portal token, straight into a curl config file: never in a variable or on a command line. 1 when it isn't set,
# 2 when the file couldn't be made.
portal_auth=""
make_portal_auth() {
  { set +x; } 2> /dev/null
  [[ -n ${CENTRAL_PORTAL_USERNAME:-} && -n ${CENTRAL_PORTAL_PASSWORD:-} ]] || return 1
  printf 'header = "Authorization: Bearer ' > "$tmp/portal.cfg" || return 2
  printf '%s:%s' "$CENTRAL_PORTAL_USERNAME" "$CENTRAL_PORTAL_PASSWORD" | base64 -w0 >> "$tmp/portal.cfg" || return 2
  printf '"\n' >> "$tmp/portal.cfg" || return 2
  portal_auth=$tmp/portal.cfg
}
rc=0; make_portal_auth || rc=$?
unset CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD
(( rc != 2 )) || cant "The Portal token's curl config couldn't be made"
need_portal() { [[ -n $portal_auth ]] || cant "CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD must be set"; }

# --- requests -----------------------------------------------------------------------------------------------------------
# http <cap> <method> <url> [curl args...]: one request, cut off at <cap> seconds or the deadline, whichever is first.
# Leaves curl's exit in $crc (99: no time left to ask), the status in $code (000 when none), the body in $tmp/body and
# the headers in $tmp/headers. In the background and waited for, so a TERM stops it at once.
http() {
  local cap=$1 method=$2 url=$3 left mt; shift 3
  rm -f "$tmp/body" "$tmp/headers" "$tmp/code"
  crc=99 code=000
  left=$(( deadline - EPOCHSECONDS ))
  (( left >= 1 )) || return 0
  mt=$(( left < cap ? left : cap ))
  if [[ $method == HEAD ]]; then set -- --head "$@"; else set -- -X "$method" "$@"; fi
  curl -sS --proto =http,https --connect-timeout $(( mt < 15 ? mt : 15 )) --max-time "$mt" \
      -o "$tmp/body" -D "$tmp/headers" -w '%{http_code}' "$@" "$url" > "$tmp/code" 2> "$tmp/curl-errors" &
  child=$!
  crc=0; wait "$child" || crc=$?
  child=""
  code=$(< "$tmp/code") || code=000
  [[ $code =~ ^[0-9]{3}$ ]] || code=000
}

# classify <kind>: the one place a probe's result is decided, from $crc, $code and a strict parse of $tmp/body. Sets R
# (and V): yes/no, state (V the deployment state), id (V the deployment id), refused, list (V artifact ids), got,
# retry (worth asking again: a throttle, a 5xx, no connection) or unknown.
classify() {
  local kind=$1 j
  R=unknown V=""
  if (( crc != 0 )); then
    # no answer at all: timed out, refused, dropped. An upload may have reached the Portal all the same.
    (( crc == 99 )) || [[ $kind == upload ]] || R=retry
    return 0
  fi
  case $kind:$code in
    published:200)
      j=$(jq -r 'if type == "object" and (.published | type) == "boolean" then .published | tostring else "-" end' "$tmp/body" 2> /dev/null) || j=-
      case $j in true) R=yes ;; false) R=no ;; esac ;;
    status:200)
      # the deployment's name too, as an id kept in an artifact could be another version's
      j=$(jq -r --arg n "$2" 'if type == "object" and (.deploymentState | type) == "string" and .deploymentName == $n
            then .deploymentState else "-" end' "$tmp/body" 2> /dev/null) || j=-
      if [[ $j =~ ^[A-Z_]{1,40}$ ]]; then R=state V=$j; fi ;;
    upload:200 | upload:201)
      if [[ $(< "$tmp/body") =~ ^[[:space:]]*\"?([0-9a-fA-F-]{8,64})\"?[[:space:]]*$ ]]; then R=id V=${BASH_REMATCH[1]}; fi ;;
    upload:429) R=retry ;;     # throttled before it took anything
    upload:4??) R=refused ;;   # refused: nothing taken
    upload:*) ;;               # a 5xx or anything else: it may have taken the bundle
    head:200 | get:200) R=yes ;;
    head:404 | get:404)
      # repo1 throttles with 404s too, but those carry Retry-After
      if grep -qi '^retry-after:' "$tmp/headers" 2> /dev/null; then R=retry; else R=no; fi ;;
    head:403 | get:403) R=retry ;;
    artifacts:200)
      # A fork's pull request runs here without the Portal token, so an artifact one kept says nothing of an upload
      # (and could name any id): only one GitHub says came from a fork is left out.
      j=$(jq -r --arg n "$2" 'def from_fork: (.workflow_run | type) == "object" and (.workflow_run.repository_id | type) == "number"
            and (.workflow_run.head_repository_id | type) == "number" and .workflow_run.head_repository_id != .workflow_run.repository_id;
          if type == "object" and (.total_count | type) == "number" and .total_count <= 100
            and (.artifacts | type) == "array" and (.artifacts | length) == .total_count
            and all(.artifacts[]; type == "object" and (.id | type) == "number" and (.name | type) == "string" and (.expired | type) == "boolean")
          then "ids:" + ([.artifacts[] | select(.name == $n and .expired == false and (from_fork | not)) | .id | tostring] | join(" ")) else "-" end' "$tmp/body" 2> /dev/null) || j=-
      if [[ $j =~ ^ids:([0-9 ]*)$ ]]; then R=list V=${BASH_REMATCH[1]}; fi ;;
    zip:200) R=got ;;
    *:429 | *:5??) R=retry ;;
  esac
}

# nap <seconds>: sleeps, unless that would pass the deadline (then 1)
nap() {
  (( EPOCHSECONDS + $1 < deadline )) || return 1
  sleep "$1" & child=$!
  wait "$child"; child=""
}

# ask <kind> <what> <cap> <method> <url> [curl args...]: http + classify, asked again on a retry (after Retry-After
# in seconds when given, else the backoff) while time is left. Ends with R anything but retry.
ask() {
  local kind=$1 what=$2 backoff=$CENTRAL_BACKOFF w ra why; shift 2
  while :; do
    http "$@"
    classify "$kind" "${expect:-}"
    [[ $R == retry ]] || return 0
    ra=$(awk 'tolower($1) == "retry-after:" { v = $2 } END { print v }' "$tmp/headers" 2> /dev/null | tr -d '\r') || ra=""
    if [[ $ra =~ ^[0-9]{1,6}$ ]]; then w=$(( 10#$ra )); why="asked to wait"
    else w=$backoff; why="backing off"; backoff=$(( backoff * 2 > CENTRAL_BACKOFF_MAX ? CENTRAL_BACKOFF_MAX : backoff * 2 )); fi
    if ! nap "$w"; then
      say "$what: answered $code (curl $crc), and waiting $w s more would pass this check's $CENTRAL_BUDGET s"
      R=unknown; return 0
    fi
    say "$what: answered $code (curl $crc); $why $w s"
  done
}

# a letter, digit or _ first: "." and ".." would be path segments, which curl resolves to another file
coord_re='^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$'
check_coords() { local c; for c in "$@"; do [[ $c =~ $coord_re ]] || cant "not a Maven coordinate: $c"; done; }
version_re='^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$'
id_re='^[0-9a-fA-F-]{8,64}$'

# portal_published <group> <artifact> <version>: R yes, no or unknown
portal_published() {
  ask published "the Central Portal, on whether $2 $3 is published" 60 GET \
      "$portal_url/api/v1/publisher/published?namespace=$1&name=$2&version=$3" --config "$portal_auth" --max-filesize 1048576
}
# repo1_probe <kind> <group> <artifact> <version> <ext> [curl args]: R yes, no or unknown
repo1_probe() {
  local kind=$1 g=$2 a=$3 v=$4 ext=$5 cap=60; shift 5
  [[ $kind == get ]] && cap=600
  ask "$kind" "repo1.maven.org, on $a-$v.$ext" "$cap" "$( [[ $kind == head ]] && echo HEAD || echo GET )" \
      "$repo1_url/${g//.//}/$a/$v/$a-$v.$ext" "$@"
}

# --- the state of an upload ---------------------------------------------------------------------------------------------
# A state dir holds at most two files: intent ("run=<id> attempt=<n>", written before the upload) and id (the deployment).
state_id() {   # sets sid when the dir holds a valid id; cant on a garbled one
  sid=""
  [[ -e $1/id ]] || return 0
  sid=$(tr -d ' \r\n' < "$1/id")
  [[ $sid =~ $id_re ]] || cant "$1/id doesn't hold a deployment id: look at the Central Portal's deployments"
}
this_attempt() {   # sets mark, the intent marker this attempt writes
  [[ ${GITHUB_RUN_ID:-} =~ ^[0-9]{1,20}$ && ${GITHUB_RUN_ATTEMPT:-} =~ ^[0-9]{1,6}$ ]] \
    || cant "GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT must be set (the upload's intent marker names the attempt)"
  mark="run=$GITHUB_RUN_ID attempt=$GITHUB_RUN_ATTEMPT"
}
intent_stop() {   # an attempt may have uploaded, and nothing says which deployment: only a person can tell
  local v=$1
  say error "An earlier attempt meant to upload Fornax4j $v to the Central Portal and kept no deployment id, so it may or may not have uploaded. Nothing is uploaded until a person checks: on central.sonatype.com, Publish, Deployments, find the deployments named fornax4j-$v (couldn't tell)"
  say "  PUBLISHED: Central has it. Re-run, and this step finds it published."
  say "  PUBLISHING, VALIDATED, VALIDATING or PENDING: wait until it is PUBLISHED, then re-run."
  say "  FAILED: Central refused it. Fix it on main and release the next patch version."
  say "  None at all: no upload happened. Delete the artifact central-deployment-$v (Actions, the run that kept it, Artifacts), then re-run."
  exit 2
}

# wait_deployment <id> <until>: until PUBLISHING (validated, being published) or PUBLISHED; answers. The Portal must
# name the deployment fornax4j-<version> ($v), as the upload did.
wait_deployment() {
  local id=$1 until=$2 expect=fornax4j-$v
  while :; do
    ask status "the Central Portal, on deployment $id" 60 POST "$portal_url/api/v1/publisher/status?id=$id" \
        --config "$portal_auth" --max-filesize 1048576
    [[ $R == state ]] || cant "The Central Portal gave no state for deployment $id of fornax4j-$v (answered $code)"
    case $V in
      PUBLISHED) say "Deployment $id is PUBLISHED"; answer published ;;
      PUBLISHING) if [[ $until == PUBLISHING ]]; then say "Deployment $id is PUBLISHING: validated, and Central is publishing it"; answer publishing; fi ;;
      FAILED) say error "The Central Portal failed deployment $id: its validation errors are on central.sonatype.com, Publish, Deployments"; answer failed ;;
    esac
    say "Deployment $id is $V: asking again in $CENTRAL_POLL s"
    nap "$CENTRAL_POLL" || cant "Deployment $id is still $V after this check's $CENTRAL_BUDGET s; run it again, which waits on the same deployment"
  done
}

# --- subcommands --------------------------------------------------------------------------------------------------------
case $cmd in
  exists)
    (( $# == 3 || $# == 4 )) || usage
    g=$1 a=$2 v=$3 ext=${4:-jar}
    [[ $ext == jar || $ext == pom ]] || usage
    check_coords "$g" "$a" "$v"
    if [[ -n $portal_auth ]]; then
      # the Portal gets a quarter of the budget (at least 30 s), so that repo1 still has time when the Portal can't tell
      pb=$(( CENTRAL_BUDGET / 4 > 30 ? CENTRAL_BUDGET / 4 : 30 ))
      full=$deadline deadline=$(( EPOCHSECONDS + (pb < CENTRAL_BUDGET ? pb : CENTRAL_BUDGET) ))
      portal_published "$g" "$a" "$v"
      deadline=$full
      case $R in
        yes) say "$a $v is on Maven Central (the Central Portal says it is published)"; answer yes ;;
        no) say "$a $v isn't on Maven Central (the Central Portal says it isn't published)"; answer no ;;
      esac
      say "The Central Portal couldn't tell whether $a $v is published (answered $code): asking repo1.maven.org"
    fi
    repo1_probe head "$g" "$a" "$v" "$ext"
    case $R in
      yes) say "$a $v is on Maven Central (repo1.maven.org)"; answer yes ;;
      no) say "$a $v isn't on Maven Central (a 404 from repo1.maven.org)"; answer no ;;
    esac
    cant "Whether $a $v is on Maven Central: repo1.maven.org last answered $code, which isn't saying it's not there" ;;

  published)
    (( $# >= 3 )) || usage
    need_portal
    g=$1 v=$2; shift 2
    check_coords "$g" "$v" "$@"
    yes=0 no=0
    for a in "$@"; do
      portal_published "$g" "$a" "$v"
      case $R in
        yes) yes=$(( yes + 1 )) ;;
        no) no=$(( no + 1 )) ;;
        *) cant "The Central Portal couldn't tell whether $a $v is published (answered $code)" ;;
      esac
    done
    say "The Central Portal says $yes of $# are published at $v"
    if (( no == 0 )); then answer yes; elif (( yes == 0 )); then answer no; else answer mixed; fi ;;

  fetch)
    (( $# == 4 )) || usage
    check_coords "$1" "$2" "$3"
    repo1_probe get "$1" "$2" "$3" jar
    case $R in
      yes) mv "$tmp/body" "$4"; say "Downloaded $2-$3.jar from repo1.maven.org"; answer fetched ;;
      no) say "$2 $3 isn't on Maven Central (a 404 from repo1.maven.org)"; answer absent ;;
    esac
    cant "Downloading $2-$3.jar: repo1.maven.org last answered $code" ;;

  state-fetch)
    (( $# == 2 )) || usage
    v=$1 state=$2
    [[ $v =~ $version_re ]] || cant "not a version: $v"
    [[ ${GITHUB_REPOSITORY:-} =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || cant "GITHUB_REPOSITORY must be set"
    [[ ${GH_TOKEN:-} =~ ^[A-Za-z0-9_.-]{1,255}$ ]] || cant "GH_TOKEN must be set"
    { printf 'header = "Authorization: Bearer '; printf '%s' "$GH_TOKEN"; printf '"\n'; } > "$tmp/github.cfg"
    unset GH_TOKEN
    mkdir -p "$state"
    found=0
    for kind in intent id; do
      artifact_name=central-deployment-$v; [[ $kind == intent ]] || artifact_name+=-id; expect=$artifact_name
      ask artifacts "GitHub, on the artifact $artifact_name" 30 GET \
          "$api_url/repos/$GITHUB_REPOSITORY/actions/artifacts?name=$artifact_name&per_page=100" \
          --config "$tmp/github.cfg" -H 'Accept: application/vnd.github+json' --max-filesize 1048576
      [[ $R == list ]] || cant "GitHub didn't list the artifacts named $artifact_name (answered $code)"
      read -ra ids <<< "$V"
      (( ${#ids[@]} <= 1 )) || cant "${#ids[@]} artifacts are named $artifact_name; there should be one at most"
      (( ${#ids[@]} == 1 )) || continue
      ask zip "GitHub, downloading $artifact_name" 60 GET "$api_url/repos/$GITHUB_REPOSITORY/actions/artifacts/${ids[0]}/zip" \
          --config "$tmp/github.cfg" -L --max-filesize 1048576
      [[ $R == got ]] || cant "GitHub didn't give the artifact $artifact_name (answered $code)"
      rm -rf "$tmp/unzip"; mkdir "$tmp/unzip"
      unzip -qq "$tmp/body" -d "$tmp/unzip" 2> /dev/null || cant "The artifact $artifact_name isn't a zip"
      [[ $(find "$tmp/unzip" -mindepth 1 | wc -l) == 1 && -f $tmp/unzip/$kind && ! -L $tmp/unzip/$kind ]] \
        || cant "The artifact $artifact_name holds something other than its $kind file"
      if [[ $kind == intent ]]; then
        [[ $(< "$tmp/unzip/intent") =~ ^run=[0-9]{1,20}\ attempt=[0-9]{1,6}$ ]] || cant "The artifact $artifact_name isn't an intent marker"
      else
        [[ $(tr -d ' \r\n' < "$tmp/unzip/id") =~ $id_re ]] || cant "The artifact $artifact_name doesn't hold a deployment id"
      fi
      cp "$tmp/unzip/$kind" "$state/$kind"
      found=$(( found + 1 ))
      say "Found $artifact_name (artifact ${ids[0]})"
    done
    if (( found )); then answer found; fi
    say "No run of $GITHUB_REPOSITORY kept an upload of Fornax4j $v"
    answer none ;;

  prepare)
    (( $# == 2 )) || usage
    v=$1 state=$2
    [[ $v =~ $version_re ]] || cant "not a version: $v"
    [[ -d $state ]] || cant "no state dir $state"
    need_portal
    state_id "$state"
    if [[ -n $sid ]]; then
      # publish waits on it, and never uploads again: whether Central has the version yet changes nothing
      say "An earlier attempt uploaded deployment $sid: not asking whether Fornax4j $v is published"
      answer deployment
    fi
    portal_published org.fornax4j fornax-core "$v"
    case $R in
      yes) say notice "Fornax4j $v is already published on Maven Central: not uploading it again"; answer published ;;
      no) ;;
      *) cant "Whether Fornax4j $v is published: the Central Portal answered $code, so nothing was uploaded; re-run the job" ;;
    esac
    # published:false isn't "absent" by itself: a deployment can be VALIDATING or PUBLISHING. The intent marker says
    # whether any attempt of any run may have uploaded one (state-fetch looks across every run).
    [[ ! -e $state/intent ]] || intent_stop "$v"
    this_attempt
    printf '%s\n' "$mark" > "$state/intent"
    say "Fornax4j $v isn't published, and no run has uploaded it: this attempt uploads it, once its intent is kept"
    answer absent ;;

  publish)
    (( $# == 3 )) || usage
    bundle=$1 v=$2 state=$3
    [[ $v =~ $version_re ]] || cant "not a version: $v"
    [[ -f $bundle ]] || cant "no bundle $bundle"
    [[ -d $state ]] || cant "no state dir $state"
    need_portal
    state_id "$state"
    if [[ -n $sid ]]; then
      say "Waiting on deployment $sid, which an earlier attempt uploaded; not uploading again"
      wait_deployment "$sid" PUBLISHING
    fi
    [[ -e $state/intent ]] || cant "publish uploads only after prepare answered absent in this attempt"
    this_attempt
    [[ $(< "$state/intent") == "$mark" ]] || intent_stop "$v"
    ask upload "the Central Portal, on the upload of $(basename "$bundle")" 900 POST \
        "$portal_url/api/v1/publisher/upload?name=fornax4j-$v&publishingType=AUTOMATIC" \
        --config "$portal_auth" --max-filesize 1048576 -F "bundle=@$bundle;type=application/octet-stream"
    case $R in
      id)
        printf '%s\n' "$V" > "$state/id"
        say "Uploaded $(basename "$bundle") for Fornax4j $v: deployment $V"
        wait_deployment "$V" PUBLISHING ;;
      refused) say error "The Central Portal refused the upload (answered $code), so it took nothing. Fix the cause, delete the artifact central-deployment-$v (Actions, the run, Artifacts), then re-run."; answer refused ;;
    esac
    say error "The Central Portal answered $code (curl $crc) to the upload, so it may or may not have taken the bundle."
    intent_stop "$v" ;;

  await-published)
    (( $# == 2 )) || usage
    v=$1 state=$2
    [[ $v =~ $version_re ]] || cant "not a version: $v"
    need_portal
    sid=""; [[ ! -d $state ]] || state_id "$state"
    [[ -z $sid ]] || wait_deployment "$sid" PUBLISHED
    while :; do
      portal_published org.fornax4j fornax-bom "$v"
      case $R in
        yes) say "The Central Portal says fornax-bom $v is published"; answer published ;;
        no) ;;
        *) cant "The Central Portal couldn't tell whether fornax-bom $v is published (answered $code)" ;;
      esac
      say "fornax-bom $v isn't published yet: asking again in $CENTRAL_POLL s"
      nap "$CENTRAL_POLL" || cant "fornax-bom $v still isn't published after this check's $CENTRAL_BUDGET s"
    done ;;

  await-served)
    (( $# == 0 )) || usage
    files=()
    while IFS= read -r line || [[ -n $line ]]; do
      [[ -n ${line// /} ]] || continue
      read -ra f <<< "$line"
      (( ${#f[@]} == 3 || ${#f[@]} == 4 )) && [[ ${f[3]:-jar} == jar || ${f[3]:-jar} == pom ]] \
        || cant "not <group> <artifact> <version> [jar|pom]: $line"
      check_coords "${f[@]:0:3}"
      files+=("$line")
    done
    (( ${#files[@]} )) || cant "no files on stdin"
    # A release appears as one deployment: while the first file isn't there the rest aren't either, so only the first
    # missing one is polled, and the rest are asked about once each after it
    wait_for=$CENTRAL_POLL i=0
    while (( i < ${#files[@]} )); do
      read -ra f <<< "${files[i]}"
      repo1_probe head "${f[0]}" "${f[1]}" "${f[2]}" "${f[3]:-jar}"
      case $R in
        yes) i=$(( i + 1 )); continue ;;
        no) ;;
        *) cant "${f[1]} ${f[2]}: repo1.maven.org last answered $code ($i of ${#files[@]} files served); re-run the job" ;;
      esac
      say "${f[1]} ${f[2]} isn't served yet ($i of ${#files[@]} files served): asking again in $wait_for s"
      if ! nap "$wait_for"; then
        say error "${f[1]} ${f[2]} isn't on repo1.maven.org (a 404) after this check's $CENTRAL_BUDGET s: $i of ${#files[@]} files served"
        answer missing
      fi
      wait_for=$(( wait_for * 2 > 300 ? 300 : wait_for * 2 ))
    done
    say "All ${#files[@]} files are served by repo1.maven.org"
    answer served ;;
esac
